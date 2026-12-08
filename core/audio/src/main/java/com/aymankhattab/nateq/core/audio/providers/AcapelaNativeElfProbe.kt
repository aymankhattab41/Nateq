package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import com.aymankhattab.nateq.core.audio.enginehost.AcapelaHostSession
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * قارئ ELF64 بالكوتلن الخالص لمكتبة Acapela الأصلية، بلا NDK ولا
 * readelf. يقرأ الرموز الديناميكية من `SHT_DYNSYM`، وإن غابت عناوين
 * الأقسام يقرأ `PT_DYNAMIC` ثم `DT_SYMTAB` و`DT_STRTAB` و`DT_HASH`
 * أو `DT_GNU_HASH`. لا يطبع أي بيانات ترخيص أو تسجيل.
 */
object AcapelaNativeElfProbe {

    const val MISMATCH_CODE = "NATIVE_BRIDGE_MISMATCH"

    /** ملف تشخيص مستقل يُرسَل من التطبيق بلا adb. */
    const val DIAGNOSTIC_FILE = "acapela_native_elf_probe.txt"

    const val LIBRARY_FILE = "libttsacattsandroidextended.so"
    const val SMALL_LIBRARY_FILE = "libacattsandroid.so"

    private const val JNI_PREFIX = "Java_com_acapelagroup_android_tts_"
    private const val EXTENDED_CLASS = "AcattsandroidService"
    private const val SMALL_CLASS = "acattsandroid"
    private const val NINIT_NAME = "nInit"
    private const val NINIT_STRING_SUFFIX = "__Ljava_lang_String_2"

    private const val ELFCLASS64 = 2
    private const val ELFDATA2LSB = 1
    private const val PT_LOAD = 1
    private const val PT_DYNAMIC = 2
    private const val SHT_DYNSYM = 11
    private const val DT_NULL = 0L
    private const val DT_HASH = 4L
    private const val DT_STRTAB = 5L
    private const val DT_SYMTAB = 6L
    private const val DT_STRSZ = 10L
    private const val DT_SYMENT = 11L
    private const val DT_GNU_HASH = 0x6ffffef5L
    private const val SYM_ENTRY_SIZE = 24
    private const val DYN_ENTRY_SIZE = 16

    data class ElfFacts(
        val machine: Int,
        val symbolCount: Int,
        val symbolNames: List<String>,
        val loadAlignments: List<Long>,
        val fileSize: Long,
        val sha256Prefix: String,
        val source: String,
        val note: String? = null
    )

    data class FoundLibrary(
        val path: String,
        val bytes: ByteArray
    )

    data class BridgeEvidence(
        val libraryFound: Boolean,
        val libraryPath: String?,
        val elf: ElfFacts?,
        val loadAttempts: List<String> = emptyList(),
        val loaded: Boolean = false,
        val note: String? = null
    )

    /** الأسماء التي تخص جسر Acapela، بترتيب ورودها وبلا تكرار. */
    fun jniSymbolNames(evidence: BridgeEvidence): List<String> =
        evidence.elf?.symbolNames.orEmpty()
            .filter { it.startsWith(JNI_PREFIX) }
            .distinct()

    private fun symbolsOfClass(evidence: BridgeEvidence, clazz: String) =
        jniSymbolNames(evidence).filter {
            it.removePrefix(JNI_PREFIX).startsWith("${clazz}_")
        }

    fun hasExtendedNInit(evidence: BridgeEvidence): Boolean =
        symbolsOfClass(evidence, EXTENDED_CLASS).any { symbol ->
            val function = symbol.removePrefix(JNI_PREFIX)
                .removePrefix("${EXTENDED_CLASS}_")
            function == NINIT_NAME ||
                function == "$NINIT_NAME$NINIT_STRING_SUFFIX"
        }

    fun smallClassSymbols(evidence: BridgeEvidence): List<String> =
        symbolsOfClass(evidence, SMALL_CLASS)

