package com.aymankhattab.nateq.core.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.util.Log
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * معقدة المعاملات الموحدة للإعدادات.
 */
data class SettingsTransaction(
    val clearFirst: Boolean = false,
    val removals: List<String> = emptyList(),
    val puts: Map<String, Any?> = emptyMap()
)

/**
 * نتيجة تنفيذ معاملة الإعدادات بعد الحفظ.
 */
data class TransactionResult(
    val success: Boolean,
    val revision: Long,
    val snapshot: Map<String, Any?>,
    /** المفاتيح المتغيّرة فقط؛ null تعني حذف المفتاح. */
    val changes: Map<String, Any?> = emptyMap(),
    val cleared: Boolean = false
)

/** سجلّ تغيير جزئي واحد يُحتفظ به في العملية المالكة للمزوّد. */
internal data class ChangeRecord(
    val revision: Long,
    val changes: Map<String, Any?>,
    val cleared: Boolean
)

/**
 * سلطة الحفظ والتسلسل الموحدة للإعدادات عبر كافة عمليات التطبيق.
 * تضمن كتابة ذرية واحدة على أحدث حالة مع تجنب مسارات الكتابة
 * القديمة المسببة لتعارضات التعديل.
 */
object SettingsAuthority {

    const val METHOD_APPLY_CHANGES = "apply_changes"
    const val METHOD_GET_SNAPSHOT = "get_snapshot"
    const val METHOD_GET_CHANGES = "get_changes"

    const val EXTRA_CLEAR = "extra_clear"
    const val EXTRA_REMOVALS = "extra_removals"
    const val EXTRA_PUTS = "extra_puts"
    const val EXTRA_STRING_SET_KEYS = "extra_string_set_keys"
    const val EXTRA_SUCCESS = "extra_success"
    const val EXTRA_REVISION = "extra_revision"
    const val EXTRA_SNAPSHOT = "extra_snapshot"
    const val EXTRA_CHANGES = "extra_changes"
    const val EXTRA_SINCE_REVISION = "extra_since_revision"
    const val EXTRA_CLEAR_CHANGES = "extra_clear_changes"

    private const val TAG = "SettingsAuthority"
    private const val MAX_CHANGE_RECORDS = 128

    /** ملف مستقل: مسح الإعدادات لا يمسّ أساس المراجعة أبداً. */
    private const val REVISION_ANCHOR_PREFS = "nateq_revision_anchor"
    private const val REVISION_ANCHOR_KEY = "revision_base"

    private val writeLock = Any()
    private val revisionLock = Any()
    private val globalRevision = AtomicLong(1L)
    private val changeLog = ConcurrentLinkedQueue<ChangeRecord>()

    @Volatile
    private var revisionSeeded = false

    @Volatile
    private var authorityContext: Context? = null

    @androidx.annotation.VisibleForTesting
    @Volatile
    var forceIpcForTesting: Boolean = false

    /**
     * تنفيذ معاملة كتابة من خلال ContentProvider أو
     * محلياً عند غيابه.
     */
    fun commitTransaction(
        context: Context,
        tx: SettingsTransaction
    ): TransactionResult {
        val appCtx = context.applicationContext ?: context
        val bundle = transactionToBundle(tx)
        val keyNames = changedKeyNames(tx)

        // محاولة واحدة إضافية عند فشل IPC — الفشل يُسجَّل بمستوى W
        // مع اسم المفتاح فقط (لا قيم)، فلا تُسقط الكتابة صامتةً.
        var resultBundle: Bundle? = null
        for (attempt in 1..2) {
            try {
                resultBundle = appCtx.contentResolver.call(
                    SettingsChangeProvider.uri(),
                    METHOD_APPLY_CHANGES,
                    null,
                    bundle
                )
            } catch (t: Exception) {
                Log.w(
                    TAG,
                    "[IpcWriteFailed] attempt=$attempt keys=$keyNames " +
                        "error=${t.javaClass.simpleName}"
                )
                resultBundle = null
            }
            if (resultBundle != null &&
                resultBundle.containsKey(EXTRA_SUCCESS) &&
                resultBundle.getBoolean(EXTRA_SUCCESS, false)
            ) {
                break
            }
            if (attempt == 1) {
                Log.w(
                    TAG,
                    "[IpcWriteFailed] attempt=1 keys=$keyNames " +
                        "— إعادة محاولة واحدة"
                )
            }
        }

        if (resultBundle != null &&
            resultBundle.containsKey(EXTRA_SUCCESS)
        ) {
            val success = resultBundle.getBoolean(EXTRA_SUCCESS, false)
            val (rev, changes, cleared) = bundleToChanges(resultBundle)
            if (!success) {
                Log.w(
                    TAG,
                    "[IpcWriteFailed] attempt=2 keys=$keyNames " +
                        "— فشل نهائي، الكتابة لم تُنفَّذ"
                )
            }
            return TransactionResult(
                success = success,
                revision = rev,
                snapshot = emptyMap(),
                changes = changes,
                cleared = cleared
            )
        }

        val isChild = !com.aymankhattab.nateq.util.ProcessUtils
            .isMainProcess(appCtx)
        if (isChild && !forceIpcForTesting) {
            return TransactionResult(
                success = false,
                revision = currentRevision(appCtx),
                snapshot = emptyMap()
            )
        }

        // مسار بديل محلي في العملية الموثوقة أو في الاختبارات
        return applyDirectly(appCtx, tx)
    }

