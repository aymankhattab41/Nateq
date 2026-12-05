package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.net.Uri
import android.util.Log
import com.aymankhattab.nateq.core.audio.CategoryFailureTracker
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.common.VisibleEngines
import com.aymankhattab.nateq.core.data.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * مستورد أصوات Acapela من حزم ZIP.
 * يستخرج الملفات إلى مجلد الأصوات المدمجة لـ Acapela بأمان كامل.
 *
 * **يتحقق من النطق فعلياً:** نجاح الاستخراج وحده لا يكفي — صوتٌ
 * موجود على القرص قد تفشل مكتبة Acapela في تحميله أو لا يصدر عنه
 * أي عيّنة، فيبدو «مستورداً بنجاح» وهو صامت. لذلك يُشغَّل المحرك
 * بعد الاستيراد ويُنطق بكل صوتٍ نصٌّ قصير، ولا يُعلَن النجاح إلا
 * بعيّنة صوتية حقيقية. وإن تعذّر تشغيل المضيف أصلاً (بيئة بلا
 * مكتبة أصلية) بقي الاستيراد ناجحاً مع تحذير.
 */
object AcapelaVoiceImporter {

    private const val TAG = "AcapelaVoiceImporter"
    private const val BUFFER_SIZE = 8192

    /** النصّ الذي يُنطق للتحقق: أقصر ما يُنتج عيّنة صوتية. */
    private const val VERIFY_TEXT = "1"

    /** سقف انتظار ربط المضيف عند التحقق (لا يعلّق الاستيراد). */
    private const val VERIFY_INIT_TIMEOUT_MS = 10_000L

    /**
     * رموز تعني «تعذّر التحقق لسببٍ بيئي» لا «الصوت تالف»، فلا تُفشل
     * الاستيراد (ومنها بيئة الاختبارات بلا مكتبة أصلية).
     */
    private val UNVERIFIABLE_CODES = setOf(
        "NATIVE_LOAD_ERROR",
        "NATIVE_SYMBOL_MISSING",
        "NATIVE_BRIDGE_MISMATCH",
        "HOST_UNAVAILABLE",
        "HOST_EOF",
        "HOST_ERROR",
        "HOST_DIED",
        "BAD_ENGINE",
        "UNKNOWN_ENGINE",
        "NOT_INITIALIZED",
        "CRASHED_LAST_RUN"
    )

    /**
     * سبب الفشل البيئي كما يصل إلى المزوّد: يُبقى الرمز الأصلي ونصّه،
     * ولا يُستبدل برمز عام مثل VOICE_LOAD_FAILED.
     */
    internal fun nativeVerificationReason(
        code: String,
        message: String?
    ): String = "$code: ${message?.takeIf { it.isNotBlank() } ?: "بدون رسالة"}"

    internal fun isUnverifiableCode(code: String): Boolean =
        code in UNVERIFIABLE_CODES

    data class ImportResult(
        val success: Boolean,
        val importedVoices: List<String> = emptyList(),
        val verifiedVoices: List<String> = emptyList(),
        val errorMessage: String? = null,
        val warning: String? = null
    )

    /** نتيجة التحقق الأصلي بعد الاستيراد. */
    private sealed class NativeVerification {
        data class Passed(
            val voices: List<String>,
            val failed: List<String>
        ) : NativeVerification()

        data class Failed(val message: String) : NativeVerification()

        data class Unavailable(val reason: String) : NativeVerification()
    }

    data class LicenseWriteOutcome(
        val voiceLabel: String,
        val destFile: File?,
        val licName: String,
        val existsAfter: Boolean,
        val sizeAfter: Long,
        val fp8: String,
        val writeOk: Boolean,
        val reason: String
    )

    private val licenseWriteOutcomes =
        ConcurrentHashMap<String, LicenseWriteOutcome>()

    /** تسجيل آخر نتيجة كتابة رخصة .lic لمجلد صوت لعرض السبب عند الفشل. */
    fun lastLicenseWriteOutcome(voiceDir: File?): LicenseWriteOutcome? {
        if (voiceDir == null) return null
        val canon = runCatching { voiceDir.canonicalPath }.getOrNull()
        return (canon?.let { licenseWriteOutcomes[it] })
            ?: licenseWriteOutcomes[voiceDir.absolutePath]
    }

    private fun recordLicenseOutcome(
        voiceDir: File,
        outcome: LicenseWriteOutcome
    ) {
        licenseWriteOutcomes[voiceDir.absolutePath] = outcome
        runCatching { voiceDir.canonicalPath }.getOrNull()?.let { c ->
            licenseWriteOutcomes[c] = outcome
        }
    }

    /** بصمة مختصرة (8 أحرف hex) لنص دون طباعة أي حرف من المحتوى. */
    fun shortTextFingerprint(text: String?): String {
        if (text.isNullOrBlank()) return "-"
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        return shortBytesFingerprint(bytes)
    }