    /** أي الكلاسين تخدمه المكتبة فعلاً كما يظهر من رموزها. */
    fun servedClass(evidence: BridgeEvidence): String {
        val extended = symbolsOfClass(evidence, EXTENDED_CLASS)
        val small = smallClassSymbols(evidence)
        return when {
            hasExtendedNInit(evidence) && extended.isNotEmpty() ->
                "AcattsandroidService (الممتد)"
            extended.isNotEmpty() -> "AcattsandroidService (الممتد)"
            small.isNotEmpty() -> "acattsandroid (الصغير)"
            evidence.elf == null -> "غير معروف (تعذّرت قراءة الرموز)"
            else -> "لا يوجد جسر Acapela في الرموز"
        }
    }

    /** رمز الفشل عند تصدير الكلاس الصغير فقط، أو null عند تطابق الجسر. */
    fun bridgeMismatchCode(evidence: BridgeEvidence): String? {
        if (evidence.elf == null) return null
        if (hasExtendedNInit(evidence)) return null
        if (smallClassSymbols(evidence).isEmpty()) return null
        return MISMATCH_CODE
    }

    /** السطر الواحد الذي يُوضَع في أعلى التقرير ويحمل الحكم النهائي. */
    fun verdictLine(evidence: BridgeEvidence): String {
        val found = if (evidence.libraryFound) "موجودة" else "غائبة"
        val loaded = if (evidence.loaded) "محمّلة" else "غير محمّلة"
        val exports = if (hasExtendedNInit(evidence)) {
            "تصدّر nInit"
        } else "لا تصدّر nInit"
        val reason = when {
            !evidence.libraryFound ->
                "المكتبة غير مضمّنة في مسارات البحث"
            bridgeMismatchCode(evidence) == MISMATCH_CODE ->
                "الجسر يخدم الكلاس الصغير acattsandroid فقط"
            evidence.elf == null ->
                "تعذّرت قراءة جدول الرموز من الملف"
            !evidence.loaded ->
                "فشل تحميل المكتبة أو التحقق من رمزها"
            else -> "لا سبب مرجّح بعد قراءة الرموز"
        }
        return "حكم المكتبة الأصلية: المكتبة $found، $loaded، " +
            "$exports، السبب المرجّح: $reason"
    }

    /** نص كامل يطبع كل ما طلبه التقرير بلا أي قيمة ترخيص. */
    fun reportBlock(evidence: BridgeEvidence): String {
        val sb = StringBuilder()
        sb.appendLine(verdictLine(evidence))
        val elf = evidence.elf
        sb.appendLine(
            "- مسار الملف: ${evidence.libraryPath ?: "غير موجود"}"
        )
        if (elf == null) {
            sb.appendLine(
                "- قراءة ELF: فشلت — " +
                    (evidence.note ?: "لا توجد بيانات رموز")
            )
        } else {
            sb.appendLine("- قراءة ELF: ناجحة من ${elf.source}")
            sb.appendLine("- عدد الرموز المقروءة: ${elf.symbolCount}")
            val names = jniSymbolNames(evidence)
            sb.appendLine(
                "- الأسماء الفريدة المصدَّرة " +
                    "(Java_com_acapelagroup_android_tts_*): ${names.size}"
            )
            names.forEach { sb.appendLine("  ${formatSymbol(it)}") }
            val plain = hasExtendedNInit(evidence)
            sb.appendLine(
                "- Java_com_acapelagroup_android_tts_" +
                    "AcattsandroidService_nInit: " +
                    "${if (plain) "موجود" else "غائب"}"
            )
            val withSuffix = jniSymbolNames(evidence).any {
                it.endsWith(
                    "${EXTENDED_CLASS}_$NINIT_NAME" +
                        "$NINIT_STRING_SUFFIX"
                )
            }
            sb.appendLine(
                "- صيغة اللاحقة __Ljava_lang_String_2 لـ nInit: " +
                    "${if (withSuffix) "موجودة" else "غائبة"}"
            )
            val small = smallClassSymbols(evidence)
            sb.appendLine(
                "- رموز الكلاس الصغير acattsandroid: ${small.size}"
            )
            small.take(24).forEach { sb.appendLine("  ${formatSymbol(it)}") }
            sb.appendLine(
                "- الكلاس الذي تخدمه المكتبة: " +
                    servedClass(evidence)
            )
            sb.appendLine(
                "- محاذاة PT_LOAD (p_align): " +
                    elf.loadAlignments.joinToString()
            )
            sb.appendLine("- e_machine: ${elf.machine}")
            sb.appendLine("- طول الملف: ${elf.fileSize} بايت")
            sb.appendLine("- بصمة SHA-256 مختصرة: ${elf.sha256Prefix}")
        }
        if (evidence.loadAttempts.isEmpty()) {
            sb.appendLine("- محاولات التحميل: لم تُسجَّل")
        } else {
            sb.appendLine("- محاولات التحميل:")
            evidence.loadAttempts.forEach { sb.appendLine("  $it") }
        }
        val mismatch = bridgeMismatchCode(evidence)
        if (mismatch != null) {
            sb.appendLine(
                "- $mismatch: المكتبة تصدّر " +
                    jniSymbolNames(evidence).joinToString() +
                    " — لا يُستدعى nInit على AcattsandroidService"
            )
        }
        return sb.toString().trimEnd()
    }