    /**
     * تسجيل كتابة محلية في العملية المالكة للمزوّد. المزوّد يعمل في
     * العملية الرئيسية، لذا تُسجَّل هنا المراجعة والتغييرات الجزئية
     * حتى يقرأها :tts عبر [getChanges] بدل تفكيك ملف XML كاملاً.
     */
    fun recordLocalChanges(tx: SettingsTransaction): Long {
        val changes = LinkedHashMap<String, Any?>()
        tx.removals.forEach { changes[it] = null }
        for ((key, value) in tx.puts) {
            changes[key] = value
        }
        if (tx.clearFirst) {
            changes.clear()
            changes.putAll(tx.puts.filterValues { it != null })
        }
        // لا سياق في توقيع هذه الدالة؛ يُستخدم السياق المخزّن عند البذر.
        val rev = nextRevision(null)
        changeLog.add(ChangeRecord(rev, HashMap(changes), tx.clearFirst))
        while (changeLog.size > MAX_CHANGE_RECORDS) {
            changeLog.poll()
        }
        return rev
    }

    /**
     * استرجاع أحدث لقطة ورقم مراجعة من السلطة الموثوقة.
     */
    fun getSnapshot(
        context: Context
    ): Pair<Long, Map<String, Any?>> {
        val appCtx = context.applicationContext ?: context
        var resultBundle: Bundle? = null
        try {
            resultBundle = appCtx.contentResolver.call(
                SettingsChangeProvider.uri(),
                METHOD_GET_SNAPSHOT,
                null,
                null
            )
        } catch (_: Exception) {
            resultBundle = null
        }

        if (resultBundle != null &&
            resultBundle.containsKey(EXTRA_REVISION)
        ) {
            return bundleToSnapshot(resultBundle)
        }

        val prefs = getAuthoritativePrefs(appCtx)
        return Pair(currentRevision(appCtx), HashMap(prefs.all))
    }

    /**
     * التغييرات الجزئية منذ مراجعة معلومة — تُقرأ في :tts بدل تفكيك
     * ملف XML كامل ومقارنة خريطتين كاملتين.
     */
    fun getChanges(
        context: Context,
        sinceRevision: Long
    ): Triple<Long, Map<String, Any?>, Boolean> {
        val appCtx = context.applicationContext ?: context
        val args = Bundle().apply {
            putLong(EXTRA_SINCE_REVISION, sinceRevision)
        }
        val b = runCatching {
            appCtx.contentResolver.call(
                SettingsChangeProvider.uri(),
                METHOD_GET_CHANGES,
                null,
                args
            )
        }.getOrNull()
        if (b != null && b.containsKey(EXTRA_SUCCESS)) {
            return bundleToChanges(b)
        }
        return Triple(currentRevision(appCtx), emptyMap(), false)
    }

    fun getChangesBundle(sinceRevision: Long): Bundle {
        val merged = LinkedHashMap<String, Any?>()
        var latest = sinceRevision
        var cleared = false
        for (record in changeLog) {
            if (record.revision <= sinceRevision) continue
            if (record.cleared) {
                merged.clear()
                cleared = true
            }
            merged.putAll(record.changes)
            latest = maxOf(latest, record.revision)
        }
        val b = Bundle()
        b.putBoolean(EXTRA_SUCCESS, true)
        b.putLong(EXTRA_REVISION, latest)
        b.putBoolean(EXTRA_CLEAR_CHANGES, cleared)
        putValues(b, EXTRA_CHANGES, merged)
        return b
    }

