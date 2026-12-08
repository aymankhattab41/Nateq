package com.aymankhattab.nateq.core.audio.providers

import com.aymankhattab.nateq.core.audio.engine.AcapelaPerformanceCounters
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * محلل حزم أصوات Acapela الموحد بنطاق الحزمة (Package-Scoped Resolver).
 *
 * يعيد حزمة مترابطة ومتحققة للصوت المطلوب تتضمن:
 * 1. هوية الصوت (المتحدث) المستخلصة بدقة.
 * 2. ملف ini الأصلي وتوجيهاته وتحديد جذور التنفيذ بدقة:
 *    - جذر الحزمة (packageContainerRoot).
 *    - ملف ini الأصلي المعتمد (authenticIni).
 *    - قاعدة التبعيات النسبية (iniDependencyBase).
 *    - جذر محرك التنفيذ الأصلي (nativeEngineSearchRoot) الممرر إلى nInit.
 * 3. ملف metadata المحدد (config.yaml) إن وُجد وطابق المتحدث دون خلط.
 * 4. مراجع الدعم والترخيص الأصلية ومساراتها الشرعية (canonical).
 * 5. كشف التكرار والتهيئات الغامضة دون تفضيل عشوائي بترتيب المسح.
 * 6. التخزين المؤقت المربوط بمراجعة التثبيت ومسار الإلغاء الصريح.
 * 7. تهدئة الفشل المحدودة (failure cooldown) ومنع تكرار الإجراءات المتزامنة.
 */
object AcapelaPackageResolver {

    enum class PackageRelation {
        CO_LOCATED,
        NESTED,
        PARENT_CONTAINER
    }

    enum class ResolutionStatus {
        SUCCESS,
        FILE_NOT_FOUND,
        SPEAKER_MISMATCH,
        SUPPORT_REFERENCE_MISMATCH,
        MULTIPLE_CANDIDATES,
        UNSUPPORTED_FORMAT,
        METADATA_CONFLICT,
        NATIVE_FAILURE
    }

    data class ResolvedPackage(
        val status: ResolutionStatus,
        val packageContainerRoot: File,
        val authenticIni: File?,
        val iniDependencyBase: File?,
        val nativeEngineSearchRoot: File,
        val expectedSpeaker: String,
        val resolvedSpeaker: String?,
        val infFile: File?,
        val metadataYaml: File?,
        val hexFile: File?,
        val registration: String,
        val relation: PackageRelation?,
        val supportFiles: List<File>,
        val resolvedDependencies: List<File> = emptyList(),
        val missingDependencies: List<String> = emptyList(),
        val diagnosticReason: String,
        val candidateHexFiles: List<File> = emptyList()
    ) {
        val isSuccess: Boolean
            get() = status == ResolutionStatus.SUCCESS

        /** عند تعدد 0x دون حسم: يمرّ للتجربة ولا يُسقط الصوت. */
        val canResolveViaHexTrial: Boolean
            get() = status == ResolutionStatus.MULTIPLE_CANDIDATES &&
                authenticIni != null &&
                candidateHexFiles.size > 1

        /** توافق خلفي مع الكود القائم: يمثل جذر محرك التنفيذ الأصلي. */
        val voiceDir: File
            get() = nativeEngineSearchRoot

        /** توافق خلفي: يمثل ملف ini المعتمد. */
        val iniFile: File?
            get() = authenticIni
    }

    private val PARAM_REGEX = Regex(
        """(?:^|\n)\s*"?param"?\s*[:=]\s*"?([^"\r\n#]+)"?""",
        setOf(RegexOption.MULTILINE)
    )

    /**
     * الجذور العامة الممنوع اعتبارها حزمة مستقلة.
     * تم استبعاد "acapela" للسماح بحاويات أصوات صحيحة تحمل هذا الاسم.
     */
    private val GENERIC_ROOTS = setOf(
        "", "/", "\\", "c:", "c:\\", "storage", "emulated", "0",
        "android", "data", "app_voices", "files", "voice"
    )

    private const val MAX_PACKAGE_CACHE_SIZE = 50
    private const val MAX_COOLDOWN_CACHE_SIZE = 50

    private data class CacheKey(
        val canonicalPath: String,
        val expectedSpeaker: String,
        val revision: Long
    )

    private val packageCache =
        ConcurrentHashMap<CacheKey, ResolvedPackage>()

    private val inFlightLocks =
        ConcurrentHashMap<String, Any>()

    private data class FailureCooldown(
        val failedAtMs: Long,
        val backoffMs: Long,
        val revision: Long,
        val failedResult: ResolvedPackage
    )

    private val failureCooldowns =
        ConcurrentHashMap<String, FailureCooldown>()

    /**
     * إبطال صريح للذاكرة المؤقتة وفترات التهدئة عند تعديل/حذف/استيراد أصوات.
     */
    fun invalidateCache() {
        packageCache.clear()
        failureCooldowns.clear()
        inFlightLocks.clear()
    }

    /**
     * فحص أمان المسار الشرعي لمنع directory traversal أو الهروب من المجلد.
     */
    fun isSafeCanonicalChild(parent: File, child: File): Boolean {
        val parentPath = runCatching {
            parent.canonicalPath
        }.getOrNull() ?: return false
        val childPath = runCatching {
            child.canonicalPath
        }.getOrNull() ?: return false
        return childPath == parentPath ||
            childPath.startsWith(parentPath + File.separator)
    }

    /**
     * قراءة param من ملف YAML محدد فقط دون تسلق أو بحث عشوائي.
     */
    fun readParamFromYaml(yamlFile: File): String? {
        if (!yamlFile.isFile || !yamlFile.exists()) return null
        if (yamlFile.length() > 512 * 1024L) return null
        val content = runCatching {
            yamlFile.readText(StandardCharsets.UTF_8)
        }.getOrNull() ?: return null
        val match = PARAM_REGEX.find(content) ?: return null
        return match.groupValues.getOrNull(1)?.trim()?.ifBlank { null }
    }

    /**
     * التحقق من تطابق هوية المتحدث المذكورة في param مع هوية الصوت المطلوب.
     */
    fun checkYamlSpeakerMatch(
        yamlFile: File,
        expectedSpeaker: String
    ): Boolean? {
        val rawParam = readParamFromYaml(yamlFile) ?: return null
        val parsed = AcapelaVoiceManifest.splitConfigYamlParam(rawParam)
            ?: return null
        val yamlSpeakerToken = AcapelaVoiceManifest
            .tokenOfIdentity(parsed.first) ?: return null
        val expectedToken = AcapelaVoiceManifest
            .tokenOfIdentity(expectedSpeaker) ?: return null
        return yamlSpeakerToken == expectedToken
    }

    /**
     * التحقق من تطابق اسم ملف ترخيص سداسي (0x...) مع اسم المتحدث المطلوب.
     */
    fun hexFileNameMatchesSpeaker(
        hexFile: File,
        expectedSpeaker: String
    ): Boolean {
        if (!hexFile.isFile || !hexFile.exists() || hexFile.length() <= 0L) {
            return false
        }
        val targetSpeaker = AcapelaVoiceManifest
            .cleanAcapelaSpeaker(expectedSpeaker)
            .lowercase(Locale.ROOT)
        if (targetSpeaker.isBlank()) return false
        val targetToken = AcapelaVoiceManifest.tokenOfIdentity(targetSpeaker)

        val nameWithoutExt = hexFile.nameWithoutExtension
        val cleanFileName = AcapelaVoiceManifest
            .cleanAcapelaSpeaker(nameWithoutExt)
            .lowercase(Locale.ROOT)
        return cleanFileName == targetSpeaker ||
            (targetToken != null &&
                AcapelaVoiceManifest.tokenOfIdentity(cleanFileName) ==
                targetToken)
    }