    /** كتابة نتيجة الفحص في ملف مستقل داخل مجلد الكاش. */
    fun writeDiagnosticFile(
        context: Context?,
        evidence: BridgeEvidence
    ): File? = runCatching {
        context ?: return@runCatching null
        val file = File(context.cacheDir, DIAGNOSTIC_FILE)
        val text = AcapelaVoiceDiagnostics.redactSensitiveText(
            reportBlock(evidence)
        )
        file.writeText(text, Charsets.UTF_8)
        file
    }.getOrNull()

    /**
     * فحص كامل يُستدعى عند بناء التقرير وعند أول فشل nInit.
     * الحكم النهائي يأتي من نتيجة التحميل الحقيقية في هذه العملية،
     * لا من قراءة ELF وحدها: قراءة الرموز لا تُثبت أن المكتبة حُمّلت.
     * كل محاولة فاشلة تُحفظ مع نوع الاستثناء ورسالته.
     */
    fun inspectAndSave(context: Context?): BridgeEvidence {
        val scanned = inspect(context)
        val load = runCatching {
            AcapelaHostSession.ensureExtendedLibraryLoaded(context)
        }.getOrNull()
        val evidence = if (load == null) {
            scanned
        } else {
            val base = load.evidence ?: scanned
            base.copy(
                loaded = base.loaded || load.ok,
                loadAttempts = base.loadAttempts.ifEmpty { load.attempts }
            )
        }
        if (bridgeMismatchCode(evidence) == MISMATCH_CODE) {
            android.util.Log.e(
                "AcapelaNativeElfProbe",
                "$MISMATCH_CODE: ${jniSymbolNames(evidence)}"
            )
        }
        writeDiagnosticFile(context, evidence)
        return evidence
    }

    fun inspect(context: Context?): BridgeEvidence {
        val info = context?.applicationInfo
        val moduleDir = context?.let {
            AcapelaModuleStorage.nativeLibDir(it).takeIf { d -> d.isDirectory }
        }
        return inspect(
            nativeDir = moduleDir?.absolutePath ?: info?.nativeLibraryDir,
            apkPaths = listOfNotNull(
                info?.sourceDir,
                *(info?.splitSourceDirs ?: emptyArray())
            )
        )
    }