    private fun shortBytesFingerprint(bytes: ByteArray): String =
        runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            md.digest(bytes).take(4).joinToString("") { b: Byte ->
                "%02x".format(b)
            }
        }.getOrDefault("00000000")

    /**
     * حساب البصمة المختصرة (8 أحرف hex) لمحتوى ملف دون تسريب أي بايت.
     */
    internal fun shortHexFingerprint(file: File): String {
        val bytes = runCatching { file.readBytes() }.getOrNull()
            ?: return "00000000"
        return shortBytesFingerprint(bytes)
    }

    /**
     * بند 2: كتابة ملف `.lic` قبل كل `nInit` مع إعادة القراءة والتحقق من
     * الوجود والطول والبصمة، وتسجيل سطر `[EngineLicense]` دائماً.
     */
    fun ensureEngineLicenseFileWithReport(
        voiceDir: File,
        iniFile: File?,
        licenseFile: File?,
        voiceLabel: String = voiceDir.name,
        overwriteExisting: Boolean = false
    ): LicenseWriteOutcome {
        val vName = voiceLabel.ifBlank { voiceDir.name }
        if (iniFile == null) {
            val out = LicenseWriteOutcome(
                voiceLabel = vName,
                destFile = null,
                licName = "unknown.lic",
                existsAfter = false,
                sizeAfter = 0L,
                fp8 = "-",
                writeOk = false,
                reason = "ini_file_missing"
            )
            recordLicenseOutcome(voiceDir, out)
            Log.i(
                "EngineLicense",
                "voice=$vName path=unknown.lic exists=false " +
                    "size=0 write=fail reason=ini_file_missing"
            )
            return out
        }
        val iniPath = iniFile.path
        if (iniPath.length <= 3) {
            val out = LicenseWriteOutcome(
                voiceLabel = vName,
                destFile = null,
                licName = "${iniFile.name}.lic",
                existsAfter = false,
                sizeAfter = 0L,
                fp8 = "-",
                writeOk = false,
                reason = "invalid_ini_path_length"
            )
            recordLicenseOutcome(voiceDir, out)
            Log.i(
                "EngineLicense",
                "voice=$vName path=${iniFile.name}.lic exists=false " +
                    "size=0 write=fail reason=invalid_ini_path_length"
            )
            return out
        }
        val dest = File(iniPath.dropLast(3) + "lic")
        if (!overwriteExisting && dest.isFile && dest.length() > 0L) {
            val out = LicenseWriteOutcome(
                voiceLabel = vName,
                destFile = dest,
                licName = dest.name,
                existsAfter = true,
                sizeAfter = dest.length(),
                fp8 = shortHexFingerprint(dest),
                writeOk = true,
                reason = "preserved_existing_lic"
            )
            recordLicenseOutcome(voiceDir, out)
            Log.i(
                "EngineLicense",
                "voice=$vName path=${dest.name} exists=true " +
                    "size=${out.sizeAfter} write=preserved " +
                    "reason=preserved_existing_lic"
            )
            return out
        }
        if (licenseFile == null || !licenseFile.isFile) {
            val existingOk = dest.isFile && dest.length() > 0L
            val existingSize = if (existingOk) dest.length() else 0L
            val existingFp = if (existingOk) shortHexFingerprint(dest) else "-"
            val reason = "source_0x_file_missing"
            val out = LicenseWriteOutcome(
                voiceLabel = vName,
                destFile = if (existingOk) dest else null,
                licName = dest.name,
                existsAfter = existingOk,
                sizeAfter = existingSize,
                fp8 = existingFp,
                writeOk = false,
                reason = reason
            )
            recordLicenseOutcome(voiceDir, out)
            Log.i(
                "EngineLicense",
                "voice=$vName path=${dest.name} exists=$existingOk " +
                    "size=$existingSize write=fail reason=$reason"
            )
            return out
        }

        val srcBytes = runCatching { licenseFile.readBytes() }
        if (srcBytes.isFailure) {
            val exMsg = srcBytes.exceptionOrNull()?.let {
                "${it.javaClass.simpleName}: ${it.message ?: "read_error"}"
            } ?: "source_read_error"
            val out = LicenseWriteOutcome(
                voiceLabel = vName,
                destFile = null,
                licName = dest.name,
                existsAfter = dest.isFile,
                sizeAfter = if (dest.isFile) dest.length() else 0L,
                fp8 = if (dest.isFile) shortHexFingerprint(dest) else "-",
                writeOk = false,
                reason = exMsg
            )
            recordLicenseOutcome(voiceDir, out)
            Log.i(
                "EngineLicense",
                "voice=$vName path=${dest.name} exists=${out.existsAfter} " +
                    "size=${out.sizeAfter} write=fail reason=$exMsg"
            )
            return out
        }

        val bytes = srcBytes.getOrThrow()
        val srcFp = shortBytesFingerprint(bytes)
        val srcSize = bytes.size.toLong()
        var failureReason = "-"

        val alreadyMatching = dest.isFile && dest.length() == srcSize &&
            shortHexFingerprint(dest) == srcFp
        if (!alreadyMatching) {
            runCatching {
                if (dest.exists() && dest.isFile) {
                    val backupDir = File(voiceDir, "licenses-backup").apply {
                        mkdirs()
                    }
                    val stamp = System.currentTimeMillis()
                    val backupFile = File(backupDir, "${dest.name}.$stamp.bak")
                    dest.copyTo(backupFile, overwrite = true)
                }
                dest.parentFile?.mkdirs()
                dest.writeBytes(bytes)
            }.onFailure { e ->
                failureReason = "${e.javaClass.simpleName}: " +
                    (e.message ?: "write_failed")
                Log.w(TAG, "فشل كتابة ملف رخصة ${dest.name}: $failureReason")
            }
        }

        // إعادة قراءة الملف الفعلي والتحقق من وجوده وطوله وبصمته بعد الكتابة
        val rereadBytes = if (dest.isFile) {
            runCatching { dest.readBytes() }.getOrNull()
        } else null
        val existsAfter = dest.isFile && rereadBytes != null
        val sizeAfter = rereadBytes?.size?.toLong() ?: 0L
        val fpAfter = if (rereadBytes != null) {
            shortBytesFingerprint(rereadBytes)
        } else "-"
        val verified = existsAfter && sizeAfter == srcSize && fpAfter == srcFp
        if (!verified && failureReason == "-") {
            failureReason = when {
                !dest.isFile -> "dest_missing_after_write"
                rereadBytes == null -> "dest_unreadable_after_write"
                sizeAfter != srcSize ->
                    "size_mismatch($sizeAfter!=$srcSize)"
                else -> "fingerprint_mismatch"
            }
        }
        val out = LicenseWriteOutcome(
            voiceLabel = vName,
            destFile = if (existsAfter) dest else null,
            licName = dest.name,
            existsAfter = existsAfter,
            sizeAfter = sizeAfter,
            fp8 = if (existsAfter) fpAfter else srcFp,
            writeOk = verified,
            reason = if (verified) "-" else failureReason
        )
        recordLicenseOutcome(voiceDir, out)
        val writeTag = if (verified) "ok" else "fail"
        Log.i(
            "EngineLicense",
            "voice=$vName path=${dest.name} exists=$existsAfter " +
                "size=$sizeAfter write=$writeTag reason=${out.reason}"
        )
        return out
    }

    /**
     * بند 1: إنشاء ملف الترخيص بمسار `.lic` الذي تطلبه المكتبة نفسها
     * (`iniFile.path.dropLast(3) + "lic"`). يحفظ نسخة احتياطية من أي ملف
     * سابق في `licenses-backup/` ولا يحذف ملفات `0x*` الأصلية ولا يعدّلها.
     */
    fun ensureEngineLicenseFile(
        voiceDir: File,
        iniFile: File?,
        licenseFile: File?,
        overwriteExisting: Boolean = true
    ): File? {
        val out = ensureEngineLicenseFileWithReport(
            voiceDir = voiceDir,
            iniFile = iniFile,
            licenseFile = licenseFile,
            overwriteExisting = overwriteExisting
        )
        return if (out.existsAfter && out.writeOk) out.destFile else null
    }

    /**
     * بند 3: إنشاء مجلد `userdicos/` داخل مجلد الصوت ونسخ كل ملف
     * `.userdico` من جذر الصوت إليه (نسخاً لا نقلاً، مع إبقاء الأصل).
     */
    fun ensureVoiceUserdicos(
        voiceDir: File,
        extraSourceRoot: File? = null
    ) {
        if (!voiceDir.isDirectory) return
        val userdicosDir = File(voiceDir, "userdicos").apply { mkdirs() }
        val sources = mutableListOf<File>()
        voiceDir.listFiles()?.filter {
            it.isFile && it.name.endsWith(".userdico", ignoreCase = true)
        }?.let { sources.addAll(it) }
        if (extraSourceRoot != null && extraSourceRoot.isDirectory) {
            extraSourceRoot.listFiles()?.filter {
                it.isFile && it.name.endsWith(".userdico", ignoreCase = true)
            }?.let { sources.addAll(it) }
        }
        for (src in sources.distinctBy { it.name.lowercase(Locale.ROOT) }) {
            val dst = File(userdicosDir, src.name)
            val alreadySame = dst.isFile && dst.length() == src.length()
            if (!alreadySame) {
                runCatching {
                    src.copyTo(dst, overwrite = true)
                }
            }
        }
    }

    private fun prepareUserdicosAcrossTree(treeRoot: File) {
        if (!treeRoot.isDirectory) return
        val candidates = treeRoot.walkTopDown().maxDepth(5).filter { d ->
            d.isDirectory &&
                !d.name.equals("userdicos", ignoreCase = true) &&
                !d.name.equals("licenses-backup", ignoreCase = true) &&
                d.listFiles()?.any { f ->
                    f.isFile && (
                        f.extension.equals("ini", ignoreCase = true) ||
                            f.extension.equals("inf", ignoreCase = true) ||
                            f.name.endsWith(".userdico", ignoreCase = true)
                        )
                } == true
        }.toList()
        for (dir in candidates) {
            val hasRootUserdico = dir.listFiles()?.any {
                it.isFile && it.name.endsWith(".userdico", ignoreCase = true)
            } == true
            val hasConfig = dir.listFiles()?.any {
                it.isFile && (
                    it.extension.equals("ini", ignoreCase = true) ||
                        it.extension.equals("inf", ignoreCase = true)
                    )
            } == true
            if (hasRootUserdico || hasConfig) {
                ensureVoiceUserdicos(dir)
            }
        }
    }

    /**
     * نسخ حرفي لشجرة كاملة مع الحفاظ على كل مسار نسبي.
     *
     * **لماذا حرفي:** حزمة MultiTTS الأصلية تضع `PRO "NLP/ar_sa.oso"` داخل
     * `leila22k_hq/ar_sa_hd_leila_22k_lf.bvcu.ini` وتضع ملفات NLP تحت
     * `NLP/`. أي تسطيح أو توليد `.ini` يفقد هذه التوجيهات فيظهر
     * `nlpInitError=-34` ثم `eb=-27` ثم `nSpeak=-2` و`PCM=0`.
     * لا يُستبعد هنا إلا `logfile.txt` (7.98 جيجابايت في المصدر المرجعي).
     *
     * الدالة نقية: لا تولّد تهيئة، لا تُطبع امتدادات، لا تُسطّح مجلدات،
     * ولا تضيف أي ملف غير موجود في المصدر.
     */
    internal fun copyVoiceTreeVerbatim(source: File, target: File): Int {
        if (!source.isDirectory) return 0
        var copied = 0
        source.walkTopDown().forEach { file ->
            val relative = file.relativeTo(source).path
                .replace(File.separatorChar, '/')
            if (relative.isEmpty() ||
                relative.substringAfterLast('/').equals(
                    AcapelaVoiceDiagnostics.LOG_FILE_NAME,
                    ignoreCase = true
                )
            ) {
                return@forEach
            }
            val out = File(target, relative)
            if (file.isDirectory) {
                out.mkdirs()
            } else if (file.isFile) {
                out.parentFile?.mkdirs()
                file.inputStream().use { input ->
                    FileOutputStream(out).use { output ->
                        input.copyTo(output, BUFFER_SIZE)
                    }
                }
                copied++
            }
        }
        return copied
    }

    /**
     * إيجاد جذر `voice/` الذي يحوي `acapela/` داخل شجرة مُستخرَجة.
     * يُفضَّل الفرع `files/voice` على `voice` لأنه المصدر المرجعي
     * المستخدم في القياس.
     */
    private fun findVerbatimVoiceRoot(root: File): File? {
        if (File(root, "acapela").isDirectory) return root
        val direct = File(root, "voice")
        if (File(direct, "acapela").isDirectory) return direct
        return root.walkTopDown().maxDepth(5).firstOrNull { dir ->
            dir.isDirectory &&
                dir.name.equals("voice", ignoreCase = true) &&
                File(dir, "acapela").isDirectory
        }?.let { found ->
            root.walkTopDown().maxDepth(5).firstOrNull { dir ->
                dir.isDirectory &&
                    dir.name.equals("voice", ignoreCase = true) &&
                    File(dir, "acapela").isDirectory &&
                    dir.parentFile?.name.equals("files", ignoreCase = true)
            } ?: found
        }
    }

    /**
     * نسخ config.yaml وملفات التسجيل المطابقة للصوت من أي مكان داخل الحزمة
     * المستخرجة إلى شجرة الهدف، حتى لو كانت خارج مجلد voice أو أعلى منه.
     */
    fun copyMatchingConfigsToTree(
        sourceTree: File,
        targetTree: File
    ): Int {
        if (!sourceTree.exists() || !targetTree.exists()) return 0
        val allYamls = sourceTree.walkTopDown().filter {
            it.isFile && it.name.equals("config.yaml", ignoreCase = true)
        }.toList()
        val allRegs = sourceTree.walkTopDown().filter {
            it.isFile && (
                it.name.matches(AcapelaVoiceManifest.HEX_REGISTRATION_REGEX) ||
                it.name.startsWith("0x") ||
                it.name.equals("registration.txt", ignoreCase = true) ||
                it.extension.equals("hex", ignoreCase = true)
            )
        }.toList()

        var copied = 0
        val targetVoiceDirs = targetTree.walkTopDown().maxDepth(5).filter { d ->
            d.isDirectory &&
                !AcapelaVoiceManifest.isIgnoredOrNonVoiceDirectory(d) &&
                d.listFiles { f ->
                    f.isFile && (
                        f.extension.equals("inf", ignoreCase = true) ||
                        f.extension.equals("ini", ignoreCase = true)
                    )
                }?.isNotEmpty() == true
        }.toList()

        for (tvd in targetVoiceDirs) {
            AcapelaVoiceManifest.reconcileVoiceTreeWithIniDirectives(
                voiceDir = tvd,
                sharedRoot = sourceTree
            )
            val info = runCatching {
                AcapelaVoiceManifest.parseVoice(tvd)
            }.getOrNull()
            val rawSpeaker = info?.rawSpeaker?.ifBlank { null }
                ?: info?.voiceName?.ifBlank { null }
                ?: tvd.name
            val speaker = AcapelaVoiceManifest.cleanAcapelaSpeaker(rawSpeaker)
            val matchingYaml = allYamls.firstOrNull {
                isValidConfigYaml(it, speaker)
            }
            if (matchingYaml != null) {
                val targetYaml = File(tvd, "config.yaml")
                if (!targetYaml.exists() ||
                    !isValidConfigYaml(targetYaml, speaker)
                ) {
                    if (copyConfigFileSafely(matchingYaml, targetYaml)) {
                        copied++
                    }
                }
            }
            val tvdYaml = File(tvd, "config.yaml").takeIf { it.isFile }
            val tvdIni = tvd.listFiles()?.firstOrNull {
                it.isFile && it.extension.equals("ini", ignoreCase = true)
            }
            ensureVoiceUserdicos(tvd)
            val localRegs = tvd.listFiles { f ->
                f.isFile && AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                    .matches(f.name)
            }?.toList().orEmpty()
            val matchingReg = when {
                localRegs.size == 1 -> localRegs.first()
                localRegs.size > 1 ->
                    AcapelaPackageResolver.resolveHexCandidateDetailed(
                        candidates = localRegs,
                        expectedSpeaker = speaker,
                        voiceDir = tvd,
                        yamlFile = tvdYaml,
                        iniFile = tvdIni
                    ).first ?: AcapelaPackageResolver
                        .sortHexCandidatesForTrial(localRegs).firstOrNull()
                allRegs.size == 1 -> allRegs.first()
                allRegs.size > 1 ->
                    AcapelaPackageResolver.resolveHexCandidateDetailed(
                        candidates = allRegs,
                        expectedSpeaker = speaker,
                        voiceDir = tvd,
                        yamlFile = tvdYaml,
                        iniFile = tvdIni
                    ).first
                else -> null
            }
            if (matchingReg != null) {
                val destReg = File(tvd, matchingReg.name)
                if (!destReg.exists()) {
                    runCatching {
                        matchingReg.copyTo(destReg, overwrite = true)
                    }
                }
                if (destReg.isFile) {
                    AcapelaPackageResolver.recordVerifiedHexFingerprint(
                        tvd,
                        destReg
                    )
                    ensureEngineLicenseFile(tvd, tvdIni, destReg)
                }
            }
        }
        return copied
    }

    /** إبطال الكاش وإظهار محرك Acapela بعد أي نسخ فعلي للملفات. */
    private fun notifyStorageChanged(context: Context) {
        AcapelaVoiceManifest.invalidateVoicesCache()
        EmbeddedStorage.bumpVersion()
        EnginePicker.invalidateAfterStorageChange()
        val settings = SettingsRepository.create(context)
        if (settings.isFilterEnginesEnabled()) {
            val cur = settings.getFilterEngines().toMutableSet()
            cur.add(AcapelaEmbeddedVoiceProvider.PROVIDER_ID)
            cur.add("acapela")
            settings.setFilterEngines(cur)
            VisibleEngines.setFilter(true, cur)
        }
    }

    /**
     * قراءة قيمة param مباشرة من ملف config.yaml محدد.
     * المصدر الوحيد للتحقق هو [AcapelaVoiceManifest]، فيُمنع تعارض
     * حكم المستورد مع حكم قارئ البيان بعد استعادة الملف.
     */
    fun readParamFromFile(yamlFile: File): String? =
        AcapelaVoiceManifest.readConfigYamlParam(yamlFile)

    /**
     * التحقق من صلاحية ملف config.yaml: طولٌ أكبر من صفر، سطر `param`
     * صالح، ومطابقة لهوية المتحدث المطلوب. الحكم مشترك مع قارئ البيان.
     */
    fun isValidConfigYaml(
        yamlFile: File,
        expectedSpeaker: String? = null
    ): Boolean = AcapelaVoiceManifest.isValidConfigYaml(
        yamlFile,
        expectedSpeaker
    )

    /**
     * نسخ ملف تهيئة بأمان عبر ملف مؤقت ثم إعادة تسمية، والتحقق من تطابق الحجم.
     */
    fun copyConfigFileSafely(
        source: File,
        destination: File
    ): Boolean {
        if (!source.isFile || !source.exists() || source.length() <= 0L) {
            Log.e(TAG, "الملف المصدر غير موجود أو فارغ: ${source.absolutePath}")
            return false
        }
        val destDir = destination.parentFile
        if (destDir != null && !destDir.exists()) {
            destDir.mkdirs()
        }
        val tempFile = File(
            destDir ?: destination.parentFile,
            "${destination.name}.tmp_${UUID.randomUUID().toString().take(8)}"
        )
        return try {
            source.copyTo(tempFile, overwrite = true)
            if (tempFile.length() != source.length()) {
                Log.e(
                    TAG,
                    "حجم الملف المؤقت (${tempFile.length()}) لا يطابق " +
                        "المصدر (${source.length()}): ${source.absolutePath}"
                )
                tempFile.delete()
                return false
            }
            if (destination.exists()) {
                destination.delete()
            }
            val renamed = tempFile.renameTo(destination)
            if (!renamed) {
                tempFile.copyTo(destination, overwrite = true)
                tempFile.delete()
            }
            if (!destination.exists() ||
                destination.length() != source.length()
            ) {
                Log.e(
                    TAG,
                    "حجم الوجهة (${destination.length()}) لا يطابق " +
                        "المصدر (${source.length()}): " +
                        destination.absolutePath
                )
                destination.delete()
                false
            } else {
                true
            }
        } catch (t: Throwable) {
            Log.e(
                TAG,
                "استثناء أثناء نسخ ${source.absolutePath} إلى " +
                    destination.absolutePath,
                t
            )
            tempFile.delete()
            false
        }
    }

    /**
     * إيجاد ملف config.yaml المطابق حصراً لهوية المتحدث المطلوب
     * دون نسخ ملف متحدث آخر (مثل Salma) إلى صوت مختلف (مثل Leila).
     * لا يُرجع ملفاً فارغاً أو بلا param.
     */
    fun findMatchingConfigYamlForVoice(
        voiceDir: File,
        candidateYamls: List<File>
    ): File? {
        val targetSpeaker = AcapelaVoiceManifest
            .cleanAcapelaSpeaker(voiceDir.name)
            .lowercase(Locale.ROOT)
        val direct = File(voiceDir, "config.yaml")
        if (isValidConfigYaml(direct, targetSpeaker)) {
            return direct
        }

        for (yaml in candidateYamls) {
            if (isValidConfigYaml(yaml, targetSpeaker)) {
                return yaml
            }
        }
        return null
    }

    /**
     * التحقق من وجود config.yaml صالح لكل صوت من Salma وLeila وNizar وغيرها
     * بعد الاستيراد وعند بدء التشغيل. وإن فُقد فأعد استنساخه من مصدر
     * الاستيراد الأصلي أو من الحزمة المطابقة.
     */
    fun ensureValidConfigYamlForVoices(
        context: Context,
        baseDir: File = EmbeddedStorage.baseDir(
            context,
            EmbeddedStorage.Engine.ACAPELA
        ),
        stagingDir: File? = null
    ): Int {
        if (!baseDir.exists() || !baseDir.isDirectory) return 0
        val voiceDirs = baseDir.walkTopDown().maxDepth(4).filter { f ->
            f.isDirectory &&
                !AcapelaVoiceManifest.isIgnoredOrNonVoiceDirectory(f) &&
                f.listFiles { c ->
                    c.isFile && (
                        c.extension.equals("inf", ignoreCase = true) ||
                        c.extension.equals("ini", ignoreCase = true)
                    )
                }?.isNotEmpty() == true
        }.toList().ifEmpty {
            baseDir.listFiles { f ->
                f.isDirectory &&
                    !AcapelaVoiceManifest.isIgnoredOrNonVoiceDirectory(f)
            }?.toList().orEmpty()
        }
        if (voiceDirs.isEmpty()) return 0
        var repairedCount = 0
        val searchDirs = EmbeddedStorage.allSearchDirs(
            context,
            EmbeddedStorage.Engine.ACAPELA
        )
        val stageDirs = mutableListOf<File>()
        if (stagingDir != null && stagingDir.isDirectory) {
            stageDirs.add(stagingDir)
        }
        context.cacheDir.listFiles { f ->
            f.isDirectory && (
                f.name.startsWith("acapela_staging_") ||
                f.name == "acapela_stage"
            )
        }?.let { stageDirs.addAll(it) }

        val allCandidateYamls = (searchDirs + stageDirs + listOf(baseDir))
            .filter { it.isDirectory }
            .flatMap { d ->
                d.walkTopDown().maxDepth(5).filter {
                    it.isFile && it.name.equals("config.yaml", true)
                }.toList()
            }.distinctBy { it.absolutePath }

        for (vd in voiceDirs) {
            val targetYaml = File(vd, "config.yaml")
            if (isValidConfigYaml(targetYaml, vd.name)) {
                continue
            }
            Log.w(
                TAG,
                "ملف config.yaml مفقود أو غير صالح للصوت ${vd.name}؛ " +
                    "جارٍ البحث عن نسخة مطابقة لاستعادتها..."
            )
            val resolvedPkg = runCatching {
                AcapelaPackageResolver.resolvePackage(vd)
            }.getOrNull()
            val pkgYaml = resolvedPkg?.metadataYaml
            if (pkgYaml != null && isValidConfigYaml(pkgYaml, vd.name)) {
                if (copyConfigFileSafely(pkgYaml, targetYaml)) {
                    Log.i(
                        TAG,
                        "تم استعادة config.yaml للصوت ${vd.name} " +
                            "من الحزمة المطابقة: ${pkgYaml.absolutePath}"
                    )
                    repairedCount++
                    continue
                }
            }

            val matchedYaml = allCandidateYamls.firstOrNull { candidate ->
                isValidConfigYaml(candidate, vd.name)
            }
            if (matchedYaml != null) {
                if (copyConfigFileSafely(matchedYaml, targetYaml)) {
                    Log.i(
                        TAG,
                        "تم استنساخ config.yaml للصوت ${vd.name} " +
                            "من المصدر: ${matchedYaml.absolutePath}"
                    )
                    repairedCount++
                } else {
                    Log.e(
                        TAG,
                        "فشل استنساخ config.yaml للصوت ${vd.name}"
                    )
                }
            } else {
                Log.w(
                    TAG,
                    "لم يُعثر على config.yaml مطابق للصوت ${vd.name}"
                )
            }
        }
        return repairedCount
    }

    /**
     * استيراد صوت Acapela من ملف أرشيف محلي في Cache عبر staging
     * مع التحقق من الهوية ومنع تسريب ملفات الدعم بين الأصوات المختلفة.
     */
    suspend fun importFromArchiveFile(
        context: Context,
        archiveFile: File,
        sessionId: String,
        cancellationSignal: java.util.concurrent.atomic.AtomicBoolean? = null
    ): ImportResult = withContext(Dispatchers.IO) {
        val baseDir = EmbeddedStorage.baseDir(
            context,
            EmbeddedStorage.Engine.ACAPELA
        )
        if (!baseDir.exists()) {
            baseDir.mkdirs()
        }
        recoverInterruptedTransactions(baseDir, context)

        val tempUnpack = File(context.cacheDir, "acapela_staging_$sessionId")
        if (tempUnpack.exists()) tempUnpack.deleteRecursively()
        tempUnpack.mkdirs()

        val backupParent = File(context.filesDir, "acapela_backups")
        if (!backupParent.exists()) backupParent.mkdirs()
        val backupDir = File(backupParent, "acapela_backup_$sessionId")
        val journalFile = File(backupParent, ".journal_acapela_$sessionId.json")
        val backups = mutableListOf<Pair<File, File>>()
        val createdTargets = mutableListOf<File>()

        // 5) سجل المعاملة يُكتب قبل نسخ أي ملف وقبل نقل المجلد القديم
        writeAcapelaJournal(
            journalFile = journalFile,
            sessionId = sessionId,
            backupDir = backupDir,
            createdTargets = createdTargets,
            backups = backups,
            baseDir = baseDir
        )

        try {
            val guard = ZipExtractionGuard(tempUnpack)
            ZipInputStream(archiveFile.inputStream()).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                while (entry != null) {
                    if (cancellationSignal?.get() == true) {
                        throw kotlinx.coroutines.CancellationException(
                            "تم إلغاء استخراج Acapela"
                        )
                    }
                    val entryName = entry.name.replace('\\', '/')
                    guard.onEntry(entry)
                    if (entryName.substringAfterLast('/').equals(
                            AcapelaVoiceDiagnostics.LOG_FILE_NAME,
                            ignoreCase = true
                        )
                    ) {
                        zis.closeEntry()
                        entry = zis.nextEntry
                        continue
                    }
                    val outFile = guard.resolve(entryName)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            guard.copy(
                                input = zis,
                                output = fos,
                                buffer = ByteArray(BUFFER_SIZE),
                                isCancelled = {
                                    cancellationSignal?.get() == true
                                }
                            )
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            if (cancellationSignal?.get() == true) {
                throw kotlinx.coroutines.CancellationException(
                    "تم إلغاء الاستيراد"
                )
            }

            // مسار MultiTTS الحرفي: فحص اكتمال الملفات قبل لمس الحي
            val verbatimRoot = findVerbatimVoiceRoot(tempUnpack)
                ?.takeIf { root ->
                    root.walkTopDown().any { f ->
                        f.isFile && (
                            f.extension.lowercase(Locale.ROOT) in
                                AcapelaVoiceManifest.DATA_EXTENSIONS ||
                            f.extension.lowercase(Locale.ROOT) in
                                AcapelaVoiceManifest.CONFIG_EXTENSIONS ||
                            f.name.equals("voicelist", ignoreCase = true)
                        )
                    }
                }

            if (verbatimRoot != null) {
                if (backupDir.exists()) backupDir.deleteRecursively()
                backupDir.mkdirs()
                val targetVoiceDir = File(baseDir, "voice")
                if (targetVoiceDir.exists()) {
                    val backupVoiceDir = File(backupDir, "voice")
                    if (!targetVoiceDir.renameTo(backupVoiceDir)) {
                        targetVoiceDir.copyRecursively(
                            backupVoiceDir,
                            overwrite = true
                        )
                        targetVoiceDir.deleteRecursively()
                    }
                    backups.add(targetVoiceDir to backupVoiceDir)
                } else {
                    createdTargets.add(targetVoiceDir)
                }
                writeAcapelaJournal(
                    journalFile = journalFile,
                    sessionId = sessionId,
                    backupDir = backupDir,
                    createdTargets = createdTargets,
                    backups = backups,
                    baseDir = baseDir
                )
                val copied = copyVoiceTreeVerbatim(
                    verbatimRoot,
                    targetVoiceDir
                )
                if (copied > 0) {
                    copyMatchingConfigsToTree(tempUnpack, targetVoiceDir)
                    copyMatchingConfigsToTree(tempUnpack, baseDir)
                    prepareUserdicosAcrossTree(targetVoiceDir)
                    Log.i(
                        TAG,
                        "نسخ MultiTTS حرفي: $copied ملفاً تحت " +
                            targetVoiceDir.absolutePath
                    )
                    writeAcapelaJournal(
                        journalFile = journalFile,
                        sessionId = sessionId,
                        backupDir = backupDir,
                        createdTargets = createdTargets,
                        backups = backups,
                        baseDir = baseDir
                    )
                    val finishResult = finishImport(
                        context = context,
                        baseDir = baseDir,
                        emptyMessage =
                            "لم يُعثر على أصوات Acapela بعد النسخ الحرفي",
                        stagingDir = tempUnpack
                    )
                    if (!finishResult.success) {
                        rollbackAcapela(
                            baseDir = baseDir,
                            createdTargets = createdTargets,
                            backups = backups,
                            backupDir = backupDir,
                            journalFile = journalFile,
                            context = context
                        )
                        return@withContext finishResult
                    }
                    notifyStorageChanged(context)
                    runCatching { backupDir.deleteRecursively() }
                    runCatching { journalFile.delete() }
                    return@withContext finishResult
                }
            }

            val allHexFiles = tempUnpack.walkTopDown().maxDepth(6).filter { f ->
                f.isFile && (f.name.matches(
                    AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                ) || f.name.equals("registration.txt", ignoreCase = true)) &&
                    f.length() > 0L
            }.toList()
            val singleHexFile = if (allHexFiles.size == 1) {
                allHexFiles.first()
            } else {
                null
            }

            val allConfigYamls = tempUnpack.walkTopDown()
                .filter { f ->
                    f.isFile && f.name.equals(
                        "config.yaml",
                        ignoreCase = true
                    )
                }.toList()

            var voiceDirs = AcapelaVoiceManifest.completeVoiceDirs(tempUnpack)
            if (voiceDirs.isEmpty()) {
                val candidateDirs = tempUnpack.walkTopDown().maxDepth(6)
                    .filter { f ->
                        f.isDirectory && (f.listFiles { c ->
                            c.isFile && (c.extension.lowercase(Locale.ROOT) in
                                AcapelaVoiceManifest.DATA_EXTENSIONS ||
                                c.extension.lowercase(Locale.ROOT) in
                                AcapelaVoiceManifest.CONFIG_EXTENSIONS)
                        }?.isNotEmpty() == true)
                    }.toList()
                voiceDirs = candidateDirs
            }
            if (voiceDirs.isEmpty() &&
                AcapelaVoiceManifest.isCompleteVoiceDir(tempUnpack)
            ) {
                voiceDirs = listOf(tempUnpack)
            }

            if (voiceDirs.isEmpty()) {
                return@withContext ImportResult(
                    success = false,
                    errorMessage =
                        "الملف لا يحتوي على بيانات صوت Acapela صالحة"
                )
            }

            if (backupDir.exists()) backupDir.deleteRecursively()
            backupDir.mkdirs()

            val sharedUserdicos = tempUnpack.walkTopDown().maxDepth(6)
                .firstOrNull {
                    it.isDirectory && it.name.equals(
                        "userdicos",
                        ignoreCase = true
                    )
                }

            val dedupedVoiceDirs = voiceDirs.distinctBy { vd ->
                val info = runCatching {
                    AcapelaVoiceManifest.parseVoice(vd)
                }.getOrNull()
                val rawVoiceName = info?.voiceName?.ifBlank { null } ?: vd.name
                AcapelaVoiceManifest.cleanAcapelaSpeaker(rawVoiceName)
                    .lowercase(Locale.ROOT)
            }

            for (vd in dedupedVoiceDirs) {
                val info = runCatching {
                    AcapelaVoiceManifest.parseVoice(vd)
                }.getOrNull()
                val rawVoiceName = info?.voiceName?.ifBlank { null }
                    ?: vd.name
                val voiceName = AcapelaVoiceManifest
                    .cleanAcapelaSpeaker(rawVoiceName)
                    .ifBlank { "voice" }

                val existingDir = baseDir.listFiles { f ->
                    f.isDirectory && AcapelaVoiceManifest.cleanAcapelaSpeaker(
                        f.name
                    ).equals(voiceName, ignoreCase = true)
                }?.firstOrNull()

                val targetDir = existingDir ?: File(baseDir, voiceName)
                if (targetDir.exists()) {
                    val backupVoiceDir = File(backupDir, targetDir.name)
                    if (!targetDir.renameTo(backupVoiceDir)) {
                        targetDir.copyRecursively(
                            backupVoiceDir,
                            overwrite = true
                        )
                        targetDir.deleteRecursively()
                    }
                    backups.add(targetDir to backupVoiceDir)
                } else {
                    createdTargets.add(targetDir)
                }
                writeAcapelaJournal(
                    journalFile = journalFile,
                    sessionId = sessionId,
                    backupDir = backupDir,
                    createdTargets = createdTargets,
                    backups = backups,
                    baseDir = baseDir
                )
                targetDir.mkdirs()

                vd.copyRecursively(targetDir, overwrite = true)
                AcapelaVoiceManifest.reconcileVoiceTreeWithIniDirectives(
                    voiceDir = targetDir,
                    sharedRoot = tempUnpack
                )
                val targetUserdicos = File(targetDir, "userdicos").apply {
                    mkdirs()
                }
                if (sharedUserdicos != null) {
                    val siblingUserdicos = File(
                        targetDir.parentFile ?: targetDir, "userdicos"
                    ).apply { mkdirs() }
                    if (sharedUserdicos != targetUserdicos) {
                        runCatching {
                            sharedUserdicos.copyRecursively(
                                targetUserdicos,
                                overwrite = true
                            )
                        }
                    }
                    if (sharedUserdicos != siblingUserdicos) {
                        runCatching {
                            sharedUserdicos.copyRecursively(
                                siblingUserdicos,
                                overwrite = true
                            )
                        }
                    }
                }
                val voiceSpeaker = voiceName.ifBlank {
                    AcapelaVoiceManifest.cleanAcapelaSpeaker(targetDir.name)
                }
                // ربط config.yaml المطابق حصراً قبل اختيار ملف الترخيص
                val yamlToCopy = findMatchingConfigYamlForVoice(
                    voiceDir = vd,
                    candidateYamls = allConfigYamls
                )
                if (yamlToCopy != null && yamlToCopy.isFile) {
                    val destYaml = File(targetDir, "config.yaml")
                    if (!destYaml.exists() ||
                        !isValidConfigYaml(destYaml, targetDir.name)
                    ) {
                        val copied = copyConfigFileSafely(yamlToCopy, destYaml)
                        if (copied) {
                            Log.i(
                                TAG,
                                "نسخ config.yaml المطابق بأمان إلى " +
                                    targetDir.name
                            )
                        } else {
                            val msg =
                                "فشل نسخ config.yaml إلى ${targetDir.name}"
                            Log.e(TAG, msg)
                            return@withContext ImportResult(
                                success = false,
                                errorMessage = msg
                            )
                        }
                    }
                }

                val targetYamlFile = File(targetDir, "config.yaml")
                    .takeIf { it.isFile }
                val targetIniFile = targetDir.listFiles()?.firstOrNull {
                    it.isFile && it.extension.equals("ini", ignoreCase = true)
                }
                val localHexFiles = targetDir.listFiles { f ->
                    f.isFile && AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                        .matches(f.name) && f.length() > 0L
                }?.toList().orEmpty()
                val voiceHex = when {
                    localHexFiles.size == 1 -> localHexFiles.first()
                    localHexFiles.size > 1 ->
                        AcapelaPackageResolver.resolveHexCandidateDetailed(
                            candidates = localHexFiles,
                            expectedSpeaker = voiceSpeaker,
                            voiceDir = targetDir,
                            yamlFile = targetYamlFile,
                            iniFile = targetIniFile
                        ).first
                    singleHexFile != null -> singleHexFile
                    else ->
                        AcapelaPackageResolver.resolveHexCandidateDetailed(
                            candidates = allHexFiles,
                            expectedSpeaker = voiceSpeaker,
                            voiceDir = targetDir,
                            yamlFile = targetYamlFile,
                            iniFile = targetIniFile
                        ).first ?: AcapelaVoiceManifest
                            .findHexRegistrationFile(vd, voiceSpeaker)
                }
                if (voiceHex != null) {
                    val destHex = File(targetDir, voiceHex.name)
                    if (!destHex.isFile ||
                        runCatching {
                            destHex.canonicalPath != voiceHex.canonicalPath
                        }.getOrDefault(false)
                    ) {
                        runCatching {
                            voiceHex.copyTo(destHex, overwrite = true)
                        }
                    }
                    if (destHex.isFile) {
                        AcapelaPackageResolver.recordVerifiedHexFingerprint(
                            targetDir,
                            destHex
                        )
                        ensureEngineLicenseFile(
                            targetDir,
                            targetIniFile,
                            destHex
                        )
                    }
                } else {
                    val fallbackLic = AcapelaPackageResolver
                        .sortHexCandidatesForTrial(localHexFiles).firstOrNull()
                    ensureEngineLicenseFile(
                        targetDir,
                        targetIniFile,
                        fallbackLic
                    )
                }
                ensureVoiceUserdicos(targetDir)

                AcapelaVoiceManifest.normalizeExtensionsCase(targetDir)
            }

            copyMatchingConfigsToTree(tempUnpack, baseDir)

            writeAcapelaJournal(
                journalFile = journalFile,
                sessionId = sessionId,
                backupDir = backupDir,
                createdTargets = createdTargets,
                backups = backups,
                baseDir = baseDir
            )

            // إنهاء وفحص النطق: النسخ الاحتياطية باقية حتى نجاح التحقق
            val finishResult = finishImport(
                context = context,
                baseDir = baseDir,
                emptyMessage =
                    "لم يتم العثور على أصوات Acapela صالحة بعد فك الضغط",
                stagingDir = tempUnpack
            )

            if (!finishResult.success) {
                rollbackAcapela(
                    baseDir = baseDir,
                    createdTargets = createdTargets,
                    backups = backups,
                    backupDir = backupDir,
                    journalFile = journalFile,
                    context = context
                )
                return@withContext finishResult
            }

            notifyStorageChanged(context)

            // نجاح التثبيت والتحقق: حذف النسخ الاحتياطية وسجل المعاملة
            runCatching { backupDir.deleteRecursively() }
            runCatching { journalFile.delete() }

            finishResult
        } catch (t: Throwable) {
            // استعادة النسخ الاحتياطية عند أي فشل أو إلغاء
            rollbackAcapela(
                baseDir = baseDir,
                createdTargets = createdTargets,
                backups = backups,
                backupDir = backupDir,
                journalFile = journalFile,
                context = context
            )
            val isCancelled = t is kotlinx.coroutines.CancellationException ||
                cancellationSignal?.get() == true
            ImportResult(
                success = false,
                errorMessage = if (isCancelled) {
                    "تم إلغاء الاستيراد من قبل المستخدم"
                } else {
                    t.message ?: "حدث خطأ غير متوقع أثناء استيراد Acapela"
                }
            )
        } finally {
            tempUnpack.deleteRecursively()
        }
    }

    /**
     * استيراد صوت Acapela من ملف ZIP عبر [Uri].
     */
    suspend fun importFromZip(
        context: Context,
        zipUri: Uri,
        suggestedName: String? = null
    ): ImportResult = withContext(Dispatchers.IO) {
        val sessionId = UUID.randomUUID().toString()
        val tempZip = File(
            context.cacheDir,
            "temp_acapela_import_$sessionId.zip"
        )
        try {
            VoicePackageImporter.copyUriWithBounds(
                context = context,
                zipUri = zipUri,
                destFile = tempZip
            )
            importFromArchiveFile(
                context = context,
                archiveFile = tempZip,
                sessionId = sessionId
            )
        } catch (t: Throwable) {
            ImportResult(
                success = false,
                errorMessage = t.message ?: "فشل فتح واستيراد ملف ZIP"
            )
        } finally {
            if (tempZip.exists()) {
                runCatching { tempZip.delete() }
            }
        }
    }

    /**
     * إنهاء الاستيراد: إزالة التهيئة المصطنعة فقط، ثم تعداد الأصوات
     * والتحقق الأصلي من نطقها.
     *
     * تعذّر تشغيل المضيف (بيئة بلا مكتبة أصلية) لا يُفشل الاستيراد
     * لأنه بيئي، ومطابقة لمنهج التطبيقات المرجعية فالملفات التي
     * تم استخراجها بنجاح لا يُلغى استيرادها بسبب تعثر المضيف.
     */
    private suspend fun finishImport(
        context: Context,
        baseDir: File,
        emptyMessage: String,
        stagingDir: File? = null
    ): ImportResult {
        // تصفير سجل التعثر لإلغاء أي حظر طوارئ قائم فوراً
        CategoryFailureTracker.reset()
        ensureValidConfigYamlForVoices(context, baseDir, stagingDir)
        // الكتابة والقراءة معاً على IO: الاستيراد ينتهي بنسخ ملفات،
        // وقارئ المانيفست لا يُشغَّل على الخيط الرئيسي هنا إطلاقاً.
        val voices = withContext(Dispatchers.IO) {
            // اكتشاف/تحقق موحّد دون توليد أو حشو تهيئة.
            // الملفات تغيّرت للتوّ: لا يجوز أن تُقرأ لقطة سابقة.
            AcapelaVoiceManifest.invalidateVoicesCache()
            AcapelaVoiceManifest.listVoices(baseDir)
        }
        if (voices.isEmpty()) {
            val candidateDirs = baseDir.walkTopDown().maxDepth(4).filter { d ->
                d.isDirectory &&
                    !AcapelaVoiceManifest.isIgnoredOrNonVoiceDirectory(d) &&
                    d.listFiles { f ->
                        f.isFile && (
                            f.extension.equals("inf", ignoreCase = true) ||
                            f.extension.equals("ini", ignoreCase = true) ||
                            f.extension.lowercase(Locale.ROOT) in
                                AcapelaVoiceManifest.DATA_EXTENSIONS
                        )
                    }?.isNotEmpty() == true
            }.toList()

            val formattedMsg = if (candidateDirs.isNotEmpty()) {
                val reasons = candidateDirs.map { dir ->
                    val inf = dir.walkTopDown().maxDepth(2).firstOrNull { f ->
                        f.isFile && f.extension.equals("inf", true)
                    }
                    val data = dir.walkTopDown().maxDepth(2).firstOrNull { f ->
                        f.isFile && f.extension.lowercase(Locale.ROOT) in
                            AcapelaVoiceManifest.DATA_EXTENSIONS
                    }
                    val speaker = if (inf != null) {
                        AcapelaVoiceManifest.cleanAcapelaSpeaker(
                            inf.nameWithoutExtension
                        )
                    } else if (data != null) {
                        AcapelaVoiceManifest.cleanAcapelaSpeaker(
                            data.nameWithoutExtension
                        )
                    } else {
                        AcapelaVoiceManifest.cleanAcapelaSpeaker(dir.name)
                            .ifBlank { dir.name }
                    }
                    val hasConfigOrParam = AcapelaVoiceManifest
                        .findConfigYamlWithParam(dir) != null
                    val hasInf = inf != null
                    val hasData = AcapelaVoiceManifest.hasVoiceData(dir)
                    when {
                        !hasInf ->
                            "ملف التعريف (.inf) للصوت $speaker مفقود"
                        !hasData ->
                            "ملف البيانات (.dat/.bvcu) للصوت $speaker مفقود"
                        !hasConfigOrParam ->
                            "ملف config.yaml أو التسجيل (param) للصوت " +
                                "$speaker مفقود في الحزمة، أضفه بجانب " +
                                "مجلد الصوت وأعد الاستيراد"
                        else -> "حزمة الصوت $speaker غير مكتملة"
                    }
                }.distinct()
                reasons.joinToString("، ")
            } else {
                emptyMessage
            }
            return ImportResult(success = false, errorMessage = formattedMsg)
        }
        EngineStatusRegistry.noteFilesPresent(
            AcapelaEmbeddedVoiceProvider.PROVIDER_ID
        )
        val imported = voices.map { it.displayName }
        val check = verifyNative(context, baseDir, voices)
        CategoryFailureTracker.reset()
        if (check is NativeVerification.Passed) {
            EngineStatusRegistry.noteReady(
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            )
        } else if (check is NativeVerification.Unavailable) {
            EngineStatusRegistry.noteFilesPresent(
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            )
        }
        return when (check) {
            is NativeVerification.Passed -> ImportResult(
                success = true,
                importedVoices = imported,
                verifiedVoices = check.voices,
                warning = if (check.failed.isEmpty()) {
                    null
                } else {
                    "أصوات لم تُثبت نطقها: ${check.failed.joinToString(", ")}"
                }
            )

            is NativeVerification.Unavailable -> ImportResult(
                success = true,
                importedVoices = imported,
                warning = "لم يُتحقق من النطق الآن (${check.reason})"
            )

            is NativeVerification.Failed -> ImportResult(
                success = false,
                errorMessage =
                    "فشل التحقق من نطق أصوات Acapela: ${check.message}"
            )
        }
    }

    /**
     * تشغيل المضيف ثم نطق نصٍّ قصير بكل صوت: الصوت الصامت يُكتشف
     * هنا لا عند أول استخدام.
     */
    private suspend fun verifyNative(
        context: Context,
        baseDir: File,
        voices: List<AcapelaVoiceManifest.VoiceInfo>
    ): NativeVerification {
        val engineId = HostProtocol.ENGINE_ACAPELA
        val init = withTimeoutOrNull(VERIFY_INIT_TIMEOUT_MS) {
            EngineHostClient.init(
                context,
                engineId,
                baseDir.absolutePath,
                force = true
            )
        }
        if (init == null) {
            return NativeVerification.Unavailable("انتهت مهلة ربط المحرك")
        }
        if (!init.ok) {
            val code = init.code.orEmpty()
            if (code == "NATIVE_LOAD_ERROR" ||
                code == "NATIVE_SYMBOL_MISSING" ||
                code == "NATIVE_BRIDGE_MISMATCH"
            ) {
                return NativeVerification.Unavailable(
                    nativeVerificationReason(code, init.message)
                )
            }
            if (code in UNVERIFIABLE_CODES || code.isBlank()) {
                return NativeVerification.Unavailable(
                    code.ifBlank { "HOST_UNAVAILABLE" }
                )
            }
            return NativeVerification.Failed(
                init.message?.takeIf { it.isNotBlank() }
                    ?: "تعذر تحميل محرك Acapela [$code]"
            )
        }

        val verified = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var lastFailure: String? = null
        for (voice in voices) {
            var bytes = 0
            val res = EngineHostClient.synthesize(
                context = context,
                engineId = engineId,
                voiceId = voice.id,
                text = VERIFY_TEXT,
                rate = 1f,
                pitch = 1f,
                volume = 1f,
                onFormatInfo = { _, _ -> },
                onAudioChunk = { _, length -> bytes += length }
            )
            if (res.ok && bytes > 0) {
                verified.add(voice.displayName)
            } else {
                failed.add(voice.displayName)
                lastFailure = res.message?.takeIf { it.isNotBlank() }
                    ?: res.code ?: "فشل التحقق"
                Log.w(
                    TAG,
                    "تحقق Acapela [${voice.id}]: ${res.code} " +
                        "${res.message}"
                )
            }
        }
        return if (verified.isNotEmpty()) {
            NativeVerification.Passed(verified, failed)
        } else {
            NativeVerification.Failed(
                lastFailure
                    ?: "لم يُنتج أي صوت Acapela عيّنة صوتية"
            )
        }
    }

    /**
     * استيراد مباشر من مجلد محلي على القرص (للاختبارات أو النقل المباشر).
     */
    suspend fun importFromDirectory(
        context: Context,
        sourceDir: File
    ): ImportResult = withContext(Dispatchers.IO) {
        try {
            if (!sourceDir.exists() || !sourceDir.isDirectory) {
                return@withContext ImportResult(
                    success = false,
                    errorMessage = "المجلد المحدد غير موجود"
                )
            }

            val baseDir = EmbeddedStorage.baseDir(
                context,
                EmbeddedStorage.Engine.ACAPELA
            )
            if (!baseDir.exists()) {
                baseDir.mkdirs()
            }

            // إن كان المجلد المختار هو voice/ أو حاوياً له فالنسخ حرفي.
            val verbatimRoot = findVerbatimVoiceRoot(sourceDir)
            if (verbatimRoot != null) {
                val copied = copyVoiceTreeVerbatim(
                    verbatimRoot,
                    File(baseDir, "voice")
                )
                if (copied > 0) {
                    copyMatchingConfigsToTree(
                        sourceDir,
                        File(baseDir, "voice")
                    )
                    copyMatchingConfigsToTree(sourceDir, baseDir)
                    prepareUserdicosAcrossTree(File(baseDir, "voice"))
                    notifyStorageChanged(context)
                    return@withContext finishImport(
                        context = context,
                        baseDir = baseDir,
                        emptyMessage =
                            "فشل التعرف على الأصوات بعد النسخ الحرفي",
                        stagingDir = sourceDir
                    )
                }
            } else if (sourceDir.name.equals("acapela", ignoreCase = true)) {
                val copied = copyVoiceTreeVerbatim(
                    sourceDir,
                    File(baseDir, "voice/acapela")
                )
                if (copied > 0) {
                    copyMatchingConfigsToTree(
                        sourceDir,
                        File(baseDir, "voice/acapela")
                    )
                    copyMatchingConfigsToTree(sourceDir, baseDir)
                    prepareUserdicosAcrossTree(File(baseDir, "voice/acapela"))
                    notifyStorageChanged(context)
                    return@withContext finishImport(
                        context = context,
                        baseDir = baseDir,
                        emptyMessage =
                            "فشل التعرف على الأصوات بعد النسخ الحرفي",
                        stagingDir = sourceDir
                    )
                }
            }

            val voiceDirs = AcapelaVoiceManifest.completeVoiceDirs(sourceDir)
            if (voiceDirs.isEmpty()) {
                return@withContext ImportResult(
                    success = false,
                    errorMessage =
                        "لا توجد أصوات Acapela صالحة داخل المجلد المحدد"
                )
            }

            val allDirHexFiles = sourceDir.walkTopDown().maxDepth(6).filter {
                f ->
                f.isFile && (f.name.matches(
                    AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                ) || f.name.equals("registration.txt", ignoreCase = true)) &&
                    f.length() > 0L
            }.toList()
            val singleDirHexFile = if (allDirHexFiles.size == 1) {
                allDirHexFiles.first()
            } else {
                null
            }

            val allDirYamls = sourceDir.walkTopDown()
                .filter { f ->
                    f.isFile && f.name.equals(
                        "config.yaml",
                        ignoreCase = true
                    )
                }.toList()
            val dirYamlSource = allDirYamls.firstOrNull()

            for (vd in voiceDirs) {
                val target = File(baseDir, vd.name).apply { mkdirs() }
                vd.copyRecursively(target, overwrite = true)
                AcapelaVoiceManifest.reconcileVoiceTreeWithIniDirectives(
                    voiceDir = target,
                    sharedRoot = sourceDir
                )
                File(target, "userdicos").mkdirs()
                val info = runCatching {
                    AcapelaVoiceManifest.parseVoice(vd)
                }.getOrNull()
                val rawSpeaker = info?.rawSpeaker?.ifBlank { null }
                    ?: info?.voiceName?.ifBlank { null }
                    ?: vd.name
                val dirVoiceSpeaker = AcapelaVoiceManifest
                    .cleanAcapelaSpeaker(rawSpeaker)
                val candidateYaml = File(vd, "config.yaml")
                    .takeIf { isValidConfigYaml(it, vd.name) }
                    ?: allDirYamls.firstOrNull {
                        it.parentFile == vd && isValidConfigYaml(it, vd.name)
                    }
                    ?: allDirYamls.firstOrNull {
                        it.parentFile == vd.parentFile &&
                            isValidConfigYaml(it, vd.name)
                    }
                    ?: allDirYamls.firstOrNull {
                        isValidConfigYaml(it, vd.name)
                    }
                if (candidateYaml != null && candidateYaml.isFile) {
                    val targetYaml = File(target, "config.yaml")
                    if (!targetYaml.exists() ||
                        !isValidConfigYaml(targetYaml, vd.name)
                    ) {
                        val copied = copyConfigFileSafely(
                            candidateYaml,
                            targetYaml
                        )
                        if (!copied) {
                            val msg =
                                "فشل نسخ config.yaml المطابق إلى ${target.name}"
                            Log.e(TAG, msg)
                            return@withContext ImportResult(
                                success = false,
                                errorMessage = msg
                            )
                        }
                    }
                }
                val dirYamlFile = File(target, "config.yaml")
                    .takeIf { it.isFile }
                val dirIniFile = target.listFiles()?.firstOrNull {
                    it.isFile && it.extension.equals("ini", ignoreCase = true)
                }
                val localDirHexes = target.listFiles { f ->
                    f.isFile && AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                        .matches(f.name) && f.length() > 0L
                }?.toList().orEmpty()
                val voiceHex = when {
                    localDirHexes.size == 1 -> localDirHexes.first()
                    localDirHexes.size > 1 ->
                        AcapelaPackageResolver.resolveHexCandidateDetailed(
                            candidates = localDirHexes,
                            expectedSpeaker = dirVoiceSpeaker,
                            voiceDir = target,
                            yamlFile = dirYamlFile,
                            iniFile = dirIniFile
                        ).first
                    singleDirHexFile != null -> singleDirHexFile
                    else ->
                        AcapelaPackageResolver.resolveHexCandidateDetailed(
                            candidates = allDirHexFiles,
                            expectedSpeaker = dirVoiceSpeaker,
                            voiceDir = target,
                            yamlFile = dirYamlFile,
                            iniFile = dirIniFile
                        ).first ?: AcapelaVoiceManifest
                            .findHexRegistrationFile(vd, dirVoiceSpeaker)
                }
                if (voiceHex != null) {
                    val destHex = File(target, voiceHex.name)
                    if (!destHex.isFile ||
                        runCatching {
                            destHex.canonicalPath != voiceHex.canonicalPath
                        }.getOrDefault(false)
                    ) {
                        runCatching {
                            voiceHex.copyTo(destHex, overwrite = true)
                        }
                    }
                    if (destHex.isFile) {
                        AcapelaPackageResolver.recordVerifiedHexFingerprint(
                            target,
                            destHex
                        )
                        ensureEngineLicenseFile(target, dirIniFile, destHex)
                    }
                } else {
                    val fallbackLic = AcapelaPackageResolver
                        .sortHexCandidatesForTrial(localDirHexes)
                        .firstOrNull()
                    ensureEngineLicenseFile(target, dirIniFile, fallbackLic)
                }
                ensureVoiceUserdicos(target)
            }

            // سطر 1088: لا تنسخ أول config.yaml عشوائياً إلى الجذر؛
            // انسخ فقط إن وُجد ملف مطابق للمتحدث أو صوت معتمد.
            val rootCandidate = allDirYamls.firstOrNull { y ->
                voiceDirs.any { vd -> isValidConfigYaml(y, vd.name) }
            }
            if (rootCandidate != null) {
                val baseRootYaml = File(baseDir, "config.yaml")
                if (!baseRootYaml.exists() ||
                    !isValidConfigYaml(baseRootYaml)
                ) {
                    copyConfigFileSafely(rootCandidate, baseRootYaml)
                }
            }

            copyMatchingConfigsToTree(sourceDir, baseDir)
            notifyStorageChanged(context)

            finishImport(
                context = context,
                baseDir = baseDir,
                emptyMessage = "فشل التعرف على الأصوات بعد نسخها",
                stagingDir = sourceDir
            )
        } catch (t: Throwable) {
            Log.e(TAG, "فشل نسخ مجلد أصوات Acapela", t)
            ImportResult(
                success = false,
                errorMessage = t.message ?: "حدث خطأ غير متوقع"
            )
        }
    }

    /**
     * تدوين سجل المعاملة للاسترجاع بعد توقف العملية المفاجئ.
     */
    private fun writeAcapelaJournal(
        journalFile: File,
        sessionId: String,
        backupDir: File,
        createdTargets: List<File>,
        backups: List<Pair<File, File>>,
        baseDir: File
    ) {
        runCatching {
            journalFile.parentFile?.mkdirs()
            val json = org.json.JSONObject()
            json.put("sessionId", sessionId)
            json.put("backupDir", backupDir.name)
            json.put("backupDirPath", backupDir.absolutePath)
            json.put("baseDirPath", baseDir.absolutePath)
            val crArr = org.json.JSONArray()
            for (ct in createdTargets) {
                crArr.put(ct.absolutePath)
            }
            json.put("created", crArr)
            val buArr = org.json.JSONArray()
            for ((tgt, bak) in backups) {
                val item = org.json.JSONObject()
                item.put("target", tgt.absolutePath)
                item.put("backup", bak.absolutePath)
                buArr.put(item)
            }
            json.put("backedUp", buArr)
            journalFile.writeText(json.toString(2), Charsets.UTF_8)
        }
    }

    /**
     * التراجع الكامل عند فشل التحقق أو حدوث استثناء في Acapela:
     * حذف الملفات التي أُنشئت حديثاً، واستعادة النسخ السابقة بالكامل،
     * وإبطال الكاش وتحديث رقم التخزين ومطابقة حالة المحرك للملفات الفعلية.
     */
    internal fun rollbackAcapela(
        baseDir: File,
        createdTargets: List<File>,
        backups: List<Pair<File, File>>,
        backupDir: File,
        journalFile: File,
        context: Context? = null
    ) {
        // 1. حذف كل مجلد أو ملف تم إنشاؤه حديثاً
        for (target in createdTargets) {
            if (target.exists()) {
                runCatching { target.deleteRecursively() }
            }
        }

        // 2. استرجاع النسخ الاحتياطية السابقة (يدعم النقل بين أقسام التخزين)
        for ((target, backup) in backups) {
            if (target.exists()) {
                runCatching { target.deleteRecursively() }
            }
            if (backup.exists()) {
                target.parentFile?.mkdirs()
                if (!backup.renameTo(target)) {
                    runCatching {
                        backup.copyRecursively(target, overwrite = true)
                        backup.deleteRecursively()
                    }
                }
            }
        }

        // 3. تنظيف أي مجلدات فرعية فارغة
        VoicePackageImporter.cleanEmptyDirs(baseDir)

        // 4. حذف مجلد النسخ الاحتياطي وسجل المعاملة
        runCatching { backupDir.deleteRecursively() }
        runCatching { journalFile.delete() }

        // 5. إبطال الكاش وتحديث رقم التخزين والمنتقي وتعديل حالة المحرك
        AcapelaVoiceManifest.invalidateVoicesCache()
        EmbeddedStorage.bumpVersion(context)
        EnginePicker.invalidateAfterStorageChange(context)
        val completeDirs = AcapelaVoiceManifest.completeVoiceDirs(baseDir)
        if (completeDirs.isNotEmpty()) {
            EngineStatusRegistry.noteFilesPresent(
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            )
        } else {
            EngineStatusRegistry.noteFilesAbsent(
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            )
        }
    }

    /**
     * التعافي من المعاملات غير المكتملة في Acapela بعد توقف العملية.
     */
    internal fun recoverInterruptedTransactions(
        baseDir: File,
        context: Context? = null
    ) {
        val backupParent = if (context != null) {
            File(context.filesDir, "acapela_backups")
        } else {
            File(baseDir.parentFile ?: baseDir, "acapela_backups")
        }

        val journalDirs = listOfNotNull(
            backupParent.takeIf { it.exists() && it.isDirectory },
            baseDir.takeIf { it.exists() && it.isDirectory }
        ).distinctBy { it.absolutePath }

        val journals = journalDirs.flatMap { d ->
            d.listFiles { f ->
                f.isFile && f.name.startsWith(".journal_acapela_") &&
                    f.name.endsWith(".json")
            }?.toList().orEmpty()
        }

        for (jf in journals) {
            runCatching {
                val text = jf.readText(Charsets.UTF_8)
                val json = org.json.JSONObject(text)
                val backupDirPath = json.optString("backupDirPath")
                val backupDir = if (backupDirPath.isNotBlank()) {
                    File(backupDirPath)
                } else {
                    val backupDirName = json.optString("backupDir")
                    File(jf.parentFile ?: baseDir, backupDirName)
                }
                val baseDirPath = json.optString("baseDirPath")
                val targetBaseDir = if (baseDirPath.isNotBlank()) {
                    File(baseDirPath)
                } else {
                    baseDir
                }
                val createdArr = json.optJSONArray("created")
                val backedUpArr = json.optJSONArray("backedUp")
                val createdList = mutableListOf<File>()
                if (createdArr != null) {
                    for (i in 0 until createdArr.length()) {
                        val pathStr = createdArr.getString(i)
                        val file = if (pathStr.startsWith("/") ||
                            pathStr.contains(":\\")
                        ) {
                            File(pathStr)
                        } else {
                            File(targetBaseDir, pathStr)
                        }
                        createdList.add(file)
                    }
                }
                val backedUpList = mutableListOf<Pair<File, File>>()
                if (backedUpArr != null) {
                    for (i in 0 until backedUpArr.length()) {
                        val item = backedUpArr.getJSONObject(i)
                        val tStr = item.getString("target")
                        val bStr = item.getString("backup")
                        val target = if (tStr.startsWith("/") ||
                            tStr.contains(":\\")
                        ) {
                            File(tStr)
                        } else {
                            File(targetBaseDir, tStr)
                        }
                        val backup = if (bStr.startsWith("/") ||
                            bStr.contains(":\\")
                        ) {
                            File(bStr)
                        } else {
                            File(backupDir, bStr)
                        }
                        backedUpList.add(target to backup)
                    }
                }
                rollbackAcapela(
                    baseDir = targetBaseDir,
                    createdTargets = createdList,
                    backups = backedUpList,
                    backupDir = backupDir,
                    journalFile = jf,
                    context = context
                )
            }
            runCatching { jf.delete() }
        }

        // حذف مجلدات .backup_acapela_ القديمة المتبقية من baseDir
        if (baseDir.exists() && baseDir.isDirectory) {
            baseDir.listFiles { f ->
                f.isDirectory && f.name.startsWith(".backup_acapela_")
            }?.forEach { runCatching { it.deleteRecursively() } }
        }
    }
}