    /**
     * التحقق من تطابق محتوى ملف ترخيص سداسي مع اسم المتحدث المطلوب.
     */
    fun hexFileContentMatchesSpeaker(
        hexFile: File,
        expectedSpeaker: String
    ): Boolean {
        if (!hexFile.isFile || !hexFile.exists() || hexFile.length() <= 0L) {
            return false
        }
        if (hexFile.length() > 512 * 1024L) return false

        val targetSpeaker = AcapelaVoiceManifest
            .cleanAcapelaSpeaker(expectedSpeaker)
            .lowercase(Locale.ROOT)
        if (targetSpeaker.isBlank()) return false
        val targetToken = AcapelaVoiceManifest.tokenOfIdentity(targetSpeaker)

        val rawBytes = runCatching { hexFile.readBytes() }.getOrNull()
            ?: return false
        if (rawBytes.isEmpty()) return false
        val (isUtf8, _) = AcapelaVoiceManifest.checkUtf8Validity(rawBytes)
        val rawText = if (isUtf8) {
            String(rawBytes, StandardCharsets.UTF_8)
        } else {
            String(rawBytes, StandardCharsets.ISO_8859_1)
        }
        if (rawText.isBlank()) return false

        for (line in rawText.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue

            // صيغة param: speaker,email,hexCode
            val withoutComment = trimmed.substringBefore('#').trim()
            if (withoutComment.isNotEmpty()) {
                val paramParts = AcapelaVoiceManifest
                    .splitConfigYamlParam(withoutComment)
                if (paramParts != null) {
                    val pSpeaker = AcapelaVoiceManifest
                        .cleanAcapelaSpeaker(paramParts.first)
                        .lowercase(Locale.ROOT)
                    if (pSpeaker == targetSpeaker ||
                        (targetToken != null &&
                            AcapelaVoiceManifest.tokenOfIdentity(pSpeaker) ==
                            targetToken)
                    ) {
                        return true
                    }
                }
            }

            // فحص كافة الرموز في السطر بما فيها التعليقات (مثل # Salma HD)
            val tokens = trimmed.split(Regex("[\\s,;:#=\"'()\\[\\]/\\\\]+"))
            for (tok in tokens) {
                if (tok.length < 2) continue
                val cleanTok = AcapelaVoiceManifest
                    .cleanAcapelaSpeaker(tok)
                    .lowercase(Locale.ROOT)
                if (cleanTok == targetSpeaker) {
                    return true
                }
                if (targetToken != null &&
                    AcapelaVoiceManifest.tokenOfIdentity(cleanTok) ==
                    targetToken
                ) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * التحقق من تطابق ملف ترخيص سداسي (0x...) مع اسم المتحدث المطلوب.
     * المطابقة غير حساسة لحالة الأحرف وتتجاهل اللواحق الشائعة
     * عبر cleanAcapelaSpeaker (بالاسم أو بالمحتوى).
     */
    fun hexFileMatchesSpeaker(
        hexFile: File,
        expectedSpeaker: String
    ): Boolean {
        return hexFileNameMatchesSpeaker(hexFile, expectedSpeaker) ||
            hexFileContentMatchesSpeaker(hexFile, expectedSpeaker)
    }

    /**
     * البحث عن سطر التسجيل param الخاص بالصوت من ملفات التهيئة YAML.
     */
    fun findParamForSpeaker(
        voiceDir: File?,
        yamlFile: File?,
        expectedSpeaker: String
    ): String? {
        val candidateYamls = mutableListOf<File>()
        if (yamlFile != null && yamlFile.isFile) {
            candidateYamls.add(yamlFile)
        }
        if (voiceDir != null && voiceDir.exists()) {
            listOf("config.yaml", "engines.yaml")
                .map { File(voiceDir, it) }
                .filter { it.isFile }
                .forEach { candidateYamls.add(it) }
            voiceDir.listFiles { it.isDirectory }?.forEach { sub ->
                listOf("config.yaml", "engines.yaml")
                    .map { File(sub, it) }
                    .filter { it.isFile }
                    .forEach { candidateYamls.add(it) }
            }
            voiceDir.parentFile?.let { p ->
                listOf("config.yaml", "engines.yaml")
                    .map { File(p, it) }
                    .filter { it.isFile }
                    .forEach { candidateYamls.add(it) }
            }
        }

        val targetSpeaker = AcapelaVoiceManifest
            .cleanAcapelaSpeaker(expectedSpeaker)
            .lowercase(Locale.ROOT)
        val targetToken = AcapelaVoiceManifest.tokenOfIdentity(targetSpeaker)

        for (yFile in candidateYamls.distinct()) {
            val content = runCatching {
                yFile.readText(StandardCharsets.UTF_8)
            }.getOrNull() ?: continue
            val matches = PARAM_REGEX.findAll(content)
            for (m in matches) {
                val rawParam = m.groupValues.getOrNull(1)
                    ?.trim()?.ifBlank { null } ?: continue
                val parsed = AcapelaVoiceManifest
                    .splitConfigYamlParam(rawParam)
                if (parsed != null) {
                    val pSpeaker = AcapelaVoiceManifest
                        .cleanAcapelaSpeaker(parsed.first)
                        .lowercase(Locale.ROOT)
                    if (pSpeaker == targetSpeaker ||
                        (targetToken != null &&
                            AcapelaVoiceManifest.tokenOfIdentity(pSpeaker) ==
                            targetToken)
                    ) {
                        return rawParam
                    }
                } else {
                    val cleanParam = rawParam.lowercase(Locale.ROOT)
                    if (cleanParam.contains(targetSpeaker) ||
                        (targetToken != null &&
                            cleanParam.contains(targetToken))
                    ) {
                        return rawParam
                    }
                }
            }
        }
        return null
    }

    /**
     * مقارنة محتوى ملف الترخيص السداسي مع التسجيل المستخرج من config.yaml.
     */
    fun hexFileMatchesYamlParam(
        hexFile: File,
        rawParam: String
    ): Boolean {
        if (!hexFile.isFile || !hexFile.exists() || hexFile.length() <= 0L) {
            return false
        }
        if (hexFile.length() > 512 * 1024L) return false
        val cleanParam = rawParam.trim()
        if (cleanParam.isEmpty()) return false

        val rawBytes = runCatching { hexFile.readBytes() }.getOrNull()
            ?: return false
        if (rawBytes.isEmpty()) return false
        val (isUtf8, _) = AcapelaVoiceManifest.checkUtf8Validity(rawBytes)
        val rawText = if (isUtf8) {
            String(rawBytes, StandardCharsets.UTF_8)
        } else {
            String(rawBytes, StandardCharsets.ISO_8859_1)
        }
        val trimmedText = rawText.trim()
        if (trimmedText.isEmpty()) return false

        // 1) فحص كود hex والبريد المستخرج من صيغة param
        val parsed = AcapelaVoiceManifest.splitConfigYamlParam(cleanParam)
        if (parsed != null) {
            val (_, email, hexCode) = parsed
            val cleanHex = hexCode.lowercase(Locale.ROOT)
                .removePrefix("0x").trim()
            val cleanEmail = email.lowercase(Locale.ROOT).trim()

            if (cleanHex.length >= 8 &&
                rawText.lowercase(Locale.ROOT).contains(cleanHex)
            ) {
                return true
            }
            if (cleanEmail.isNotEmpty() &&
                rawText.lowercase(Locale.ROOT).contains(cleanEmail)
            ) {
                return true
            }
        }

        // 2) فحص أي رمز سداسي بطول >= 8 خانات من سطر param
        val hexTokens = Regex("""(?i)\b(?:0x)?([0-9a-f]{8,32})\b""")
            .findAll(cleanParam)
            .map { it.groupValues[1].lowercase(Locale.ROOT) }
            .toList()
        for (tok in hexTokens) {
            if (rawText.lowercase(Locale.ROOT).contains(tok)) {
                return true
            }
        }

        // 3) مطابقة مباشرة للمفتاح المفكك أو السلسلة
        val parsedKeyInFile = AcapelaVoiceManifest.parseHexKeyContent(rawText)
        val parsedKeyInParam = AcapelaVoiceManifest
            .parseHexKeyContent(cleanParam)
        if (parsedKeyInFile != null && parsedKeyInParam != null &&
            parsedKeyInFile == parsedKeyInParam
        ) {
            return true
        }

        return false
    }

    /**
     * التحقق من تطابق محتوى أو مفاتيح كافة الملفات المرشحة (تسجيل موحد).
     */
    fun areFilesEquivalentRegistration(files: List<File>): Boolean {
        if (files.size <= 1) return true
        val firstBytes = runCatching { files[0].readBytes() }.getOrNull()
            ?: return false
        val firstText = String(firstBytes, StandardCharsets.UTF_8).trim()
        val firstKey = AcapelaVoiceManifest.parseHexKeyContent(firstText)

        return files.drop(1).all { f ->
            val bytes = runCatching { f.readBytes() }.getOrNull()
                ?: return@all false
            if (bytes.contentEquals(firstBytes)) return@all true
            val text = String(bytes, StandardCharsets.UTF_8).trim()
            if (text == firstText) return@all true
            val key = AcapelaVoiceManifest.parseHexKeyContent(text)
            key != null && key == firstKey
        }
    }

    private val INI_SPEAKER_KEY_REGEX = Regex(
        """(?im)^\s*(?:VOICE|SPEAKER|NAME|DESCRIPTION)\s*[:=]?\s*""" +
            """"?([^"\r\n]+)"?"""
    )

    /** استخراج كافة أسماء المتحدث المعلنة داخل ملف ini (بما فيها اسم الملف). */
    fun extractIniSpeakerNames(iniFile: File?): List<String> {
        if (iniFile == null || !iniFile.isFile) return emptyList()
        val names = LinkedHashSet<String>()
        names.add(iniFile.nameWithoutExtension)
        val cleanBase = AcapelaVoiceManifest.cleanAcapelaSpeaker(
            iniFile.nameWithoutExtension
        )
        if (cleanBase.isNotBlank()) names.add(cleanBase)
        val content = runCatching {
            iniFile.readText(StandardCharsets.ISO_8859_1)
        }.getOrNull().orEmpty()
        INI_SPEAKER_KEY_REGEX.findAll(content).forEach { m ->
            val raw = m.groupValues.getOrNull(1)?.trim().orEmpty()
            if (raw.isNotBlank()) {
                names.add(raw)
                val cleaned = AcapelaVoiceManifest.cleanAcapelaSpeaker(raw)
                if (cleaned.isNotBlank()) names.add(cleaned)
            }
        }
        return names.filter { it.isNotBlank() }.distinct()
    }

    const val HEX_FINGERPRINT_FILE = ".hex_fingerprint"
    const val LICENSE_CHOICE_FILE = "license.choice"
    const val LOAD_CHOICE_FILE = "load.choice"

    data class LoadChoiceSpec(
        val variant: String,
        val pathTrailingSlash: Boolean,
        val voiceMode: String?
    )

    /** حفظ متغير التحميل الفائز (a|b|c|d) في `<voice>/load.choice`. */
    fun saveLoadChoice(
        voiceDir: File,
        variant: String,
        pathTrailingSlash: Boolean,
        voiceMode: String?
    ) {
        if (!voiceDir.isDirectory) return
        val modeTxt = voiceMode ?: "none"
        runCatching {
            File(voiceDir, LOAD_CHOICE_FILE).writeText(
                "variant=$variant\n" +
                    "pathTrailingSlash=$pathTrailingSlash\n" +
                    "voiceMode=$modeTxt\n",
                StandardCharsets.UTF_8
            )
            invalidateCache()
        }
    }

    /** قراءة متغير التحميل المحفوظ من `<voice>/load.choice` إن وُجد. */
    fun readLoadChoice(voiceDir: File?): LoadChoiceSpec? {
        val f = voiceDir?.let { File(it, LOAD_CHOICE_FILE) } ?: return null
        if (!f.isFile || f.length() !in 1..4096) return null
        val txt = runCatching {
            f.readText(StandardCharsets.UTF_8)
        }.getOrDefault("")
        val variant = Regex("""(?im)^variant\s*=\s*([a-z0-9_]+)\s*$""")
            .find(txt)?.groupValues?.get(1)?.trim() ?: return null
        val slash = Regex("""(?im)^pathTrailingSlash\s*=\s*(true|false)\s*$""")
            .find(txt)?.groupValues?.get(1)?.equals("true", true) ?: true
        val modeRaw = Regex("""(?im)^voiceMode\s*=\s*([^\r\n]+)\s*$""")
            .find(txt)?.groupValues?.get(1)?.trim() ?: "prep_hd"
        val voiceMode = if (modeRaw.equals("none", ignoreCase = true)) {
            null
        } else if (modeRaw.equals("prep_hd", ignoreCase = true)) {
            "MODE=prep_hd"
        } else {
            modeRaw
        }
        return LoadChoiceSpec(
            variant = variant,
            pathTrailingSlash = slash,
            voiceMode = voiceMode
        )
    }

    /** ترتيب مرشحي الترخيص السداسي: الأحدث تعديلاً أولاً ثم الاسم تصاعدياً. */
    fun sortHexCandidatesForTrial(candidates: List<File>): List<File> =
        candidates.sortedWith(
            compareByDescending<File> {
                runCatching { it.lastModified() }.getOrDefault(0L)
            }.thenBy { it.name.lowercase(Locale.ROOT) }
        )

    /** حفظ بصمة المرشح المقبول بالتجربة في `<voice>/license.choice`. */
    fun saveLicenseChoice(voiceDir: File, hexFile: File): String? {
        if (!voiceDir.isDirectory || !hexFile.isFile) return null
        val shortFp = contentFingerprintOfHex(hexFile)
        val full = fullSha256OfHex(hexFile)
        runCatching {
            File(voiceDir, LICENSE_CHOICE_FILE).writeText(
                "fp=$shortFp\nsha256=$full\nfile=${hexFile.name}\n",
                StandardCharsets.UTF_8
            )
            invalidateCache()
        }
        return shortFp
    }

    /** حفظ `none` في `<voice>/license.choice` عند فشل المحاولات الأربع. */
    fun saveLicenseChoiceNone(voiceDir: File) {
        if (!voiceDir.isDirectory) return
        runCatching {
            File(voiceDir, LICENSE_CHOICE_FILE).writeText(
                "fp=none\n",
                StandardCharsets.UTF_8
            )
            invalidateCache()
        }
    }

    /** قراءة البصمة المحفوظة من `<voice>/license.choice` إن وُجدت. */
    fun readLicenseChoice(voiceDir: File?): String? {
        val f = voiceDir?.let { File(it, LICENSE_CHOICE_FILE) } ?: return null
        if (!f.isFile || f.length() !in 1..4096) return null
        val txt = runCatching {
            f.readText(StandardCharsets.UTF_8)
        }.getOrDefault("")
        if (Regex("""(?im)^(?:fp\s*=\s*)?none\s*$""").containsMatchIn(txt)) {
            return "none"
        }
        return Regex("""(?i)\b([0-9a-f]{8}|[0-9a-f]{64})\b""")
            .find(txt)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
    }

    internal fun shortHexFingerprintOfHex(hexFile: File): String =
        contentFingerprintOfHex(hexFile)

    private fun contentFingerprintOfHex(hexFile: File): String {
        val bytes = runCatching { hexFile.readBytes() }.getOrNull()
            ?: return "00000000"
        return runCatching {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.digest(bytes).take(4).joinToString("") { "%02x".format(it) }
        }.getOrDefault("00000000")
    }

    /** البصمة الكاملة (SHA-256) لمحتوى ملف الترخيص السداسي دون تسريب قيمته. */
    fun fullSha256OfHex(hexFile: File): String {
        val bytes = runCatching { hexFile.readBytes() }.getOrNull()
            ?: return ""
        return runCatching {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.digest(bytes).joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    /** حفظ بصمة محتوى ملف الترخيص المتحقق داخل مجلد الصوت حصراً. */
    fun recordVerifiedHexFingerprint(
        voiceDir: File,
        hexFile: File?
    ): String? {
        if (!voiceDir.isDirectory || hexFile == null || !hexFile.isFile) {
            return null
        }
        val full = fullSha256OfHex(hexFile)
        val shortFp = contentFingerprintOfHex(hexFile)
        if (full.isBlank()) return null
        runCatching {
            File(voiceDir, HEX_FINGERPRINT_FILE).writeText(
                "sha256=$full\nshort=$shortFp\nfile=${hexFile.name}\n",
                StandardCharsets.UTF_8
            )
        }
        return shortFp
    }

    /** إزالة ملفات 0x* الأجنبية غير المعتمدة من مجلد الصوت بعد حسم الفائز. */
    fun pruneUnselectedHexFiles(
        voiceDir: File,
        winnerHexFile: File
    ) {
        if (!voiceDir.isDirectory) return
        val winnerCanon = runCatching { winnerHexFile.canonicalPath }
            .getOrDefault(winnerHexFile.absolutePath)
        runCatching {
            voiceDir.listFiles()?.forEach { f ->
                if (f.isFile &&
                    AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                        .matches(f.name)
                ) {
                    val fc = runCatching { f.canonicalPath }
                        .getOrDefault(f.absolutePath)
                    if (fc != winnerCanon) {
                        f.delete()
                    }
                }
            }
        }
    }

    private fun readRecordedHexFingerprints(
        voiceDir: File?,
        yamlFile: File?
    ): Set<String> {
        val out = LinkedHashSet<String>()
        val fpRegex = Regex("""(?i)\b([0-9a-f]{8}|[0-9a-f]{64})\b""")
        val choiceFile = voiceDir?.let { File(it, LICENSE_CHOICE_FILE) }
        if (choiceFile != null && choiceFile.isFile &&
            choiceFile.length() in 1..4096
        ) {
            val txt = runCatching {
                choiceFile.readText(StandardCharsets.UTF_8)
            }.getOrDefault("")
            fpRegex.findAll(txt).forEach { m ->
                out += m.groupValues[1].lowercase(Locale.ROOT)
            }
        }
        val fpFile = voiceDir?.let { File(it, HEX_FINGERPRINT_FILE) }
        if (fpFile != null && fpFile.isFile && fpFile.length() in 1..4096) {
            val txt = runCatching {
                fpFile.readText(StandardCharsets.UTF_8)
            }.getOrDefault("")
            fpRegex.findAll(txt).forEach { m ->
                out += m.groupValues[1].lowercase(Locale.ROOT)
            }
        }
        if (yamlFile != null && yamlFile.isFile &&
            yamlFile.length() in 1..65536
        ) {
            val txt = runCatching {
                yamlFile.readText(StandardCharsets.UTF_8)
            }.getOrDefault("")
            Regex(
                """(?im)^\s*(?:hex_?fingerprint|fingerprint|sha256)\s*[:=]""" +
                    """\s*["']?([0-9a-f]{8,64})["']?"""
            ).findAll(txt).forEach { m ->
                out += m.groupValues[1].lowercase(Locale.ROOT)
            }
        }
        return out
    }

    private data class HexKeyEvaluation(
        val file: File,
        val yamlMatch: Boolean,
        val iniMatch: Boolean,
        val contentMatch: Boolean,
        val fingerprint: String
    ) {
        val anyMatch: Boolean get() = yamlMatch || iniMatch || contentMatch
        fun failedKeys(): List<String> = buildList {
            if (!contentMatch) add("بصمة المحتوى")
            if (!yamlMatch) add("config.yaml")
            if (!iniMatch) add("ini")
        }
    }

    /**
     * حسم تعدد المرشحات لملف الترخيص السداسي: بصمة المحتوى أولاً، ثم اسم
     * الصوت في config.yaml، ثم الاسم داخل ini؛ ومع التعدد يُطبع لكل ملف
     * أي مفتاح فشل.
     */
    fun resolveHexCandidateDetailed(
        candidates: List<File>,
        expectedSpeaker: String,
        voiceDir: File? = null,
        yamlFile: File? = null,
        relationLabel: String = "",
        iniFile: File? = null
    ): Pair<File?, String?> {
        if (candidates.isEmpty()) return Pair(null, null)
        if (candidates.size == 1) return Pair(candidates.first(), null)

        val iniSpeakers = (listOf(expectedSpeaker) +
            extractIniSpeakerNames(iniFile)).distinct()
        val paramForSpeaker = iniSpeakers.firstNotNullOfOrNull { spk ->
            findParamForSpeaker(voiceDir, yamlFile, spk)
        }
        val recordedFps = readRecordedHexFingerprints(voiceDir, yamlFile)
        val yamlVoiceName = yamlFile?.takeIf { it.isFile }?.let { yFile ->
            runCatching {
                val txt = yFile.readText(StandardCharsets.UTF_8)
                Regex("(?m)^(?:name|speaker)\\s*:\\s*[\"']?([^\"'\\r\\n]+)")
                    .find(txt)?.groupValues?.get(1)?.trim()
            }.getOrNull()
        }

        // مطابقة كل ملف بثلاثة مفاتيح قبل أي حكم بالفشل
        val evaluations = candidates.map { f ->
            val shortFp = contentFingerprintOfHex(f)
            val fullFp = fullSha256OfHex(f)
            val fpRecordedMatch = recordedFps.isNotEmpty() && (
                shortFp.lowercase(Locale.ROOT) in recordedFps ||
                    fullFp.lowercase(Locale.ROOT) in recordedFps
                )
            val yamlMatch = (paramForSpeaker != null &&
                hexFileMatchesYamlParam(f, paramForSpeaker)) ||
                (!yamlVoiceName.isNullOrBlank() &&
                    iniSpeakers.any {
                        AcapelaVoiceManifest.tokenOfIdentity(yamlVoiceName) ==
                            AcapelaVoiceManifest.tokenOfIdentity(it)
                    } &&
                    hexFileMatchesSpeaker(f, yamlVoiceName))
            val iniMatch = iniSpeakers.any { spk ->
                hexFileMatchesSpeaker(f, spk)
            }
            val contentMatch = fpRecordedMatch ||
                iniSpeakers.any { spk ->
                    hexFileContentMatchesSpeaker(f, spk)
                } ||
                (paramForSpeaker != null &&
                    hexFileMatchesYamlParam(f, paramForSpeaker))
            HexKeyEvaluation(
                file = f,
                yamlMatch = yamlMatch,
                iniMatch = iniMatch,
                contentMatch = contentMatch,
                fingerprint = shortFp
            )
        }

        // الأولوية 1: بصمة المحتوى
        val contentHits = evaluations.filter { it.contentMatch }
            .map { it.file }
        if (contentHits.size == 1 ||
            (contentHits.size > 1 &&
                areFilesEquivalentRegistration(contentHits))
        ) {
            return Pair(contentHits.first(), null)
        }

        // الأولوية 2: اسم الصوت / المفتاح في config.yaml
        val yamlHits = evaluations.filter { it.yamlMatch }.map { it.file }
        if (yamlHits.size == 1 ||
            (yamlHits.size > 1 && areFilesEquivalentRegistration(yamlHits))
        ) {
            return Pair(yamlHits.first(), null)
        }

        // الأولوية 3: الاسم داخل ini
        val iniHits = evaluations.filter { it.iniMatch }.map { it.file }
        if (iniHits.size == 1 ||
            (iniHits.size > 1 && areFilesEquivalentRegistration(iniHits))
        ) {
            return Pair(iniHits.first(), null)
        }

        val anyHits = evaluations.filter { it.anyMatch }.map { it.file }
        if (anyHits.size == 1 ||
            (anyHits.size > 1 && areFilesEquivalentRegistration(anyHits))
        ) {
            return Pair(anyHits.first(), null)
        }

        if (paramForSpeaker != null) {
            val cleanSpeaker = AcapelaVoiceManifest
                .cleanAcapelaSpeaker(expectedSpeaker)
            val infoReason = "تم اعتماد التسجيل من config.yaml للصوت " +
                "($cleanSpeaker) مع رصد تعدد ملفات الترخيص (${candidates.size})"
            return Pair(candidates.first(), infoReason)
        }

        if (areFilesEquivalentRegistration(candidates)) {
            return Pair(candidates.first(), null)
        }

        val cleanSpeaker = AcapelaVoiceManifest
            .cleanAcapelaSpeaker(expectedSpeaker)
        val matchCount = anyHits.size
        val fileDetails = evaluations.joinToString("؛ ") { ev ->
            val yStr = if (ev.yamlMatch) "نعم" else "لا"
            val iStr = if (ev.iniMatch) "نعم" else "لا"
            val cStr = if (ev.contentMatch) "نعم" else "لا"
            val sizeBytes = runCatching { ev.file.length() }.getOrDefault(0L)
            val failed = ev.failedKeys()
            val failText = if (failed.isEmpty()) {
                "تعارض مع مرشح آخر بمفتاح مختلف"
            } else {
                "فشل مفاتيح: ${failed.joinToString("، ")}"
            }
            "ملف: ${ev.file.name} ($sizeBytes بايت | fp:${ev.fingerprint}) " +
                "[اسم: $iStr (ini)، محتوى: $cStr (بصمة المحتوى)، " +
                "yaml: $yStr (config.yaml)] -> $failText"
        }

        val labelPart = if (relationLabel.isNotBlank()) {
            " $relationLabel"
        } else {
            ""
        }
        val rawReason = "تعدد ملفات الترخيص (${candidates.size})$labelPart: " +
            "وُجد $matchCount ملف يطابق الصوت ($cleanSpeaker) دون حسم؛ " +
            "التفاصيل: $fileDetails"
        val redactedReason = AcapelaVoiceDiagnostics
            .redactSensitiveText(rawReason)
        return Pair(null, redactedReason)
    }

    /**
     * اختيار ملف الترخيص المطابق للصوت حصراً عند تعدد المرشحين.
     * يُرجع الملف إذا حُسم مرشح واحد فقط للصوت، وإلا يُرجع null.
     */
    fun selectHexBySpeaker(
        candidates: List<File>,
        expectedSpeaker: String,
        voiceDir: File? = null,
        yamlFile: File? = null
    ): File? {
        return resolveHexCandidateDetailed(
            candidates = candidates,
            expectedSpeaker = expectedSpeaker,
            voiceDir = voiceDir,
            yamlFile = yamlFile
        ).first
    }

    /**
     * التحقق من توثيق ملكية الحاوية الأب للصوت المطلوب (عبر voicelist
     * أو ملف YAML خاص بالصوت).
     */
    private fun isParentContainerDocumentedForVoice(
        parentDir: File,
        voiceDir: File,
        expectedSpeaker: String
    ): Boolean {
        if (!parentDir.exists() || !parentDir.isDirectory) return false
        val parentCanonical = runCatching {
            parentDir.canonicalFile
        }.getOrNull() ?: return false
        if (parentCanonical.parentFile == null) return false
        val parentName = parentCanonical.name.lowercase(Locale.ROOT)
        if (parentName in GENERIC_ROOTS) return false

        // 1. فحص ملف voicelist في الحاوية الأب
        val voicelistFile = File(parentDir, "voicelist")
        if (voicelistFile.isFile && voicelistFile.length() in 1..4096) {
            val content = runCatching {
                voicelistFile.readText(StandardCharsets.UTF_8)
            }.getOrDefault("").lowercase(Locale.ROOT)
            val speakerToken = AcapelaVoiceManifest
                .tokenOfIdentity(expectedSpeaker) ?: ""
            val dirToken = AcapelaVoiceManifest
                .tokenOfIdentity(voiceDir.name) ?: ""
            if (content.contains(expectedSpeaker.lowercase(Locale.ROOT)) ||
                (speakerToken.isNotBlank() && content.contains(speakerToken)) ||
                (dirToken.isNotBlank() && content.contains(dirToken))
            ) {
                return true
            }
        }

        // 2. فحص وجود YAML خاص بالصوت داخل الحاوية الأب
        val speakerToken = AcapelaVoiceManifest
            .tokenOfIdentity(expectedSpeaker)
        if (speakerToken != null) {
            val specificYaml = File(parentDir, "${speakerToken}.yaml")
                .takeIf { it.isFile }
                ?: File(parentDir, "config_${speakerToken}.yaml")
                    .takeIf { it.isFile }
            if (specificYaml != null &&
                checkYamlSpeakerMatch(specificYaml, expectedSpeaker) == true
            ) {
                return true
            }
        }

        // 3. فحص config.yaml/engines.yaml العام في الحاوية الأب
        // (شرط تطابق الهوية)
        val defaultYaml = listOf("config.yaml", "engines.yaml")
            .map { File(parentDir, it) }
            .firstOrNull { it.isFile }
        if (defaultYaml != null) {
            return checkYamlSpeakerMatch(defaultYaml, expectedSpeaker) == true
        }

        // 4. فحص وجود ملف ترخيص سداسي يطابق هوية الصوت في الحاوية الأب
        val matchingHex = parentDir.listFiles { f ->
            f.isFile && f.name.matches(
                AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
            ) && f.length() > 0L
        }?.any { hexFileMatchesSpeaker(it, expectedSpeaker) } == true
        if (matchingHex) return true

        return false
    }

    /**
     * جمع كل ملفات ini بأمان داخل الحاوية مع مراعاة حدود المسار الشرعي.
     */
    private fun collectSafeIniFiles(packageRoot: File): List<File> {
        val inis = mutableListOf<File>()
        val visited = mutableSetOf<String>()

        fun walk(dir: File, depth: Int) {
            if (depth > 5) return
            val canonical = runCatching {
                dir.canonicalFile
            }.getOrNull() ?: return
            if (!visited.add(canonical.canonicalPath)) return

            dir.listFiles()?.forEach { file ->
                if (file.isDirectory) {
                    if (isSafeCanonicalChild(packageRoot, file)) {
                        walk(file, depth + 1)
                    }
                } else if (file.isFile &&
                    file.extension.equals("ini", ignoreCase = true)
                ) {
                    if (isSafeCanonicalChild(packageRoot, file)) {
                        inis += file
                    }
                }
            }
        }

        walk(packageRoot, 0)
        return inis.distinctBy { it.canonicalPath }
    }

    private data class CandidateEvaluation(
        val file: File,
        val isAuthentic: Boolean,
        val score: Int,
        val resolvedFiles: List<File>,
        val missingDirectives: List<String>,
        val dependencyBase: File
    )

    /**
     * حل المسار النسبي ضمن حدود حاوية محددة لمنع الهروب خارج حزمة الصوت.
     */
    private fun resolveRelativeWithinBoundary(
        startDir: File,
        boundaryDir: File,
        relativePath: String
    ): File? {
        val canonicalBoundary = runCatching {
            boundaryDir.canonicalFile
        }.getOrNull() ?: return null
        val boundaryPath = canonicalBoundary.canonicalPath

        fun isInside(f: File): Boolean {
            val p = runCatching { f.canonicalPath }
                .getOrNull() ?: return false
            return p == boundaryPath ||
                p.startsWith(boundaryPath + File.separator)
        }

        val cleaned = relativePath.replace('\\', '/').trim()
        if (cleaned.isEmpty()) return null
        val parts = cleaned.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null

        var current = startDir
        for (part in parts) {
            if (part == ".") continue
            if (part == "..") {
                val parent = current.parentFile ?: return null
                if (!isInside(parent)) return null
                current = parent
                continue
            }
            if (!current.isDirectory) return null
            val exact = File(current, part)
            current = if (exact.exists()) {
                exact
            } else {
                current.listFiles()?.firstOrNull {
                    it.name.equals(part, ignoreCase = true)
                } ?: return null
            }
            if (!isInside(current)) return null
        }
        return if (isInside(current) && current.exists()) current else null
    }

    /** نتيجة حل تبعية واحدة معلنة داخل ملف ini. */
    data class IniDependencyResolution(
        val resolvedFile: File?,
        val resolvedRoot: File?,
        val firstSearchPath: String
    )

    private val SYSTEM_TOP_ROOTS = setOf("", "/", "\\", "storage", "emulated")

    /**
     * يبني قائمة جذور البحث المرتّبة لتبعيات ini: الجذر الأصلي للحزمة أولاً
     * ثم مجلد ini ثم حاوية الحزمة ثم المجلدات المشتركة فوقها (مثل NLP).
     */
    fun buildIniSearchRoots(
        iniFile: File?,
        packageRoot: File,
        nativeSearchRoot: File? = null
    ): List<File> {
        val candidates = mutableListOf<File>()
        fun addIfValid(dir: File?) {
            if (dir == null || !dir.isDirectory) return
            val name = dir.name.lowercase(Locale.ROOT)
            if (name in SYSTEM_TOP_ROOTS) return
            candidates += dir
        }
        addIfValid(nativeSearchRoot)
        addIfValid(iniFile?.parentFile)
        addIfValid(packageRoot)
        addIfValid(nativeSearchRoot?.parentFile)
        addIfValid(packageRoot.parentFile)
        return candidates.distinctBy {
            runCatching { it.canonicalPath }.getOrDefault(it.absolutePath)
        }
    }

    /**
     * يحل تبعية ini بدءاً من الجذر الأصلي للحزمة ثم المجلدات المشتركة فوقه،
     * ويعيد أول مسار بُحث فيه للتمييز بين النقص الحقيقي وخطأ الجذر.
     */
    fun resolveIniDependency(
        dep: AcapelaVoiceManifest.IniDependency,
        iniFile: File?,
        packageRoot: File,
        nativeSearchRoot: File? = null
    ): IniDependencyResolution {
        val searchRoots = buildIniSearchRoots(
            iniFile = iniFile,
            packageRoot = packageRoot,
            nativeSearchRoot = nativeSearchRoot
        )
        val primaryRoot = searchRoots.firstOrNull()
            ?: nativeSearchRoot
            ?: iniFile?.parentFile
            ?: packageRoot
        val firstSearchPath = File(primaryRoot, dep.relativePath).absolutePath
        val rel = dep.relativePath
        val parentBound = packageRoot.parentFile
        val isParentSafe = parentBound != null &&
            parentBound.parentFile != null &&
            parentBound.name.lowercase(Locale.ROOT) !in SYSTEM_TOP_ROOTS
        val boundary = if (isParentSafe) parentBound!! else packageRoot

        for (root in searchRoots) {
            val direct = AcapelaVoiceManifest.resolveRelativeFile(root, rel)
            if (direct != null && direct.exists()) {
                return IniDependencyResolution(direct, root, firstSearchPath)
            }
            if (rel.contains("..")) {
                val bounded = resolveRelativeWithinBoundary(
                    root, boundary, rel
                )
                if (bounded != null && bounded.exists()) {
                    return IniDependencyResolution(
                        bounded, root, firstSearchPath
                    )
                }
            }
        }
        return IniDependencyResolution(null, null, firstSearchPath)
    }

    /**
     * فحص توجيهات ini وحل تبعياتها داخل حدود الحزمة بأمان.
     */
    private fun evaluateCandidate(
        iniFile: File,
        targetToken: String?,
        packageRoot: File,
        nativeSearchRoot: File? = null
    ): CandidateEvaluation {
        val classification = AcapelaVoiceManifest
            .classifyIniCandidate(iniFile, targetToken ?: "")
        val isAuthentic = classification.state ==
            AcapelaVoiceManifest.IniDiscoveryState.AUTHENTIC

        val dependencies = AcapelaVoiceManifest.parseIniDependencies(iniFile)
        val resolved = mutableListOf<File>()
        val missing = mutableListOf<String>()

        val parentDir = iniFile.parentFile ?: packageRoot
        var resolvedAtParent = 0
        var resolvedAtRoot = 0

        dependencies.forEach { dep ->
            val res = resolveIniDependency(
                dep = dep,
                iniFile = iniFile,
                packageRoot = packageRoot,
                nativeSearchRoot = nativeSearchRoot
            )
            val found = res.resolvedFile
            if (found != null && found.exists()) {
                resolved += found
                if (res.resolvedRoot?.canonicalPath ==
                    parentDir.canonicalPath
                ) {
                    resolvedAtParent++
                } else {
                    resolvedAtRoot++
                }
            } else {
                missing += "${dep.key}: ${dep.relativePath} " +
                    "(أول مسار بُحث فيه: ${res.firstSearchPath})"
            }
        }

        val chosenBase = if (resolvedAtParent >= resolvedAtRoot) {
            parentDir
        } else {
            packageRoot
        }

        return CandidateEvaluation(
            file = iniFile,
            isAuthentic = isAuthentic,
            score = classification.identityScore,
            resolvedFiles = resolved.distinctBy { it.canonicalPath },
            missingDirectives = missing,
            dependencyBase = chosenBase
        )
    }

    /**
     * تحديد جذر محرك التنفيذ الأصلي الممرر إلى nInit وفق عقد التنفيذ الفعلي
     * والمسار الناجح لسلمى، دون الاقتصار السطحي على ini.parentFile.
     */
    private fun determineNativeSearchRoot(
        packageRoot: File,
        canonicalVoiceDir: File,
        authenticIni: File?,
        dependencyBase: File?,
        voiceSubpackageDir: File? = null
    ): File {
        if (authenticIni == null) {
            return voiceSubpackageDir ?: canonicalVoiceDir
        }
        val iniParent = authenticIni.parentFile ?: voiceSubpackageDir
            ?: canonicalVoiceDir

        if (iniParent.canonicalPath == packageRoot.canonicalPath) {
            return packageRoot
        }

        // إذا كان جذر الحزمة يحتوي على ini مكرر أو بديل سطحي يختلف عن الأصلي،
        // فإن تمرير جذر الحزمة لـ nInit سيجعل المكتبة الأصلية تفتح الملف السطحي
        // الفاسد وتفشل بـ eb=-27 و nlpInitError=-34. في هذه الحالة يجب تمرير
        // المجلد الذي يحتوي على ini الأصلي المعتمد (مثل salma_lf).
        val shallowInis = packageRoot.listFiles { f ->
            f.isFile && f.extension.equals("ini", ignoreCase = true)
        }?.toList().orEmpty()

        val hasConflictingShallow = shallowInis.any {
            it.canonicalPath != authenticIni.canonicalPath
        }

        if (hasConflictingShallow) {
            return iniParent
        }

        return if (dependencyBase != null &&
            dependencyBase.canonicalPath == iniParent.canonicalPath
        ) {
            iniParent
        } else {
            dependencyBase ?: iniParent
        }
    }

    /**
     * حل حزمة صوت Acapela بنطاق الحزمة الصارم وبشكل آمن متزامن.
     *
     * @param voiceDir مجلد حزمة الصوت المطلوب فحصها.
     * @param expectedSpeakerHint تلميح هوية المتحدث (اختياري).
     * @param forceRetry تجاوز فترة التهدئة وإعادة الفحص الفعلي.
     */
    fun resolvePackage(
        voiceDir: File,
        expectedSpeakerHint: String? = null,
        forceRetry: Boolean = false
    ): ResolvedPackage {
        if (!voiceDir.exists() || !voiceDir.isDirectory) {
            return ResolvedPackage(
                status = ResolutionStatus.FILE_NOT_FOUND,
                packageContainerRoot = voiceDir,
                authenticIni = null,
                iniDependencyBase = null,
                nativeEngineSearchRoot = voiceDir,
                expectedSpeaker = expectedSpeakerHint ?: voiceDir.name,
                resolvedSpeaker = null,
                infFile = null,
                metadataYaml = null,
                hexFile = null,
                registration = "",
                relation = null,
                supportFiles = emptyList(),
                diagnosticReason = "مجلد الصوت غير موجود: ${voiceDir.name}"
            )
        }

        val normalizedSpeaker = expectedSpeakerHint?.trim()?.ifBlank { null }
            ?: voiceDir.name
        val canonicalVoiceDir = runCatching {
            voiceDir.canonicalFile
        }.getOrNull()
        if (canonicalVoiceDir == null ||
            canonicalVoiceDir.parentFile == null ||
            canonicalVoiceDir.name.lowercase(Locale.ROOT) in GENERIC_ROOTS
        ) {
            val rootName = canonicalVoiceDir?.name ?: voiceDir.name
            return ResolvedPackage(
                status = ResolutionStatus.FILE_NOT_FOUND,
                packageContainerRoot = voiceDir,
                authenticIni = null,
                iniDependencyBase = null,
                nativeEngineSearchRoot = voiceDir,
                expectedSpeaker = normalizedSpeaker,
                resolvedSpeaker = null,
                infFile = null,
                metadataYaml = null,
                hexFile = null,
                registration = "",
                relation = null,
                supportFiles = emptyList(),
                diagnosticReason = "المسار '$rootName' جذر حاوية عام " +
                    "وليس مجلد الصوت '$normalizedSpeaker'"
            )
        }
        val currentRevision = AcapelaVoiceRepository.getStorageRevision()
        val cacheKey = CacheKey(
            canonicalPath = canonicalVoiceDir.canonicalPath,
            expectedSpeaker = normalizedSpeaker,
            revision = currentRevision
        )

        if (!forceRetry) {
            packageCache[cacheKey]?.let { return it }

            val cooldownKey =
                "${canonicalVoiceDir.canonicalPath}|$normalizedSpeaker"
            val cooldown = failureCooldowns[cooldownKey]
            if (cooldown != null && cooldown.revision == currentRevision) {
                val elapsed = System.currentTimeMillis() - cooldown.failedAtMs
                if (elapsed < cooldown.backoffMs) {
                    return cooldown.failedResult
                }
            }
        }

        val lockKey = "${canonicalVoiceDir.canonicalPath}|$normalizedSpeaker"
        val lock = inFlightLocks.computeIfAbsent(lockKey) { Any() }

        return synchronized(lock) {
            if (!forceRetry) {
                packageCache[cacheKey]?.let { return@synchronized it }
            }

            AcapelaPerformanceCounters.recordScan("AcapelaPackageResolver")
            val resolved = resolvePackageInternal(
                canonicalVoiceDir = canonicalVoiceDir,
                expectedSpeakerHint = expectedSpeakerHint
            )

            if (resolved.isSuccess) {
                if (packageCache.size >= MAX_PACKAGE_CACHE_SIZE) {
                    val oldest = packageCache.keys().toList().firstOrNull()
                    if (oldest != null) packageCache.remove(oldest)
                }
                packageCache[cacheKey] = resolved
                failureCooldowns.remove(lockKey)
            } else {
                val prevCooldown = failureCooldowns[lockKey]
                val prevBackoff = prevCooldown?.backoffMs ?: 500L
                val nextBackoff = (prevBackoff * 2L).coerceAtMost(15_000L)
                if (failureCooldowns.size >= MAX_COOLDOWN_CACHE_SIZE) {
                    val oldest = failureCooldowns.keys().toList().firstOrNull()
                    if (oldest != null) failureCooldowns.remove(oldest)
                }
                failureCooldowns[lockKey] = FailureCooldown(
                    failedAtMs = System.currentTimeMillis(),
                    backoffMs = nextBackoff,
                    revision = currentRevision,
                    failedResult = resolved
                )
            }

            resolved
        }
    }

    private fun resolvePackageInternal(
        canonicalVoiceDir: File,
        expectedSpeakerHint: String?
    ): ResolvedPackage {
        val packageContainerRoot = runCatching {
            AcapelaVoiceManifest.findPackageRoot(canonicalVoiceDir)
        }.getOrDefault(canonicalVoiceDir)

        // 1. تحديد هوية المتحدث المبدئية
        val hintToken = expectedSpeakerHint?.let {
            AcapelaVoiceManifest.tokenOfIdentity(it)
        }
        val dirToken = AcapelaVoiceManifest.tokenOfIdentity(
            canonicalVoiceDir.name
        )

        // 2. البحث عن ملفات .inf لاستخلاص المتحدث الرسمي
        val directInfs = canonicalVoiceDir.listFiles { f ->
            f.isFile && f.extension.equals("inf", ignoreCase = true)
        }?.toList().orEmpty()

        val subInfs = if (directInfs.isEmpty()) {
            packageContainerRoot.listFiles { it.isDirectory }?.flatMap { sub ->
                if (isSafeCanonicalChild(packageContainerRoot, sub)) {
                    sub.listFiles { f ->
                        f.isFile && f.extension.equals("inf", ignoreCase = true)
                    }?.toList().orEmpty()
                } else emptyList()
            }.orEmpty()
        } else emptyList()

        val allInfs = (directInfs + subInfs).distinct()
        val infFile = allInfs.firstOrNull()
        val parsedSpeakerFromInf = infFile?.let { f ->
            if (f.length() > 512 * 1024L) return@let null
            runCatching {
                val text = f.readText(StandardCharsets.ISO_8859_1)
                val pattern =
                    """(?i)^\s*(?:speaker|voicename)\s*[:=]\s*"?([^"\r\n]+)"?"""
                val raw = Regex(pattern, RegexOption.MULTILINE)
                    .find(text)?.groupValues?.getOrNull(1)?.trim()
                raw?.let { AcapelaVoiceManifest.cleanAcapelaSpeaker(it) }
            }.getOrNull()
        }
        val infToken = parsedSpeakerFromInf?.let {
            AcapelaVoiceManifest.tokenOfIdentity(it)
        }

        val targetToken = hintToken ?: infToken ?: dirToken
        val resolvedSpeaker = parsedSpeakerFromInf
            ?: expectedSpeakerHint?.trim()?.ifBlank { null }
            ?: dirToken?.replaceFirstChar { it.titlecase(Locale.ROOT) }
            ?: AcapelaVoiceManifest.cleanAcapelaSpeaker(canonicalVoiceDir.name)

        val expectedSpeaker = expectedSpeakerHint?.trim()?.ifBlank { null }
            ?: resolvedSpeaker

        // 3. جمع وفحص كافة ملفات ini داخل الحزمة
        val allInis = collectSafeIniFiles(packageContainerRoot)
        val evaluations = allInis.map { ini ->
            evaluateCandidate(ini, targetToken, packageContainerRoot)
        }

        // فحص مطابقة الهوية لملفات ini المستبعدة
        val speakerMismatches = allInis.filter { ini ->
            val tok = AcapelaVoiceManifest.tokenOfIdentity(ini.name)
            targetToken != null && tok != null && tok != targetToken
        }

        // عزل المرشحات المتطابقة مع هوية الصوت المطلوب
        val matchingCandidates = evaluations.filter { ev ->
            val tok = AcapelaVoiceManifest.tokenOfIdentity(ev.file.name)
            targetToken == null || tok == null || tok == targetToken
        }

        val authenticCandidates = matchingCandidates.filter { it.isAuthentic }

        val chosenEvaluation: CandidateEvaluation?
        var ambiguousConflictReason: String? = null

        when {
            authenticCandidates.size == 1 -> {
                chosenEvaluation = authenticCandidates.first()
            }
            authenticCandidates.size > 1 -> {
                // كشف التكرار: إذا كانت التهيئات متطابقة تماماً في المحتوى
                val byFingerprint = authenticCandidates.groupBy { c ->
                    if (c.file.length() > 512 * 1024L) {
                        return@groupBy c.file.name
                    }
                    runCatching {
                        c.file.readText(StandardCharsets.ISO_8859_1)
                            .replace("\r\n", "\n").trim()
                    }.getOrDefault(c.file.name)
                }

                if (byFingerprint.size == 1) {
                    // اختيار النسخة التي تطابق قاعدة التبعيات المحلولة
                    val best = authenticCandidates.maxByOrNull {
                        it.resolvedFiles.size
                    } ?: authenticCandidates.first()
                    chosenEvaluation = best
                } else {
                    // مقارنة عدد التبعيات المحلولة على القرص
                    val maxResolved = authenticCandidates.maxOf {
                        it.resolvedFiles.size
                    }
                    val topResolved = authenticCandidates.filter {
                        it.resolvedFiles.size == maxResolved &&
                            it.missingDirectives.isEmpty()
                    }
                    if (topResolved.size == 1) {
                        chosenEvaluation = topResolved.first()
                    } else {
                        // مرشحات أصيلة متعددة متعارضة دون حسم آمن
                        chosenEvaluation = null
                        ambiguousConflictReason =
                            "تعدد ملفات ini الأصيلة " +
                            "(${authenticCandidates.size}) " +
                            "المتعارضة داخل الحزمة"
                    }
                }
            }
            else -> {
                chosenEvaluation = null
            }
        }

        if (ambiguousConflictReason != null) {
            return ResolvedPackage(
                status = ResolutionStatus.MULTIPLE_CANDIDATES,
                packageContainerRoot = packageContainerRoot,
                authenticIni = null,
                iniDependencyBase = null,
                nativeEngineSearchRoot = canonicalVoiceDir,
                expectedSpeaker = expectedSpeaker,
                resolvedSpeaker = resolvedSpeaker,
                infFile = infFile,
                metadataYaml = null,
                hexFile = null,
                registration = "",
                relation = null,
                supportFiles = emptyList(),
                diagnosticReason = ambiguousConflictReason
            )
        }

        if (chosenEvaluation == null &&
            matchingCandidates.isEmpty() &&
            speakerMismatches.isNotEmpty()
        ) {
            val foreign = speakerMismatches.first()
            return ResolvedPackage(
                status = ResolutionStatus.SPEAKER_MISMATCH,
                packageContainerRoot = packageContainerRoot,
                authenticIni = null,
                iniDependencyBase = null,
                nativeEngineSearchRoot = canonicalVoiceDir,
                expectedSpeaker = expectedSpeaker,
                resolvedSpeaker = resolvedSpeaker,
                infFile = infFile,
                metadataYaml = null,
                hexFile = null,
                registration = "",
                relation = null,
                supportFiles = emptyList(),
                diagnosticReason = "ملف ini (${foreign.name}) يخص صوتاً آخر " +
                    "ولا يطابق الصوت المطلوب ($expectedSpeaker)"
            )
        }

        val voiceSubpackageDir = if (targetToken != null) {
            val directSub = canonicalVoiceDir.listFiles { f ->
                f.isDirectory &&
                    f.name.lowercase(Locale.ROOT).contains(targetToken)
            }?.firstOrNull()
            directSub ?: canonicalVoiceDir
        } else {
            canonicalVoiceDir
        }

        val authenticIni = chosenEvaluation?.file
        val iniDependencyBase = chosenEvaluation?.dependencyBase
        if (authenticIni != null) {
            val iniSize = runCatching { authenticIni.length() }.getOrDefault(0L)
            val iniMsg = "[AcapelaIni] تم اختيار: " +
                "الاسم=${authenticIni.name} | " +
                "المسار=${authenticIni.absolutePath} | " +
                "الحجم=$iniSize بايت"
            runCatching { android.util.Log.i("AcapelaResolver", iniMsg) }
        }

        val nativeEngineSearchRoot = determineNativeSearchRoot(
            packageRoot = packageContainerRoot,
            canonicalVoiceDir = canonicalVoiceDir,
            authenticIni = authenticIni,
            dependencyBase = iniDependencyBase,
            voiceSubpackageDir = voiceSubpackageDir
        )
        val finalDepEvaluation = if (authenticIni != null) {
            evaluateCandidate(
                iniFile = authenticIni,
                targetToken = targetToken,
                packageRoot = packageContainerRoot,
                nativeSearchRoot = nativeEngineSearchRoot
            )
        } else null
        val resolvedDeps = finalDepEvaluation?.resolvedFiles
            ?: chosenEvaluation?.resolvedFiles.orEmpty()
        val missingDeps = finalDepEvaluation?.missingDirectives
            ?: chosenEvaluation?.missingDirectives.orEmpty()

        // 4. فحص ملف config.yaml/engines.yaml (المجلد الفرعي أولاً ثم الحاوية)
        val subYaml = listOf("config.yaml", "engines.yaml")
            .map { File(voiceSubpackageDir, it) }
            .firstOrNull { it.isFile }
        val rootYaml = listOf("config.yaml", "engines.yaml")
            .map { File(canonicalVoiceDir, it) }
            .firstOrNull { it.isFile }
            ?: listOf("config.yaml", "engines.yaml")
                .map { File(packageContainerRoot, it) }
                .firstOrNull { it.isFile }

        val directYaml = subYaml ?: rootYaml
        var matchingYaml: File? = null
        var hasConflictingMetadata = false

        if (subYaml != null) {
            val isSubMatch = checkYamlSpeakerMatch(subYaml, expectedSpeaker)
            if (isSubMatch == true) {
                matchingYaml = subYaml
            } else if (isSubMatch == false) {
                hasConflictingMetadata = true
            } else {
                matchingYaml = subYaml
            }
        } else if (rootYaml != null) {
            val isRootMatch = checkYamlSpeakerMatch(rootYaml, expectedSpeaker)
            if (isRootMatch == true) {
                matchingYaml = rootYaml
            } else if (isRootMatch == false) {
                hasConflictingMetadata = true
            } else {
                matchingYaml = rootYaml
            }
        }

        // 5. حل ملف الدعم السداسي (0x...) عبر الترتيبات الثلاثة
        val coLocatedHexList = canonicalVoiceDir.listFiles { f ->
            f.isFile && f.name.matches(
                AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
            ) && f.length() > 0L
        }?.toList().orEmpty()

        val nestedHexList = canonicalVoiceDir.listFiles {
            it.isDirectory
        }?.flatMap { subDir ->
            if (isSafeCanonicalChild(canonicalVoiceDir, subDir)) {
                subDir.listFiles { f ->
                    f.isFile && f.name.matches(
                        AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                    ) && f.length() > 0L
                }?.toList().orEmpty()
            } else emptyList()
        }.orEmpty()

        val parentContainer = canonicalVoiceDir.parentFile
            ?.takeIf { it.exists() && it.isDirectory }
        val isParentDocumented = parentContainer != null &&
            isParentContainerDocumentedForVoice(
                parentDir = parentContainer,
                voiceDir = canonicalVoiceDir,
                expectedSpeaker = expectedSpeaker
            )

        val parentHexList = if (isParentDocumented) {
            parentContainer?.listFiles { f ->
                f.isFile && f.name.matches(
                    AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                ) && f.length() > 0L
            }?.toList().orEmpty()
        } else emptyList()

        val hexCandidate: File?
        val relation: PackageRelation?
        var hexDiagReason: String? = null
        val detectedHexFiles = when {
            coLocatedHexList.isNotEmpty() -> coLocatedHexList
            nestedHexList.isNotEmpty() -> nestedHexList
            else -> parentHexList
        }

        when {
            coLocatedHexList.size == 1 -> {
                hexCandidate = coLocatedHexList.first()
                relation = PackageRelation.CO_LOCATED
            }
            coLocatedHexList.size > 1 -> {
                val (matched, diagReason) = resolveHexCandidateDetailed(
                    candidates = coLocatedHexList,
                    expectedSpeaker = expectedSpeaker,
                    voiceDir = canonicalVoiceDir,
                    yamlFile = matchingYaml ?: directYaml,
                    relationLabel = "المتجاورة",
                    iniFile = authenticIni
                )
                if (matched != null) {
                    hexCandidate = matched
                    relation = PackageRelation.CO_LOCATED
                    hexDiagReason = diagReason
                } else {
                    val sorted = sortHexCandidatesForTrial(coLocatedHexList)
                    return ResolvedPackage(
                        status = ResolutionStatus.MULTIPLE_CANDIDATES,
                        packageContainerRoot = packageContainerRoot,
                        authenticIni = authenticIni,
                        iniDependencyBase = iniDependencyBase,
                        nativeEngineSearchRoot = nativeEngineSearchRoot,
                        expectedSpeaker = expectedSpeaker,
                        resolvedSpeaker = resolvedSpeaker,
                        infFile = infFile,
                        metadataYaml = matchingYaml,
                        hexFile = null,
                        registration = "",
                        relation = PackageRelation.CO_LOCATED,
                        supportFiles = sorted,
                        diagnosticReason = diagReason.orEmpty(),
                        candidateHexFiles = sorted
                    )
                }
            }
            nestedHexList.size == 1 -> {
                hexCandidate = nestedHexList.first()
                relation = PackageRelation.NESTED
            }
            nestedHexList.size > 1 -> {
                val (matched, diagReason) = resolveHexCandidateDetailed(
                    candidates = nestedHexList,
                    expectedSpeaker = expectedSpeaker,
                    voiceDir = canonicalVoiceDir,
                    yamlFile = matchingYaml ?: directYaml,
                    relationLabel = "المتداخلة",
                    iniFile = authenticIni
                )
                if (matched != null) {
                    hexCandidate = matched
                    relation = PackageRelation.NESTED
                    hexDiagReason = diagReason
                } else {
                    val sorted = sortHexCandidatesForTrial(nestedHexList)
                    return ResolvedPackage(
                        status = ResolutionStatus.MULTIPLE_CANDIDATES,
                        packageContainerRoot = packageContainerRoot,
                        authenticIni = authenticIni,
                        iniDependencyBase = iniDependencyBase,
                        nativeEngineSearchRoot = nativeEngineSearchRoot,
                        expectedSpeaker = expectedSpeaker,
                        resolvedSpeaker = resolvedSpeaker,
                        infFile = infFile,
                        metadataYaml = matchingYaml,
                        hexFile = null,
                        registration = "",
                        relation = PackageRelation.NESTED,
                        supportFiles = sorted,
                        diagnosticReason = diagReason.orEmpty(),
                        candidateHexFiles = sorted
                    )
                }
            }
            isParentDocumented && parentHexList.size == 1 -> {
                hexCandidate = parentHexList.first()
                relation = PackageRelation.PARENT_CONTAINER
            }
            isParentDocumented && parentHexList.size > 1 -> {
                val (matched, diagReason) = resolveHexCandidateDetailed(
                    candidates = parentHexList,
                    expectedSpeaker = expectedSpeaker,
                    voiceDir = canonicalVoiceDir,
                    yamlFile = matchingYaml ?: directYaml,
                    relationLabel = "في الحاوية الأب",
                    iniFile = authenticIni
                )
                if (matched != null) {
                    hexCandidate = matched
                    relation = PackageRelation.PARENT_CONTAINER
                    hexDiagReason = diagReason
                } else {
                    val sorted = sortHexCandidatesForTrial(parentHexList)
                    return ResolvedPackage(
                        status = ResolutionStatus.MULTIPLE_CANDIDATES,
                        packageContainerRoot = packageContainerRoot,
                        authenticIni = authenticIni,
                        iniDependencyBase = iniDependencyBase,
                        nativeEngineSearchRoot = nativeEngineSearchRoot,
                        expectedSpeaker = expectedSpeaker,
                        resolvedSpeaker = resolvedSpeaker,
                        infFile = infFile,
                        metadataYaml = matchingYaml,
                        hexFile = null,
                        registration = "",
                        relation = PackageRelation.PARENT_CONTAINER,
                        supportFiles = sorted,
                        diagnosticReason = diagReason.orEmpty(),
                        candidateHexFiles = sorted
                    )
                }
            }
            else -> {
                hexCandidate = null
                relation = null
            }
        }

        // 6. التحقق من التعارض وإمكانية الاعتماد
        if (hasConflictingMetadata && hexCandidate == null) {
            return ResolvedPackage(
                status = ResolutionStatus.METADATA_CONFLICT,
                packageContainerRoot = packageContainerRoot,
                authenticIni = authenticIni,
                iniDependencyBase = iniDependencyBase,
                nativeEngineSearchRoot = nativeEngineSearchRoot,
                expectedSpeaker = expectedSpeaker,
                resolvedSpeaker = resolvedSpeaker,
                infFile = infFile,
                metadataYaml = null,
                hexFile = null,
                registration = "",
                relation = null,
                supportFiles = listOfNotNull(directYaml),
                diagnosticReason = "ملف config.yaml يخص صوتاً آخر ولا توجد " +
                    "ملفات دعم أصلية للصوت $expectedSpeaker"
            )
        }

        if (authenticIni == null && hexCandidate == null &&
            matchingYaml == null
        ) {
            return ResolvedPackage(
                status = ResolutionStatus.FILE_NOT_FOUND,
                packageContainerRoot = packageContainerRoot,
                authenticIni = null,
                iniDependencyBase = null,
                nativeEngineSearchRoot = nativeEngineSearchRoot,
                expectedSpeaker = expectedSpeaker,
                resolvedSpeaker = resolvedSpeaker,
                infFile = infFile,
                metadataYaml = null,
                hexFile = null,
                registration = "",
                relation = null,
                supportFiles = emptyList(),
                diagnosticReason = "حزمة الصوت $expectedSpeaker غير مكتملة " +
                    "(غياب ملفات ini والترخيص والتهيئة)"
            )
        }

        // 7. استخراج سلسلة التسجيل الأصلية دون اختراع أو استعارة أسرار
        val authenticReg = when {
            matchingYaml != null -> {
                readParamFromYaml(matchingYaml)?.let { rawParam ->
                    val extracted = AcapelaVoiceManifest
                        .extractRegistrationFromParam(rawParam)
                    if (AcapelaVoiceManifest
                            .isRegistrationMetadata(extracted)
                    ) {
                        extracted
                    } else {
                        val parsed = AcapelaVoiceManifest
                            .splitConfigYamlParam(rawParam)
                        if (parsed != null) {
                            val comb = "${parsed.second}${parsed.third}"
                            if (AcapelaVoiceManifest
                                    .isRegistrationMetadata(comb)
                            ) comb else ""
                        } else ""
                    }
                }.orEmpty()
            }
            directYaml != null -> {
                findParamForSpeaker(
                    canonicalVoiceDir, directYaml, expectedSpeaker
                )?.let { rawParam ->
                    val extracted = AcapelaVoiceManifest
                        .extractRegistrationFromParam(rawParam)
                    if (AcapelaVoiceManifest
                            .isRegistrationMetadata(extracted)
                    ) {
                        extracted
                    } else {
                        val parsed = AcapelaVoiceManifest
                            .splitConfigYamlParam(rawParam)
                        if (parsed != null) {
                            val comb = "${parsed.second}${parsed.third}"
                            if (AcapelaVoiceManifest
                                    .isRegistrationMetadata(comb)
                            ) comb else ""
                        } else ""
                    }
                }.orEmpty()
            }
            else -> ""
        }

        val supportFiles = listOfNotNull(
            matchingYaml,
            hexCandidate
        ).distinct()

        val reason = if (!hexDiagReason.isNullOrBlank()) {
            hexDiagReason
        } else if (hasConflictingMetadata) {
            "تم اعتماد حزمة $expectedSpeaker الأصلية (${relation?.name}) " +
                "وتجاهل ملف metadata المنسوخ المتعارض"
        } else {
            "تم التحقق بنجاح من حزمة $expectedSpeaker (${relation?.name})"
        }

        return ResolvedPackage(
            status = ResolutionStatus.SUCCESS,
            packageContainerRoot = packageContainerRoot,
            authenticIni = authenticIni,
            iniDependencyBase = iniDependencyBase,
            nativeEngineSearchRoot = nativeEngineSearchRoot,
            expectedSpeaker = expectedSpeaker,
            resolvedSpeaker = resolvedSpeaker,
            infFile = infFile,
            metadataYaml = matchingYaml,
            hexFile = hexCandidate,
            registration = authenticReg,
            relation = relation,
            supportFiles = supportFiles,
            resolvedDependencies = resolvedDeps,
            missingDependencies = missingDeps,
            diagnosticReason = reason,
            candidateHexFiles = detectedHexFiles
        )
    }
}