    /** نسخة نقية قابلة للاختبار بلا سياق أندرويد. */
    fun inspect(
        nativeDir: String?,
        apkPaths: List<String> = emptyList()
    ): BridgeEvidence {
        val found = findLibrary(nativeDir, apkPaths)
            ?: return BridgeEvidence(
                libraryFound = false,
                libraryPath = null,
                elf = null,
                note = "المكتبة غير موجودة: " +
                    "libttsacattsandroidextended.so لا في nativeLibraryDir " +
                    "ولا داخل APK"
            )
        val facts = runCatching { parse(found.bytes, found.path) }
        return if (facts.isSuccess) {
            BridgeEvidence(
                libraryFound = true,
                libraryPath = found.path,
                elf = facts.getOrThrow()
            )
        } else {
            BridgeEvidence(
                libraryFound = true,
                libraryPath = found.path,
                elf = null,
                note = "تعذّرت قراءة ELF: " +
                    (facts.exceptionOrNull()?.message ?: "خطأ غير معروف")
            )
        }
    }

    /** قراءة المكتبة من ملفات الـAPK الحية أولاً إن وُجدت. */
    private fun findLibraryInApks(apkPaths: List<String>): FoundLibrary? {
        for (path in apkPaths.distinct()) {
            val found = runCatching {
                ZipFile(path).use { zip ->
                    val entry = zip.entries().toList().firstOrNull {
                        !it.isDirectory &&
                            it.name.substringAfterLast('/') == LIBRARY_FILE
                    }
                    if (entry == null) {
                        null
                    } else {
                        val bytes = zip.getInputStream(entry).use {
                            it.readBytes()
                        }
                        FoundLibrary("$path!/${entry.name}", bytes)
                    }
                }
            }.getOrNull()
            if (found != null) return found
        }
        return null
    }

    /** البحث أولاً في مجلد المكتبات ثم داخل الـAPK وملفاته المقسّمة. */
    fun findLibrary(
        nativeDir: String?,
        apkPaths: List<String> = emptyList()
    ): FoundLibrary? {
        if (!nativeDir.isNullOrBlank()) {
            val file = File(nativeDir, LIBRARY_FILE)
            if (file.isFile) {
                val bytes = runCatching { file.readBytes() }.getOrNull()
                if (bytes != null) return FoundLibrary(file.path, bytes)
            }
        }
        return findLibraryInApks(apkPaths)
    }

    private val VOCAB_KEYWORDS = listOf(
        "babile",
        "license",
        "init",
        "voice",
        "error"
    )

    /**
     * بند 4: استخراج السلاسل النصية المطبوعة (4 أحرف فأكثر) من بايتات
     * المكتبة المرشّحة لكلمات BABILE/license/init/voice/error.
     */
    fun extractLibraryVocabulary(
        bytes: ByteArray,
        limit: Int = 40
    ): List<String> {
        val unique = LinkedHashSet<String>()
        val cur = StringBuilder()

        fun flushToken() {
            if (cur.length >= 4) {
                val str = cur.toString().trim()
                if (str.length >= 4 && str.length <= 160) {
                    val low = str.lowercase()
                    if (VOCAB_KEYWORDS.any { low.contains(it) }) {
                        unique += AcapelaVoiceDiagnostics.redactSensitiveLine(
                            str
                        )
                    }
                }
            }
            cur.setLength(0)
        }

        for (b in bytes) {
            val code = b.toInt() and 0xFF
            if (code in 0x20..0x7E) {
                cur.append(code.toChar())
            } else {
                flushToken()
                if (unique.size >= limit) break
            }
        }
        if (unique.size < limit) flushToken()
        return unique.take(limit)
    }

    /** قسم «مفردات المكتبة» من الـAPK مباشرة (أول 40 سلسلة فريدة). */
    fun buildLibraryVocabularySection(context: Context?): String {
        val info = context?.applicationInfo
        val apks = listOfNotNull(
            info?.sourceDir,
            *(info?.splitSourceDirs ?: emptyArray())
        )
        val found = findLibraryInApks(apks)
            ?: findLibrary(info?.nativeLibraryDir, apks)
        return buildLibraryVocabularySection(found)
    }