    /**
     * معالجة نداء IPC من مزود الإعدادات.
     */
    fun applyFromIpc(
        context: Context,
        extras: Bundle
    ): Bundle {
        val tx = bundleToTransaction(extras)
        val result = applyDirectly(context, tx)
        return resultChangesToBundle(result)
    }

    /**
     * تجهيز حزمة اللقطة الحالية لمزود الإعدادات.
     */
    fun getSnapshotBundle(context: Context): Bundle {
        val prefs = getAuthoritativePrefs(context)
        val result = TransactionResult(
            success = true,
            revision = currentRevision(context),
            snapshot = HashMap(prefs.all)
        )
        return resultToBundle(result)
    }

    /**
     * تطبيق المعاملة مباشرة على المخزن الموثوق مع
     * قفل تزامني.
     */
    fun applyDirectly(
        context: Context,
        tx: SettingsTransaction
    ): TransactionResult {
        val appCtx = context.applicationContext ?: context
        val changes = LinkedHashMap<String, Any?>()
        val result = synchronized(writeLock) {
            val prefs = getAuthoritativePrefs(appCtx)
            val editor = prefs.edit()
            if (tx.clearFirst) editor.clear()
            for (key in tx.removals) {
                editor.remove(key)
                changes[key] = null
            }
            for ((key, value) in tx.puts) {
                when (value) {
                    null -> {
                        editor.remove(key)
                        changes[key] = null
                    }
                    is String -> {
                        editor.putString(key, value)
                        changes[key] = value
                    }
                    is Int -> {
                        editor.putInt(key, value)
                        changes[key] = value
                    }
                    is Long -> {
                        editor.putLong(key, value)
                        changes[key] = value
                    }
                    is Float -> {
                        editor.putFloat(key, value)
                        changes[key] = value
                    }
                    is Boolean -> {
                        editor.putBoolean(key, value)
                        changes[key] = value
                    }
                    is Set<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        val set = (value as Set<String>).toSet()
                        editor.putStringSet(key, set)
                        changes[key] = set
                    }
                }
            }

            // apply بدل commit: لا fsync على خيط الاستدعاء. الإشعار يُرسل
            // بعد القفل حتى لا يجري IPC داخل synchronized.
            editor.apply()
            val rev = nextRevision(appCtx)
            if (tx.clearFirst) {
                changes.clear()
                changes.putAll(tx.puts.filterValues { it != null })
            }
            changeLog.add(
                ChangeRecord(rev, HashMap(changes), tx.clearFirst)
            )
            while (changeLog.size > MAX_CHANGE_RECORDS) {
                changeLog.poll()
            }
            rev
        }

