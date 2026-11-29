package com.aymankhattab.nateq.core.data

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * تفويض طابور «اقرأ لاحقاً» — تخزين دائم لقائمة النصوص المحفوظة
 * مع معالجة آمنة للنصوص الطويلة، ومعرفات فريدة غير متصادمة،
 * ومقارنة موحدة تمنع التكرار الزائف، وعمليات غير حاجبة للمسار الساخن.
 */
internal class SettingsReadLaterDelegate(
    private val repo: SettingsRepository
) {

    private val writeGate = Any()
    private val writeVersion = AtomicLong(0L)

    // أحدث حالة جاهزة قبل أن يحدّث applyُ الـ prefs؛ تُقرأ تحت قفل repo.
    private var pendingJson: String? = null

    private data class PendingWrite(
        val version: Long,
        val json: String?
    )

    private data class ItemRead(
        val items: List<SettingsRepository.ReadLaterItem>,
        val pending: PendingWrite?
    )

    private data class FullTextRead(
        val diskText: String?,
        val items: List<SettingsRepository.ReadLaterItem>,
        val pending: PendingWrite?
    )

    private data class SaveOutcome(
        val result: SettingsRepository.ReadLaterSaveResult,
        val pending: PendingWrite?,
        val evicted: List<SettingsRepository.ReadLaterItem> =
            emptyList()
    )

    private data class DuplicateKey(
        val length: Int,
        val preview: String
    )

    /**
     * عدد قراءات ملفات النصوص الكاملة أثناء فحص التكرار —
     * يُستخدم لضمان قراءة كل عنصر مرشح مرة واحدة لا أكثر.
     */
    internal var duplicateFileReadCount = 0
        private set

    internal fun resetDuplicateFileReadCount() {
        duplicateFileReadCount = 0
    }

    private fun rawReadLaterLocked(): String? =
        pendingJson ?: repo.prefs.getString(
            SettingsRepository.KEY_READ_LATER, null
        )

    private fun stageWriteLocked(json: String?): PendingWrite {
        val version = writeVersion.incrementAndGet()
        pendingJson = json
        return PendingWrite(version, json)
    }

    /**
     * الكتابة الفعلية تتم هنا خارج synchronized(repo):
     * apply يحدّث لقطة الذاكرة فوراً ويؤجّل fsync، فلا نحجز قفل
     * القرّاء أثناء إعداد المحرّر. رقم الإصدار يمنع كتابةً قديمة
     * من إحياء عنصرٍ حُذف أو إسقاط عنصرٍ أُضيف أثناء انتظار الدور.
     */
    private fun persistReadLater(pending: PendingWrite) {
        synchronized(writeGate) {
            if (pending.version != writeVersion.get()) return
            val editor = repo.prefs.edit()
            val json = pending.json
            if (json == null) {
                editor.remove(SettingsRepository.KEY_READ_LATER)
            } else {
                editor.putString(SettingsRepository.KEY_READ_LATER, json)
            }
            editor.apply()
        }
        synchronized(repo) {
            if (pending.version == writeVersion.get()) {
                pendingJson = null
            }
        }
    }

    private fun parseExistingMaxId(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching {
            val arr = JSONArray(raw)
            var maxId = 0L
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optLong("id", 0L)
                if (id > maxId) maxId = id
            }
            maxId
        }.getOrDefault(0L)
    }

    private val idCounter: AtomicLong by lazy {
        val maxExisting = parseExistingMaxId(rawReadLaterLocked())
        val initial = maxOf(
            System.currentTimeMillis() * 1000L,
            maxExisting + 1L
        )
        AtomicLong(initial)
    }

    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ReadLaterStorageIO").apply { isDaemon = true }
    }

    internal val storageDir: File by lazy {
        File(repo.appContext.filesDir, "read_later_texts").apply {
            mkdirs()
        }
    }

    private fun generateUniqueId(): Long = idCounter.incrementAndGet()

    companion object {
        private val BIDI_AND_CONTROL_REGEX = Regex(
            "[\u200E\u200F\u061C\u202A-\u202E\u2066-\u2069\uFEFF]"
        )

        /**
         * توحيد صياغة النص لمقارنة التكرار والحفظ:
         * إزالة محارف bidi والتوجيه الخفية وتوحيد فواصل الأسطر والفراغات.
         */
        fun canonicalize(text: String): String {
            return text
                .replace(BIDI_AND_CONTROL_REGEX, "")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .trim()
        }
    }

    /**
     * قراءة الفهرس وترحيل المعرفات القديمة تحت قفل repo، دون لمس القرص
     * للالتزام؛ المتصل هو من يُخرج الكتابة الناتجة من القفل.
     */
    private fun readItemsLocked(loadFullText: Boolean): ItemRead {
        val raw = rawReadLaterLocked()
            ?: return ItemRead(emptyList(), null)
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<SettingsRepository.ReadLaterItem>(
                arr.length()
            )
            val seenIds = mutableSetOf<Long>()

            var migrated = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val textFromObj = obj.optString("text", "").trim()
                if (textFromObj.isEmpty()) continue

                var itemId = obj.optLong("id", 0L)
                val ts = obj.optLong("ts", 0L)
                val isTruncated = obj.optBoolean("trunc", false)
                val hasFull = obj.optBoolean("hasFull", false)
                val fullLen = obj.optInt(
                    "len",
                    if (isTruncated) {
                        SettingsRepository.MAX_READ_LATER_TEXT_CHARS
                    } else {
                        textFromObj.length
                    }
                )

                if (itemId <= 0L || itemId in seenIds) {
                    itemId = generateUniqueId()
                    migrated = true
                }
                seenIds.add(itemId)

                val itemText = if (loadFullText) {
                    val fullTextFile = File(storageDir, "text_$itemId.txt")
                    if (fullTextFile.exists()) {
                        runCatching {
                            fullTextFile.readText(StandardCharsets.UTF_8)
                        }.getOrDefault(textFromObj)
                    } else {
                        textFromObj
                    }
                } else {
                    textFromObj
                }

                out.add(
                    SettingsRepository.ReadLaterItem(
                        id = itemId,
                        text = itemText,
                        timestampMs = ts,
                        isTruncated = isTruncated,
                        hasFullText = hasFull || (!isTruncated &&
                            File(storageDir, "text_$itemId.txt").exists()),
                        fullTextLength = fullLen
                    )
                )
            }
            val pending = if (migrated) {
                stageWriteLocked(serializeReadLaterItems(out))
            } else {
                null
            }
            ItemRead(out, pending)
        }.getOrDefault(ItemRead(emptyList(), null))
    }

    /**
     * استرجاع عناصر اقرأ لاحقاً. افتراضياً لا يقرأ ملفات النصوص
     * الكاملة من القرص تجنباً لتعطيل خيط الواجهة.
     */
    fun getReadLaterItems(
        loadFullText: Boolean = false
    ): List<SettingsRepository.ReadLaterItem> {
        val read = synchronized(repo) {
            readItemsLocked(loadFullText)
        }
        read.pending?.let { persistReadLater(it) }
        return read.items
    }

    /**
     * استرجاع النص الكامل لعنصر محدد، من القرص إن وجد أو من المعاينة.
     */
    fun getReadLaterFullText(id: Long): String? {
        val read = synchronized(repo) {
            val file = File(storageDir, "text_$id.txt")
            val diskText = if (file.exists()) {
                runCatching {
                    file.readText(StandardCharsets.UTF_8)
                }.getOrNull()
            } else {
                null
            }
            if (!diskText.isNullOrEmpty()) {
                return@synchronized FullTextRead(diskText, emptyList(), null)
            }
            val parsed = readItemsLocked(loadFullText = false)
            FullTextRead(null, parsed.items, parsed.pending)
        }
        if (!read.diskText.isNullOrEmpty()) return read.diskText
        read.pending?.let { persistReadLater(it) }
        return read.items.firstOrNull { it.id == id }?.text
    }

    /**
     * قراءة النص الكامل لمرشح التكرار مرة واحدة؛ إن غاب الملف تُستعمل
     * المعاينة المخزّنة تماماً كما يفعل getReadLaterFullText.
     */
    private fun fullTextForDuplicateCheck(
        item: SettingsRepository.ReadLaterItem
    ): String? {
        val file = File(storageDir, "text_${item.id}.txt")
        if (file.exists()) {
            duplicateFileReadCount++
            val text = runCatching {
                file.readText(StandardCharsets.UTF_8)
            }.getOrNull()
            if (!text.isNullOrEmpty()) return text
        }
        return item.text
    }

    fun saveReadLaterText(
        text: String
    ): SettingsRepository.ReadLaterSaveResult {
        val outcome = synchronized(repo) {
            val canonical = canonicalize(text)
            if (canonical.isEmpty()) {
                return@synchronized SaveOutcome(
                    SettingsRepository.ReadLaterSaveResult.EMPTY,
                    null
                )
            }

            val read = readItemsLocked(loadFullText = false)
            val current = read.items.toMutableList()
            val canonTarget = canonical
            val targetLen = canonical.length
            val targetPreview = if (
                targetLen > SettingsRepository.MAX_READ_LATER_TEXT_CHARS
            ) {
                canonical.take(SettingsRepository.MAX_READ_LATER_TEXT_CHARS)
            } else {
                canonical
            }

            // فهرس (الطول، المعاينة) يُبنى مرة واحدة، ثم فحص O(1) لكل عنصر.
            val byKey = HashMap<
                DuplicateKey,
                MutableList<SettingsRepository.ReadLaterItem>
            >()
            for (item in current) {
                val key = DuplicateKey(item.fullTextLength, item.text)
                byKey.getOrPut(key) { ArrayList() }.add(item)
            }
            val targetKey = DuplicateKey(targetLen, targetPreview)
            val candidates = byKey[targetKey].orEmpty()
            val fullCache = HashMap<Long, String?>()
            val isDuplicate = if (
                targetLen <= SettingsRepository.MAX_READ_LATER_TEXT_CHARS
            ) {
                candidates.isNotEmpty()
            } else {
                candidates.any { item ->
                    val full = if (fullCache.containsKey(item.id)) {
                        fullCache[item.id]
                    } else {
                        val value = fullTextForDuplicateCheck(item)
                        fullCache[item.id] = value
                        value
                    }
                    full != null && canonicalize(full) == canonTarget
                }
            }

            if (isDuplicate) {
                return@synchronized SaveOutcome(
                    SettingsRepository.ReadLaterSaveResult.DUPLICATE,
                    read.pending
                )
            }

            val now = System.currentTimeMillis()
            val uniqueId = generateUniqueId()
            val isLongText =
                canonical.length > SettingsRepository.MAX_READ_LATER_TEXT_CHARS
            val policy = repo.getReadLaterLongTextPolicy()

            val itemText: String
            val resultStatus: SettingsRepository.ReadLaterSaveResult
            val hasFull: Boolean
            val isTruncated: Boolean
            val fullLen: Int

            if (isLongText) {
                if (policy == SettingsRepository.READ_LATER_POLICY_TRUNCATE) {
                    itemText = canonical.take(
                        SettingsRepository.MAX_READ_LATER_TEXT_CHARS
                    )
                    resultStatus =
                        SettingsRepository.ReadLaterSaveResult.SAVED_TRUNCATED
                    hasFull = false
                    isTruncated = true
                    fullLen = SettingsRepository.MAX_READ_LATER_TEXT_CHARS
                } else {
                    // حفظ ذري للنص الكامل أولاً قبل تحديث الفهرس
                    val fileSaved = saveExternalTextAtomic(uniqueId, canonical)
                    if (!fileSaved) {
                        return@synchronized SaveOutcome(
                            SettingsRepository.ReadLaterSaveResult.FAILED,
                            read.pending
                        )
                    }
                    itemText = canonical.take(
                        SettingsRepository.MAX_READ_LATER_TEXT_CHARS
                    )
                    resultStatus =
                        SettingsRepository.ReadLaterSaveResult.SAVED
                    hasFull = true
                    isTruncated = false
                    fullLen = canonical.length
                }
            } else {
                itemText = canonical
                resultStatus = SettingsRepository.ReadLaterSaveResult.SAVED
                hasFull = false
                isTruncated = false
                fullLen = canonical.length
            }

            current.add(
                0,
                SettingsRepository.ReadLaterItem(
                    id = uniqueId,
                    text = itemText,
                    timestampMs = now,
                    isTruncated = isTruncated,
                    hasFullText = hasFull,
                    fullTextLength = fullLen
                )
            )

            val evictedItems = if (
                current.size > SettingsRepository.MAX_READ_LATER_ITEMS
            ) {
                current.drop(SettingsRepository.MAX_READ_LATER_ITEMS)
            } else {
                emptyList()
            }

            val capped = current.take(SettingsRepository.MAX_READ_LATER_ITEMS)
            SaveOutcome(
                resultStatus,
                stageWriteLocked(serializeReadLaterItems(capped)),
                evictedItems
            )
        }
        outcome.pending?.let { persistReadLater(it) }
        if (outcome.evicted.isNotEmpty()) {
            ioExecutor.execute {
                for (rem in outcome.evicted) {
                    deleteExternalText(rem.id)
                }
            }
        }
        return outcome.result
    }

    fun addReadLaterText(text: String): Boolean {
        val res = saveReadLaterText(text)
        return res == SettingsRepository.ReadLaterSaveResult.SAVED ||
            res == SettingsRepository.ReadLaterSaveResult.SAVED_TRUNCATED ||
            res == SettingsRepository.ReadLaterSaveResult.DUPLICATE
    }

    fun removeReadLaterItem(id: Long): Boolean {
        val pending = synchronized(repo) {
            val current = readItemsLocked(loadFullText = false).items
            val filtered = current.filterNot { it.id == id }
            stageWriteLocked(serializeReadLaterItems(filtered))
        }
        persistReadLater(pending)
        ioExecutor.execute {
            deleteExternalText(id)
        }
        return true
    }

    fun clearReadLater(): Boolean {
        val pending = synchronized(repo) {
            stageWriteLocked(null)
        }
        persistReadLater(pending)
        ioExecutor.execute {
            runCatching {
                storageDir.listFiles()?.forEach { it.delete() }
            }
        }
        return true
    }

    /**
     * حفظ ذري لملف النص عبر ملف مؤقت وتبديل موثوق.
     */
    fun saveExternalTextAtomic(id: Long, text: String): Boolean {
        return try {
            storageDir.mkdirs()
            val tmpFile = File(storageDir, "text_$id.tmp")
            val targetFile = File(storageDir, "text_$id.txt")

            FileOutputStream(tmpFile).use { fos ->
                val writer = OutputStreamWriter(fos, StandardCharsets.UTF_8)
                writer.write(text)
                writer.flush()
                runCatching { fos.fd.sync() }
            }

            if (targetFile.exists()) {
                targetFile.delete()
            }
            val renamed = tmpFile.renameTo(targetFile)
            if (!renamed) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            targetFile.exists() && targetFile.length() > 0L
        } catch (_: Throwable) {
            runCatching { File(storageDir, "text_$id.tmp").delete() }
            false
        }
    }

    private fun deleteExternalText(id: Long) {
        runCatching {
            File(storageDir, "text_$id.txt").delete()
            File(storageDir, "text_$id.tmp").delete()
        }
    }

    /**
     * تنظيف الملفات اليتيمة المملوكة للتطبيق التي لا توجد في الفهرس.
     */
    fun cleanOrphanFiles() {
        ioExecutor.execute {
            runCatching {
                val activeIds = getReadLaterItems(loadFullText = false)
                    .map { it.id }.toSet()
                val files = storageDir.listFiles() ?: return@runCatching
                for (file in files) {
                    val name = file.name
                    if (name.endsWith(".tmp")) {
                        file.delete()
                        continue
                    }
                    if (name.startsWith("text_") && name.endsWith(".txt")) {
                        val idStr = name.substringAfter("text_")
                            .substringBefore(".txt")
                        val id = idStr.toLongOrNull()
                        if (id != null && id !in activeIds) {
                            file.delete()
                        }
                    }
                }
            }
        }
    }

    private fun serializeReadLaterItems(
        items: List<SettingsRepository.ReadLaterItem>
    ): String {
        val arr = JSONArray()
        for (item in items) {
            val obj = JSONObject()
            obj.put("id", item.id)
            val preview = if (
                item.text.length > SettingsRepository.MAX_READ_LATER_TEXT_CHARS
            ) {
                item.text.take(SettingsRepository.MAX_READ_LATER_TEXT_CHARS)
            } else {
                item.text
            }
            obj.put("text", preview)
            obj.put("ts", item.timestampMs)
            obj.put("trunc", item.isTruncated)
            obj.put("hasFull", item.hasFullText)
            obj.put("len", item.fullTextLength)
            arr.put(obj)
        }
        return arr.toString()
    }
}