    /** بناء قسم «مفردات المكتبة» من مكتبة مقروءة (قابل للاختبار النقي). */
    fun buildLibraryVocabularySection(found: FoundLibrary?): String {
        val sb = StringBuilder()
        sb.appendLine("=== مفردات المكتبة ===")
        if (found == null) {
            sb.appendLine("- لم يُعثر على $LIBRARY_FILE لقراءة مفرداتها.")
            return sb.toString().trimEnd()
        }
        val terms = extractLibraryVocabulary(found.bytes, limit = 40)
        val hasBabileErrNames = terms.any {
            it.contains("E_BABILE_", ignoreCase = true)
        }
        sb.appendLine("- المصدر: ${found.path}")
        sb.appendLine("- عدد المفردات الفريدة (حد 40): ${terms.size}")
        sb.appendLine(
            "- هل تحمل أسماء أكواد E_BABILE_*: " +
                if (hasBabileErrNames) "نعم" else "لا"
        )
        terms.forEachIndexed { idx, s ->
            sb.appendLine("  ${idx + 1}. $s")
        }
        return sb.toString().trimEnd()
    }

    fun parse(bytes: ByteArray, source: String = "memory"): ElfFacts {
        require(bytes.size >= 64) { "الملف أصغر من ترويسة ELF64" }
        require(
            bytes[0] == 0x7f.toByte() && bytes[1] == 'E'.code.toByte() &&
                bytes[2] == 'L'.code.toByte() &&
                bytes[3] == 'F'.code.toByte()
        ) { "بصمة ELF غير مطابقة" }
        require(bytes[4].toInt() == ELFCLASS64) { "ليس ELF64" }
        require(bytes[5].toInt() == ELFDATA2LSB) { "ليس little-endian" }

        val machine = u16(bytes, 18)
        val phoff = u64(bytes, 32)
        val shoff = u64(bytes, 40)
        val phentsize = u16(bytes, 54)
        val phnum = u16(bytes, 56)
        val shentsize = u16(bytes, 58)
        val shnum = u16(bytes, 60)

        val segments = mutableListOf<Segment>()
        for (i in 0 until phnum) {
            val off = phoff + i.toLong() * phentsize
            if (off < 0 || off + 56 > bytes.size) break
            val type = u32(bytes, off.toInt()).toInt()
            segments += Segment(
                type = type,
                offset = u64(bytes, off.toInt() + 8),
                vaddr = u64(bytes, off.toInt() + 16),
                fileSize = u64(bytes, off.toInt() + 32),
                align = u64(bytes, off.toInt() + 48)
            )
        }
        val alignments = segments.filter { it.type == PT_LOAD }
            .map { it.align }.distinct()

        val dynamicNames = readDynsymNames(
            bytes, shoff, shnum, shentsize
        )
        val names = if (dynamicNames != null) {
            dynamicNames
        } else {
            readDynamicNames(bytes, segments)
        }
        return ElfFacts(
            machine = machine,
            symbolCount = names.second,
            symbolNames = names.first,
            loadAlignments = alignments,
            fileSize = bytes.size.toLong(),
            sha256Prefix = sha256Prefix(bytes),
            source = source
        )
    }

    private data class Segment(
        val type: Int,
        val offset: Long,
        val vaddr: Long,
        val fileSize: Long,
        val align: Long
    )

