package com.aymankhattab.nateq.core.data

import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

/**
 * غلاف [SharedPreferences] يقرأ كل مفاتيحه من لقطة ذاكرة قابلة للاستبدال،
 * ويعيد توجيه الكتابة إلى المخزن الحقيقي على القرص، وينبّه [onChanged]
 * بعد كل التزام.
 *
 * تخدم هذه الطبقة المرحلة 6 (تحديث الإعدادات بين العمليتين بلا كتابةٍ
 * جرّاء القراءة): [SettingsRepository.reload] يستبدل اللقطة التي تُقرأ
 * منها القيم من ملخص قرصِ العملية الأخرى دون لمس المخزن — فلم يعد
 * كل تحديثٍ يعيد كتابة الملف ويرسل الاهتزاز للأطراف (ونقض السباق بين
 * العملية الرئيسية و :tts).
 *
 * [onChanged] يُستدعى بعد كل [apply]/[commit] ناجح ليتولى المتصل إبلاغ
 * العملية الأخرى عبر [SettingsChangeProvider] بلا علاقةٍ هنا بآلية البث.
 */
internal class SnapshotPrefs(
    @Volatile private var delegate: SharedPreferences,
    private val context: android.content.Context? = null,
    private val onChanged: () -> Unit = {},
    private val stampProvider: () -> Pair<Long, Long> = { 0L to 0L }
) : SharedPreferences {

    companion object {
        private val writeExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "nateq-prefs-writer").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY - 1
                }
            }

        fun awaitPendingWritesForTesting(timeoutMs: Long = 5000) {
            val latch = java.util.concurrent.CountDownLatch(1)
            writeExecutor.execute { latch.countDown() }
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    /**
     * رقم المراجعة المونوتوني للقطة الحالية.
     */
    @Volatile
    private var revision: Long = 0L

    fun getRevision(): Long = revision

    /**
     * كتابةٌ محلية أُطلقت بـ[apply] ولم يُعرف بعد أنها بلغت القرص، مع بصمةٍ
     * للملف لحظة الكتابة. تكشف [replaceSnapshot] بها أن قراءة القرص أقدم من
     * ذاكرة العملية فلا تُسقط تعديلاً لم يُفرَّغ بعد.
     */
    private data class PendingLocalWrite(
        val value: Any?,
        val stamp: Pair<Long, Long>
    )

    private val pendingLocalWrites =
        java.util.concurrent.ConcurrentHashMap<String, PendingLocalWrite>()

    /** ConcurrentHashMap يرفض القيم null، فتُستبعد من اللقطة. */
    private fun snapshotOf(
        values: Map<String, Any?>
    ): MutableMap<String, Any?> {
        val map: MutableMap<String, Any?> =
            ConcurrentHashMap<String, Any?>()
        values.forEach { (key, value) ->
            if (value != null) map[key] = value
        }
        return map
    }

    @Volatile
    private var snapshot: MutableMap<String, Any?> =
        snapshotOf(delegate.all)

    /** مفاتيح طرأت عليها كتابة وتنتظر تحديث مرآة الإقلاع. */
    private val mirrorKeys = ConcurrentHashMap.newKeySet<String>()

    /** مستمعو تغيّر التفضيلات في الذاكرة (محلياً وعبر IPC). */
    private val listeners =
        java.util.concurrent.CopyOnWriteArraySet<
            SharedPreferences.OnSharedPreferenceChangeListener
        >()

    private fun notifyListeners(changedKeys: Collection<String?>) {
        if (changedKeys.isEmpty() || listeners.isEmpty()) return
        changedKeys.distinct().forEach { key ->
            listeners.forEach { listener ->
                runCatching { listener.onSharedPreferenceChanged(this, key) }
            }
        }
    }

    fun drainMirrorKeys(): Set<String> = synchronized(this) {
        val drained = mirrorKeys.toSet()
        mirrorKeys.clear()
        drained
    }

    /** قراءة قيم مفاتيح بعينها من اللقطة الذاكرة بلا مسح كل المفاتيح. */
    fun snapshotValues(keys: Collection<String>): Map<String, Any?> {
        val current = snapshot
        return keys.associateWith { current[it] }
    }

    private val preferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            // كتابتنا المحلية حدّثت اللقطة بالفعل عبر applyLocalChanges؛
            // إعادة بنائها من delegate.all تعني مسح كل المفاتيح من القرص
            // بعد كل كتابة، وهو ما أُزيل من المسار السريع.
            if (key == null || pendingLocalWrites.containsKey(key)) {
                return@OnSharedPreferenceChangeListener
            }
            snapshot = snapshotOf(delegate.all)
            notifyListeners(listOf(key))
        }

    init {
        delegate.registerOnSharedPreferenceChangeListener(
            preferenceChangeListener
        )
    }

    /** يستبدل اللقطة التي تُقرأ منها القيم دون أي مساس بالقرص — جوهر
     *  الرحلة النظيفة في [SettingsRepository.reload].
     *
     * كتابةُ [apply] المحلية تظهر في ذاكرة العملية فوراً وتُفرَّغ على القرص
     * لاحقاً؛ فإن جاءت قراءةُ القرص (من إشعار المراقب) قبل التفريغ حملت
     * حالةً أقدم، وكان استبدالُ اللقطة بها يمحو التعديلَ من القراءة التالية
     * (سباقٌ ظهر في تسجيل تطبيق محمي ثم محوه فوراً). لذلك تُحفظ الكتابات
     * المحلية المعلّقة ما دامت بصمة الملف لم تتغيّر عن لحظة كتابتها: فحين
     * تتغيّر البصمة صار القرص أحدث (تفريغٌ أو كتابةُ عمليةٍ أخرى) فيُؤخذ.
     */
    fun replaceSnapshot(
        values: Map<String, Any?>,
        newRevision: Long = 0L
    ) {
        if (newRevision > 0 && newRevision < revision) {
            return
        }
        if (newRevision > 0) {
            revision = newRevision
        }
        if (pendingLocalWrites.isEmpty()) {
            val prev = snapshot
            val next = snapshotOf(values)
            snapshot = next
            val diff = (prev.keys + next.keys).filter { k ->
                prev[k] != next[k]
            }
            notifyListeners(diff)
            return
        }
        val currentStamp = stampProvider()
        val merged = HashMap<String, Any?>(values)
        pendingLocalWrites.forEach { (key, pending) ->
            when {
                pending.stamp != currentStamp ->
                    pendingLocalWrites.remove(key, pending)
                values[key] == pending.value ->
                    pendingLocalWrites.remove(key, pending)
                else -> merged[key] = pending.value
            }
        }
        val prev = snapshot
        val next = snapshotOf(merged)
        snapshot = next
        val diff = (prev.keys + next.keys).filter { k -> prev[k] != next[k] }
        notifyListeners(diff)
    }

    /**
     * يستبدل المخزن الحقيقي وينقل المراقبة إليه بعد فتح القفل (الأمر 6).
     */
    fun updateDelegate(newDelegate: SharedPreferences) {
        runCatching {
            delegate.unregisterOnSharedPreferenceChangeListener(
                preferenceChangeListener
            )
        }
        delegate = newDelegate
        runCatching {
            newDelegate.registerOnSharedPreferenceChangeListener(
                preferenceChangeListener
            )
        }
        pendingLocalWrites.clear()
        val prev = snapshot
        val next = snapshotOf(newDelegate.all)
        snapshot = next
        val diff = (prev.keys + next.keys).filter { k -> prev[k] != next[k] }
        notifyListeners(diff)
    }

    /**
     * تحديث اللقطة بالمفاتيح المتغيّرة وحدها — بلا إعادة قراءة كل المفاتيح
     * من القرص بعد كل كتابة.
     */
    private fun applyLocalChanges(
        clearFirst: Boolean,
        removals: List<String>,
        puts: Map<String, Any?>
    ) {
        val changedKeys = LinkedHashSet<String?>()
        synchronized(this) {
            if (clearFirst) {
                snapshot.keys.toList().forEach { mirrorKeys.add(it) }
                snapshot.clear()
                changedKeys.add(null)
            }
            removals.forEach { key ->
                val hadKey = snapshot.containsKey(key)
                snapshot.remove(key)
                mirrorKeys.add(key)
                if (hadKey) changedKeys.add(key)
            }
            puts.forEach { (key, value) ->
                val old = snapshot[key]
                if (value == null) {
                    snapshot.remove(key)
                    if (old != null) changedKeys.add(key)
                } else {
                    snapshot[key] = value
                    if (old != value) changedKeys.add(key)
                }
                mirrorKeys.add(key)
            }
        }
        notifyListeners(changedKeys)
    }

    /** تطبيق التغييرات الجزئية القادمة من العملية الأخرى. */
    fun applyChangesFromIpc(
        changes: Map<String, Any?>,
        cleared: Boolean,
        newRevision: Long
    ) {
        val changedKeys = LinkedHashSet<String?>()
        synchronized(this) {
            if (newRevision < revision) return
            revision = newRevision
            if (cleared) {
                snapshot.keys.toList().forEach { mirrorKeys.add(it) }
                snapshot.clear()
                changedKeys.add(null)
            }
            changes.forEach { (key, value) ->
                val old = snapshot[key]
                if (value == null) {
                    snapshot.remove(key)
                    if (old != null) changedKeys.add(key)
                } else {
                    snapshot[key] = value
                    if (old != value) changedKeys.add(key)
                }
                mirrorKeys.add(key)
            }
        }
        notifyListeners(changedKeys)
    }

    override fun getAll(): MutableMap<String, *> = HashMap(snapshot)

    override fun getString(key: String, defValue: String?): String? {
        val value = snapshot[key] ?: return defValue
        return if (value is String) value else defValue
    }

    override fun getStringSet(
        key: String,
        defValues: MutableSet<String>?
    ): MutableSet<String>? {
        val value = snapshot[key] ?: return defValues
        if (value !is Set<*>) return defValues
        @Suppress("UNCHECKED_CAST")
        return (value as Set<String>).toMutableSet()
    }

    override fun getInt(key: String, defValue: Int): Int {
        val value = snapshot[key] ?: return defValue
        return if (value is Int) value else defValue
    }

    override fun getLong(key: String, defValue: Long): Long {
        val value = snapshot[key] ?: return defValue
        return if (value is Long) value else defValue
    }

    override fun getFloat(key: String, defValue: Float): Float {
        val value = snapshot[key] ?: return defValue
        return if (value is Float) value else defValue
    }

    override fun getBoolean(key: String, defValue: Boolean): Boolean {
        val value = snapshot[key] ?: return defValue
        return if (value is Boolean) value else defValue
    }

    override fun contains(key: String): Boolean = snapshot.containsKey(key)

    override fun edit(): SharedPreferences.Editor = SnapshotEditor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        listeners.add(listener)
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        listeners.remove(listener)
    }

    /** محرر يجمّع تعديلاته ثم يطبقها معاملة موحدة. */
    private inner class SnapshotEditor : SharedPreferences.Editor {
        private var clearFirst = false
        private val removals = LinkedHashSet<String>()
        private val puts = LinkedHashMap<String, Any?>()

        override fun clear(): SharedPreferences.Editor =
            apply {
                clearFirst = true
                removals.clear()
                puts.clear()
            }

        override fun remove(key: String): SharedPreferences.Editor =
            apply {
                removals.add(key)
                puts.remove(key)
            }

        override fun putString(key: String, value: String?) =
            apply {
                if (value == null) {
                    removals.add(key)
                    puts.remove(key)
                } else {
                    removals.remove(key)
                    puts[key] = value
                }
            }

        override fun putStringSet(key: String, values: Set<String>?) =
            apply {
                if (values == null) {
                    removals.add(key)
                    puts.remove(key)
                } else {
                    removals.remove(key)
                    puts[key] = values
                }
            }

        override fun putInt(key: String, value: Int) =
            apply { puts[key] = value }

        override fun putLong(key: String, value: Long) =
            apply { puts[key] = value }

        override fun putFloat(key: String, value: Float) =
            apply { puts[key] = value }

        override fun putBoolean(key: String, value: Boolean) =
            apply { puts[key] = value }

        override fun commit(): Boolean {
            val tx = SettingsTransaction(
                clearFirst = clearFirst,
                removals = removals.toList(),
                puts = HashMap(puts)
            )
            val ctx = context
            val isChildProcess = ctx != null &&
                (!com.aymankhattab.nateq.util.ProcessUtils.isMainProcess(ctx) ||
                    SettingsAuthority.forceIpcForTesting)
            if (ctx != null && isChildProcess) {
                val result = SettingsAuthority.commitTransaction(ctx, tx)
                if (result.success) {
                    applyChangesFromIpc(
                        result.changes, result.cleared, result.revision
                    )
                    pendingLocalWrites.clear()
                    onChanged()
                    return true
                }
                return false
            } else {
                // تُسجَّل الكتابة المعلّقة قبل اللمس حتى يتجاهلها المستمع
                // فلا يعيد بناء اللقطة من القرص بعد كل تعديل محلي.
                val stampAtWrite = stampProvider()
                removals.forEach { key ->
                    pendingLocalWrites[key] =
                        PendingLocalWrite(null, stampAtWrite)
                }
                puts.forEach { (key, value) ->
                    pendingLocalWrites[key] =
                        PendingLocalWrite(value, stampAtWrite)
                }
                // apply بدل commit: لا fsync متزامن على خيط الواجهة.
                delegate.edit().also { applyOps(it) }.apply()
                revision = SettingsAuthority.recordLocalChanges(tx)
                applyLocalChanges(
                    clearFirst, removals.toList(), HashMap(puts)
                )
                pendingLocalWrites.clear()
                onChanged()
                return true
            }
        }

        override fun apply() {
            val tx = SettingsTransaction(
                clearFirst = clearFirst,
                removals = removals.toList(),
                puts = HashMap(puts)
            )
            val ctx = context
            val isChildProcess = ctx != null &&
                (!com.aymankhattab.nateq.util.ProcessUtils.isMainProcess(ctx) ||
                    SettingsAuthority.forceIpcForTesting)
            if (ctx != null && isChildProcess) {
                val stampAtWrite = stampProvider()
                val optimistic = HashMap(snapshot)
                if (clearFirst) optimistic.clear()
                removals.forEach { optimistic.remove(it) }
                for ((key, value) in puts) {
                    if (value == null) {
                        optimistic.remove(key)
                    } else {
                        optimistic[key] = value
                    }
                }
                snapshot = optimistic
                writeExecutor.execute {
                    val result = SettingsAuthority.commitTransaction(ctx, tx)
                    if (result.success) {
                        applyChangesFromIpc(
                            result.changes, result.cleared, result.revision
                        )
                        pendingLocalWrites.clear()
                        onChanged()
                    }
                }
            } else {
                val stampAtWrite = stampProvider()
                val keysBeforeClear = if (clearFirst) {
                    snapshot.keys.toList()
                } else {
                    emptyList()
                }
                // التسجيل قبل apply يمنع المستمع من مسح اللقطة وإعادة
                // قراءة كل المفاتيح فور كل كتابة محلية.
                keysBeforeClear.forEach { key ->
                    pendingLocalWrites[key] =
                        PendingLocalWrite(null, stampAtWrite)
                }
                removals.forEach { key ->
                    pendingLocalWrites[key] =
                        PendingLocalWrite(null, stampAtWrite)
                }
                puts.forEach { (key, value) ->
                    pendingLocalWrites[key] =
                        PendingLocalWrite(value, stampAtWrite)
                }
                delegate.edit().also { applyOps(it) }.apply()
                revision = SettingsAuthority.recordLocalChanges(tx)
                applyLocalChanges(
                    clearFirst, removals.toList(), HashMap(puts)
                )
                onChanged()
            }
        }

        private fun applyOps(editor: SharedPreferences.Editor) {
            if (clearFirst) editor.clear()
            removals.forEach { editor.remove(it) }
            for ((key, value) in puts) {
                when (value) {
                    null -> editor.remove(key)
                    is String -> editor.putString(key, value)
                    is Set<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        editor.putStringSet(key, value as Set<String>)
                    }
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                }
            }
        }
    }
}