        runCatching {
            appCtx.contentResolver.notifyChange(
                SettingsChangeProvider.uri(),
                null
            )
        }
        return TransactionResult(
            success = true,
            revision = result,
            snapshot = emptyMap(),
            changes = changes,
            cleared = tx.clearFirst
        )
    }

    /**
     * حفظ سياق التطبيق مرة واحدة لكل عملية حتى يستطيع [recordLocalChanges]
     * — بلا سياق صريح — الوصول إلى ملف أساس المراجعة.
     */
    private fun rememberContext(context: Context?) {
        val app = context?.applicationContext ?: context ?: return
        authorityContext = app
    }

    private fun anchorPrefs(context: Context?): SharedPreferences? {
        rememberContext(context)
        val app = context?.applicationContext ?: authorityContext
            ?: return null
        return app.getSharedPreferences(
            REVISION_ANCHOR_PREFS,
            Context.MODE_PRIVATE
        )
    }

    /**
     * البذر مرة واحدة لكل عملية من max(المحفوظ، الساعة). التحديث بـ max
     * يمنع النكس حتى لو سبقت كتاباتٌ البذرَ في الذاكرة.
     */
    private fun seedRevisionLocked(prefs: SharedPreferences?) {
        if (revisionSeeded) return
        val stored = prefs?.getLong(REVISION_ANCHOR_KEY, 0L) ?: 0L
        val floor = maxOf(stored, System.currentTimeMillis())
        globalRevision.updateAndGet { maxOf(it, floor) }
        if (prefs != null) {
            prefs.edit()
                .putLong(REVISION_ANCHOR_KEY, globalRevision.get())
                .commit()
            revisionSeeded = true
        }
    }

    /** قراءة تضمن البذر قبل أي استخدام للمراجعة. */
    private fun currentRevision(context: Context?): Long =
        synchronized(revisionLock) {
            seedRevisionLocked(anchorPrefs(context))
            globalRevision.get()
        }

    /** زيادة تحفظ الأساس الجديد ليصمد أمام إعادة تشغيل العملية. */
    private fun nextRevision(context: Context?): Long =
        synchronized(revisionLock) {
            val prefs = anchorPrefs(context)
            seedRevisionLocked(prefs)
            val rev = globalRevision.incrementAndGet()
            prefs?.edit()?.putLong(REVISION_ANCHOR_KEY, rev)?.commit()
            rev
        }

    /**
     * محاكاة إقلاع عملية جديدة: يُصفّر البذر في الذاكرة ويُحذف الأساس
     * المحفوظ، فيُعاد البذر من الساعة عند أول قراءة أو كتابة.
     */
    @androidx.annotation.VisibleForTesting
    fun resetRevisionStateForTesting() {
        synchronized(revisionLock) {
            revisionSeeded = false
            globalRevision.set(1L)
            anchorPrefs(null)?.edit()?.clear()?.commit()
        }
    }

    /**
     * يفرّغ سجل التغييرات بين الاختبارات: مراجعة المستقبل المُختبَرة
     * لو بقيت في السجل لقفزت فوق كتابات الاختبارات التالية فتُرفض.
     */
    @androidx.annotation.VisibleForTesting
    fun clearChangeRecordsForTesting() {
        changeLog.clear()
    }

    fun getAuthoritativePrefs(context: Context): SharedPreferences {
        val appCtx = context.applicationContext ?: context
        rememberContext(appCtx)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            !isUserUnlocked(appCtx)
        ) {
            val deviceContext = appCtx.createDeviceProtectedStorageContext()
            return deviceContext.getSharedPreferences(
                SettingsRepository.BOOT_MIRROR_PREFS,
                Context.MODE_PRIVATE
            )
        }
        return appCtx.getSharedPreferences(
            SettingsRepository.NEW_PREFS,
            Context.MODE_PRIVATE
        )
    }

    private fun isUserUnlocked(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val um = context.getSystemService(UserManager::class.java)
            return um?.isUserUnlocked ?: true
        }
        return true
    }

    fun transactionToBundle(tx: SettingsTransaction): Bundle {
        val b = Bundle()
        b.putBoolean(EXTRA_CLEAR, tx.clearFirst)
        val allRemovals = LinkedHashSet(tx.removals)
        val puts = LinkedHashMap<String, Any?>()
        for ((key, value) in tx.puts) {
            if (value == null) allRemovals.add(key) else puts[key] = value
        }
        val (putsBundle, types) = typedValues(puts)
        b.putStringArrayList(EXTRA_REMOVALS, ArrayList(allRemovals))
        b.putBundle(EXTRA_PUTS, putsBundle)
        b.putStringArrayList(
            EXTRA_STRING_SET_KEYS,
            ArrayList(types.keySet().filter { types.getString(it) == TYPE_SET })
        )
        b.putBundle(EXTRA_PUTS + "_types", types)
        return b
    }

    fun bundleToTransaction(b: Bundle): SettingsTransaction {
        val clearFirst = b.getBoolean(EXTRA_CLEAR, false)
        val removals = b.getStringArrayList(EXTRA_REMOVALS) ?: emptyList()
        val types = b.getBundle(EXTRA_PUTS + "_types")
        val puts = readTyped(b.getBundle(EXTRA_PUTS), types)
        return SettingsTransaction(clearFirst, removals, puts)
    }

    fun resultToBundle(result: TransactionResult): Bundle {
        val b = Bundle()
        b.putBoolean(EXTRA_SUCCESS, result.success)
        b.putLong(EXTRA_REVISION, result.revision)
        val (snapBundle, types) = typedValues(result.snapshot)
        b.putBundle(EXTRA_SNAPSHOT, snapBundle)
        b.putStringArrayList(
            EXTRA_STRING_SET_KEYS,
            ArrayList(types.keySet().filter { types.getString(it) == TYPE_SET })
        )
        b.putBundle(EXTRA_SNAPSHOT + "_types", types)
        return b
    }

    fun bundleToSnapshot(b: Bundle): Pair<Long, Map<String, Any?>> {
        val rev = b.getLong(EXTRA_REVISION, 0L)
        return Pair(
            rev,
            readTyped(b.getBundle(EXTRA_SNAPSHOT), b.getBundle(
                EXTRA_SNAPSHOT + "_types"
            ))
        )
    }

    /** أسماء المفاتيح المتغيّرة فقط — تُستخدم في السجلات بلا قيم. */
    internal fun changedKeyNames(tx: SettingsTransaction): String {
        val names = LinkedHashSet<String>()
        names.addAll(tx.removals)
        names.addAll(tx.puts.keys)
        return names.joinToString(",")
    }

    private const val TYPE_STRING = "s"
    private const val TYPE_INT = "i"
    private const val TYPE_LONG = "l"
    private const val TYPE_FLOAT = "f"
    private const val TYPE_BOOL = "b"
    private const val TYPE_SET = "set"

    /** أنواع القيم تُخزَّن صراحةً لتُقرأ بلا Bundle.get المُهمَل. */
    private fun typedValues(
        values: Map<String, Any?>
    ): Pair<Bundle, Bundle> {
        val data = Bundle()
        val types = Bundle()
        for ((key, value) in values) {
            when (value) {
                is String -> {
                    types.putString(key, TYPE_STRING)
                    data.putString(key, value)
                }
                is Int -> {
                    types.putString(key, TYPE_INT)
                    data.putInt(key, value)
                }
                is Long -> {
                    types.putString(key, TYPE_LONG)
                    data.putLong(key, value)
                }
                is Float -> {
                    types.putString(key, TYPE_FLOAT)
                    data.putFloat(key, value)
                }
                is Boolean -> {
                    types.putString(key, TYPE_BOOL)
                    data.putBoolean(key, value)
                }
                is Set<*> -> {
                    types.putString(key, TYPE_SET)
                    @Suppress("UNCHECKED_CAST")
                    data.putStringArrayList(
                        key,
                        ArrayList(value as Set<String>)
                    )
                }
            }
        }
        return Pair(data, types)
    }

    private fun readTyped(
        data: Bundle?,
        types: Bundle?
    ): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        if (data == null) return map
        for (key in data.keySet()) {
            map[key] = when (types?.getString(key)) {
                TYPE_STRING -> data.getString(key)
                TYPE_INT -> data.getInt(key)
                TYPE_LONG -> data.getLong(key)
                TYPE_FLOAT -> data.getFloat(key)
                TYPE_BOOL -> data.getBoolean(key)
                TYPE_SET -> data.getStringArrayList(key)?.toSet()
                    ?: emptySet<String>()
                else -> null
            }
        }
        return map
    }

    /** إرسال القيم الجزئية فقط في حزمة IPC. */
    internal fun putValues(
        b: Bundle,
        key: String,
        values: Map<String, Any?>
    ) {
        val nonNull = LinkedHashMap<String, Any?>()
        val removedKeys = ArrayList<String>()
        for ((k, v) in values) {
            if (v == null) removedKeys.add(k) else nonNull[k] = v
        }
        val (data, types) = typedValues(nonNull)
        b.putBundle(key, data)
        b.putBundle(key + "_types", types)
        b.putStringArrayList(key + "_removed", removedKeys)
    }

    internal fun readValues(
        b: Bundle?,
        removedKeys: List<String> = emptyList(),
        types: Bundle? = null
    ): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        removedKeys.forEach { map[it] = null }
        map.putAll(readTyped(b, types))
        return map
    }

    fun resultChangesToBundle(result: TransactionResult): Bundle {
        val b = Bundle()
        b.putBoolean(EXTRA_SUCCESS, result.success)
        b.putLong(EXTRA_REVISION, result.revision)
        b.putBoolean(EXTRA_CLEAR_CHANGES, result.cleared)
        putValues(b, EXTRA_CHANGES, result.changes)
        return b
    }

    fun bundleToChanges(
        b: Bundle
    ): Triple<Long, Map<String, Any?>, Boolean> {
        val rev = b.getLong(EXTRA_REVISION, 0L)
        val cleared = b.getBoolean(EXTRA_CLEAR_CHANGES, false)
        val removed = b.getStringArrayList(
            EXTRA_CHANGES + "_removed"
        ) ?: emptyList()
        return Triple(
            rev,
            readValues(
                b.getBundle(EXTRA_CHANGES),
                removed,
                b.getBundle(EXTRA_CHANGES + "_types")
            ),
            cleared
        )
    }
}