    /** قراءة `SHT_DYNSYM` من جدول المقاطع إن وُجد. */
    private fun readDynsymNames(
        bytes: ByteArray,
        shoff: Long,
        shnum: Int,
        shentsize: Int
    ): Pair<List<String>, Int>? {
        if (shoff <= 0 || shnum == 0 || shentsize < 64) return null
        for (i in 0 until shnum) {
            val off = shoff + i.toLong() * shentsize
            if (off < 0 || off + 64 > bytes.size) break
            val base = off.toInt()
            if (u32(bytes, base + 4).toInt() != SHT_DYNSYM) continue
            val link = u32(bytes, base + 40).toInt()
            if (link < 0 || link >= shnum) continue
            val strOff = shoff + link.toLong() * shentsize
            if (strOff < 0 || strOff + 64 > bytes.size) continue
            val strBase = strOff.toInt()
            val strStart = u64(bytes, strBase + 24)
            val strSize = u64(bytes, strBase + 32)
            val symStart = u64(bytes, base + 24)
            val symSize = u64(bytes, base + 32)
            val entrySize = u64(bytes, base + 56)
                .takeIf { it >= SYM_ENTRY_SIZE }
                ?: SYM_ENTRY_SIZE.toLong()
            val count = (symSize / entrySize).toInt()
            if (count <= 0 || symStart < 0 || strStart < 0) continue
            val names = readNames(
                bytes, symStart.toInt(), strStart.toInt(),
                strSize.toInt(), count, entrySize.toInt()
            )
            return names to count
        }
        return null
    }

    /** القراءة البديلة من `PT_DYNAMIC` عند غياب جدول المقاطع. */
    private fun readDynamicNames(
        bytes: ByteArray,
        segments: List<Segment>
    ): Pair<List<String>, Int> {
        val dynamic = segments.firstOrNull { it.type == PT_DYNAMIC }
            ?: return emptyList<String>() to 0
        var symAddr = -1L
        var strAddr = -1L
        var strSize = 0L
        var entrySize = SYM_ENTRY_SIZE.toLong()
        var hashAddr = -1L
        var gnuHashAddr = -1L
        val start = dynamic.offset
        val end = minOf(bytes.size.toLong(), start + dynamic.fileSize)
        var off = start
        while (off + DYN_ENTRY_SIZE <= end) {
            val tag = u64(bytes, off.toInt())
            if (tag == DT_NULL) break
            val value = u64(bytes, off.toInt() + 8)
            when (tag) {
                DT_SYMTAB -> symAddr = value
                DT_STRTAB -> strAddr = value
                DT_HASH -> hashAddr = value
                DT_GNU_HASH -> gnuHashAddr = value
                DT_SYMENT -> if (value > 0) entrySize = value
                DT_STRSZ -> strSize = value
            }
            off += DYN_ENTRY_SIZE
        }
        if (symAddr < 0 || strAddr < 0) return emptyList<String>() to 0
        val symOff = fileOffset(segments, symAddr)
            ?: return (emptyList<String>() to 0)
        val strOff = fileOffset(segments, strAddr)
            ?: return (emptyList<String>() to 0)
        val count = dynamicSymbolCount(
            bytes, segments, hashAddr, gnuHashAddr, symOff, strOff,
            entrySize.toInt()
        )
        val names = readNames(
            bytes, symOff, strOff, strSize.toInt(), count,
            entrySize.toInt()
        )
        return names to count
    }

    private fun dynamicSymbolCount(
        bytes: ByteArray,
        segments: List<Segment>,
        hashAddr: Long,
        gnuHashAddr: Long,
        symOff: Int,
        strOff: Int,
        entrySize: Int
    ): Int {
        if (hashAddr >= 0) {
            val off = fileOffset(segments, hashAddr) ?: -1
            if (off >= 0 && off + 8 <= bytes.size) {
                val nchain = u32(bytes, off + 4).toInt()
                if (nchain in 1..100_000) return nchain
            }
        }
        if (gnuHashAddr >= 0) {
            val count = gnuHashSymbolCount(bytes, segments, gnuHashAddr)
            if (count > 0) return count
        }
        val gap = strOff - symOff
        return if (gap > 0 && entrySize > 0) gap / entrySize else 0
    }

    /** آخر رمز في سلاسل DT_GNU_HASH determines عدد الرموز. */
    private fun gnuHashSymbolCount(
        bytes: ByteArray,
        segments: List<Segment>,
        address: Long
    ): Int {
        val base = fileOffset(segments, address) ?: return 0
        if (base + 16 > bytes.size) return 0
        val buckets = u32(bytes, base).toInt()
        val symOffset = u32(bytes, base + 4).toInt()
        val bloomSize = u32(bytes, base + 8).toInt()
        if (buckets <= 0 || buckets > 100_000 || bloomSize <= 0) return 0
        val bucketBase = base + 16 + bloomSize * 8
        if (bucketBase + buckets * 4L > bytes.size) return 0
        var last = symOffset - 1
        for (i in 0 until buckets) {
            val start = u32(bytes, bucketBase.toInt() + i * 4).toInt()
            if (start < symOffset) continue
            var idx = start
            while (idx < 100_000) {
                val chainOff = bucketBase.toInt() +
                    buckets * 4 + (idx - symOffset) * 4
                if (chainOff + 4 > bytes.size) break
                val value = u32(bytes, chainOff).toInt()
                if (value > last) last = idx
                if (value and 1 == 1) break
                idx++
            }
        }
        return (last + 1).coerceAtLeast(0)
    }

    private fun fileOffset(segments: List<Segment>, address: Long): Int? {
        segments.filter { it.type == PT_LOAD }.forEach { seg ->
            if (address >= seg.vaddr &&
                address < seg.vaddr + seg.fileSize
            ) {
                val off = seg.offset + (address - seg.vaddr)
                if (off >= 0 && off < Int.MAX_VALUE) return off.toInt()
            }
        }
        return null
    }

    private fun readNames(
        bytes: ByteArray,
        symOff: Int,
        strOff: Int,
        strSize: Int,
        count: Int,
        entrySize: Int
    ): List<String> {
        val out = mutableListOf<String>()
        val boundedCount = minOf(count, 100_000)
        for (i in 0 until boundedCount) {
            val off = symOff.toLong() + i.toLong() * entrySize
            if (off < 0 || off + 4 > bytes.size) break
            val nameOffset = u32(bytes, off.toInt()).toInt()
            if (nameOffset <= 0 || nameOffset >= strSize) continue
            val name = readCString(
                bytes, strOff + nameOffset,
                minOf(bytes.size, strOff + strSize)
            )
            if (name.startsWith(JNI_PREFIX)) out += name
        }
        return out
    }

    private fun readCString(
        bytes: ByteArray,
        start: Int,
        end: Int
    ): String {
        if (start < 0 || start >= end || end > bytes.size) return ""
        var i = start
        while (i < end && bytes[i] != 0.toByte()) i++
        return String(bytes, start, i - start, Charsets.UTF_8)
    }

    private fun formatSymbol(symbol: String): String {
        val body = symbol.removePrefix(JNI_PREFIX)
        val split = body.indexOf('_')
        return if (split <= 0) body else
            "${body.substring(0, split)}.${body.substring(split + 1)}"
    }

    private fun sha256Prefix(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder()
        for (i in 0 until minOf(12, digest.size)) {
            val v = digest[i].toInt() and 0xff
            out.append(HEX[(v ushr 4) and 0x0f])
            out.append(HEX[v and 0x0f])
        }
        return out.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()

    private fun u16(bytes: ByteArray, off: Int): Int =
        (bytes[off].toInt() and 0xff) or
            ((bytes[off + 1].toInt() and 0xff) shl 8)

    private fun u32(bytes: ByteArray, off: Int): Long =
        (bytes[off].toLong() and 0xff) or
            ((bytes[off + 1].toLong() and 0xff) shl 8) or
            ((bytes[off + 2].toLong() and 0xff) shl 16) or
            ((bytes[off + 3].toLong() and 0xff) shl 24)

    private fun u64(bytes: ByteArray, off: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or
                ((bytes[off + i].toLong() and 0xff) shl (i * 8))
        }
        return value
    }
}
