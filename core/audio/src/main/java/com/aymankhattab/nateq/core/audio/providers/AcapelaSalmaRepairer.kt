package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.util.Log
import com.aymankhattab.nateq.core.audio.engine.SpeechFallbackTracker
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import com.aymankhattab.nateq.core.audio.enginehost.HostLog
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.enginehost.HostWarmStatusRegistry
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject

/**
 * مُصلِح أصول صوت سلمى المدمجة عند بدء التطبيق (بند 2، 3، 4):
 * - يستهدف مجلد `files/Acapela/Salma` بالحرف بدل أي مسار متداخل.
 * - ينقل ملفات النموذج الكبيرة الموجودة في مسار متداخل إلى `Salma` ويحذف
 *   الشجرات المكررة تحت `files/Acapela/`.
 * - يحذف أي ملف `ar_sa_hd_salma_22k_lf.bvcu.ini` مكسور بحجم 61 بايت.
 * - ينسخ الأصول الصغيرة (بما فيها `ini` المرجع بحجم 1047 بايت) من حزمة
 *   الإصلاح المضمّنة (`<= 256KB`، دون `.bvcu`) ثم يتحقق من الحجم والبصمة
 *   ويطبع سطر `إصلاح الأصول`.
 */
object AcapelaSalmaRepairer {

    private const val TAG = "AcapelaSalmaRepairer"
    internal const val TARGET_SALMA_DIR_NAME = "Salma"
    internal const val REPAIR_MANIFEST_ASSET =
        "acapela/repair/salma/repair.json"
    internal const val REPAIR_REPORT_FILE =
        "acapela_salma_repair_report.txt"
    internal const val BROKEN_INI_NAME =
        "ar_sa_hd_salma_22k_lf.bvcu.ini"
    internal const val LEGACY_BROKEN_INI_NAME =
        "ar_sa_hd_salma_22k_lf.ini"
    internal const val BROKEN_INI_SIZE_BYTES = 61L
    internal const val SALMA_BVCU_NAME = "salma_22k_lf.bvcu"
    internal const val MIN_REAL_BVCU_BYTES = 20_000_000L
    internal const val MAX_BUNDLED_FILE_BYTES = 262_144L

    internal data class RepairAssetEntry(
        val assetPath: String,
        val scope: String,
        val targetRelative: String,
        val sourceRelative: String,
        val size: Long,
        val sha256: String
    )

    internal data class SkippedLargeEntry(
        val sourceRelative: String,
        val size: Long,
        val sha256: String,
        val reason: String
    )

    internal data class RepairManifest(
        val version: Int,
        val voiceId: String,
        val referenceIniSize: Long,
        val maxBundledFileBytes: Long,
        val entries: List<RepairAssetEntry>,
        val missingInReference: List<String>,
        val skippedLargeFiles: List<SkippedLargeEntry>
    )

    data class RepairResult(
        val foundSalma: Boolean,
        val salmaVoiceDir: File?,
        val copiedCount: Int,
        val intactCount: Int,
        val failedCount: Int,
        val deletedBrokenIniPaths: List<String>,
        val deletedDuplicateDirs: List<String>,
        val restartedHost: Boolean,
        val reportLines: List<String>,
        val summaryLine: String
    ) {
        val modifiedAnything: Boolean
            get() = copiedCount > 0 ||
                deletedBrokenIniPaths.isNotEmpty() ||
                deletedDuplicateDirs.isNotEmpty()
    }

    /** تشغيل الإصلاح عند الإقلاع على خلفية IO (خارج `:engine_host`). */
    suspend fun repairAtStartup(context: Context): RepairResult {
        val app = context.applicationContext ?: context
        return repairSalmaAssets(
            context = app,
            acapelaBaseDirOverride = null,
            assetOpener = null,
            hostRestart = null
        )
    }

    /** قراءة التقرير المحفوظ لعرضه داخل تقرير تشخيص Acapela الكامل. */
    fun readSavedReport(context: Context): String {
        val reportFile = File(context.cacheDir, REPAIR_REPORT_FILE)
        if (!reportFile.isFile || reportFile.length() <= 0L) return ""
        return runCatching { reportFile.readText(Charsets.UTF_8).trimEnd() }
            .getOrDefault("")
    }

    internal suspend fun repairSalmaAssets(
        context: Context,
        acapelaBaseDirOverride: File? = null,
        assetOpener: ((String) -> InputStream)? = null,
        hostRestart: (suspend () -> Boolean)? = null
    ): RepairResult {
        val lines = mutableListOf<String>()
        val openAsset: (String) -> InputStream = assetOpener ?: { path ->
            context.assets.open(path)
        }
        val baseDir = acapelaBaseDirOverride ?: EmbeddedStorage.baseDir(
            context,
            EmbeddedStorage.Engine.ACAPELA
        )
        val acapelaVoiceRoot = File(baseDir, "voice/acapela")
        val targetSalmaDir = resolveCanonicalSalmaDir(baseDir)

        if (!hasSalmaOnDisk(baseDir, targetSalmaDir)) {
            val summary = "إصلاح الأصول: نُسخ 0، سليم 0، فشل 0 " +
                "(صوت سلمى غير مثبت)"
            lines.add(summary)
            runCatching { Log.i(TAG, summary) }
            runCatching { HostLog.i(HostProtocol.ENGINE_ACAPELA, summary) }
            persistReport(context, lines)
            return RepairResult(
                foundSalma = false,
                salmaVoiceDir = null,
                copiedCount = 0,
                intactCount = 0,
                failedCount = 0,
                deletedBrokenIniPaths = emptyList(),
                deletedDuplicateDirs = emptyList(),
                restartedHost = false,
                reportLines = lines,
                summaryLine = summary
            )
        }

        if (!targetSalmaDir.exists()) {
            targetSalmaDir.mkdirs()
        }

        val deletedInis = cleanupBrokenSalmaIni(
            roots = listOf(
                baseDir,
                targetSalmaDir,
                acapelaVoiceRoot
            ).distinct(),
            lines = lines
        )

        val migrated = migrateNestedSalmaToTarget(
            baseDir = baseDir,
            targetSalmaDir = targetSalmaDir,
            lines = lines
        )
        val deletedDuplicates = (
            migrated + deduplicateSalmaTrees(acapelaVoiceRoot, lines)
            ).distinct()

        val manifest = runCatching {
            openAsset(REPAIR_MANIFEST_ASSET).use { stream ->
                parseManifest(stream.bufferedReader(Charsets.UTF_8).readText())
            }
        }.getOrElse { t ->
            val msg = "فشل قراءة بيان الإصلاح ($REPAIR_MANIFEST_ASSET): " +
                "${t.javaClass.simpleName}"
            runCatching { Log.e(TAG, msg, t) }
            lines.add(msg)
            val summary = "إصلاح الأصول: نُسخ 0، سليم 0، فشل 1"
            lines.add(summary)
            runCatching { Log.i(TAG, summary) }
            runCatching { HostLog.i(HostProtocol.ENGINE_ACAPELA, summary) }
            persistReport(context, lines)
            return RepairResult(
                foundSalma = true,
                salmaVoiceDir = targetSalmaDir,
                copiedCount = 0,
                intactCount = 0,
                failedCount = 1,
                deletedBrokenIniPaths = deletedInis,
                deletedDuplicateDirs = deletedDuplicates,
                restartedHost = false,
                reportLines = lines,
                summaryLine = summary
            )
        }

        val voiceDir = targetSalmaDir
        val parentDir = baseDir
        lines.add("مجلد الهدف المعتمد: ${voiceDir.absolutePath}")

        var copiedCount = 0
        var intactCount = 0
        var failedCount = 0

        for (entry in manifest.entries) {
            if (entry.size > MAX_BUNDLED_FILE_BYTES ||
                entry.size > manifest.maxBundledFileBytes ||
                entry.targetRelative.endsWith(".bvcu", ignoreCase = true)
            ) {
                failedCount++
                val skipErr = "فشل الأمان: رفض نسخ ملف كبير/نموذج " +
                    "${entry.targetRelative} (${entry.size} بايت)"
                runCatching { Log.e(TAG, skipErr) }
                lines.add(skipErr)
                continue
            }
            val targetFile = resolveTargetFile(
                entry = entry,
                voiceDir = voiceDir,
                parentDir = parentDir
            )
            if (isFileIntact(targetFile, entry.size, entry.sha256)) {
                intactCount++
                val okLine = "سليم: ${entry.targetRelative} " +
                    "(${entry.size} بايت)"
                lines.add(okLine)
                continue
            }
            val copyError = copyAndVerifyEntry(
                entry = entry,
                targetFile = targetFile,
                openAsset = openAsset
            )
            if (copyError == null) {
                copiedCount++
                val fixedLine = "أصلحت ${entry.targetRelative} " +
                    "(${entry.size} بايت)"
                runCatching { Log.i(TAG, fixedLine) }
                runCatching {
                    HostLog.i(HostProtocol.ENGINE_ACAPELA, fixedLine)
                }
                lines.add(fixedLine)
            } else {
                failedCount++
                val errLine = "فشل إصلاح ${entry.targetRelative}: $copyError"
                runCatching { Log.e(TAG, errLine) }
                runCatching {
                    HostLog.e(HostProtocol.ENGINE_ACAPELA, errLine)
                }
                lines.add(errLine)
            }
        }

        if (manifest.missingInReference.isNotEmpty()) {
            lines.add(
                "ملاحظة المرجع (غائبة): " +
                    manifest.missingInReference.joinToString()
            )
        }
        if (manifest.skippedLargeFiles.isNotEmpty()) {
            lines.add("ملفات كبيرة لم تُشحَن (>256KB):")
            manifest.skippedLargeFiles.forEach { s ->
                lines.add("  - ${s.sourceRelative} (${s.size} بايت)")
            }
        }
        val nuulSizeReport =
            AcapelaVoiceDiagnostics.formatSalmaNuulFileSizeReport(
            context = context,
            baseDirOverride = baseDir
        )
        nuulSizeReport.lines().forEach { nuulLine ->
            lines.add(nuulLine)
            runCatching { Log.i(TAG, nuulLine) }
            runCatching { HostLog.i(HostProtocol.ENGINE_ACAPELA, nuulLine) }
        }
        val summary = "إصلاح الأصول: نُسخ $copiedCount، سليم $intactCount، " +
            "فشل $failedCount -> ${voiceDir.absolutePath}"
        lines.add(summary)
        runCatching { Log.i(TAG, summary) }
        runCatching { HostLog.i(HostProtocol.ENGINE_ACAPELA, summary) }
        persistReport(context, lines)

        val modified = copiedCount > 0 ||
            deletedInis.isNotEmpty() ||
            deletedDuplicates.isNotEmpty()
        var restarted = false
        if (modified) {
            runCatching {
                EngineStatusRegistry.clearEngineFailure(
                    context,
                    HostProtocol.ENGINE_ACAPELA
                )
                SpeechFallbackTracker.clearAcapelaFallbackState()
                HostWarmStatusRegistry.clearWarmStatus(
                    context,
                    HostProtocol.ENGINE_ACAPELA
                )
                AcapelaModuleProvider.resetCache()
                AcapelaPackageResolver.invalidateCache()
                AcapelaVoiceDiagnostics.invalidateVerificationCache()
                AcapelaVoiceRepository.invalidate(context)
            }
            restarted = runCatching {
                if (hostRestart != null) {
                    hostRestart()
                } else {
                    EngineHostClient.restartHostProcess(
                        context,
                        HostProtocol.ENGINE_ACAPELA
                    )
                }
            }.getOrDefault(false)
            runCatching {
                Log.i(
                    TAG,
                    "إعادة فتح Acapela بعد الإصلاح: restartedHost=$restarted"
                )
            }
        }

        return RepairResult(
            foundSalma = true,
            salmaVoiceDir = voiceDir,
            copiedCount = copiedCount,
            intactCount = intactCount,
            failedCount = failedCount,
            deletedBrokenIniPaths = deletedInis,
            deletedDuplicateDirs = deletedDuplicates,
            restartedHost = restarted,
            reportLines = lines,
            summaryLine = summary
        )
    }

    /** مسار سلمى القياسي المباشر: `files/Acapela/Salma`. */
    internal fun resolveCanonicalSalmaDir(baseDir: File): File {
        val exact = File(baseDir, TARGET_SALMA_DIR_NAME)
        if (exact.exists()) return exact
        val caseMatch = baseDir.listFiles()?.firstOrNull { f ->
            f.isDirectory && f.name.equals(
                TARGET_SALMA_DIR_NAME,
                ignoreCase = true
            )
        }
        return caseMatch ?: exact
    }

    private fun hasSalmaOnDisk(baseDir: File, targetSalmaDir: File): Boolean {
        if (targetSalmaDir.exists() && targetSalmaDir.isDirectory) return true
        if (!baseDir.exists() || !baseDir.isDirectory) return false
        return runCatching {
            baseDir.walkTopDown().maxDepth(6).any { f ->
                val name = f.name.lowercase(Locale.ROOT)
                if (f.isDirectory) {
                    name == "salma" || name == "salma22k_hq"
                } else {
                    name == SALMA_BVCU_NAME ||
                        name == BROKEN_INI_NAME ||
                        name == LEGACY_BROKEN_INI_NAME ||
                        name == "ar_sa_hd_salma_22k_lf.bvcu.inf"
                }
            }
        }.getOrDefault(false)
    }

    /**
     * ترحيل ملفات سلمى الكبيرة (>256KB) وملفاتها الداعمة من أي مسار متداخل إلى
     * `files/Acapela/Salma` ثم حذف المسار المتداخل المكرر.
     */
    internal fun migrateNestedSalmaToTarget(
        baseDir: File,
        targetSalmaDir: File,
        lines: MutableList<String>? = null
    ): List<String> {
        val targetCanon = canonicalOf(targetSalmaDir)
        val candidates = collectSalmaVoiceDirs(baseDir)
            .filter { dir ->
                val canon = canonicalOf(dir)
                canon != targetCanon &&
                    !targetCanon.startsWith(canon + File.separator) &&
                    !canon.startsWith(targetCanon + File.separator)
            }
        if (candidates.isEmpty()) return emptyList()

        val sorted = candidates.sortedWith(
            compareByDescending<File> {
                bvcuSizeInTree(it) >= MIN_REAL_BVCU_BYTES
            }
                .thenByDescending { bvcuSizeInTree(it) }
                .thenByDescending { countFilesInTree(it) }
                .thenBy { it.absolutePath }
        )
        val deleted = mutableListOf<String>()
        for (nestedDir in sorted) {
            relocateLargeAndHexFiles(nestedDir, targetSalmaDir, lines)
            nestedDir.parentFile?.let { nestedParent ->
                if (canonicalOf(nestedParent) != canonicalOf(baseDir)) {
                    copyHexIfMissing(nestedParent, targetSalmaDir)
                }
            }
            val nestedCanon = canonicalOf(nestedDir)
            val removed = runCatching { nestedDir.deleteRecursively() }
                .getOrDefault(false)
            if (removed) {
                deleted.add(nestedCanon)
                val msg = "حُذف مسار سلمى المتداخل: $nestedCanon"
                runCatching { Log.i(TAG, msg) }
                runCatching { HostLog.i(HostProtocol.ENGINE_ACAPELA, msg) }
                lines?.add(msg)
            }
        }
        return deleted
    }

    private fun relocateLargeAndHexFiles(
        sourceDir: File,
        targetSalmaDir: File,
        lines: MutableList<String>?
    ) {
        if (!sourceDir.isDirectory) return
        runCatching {
            sourceDir.walkTopDown().maxDepth(4).forEach { file ->
                if (!file.isFile) return@forEach
                val rel = file.relativeTo(sourceDir).path
                    .replace(File.separatorChar, '/')
                val lowName = file.name.lowercase(Locale.ROOT)
                val isModel = lowName.endsWith(".bvcu") ||
                    lowName.contains(".nuul") ||
                    (lowName.endsWith(".dca") &&
                        file.length() > MAX_BUNDLED_FILE_BYTES)
                val isHex = AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                    .matches(file.name)
                if (!isModel && !isHex) return@forEach

                val targetRel = when {
                    lowName.endsWith(".bvcu") || lowName.contains(".nuul") ->
                        if (rel.startsWith("salma_lf/", true)) {
                            rel
                        } else {
                            "salma_lf/${file.name}"
                        }
                    lowName.endsWith(".dca") ->
                        if (rel.startsWith("NLP/", true)) {
                            rel
                        } else {
                            "NLP/${file.name}"
                        }
                    else -> file.name
                }
                val dst = File(targetSalmaDir, targetRel)
                val alreadyValid = dst.isFile && dst.length() == file.length()
                if (!alreadyValid) {
                    dst.parentFile?.mkdirs()
                    if (!file.renameTo(dst)) {
                        file.copyTo(dst, overwrite = true)
                    }
                    val moveMsg = "نُقل ${file.name} (${dst.length()} بايت) " +
                        "إلى ${targetSalmaDir.name}/$targetRel"
                    runCatching { Log.i(TAG, moveMsg) }
                    lines?.add(moveMsg)
                }
            }
        }
    }

    private fun copyHexIfMissing(sourceDir: File, targetSalmaDir: File) {
        sourceDir.listFiles { f ->
            f.isFile && AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                .matches(f.name) && f.length() > 0L
        }?.forEach { hex ->
            val dst = File(targetSalmaDir, hex.name)
            if (!dst.isFile || dst.length() != hex.length()) {
                runCatching { hex.copyTo(dst, overwrite = true) }
            }
        }
    }

    /**
     * حذف أي ملف `ar_sa_hd_salma_22k_lf.bvcu.ini` حجمه 61 بايت داخل مجلد الصوت
     * (والمجلدات المحيطة لحزمة سلمى).
     */
    fun cleanupBrokenSalmaIni(
        roots: List<File>,
        lines: MutableList<String>? = null
    ): List<String> {
        val deleted = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (root in roots) {
            if (!root.exists() || !root.isDirectory) continue
            runCatching {
                root.walkTopDown().maxDepth(5).forEach { file ->
                    if (!file.isFile) return@forEach
                    val nameMatch = file.name.equals(
                        BROKEN_INI_NAME,
                        ignoreCase = true
                    ) || file.name.equals(
                        LEGACY_BROKEN_INI_NAME,
                        ignoreCase = true
                    )
                    if (!nameMatch) return@forEach
                    if (file.length() != BROKEN_INI_SIZE_BYTES) return@forEach
                    val canon = canonicalOf(file)
                    if (!seen.add(canon)) return@forEach
                    if (file.delete()) {
                        deleted.add(canon)
                        val msg = "حُذف ملف ini المكسور (61 بايت): $canon"
                        runCatching { Log.i(TAG, msg) }
                        runCatching {
                            HostLog.i(HostProtocol.ENGINE_ACAPELA, msg)
                        }
                        lines?.add(msg)
                    }
                }
            }
        }
        return deleted
    }

    /**
     * إذا وُجد أكثر من مجلد صوت لسلمى، يحتفظ بواحد فقط (يُفضَّل `Salma` أو الذي
     * يضم `salma_22k_lf.bvcu`) ويحذف الشجرات المكررة الأخرى.
     */
    fun deduplicateSalmaTrees(
        acapelaVoiceRoot: File,
        lines: MutableList<String>? = null
    ): List<String> {
        if (!acapelaVoiceRoot.exists() || !acapelaVoiceRoot.isDirectory) {
            return emptyList()
        }
        val candidates = collectSalmaVoiceDirs(acapelaVoiceRoot)
        if (candidates.size <= 1) return emptyList()

        val sorted = candidates.sortedWith(
            compareByDescending<File> {
                bvcuSizeInTree(it) >= MIN_REAL_BVCU_BYTES
            }
                .thenByDescending { bvcuSizeInTree(it) }
                .thenByDescending {
                    it.name.equals(TARGET_SALMA_DIR_NAME, ignoreCase = true)
                }
                .thenByDescending { hasValid1047Ini(it) }
                .thenByDescending { countFilesInTree(it) }
                .thenBy { it.absolutePath }
        )
        val keeper = sorted.first()
        val keeperCanon = canonicalOf(keeper)
        val deleted = mutableListOf<String>()

        runCatching {
            Log.i(
                TAG,
                "الإبقاء على مجلد سلمى الرئيسي: $keeperCanon " +
                    "(bvcu=${bvcuSizeInTree(keeper)} بايت)"
            )
        }

        for (dup in sorted.drop(1)) {
            val dupCanon = canonicalOf(dup)
            if (dupCanon == keeperCanon) continue
            if (keeperCanon.startsWith(dupCanon + File.separator) ||
                dupCanon.startsWith(keeperCanon + File.separator)
            ) {
                continue
            }
            val dupBvcu = bvcuSizeInTree(dup)
            val dupHasProtectedNuul = hasNuulWithoutMatchInKeeper(dup, keeper)
            if (dupHasProtectedNuul) {
                val keepMsg = "الإبقاء على $dupCanon لاحتوائه " +
                    AcapelaVoiceDiagnostics.SALMA_NUUL_FILE_NAME
                runCatching { Log.w(TAG, keepMsg) }
                lines?.add(keepMsg)
                continue
            }
            val ok = runCatching { dup.deleteRecursively() }.getOrDefault(false)
            if (ok) {
                deleted.add(dupCanon)
                val msg = "حُذف مجلد سلمى المكرر: $dupCanon " +
                    "(bvcu=$dupBvcu بايت)"
                runCatching { Log.i(TAG, msg) }
                runCatching { HostLog.i(HostProtocol.ENGINE_ACAPELA, msg) }
                lines?.add(msg)
            }
        }
        return deleted
    }

    private fun hasNuulWithoutMatchInKeeper(
        dupDir: File,
        keeperDir: File
    ): Boolean {
        val dupNuul = runCatching {
            dupDir.walkTopDown().maxDepth(4).firstOrNull { f ->
                f.isFile && f.name.equals(
                    AcapelaVoiceDiagnostics.SALMA_NUUL_FILE_NAME,
                    ignoreCase = true
                )
            }
        }.getOrNull() ?: return false
        val keeperNuul = runCatching {
            keeperDir.walkTopDown().maxDepth(4).firstOrNull { f ->
                f.isFile && f.name.equals(
                    AcapelaVoiceDiagnostics.SALMA_NUUL_FILE_NAME,
                    ignoreCase = true
                )
            }
        }.getOrNull()
        return keeperNuul == null || keeperNuul.length() < dupNuul.length()
    }

    internal fun collectSalmaVoiceDirs(searchRoot: File): List<File> {
        if (!searchRoot.isDirectory) return emptyList()
        val rawDirs = linkedMapOf<String, File>()
        runCatching {
            searchRoot.walkTopDown().maxDepth(6).forEach { dir ->
                if (!dir.isDirectory) return@forEach
                if (canonicalOf(dir) == canonicalOf(searchRoot)) {
                    return@forEach
                }
                if (isSalmaVoicePackageDir(dir, searchRoot)) {
                    val normalized = normalizeSalmaPackageRoot(
                        dir,
                        searchRoot
                    )
                    rawDirs[canonicalOf(normalized)] = normalized
                }
            }
        }
        val all = rawDirs.values.toList()
        return all.filterNot { cand ->
            val candCanon = canonicalOf(cand)
            all.any { other ->
                val otherCanon = canonicalOf(other)
                candCanon != otherCanon &&
                    candCanon.startsWith(otherCanon + File.separator)
            }
        }
    }

    private fun isSalmaVoicePackageDir(
        dir: File,
        searchRoot: File
    ): Boolean {
        val children = dir.listFiles() ?: emptyArray()
        val hasSalmaMarkerFile = children.any { f ->
            f.isFile && (
                f.name.equals(SALMA_BVCU_NAME, ignoreCase = true) ||
                    f.name.equals(BROKEN_INI_NAME, ignoreCase = true) ||
                    f.name.equals(LEGACY_BROKEN_INI_NAME, ignoreCase = true) ||
                    f.name.equals(
                        "ar_sa_hd_salma_22k_lf.bvcu.inf",
                        ignoreCase = true
                    )
                )
        }
        if (hasSalmaMarkerFile) return true
        val low = dir.name.lowercase(Locale.ROOT)
        if (low == "salma" || low == "salma22k_hq" || low == "salma_lf") {
            val isDirectLeaf = low == "salma_lf" &&
                dir.parentFile?.let {
                    canonicalOf(it) != canonicalOf(searchRoot)
                } == true
            if (!isDirectLeaf) return true
            return children.any { it.isFile }
        }
        return false
    }

    private fun normalizeSalmaPackageRoot(
        dir: File,
        searchRoot: File
    ): File {
        if (dir.name.equals("salma_lf", ignoreCase = true)) {
            val parent = dir.parentFile
            if (parent != null &&
                canonicalOf(parent) != canonicalOf(searchRoot)
            ) {
                return parent
            }
        }
        return dir
    }

    private fun bvcuSizeInTree(dir: File): Long {
        var best = 0L
        runCatching {
            dir.walkTopDown().maxDepth(4).forEach { f ->
                if (f.isFile && f.name.equals(SALMA_BVCU_NAME, true)) {
                    if (f.length() > best) best = f.length()
                }
            }
        }
        return best
    }

    private fun hasValid1047Ini(dir: File): Int {
        val ini = File(dir, BROKEN_INI_NAME)
        return if (ini.isFile && ini.length() == 1047L) 1 else 0
    }

    private fun countFilesInTree(dir: File): Int {
        var count = 0
        runCatching {
            dir.walkTopDown().maxDepth(4).forEach { if (it.isFile) count++ }
        }
        return count
    }

    private fun resolveTargetFile(
        entry: RepairAssetEntry,
        voiceDir: File,
        parentDir: File
    ): File {
        val relLow = entry.targetRelative.lowercase(Locale.ROOT)
        if (entry.scope == "parent" && relLow.startsWith("userdicos/")) {
            return File(parentDir, entry.targetRelative)
        }
        return File(voiceDir, entry.targetRelative)
    }

    private fun isFileIntact(
        file: File,
        expectedSize: Long,
        expectedSha256: String
    ): Boolean {
        if (!file.isFile || file.length() != expectedSize) return false
        val actualHash = runCatching { sha256Hex(file) }.getOrNull()
        return actualHash != null &&
            actualHash.equals(expectedSha256, ignoreCase = true)
    }

    private fun copyAndVerifyEntry(
        entry: RepairAssetEntry,
        targetFile: File,
        openAsset: (String) -> InputStream
    ): String? {
        val bytes = runCatching {
            openAsset(entry.assetPath).use { it.readBytes() }
        }.getOrElse { t ->
            return "فشل قراءة الأصل: ${t.javaClass.simpleName}"
        }
        if (bytes.size.toLong() != entry.size) {
            return "عدم تطابق حجم الأصل (${bytes.size} != ${entry.size})"
        }
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return "تعذر إنشاء المجلد ${parent.absolutePath}"
        }
        val tmp = File(
            parent ?: targetFile,
            ".tmp_${targetFile.name}.${System.nanoTime()}"
        )
        return try {
            tmp.writeBytes(bytes)
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tmp.renameTo(targetFile)) {
                targetFile.writeBytes(bytes)
                tmp.delete()
            }
            if (!targetFile.isFile || targetFile.length() != entry.size) {
                return "عدم تطابق الحجم بعد النسخ (${targetFile.length()})"
            }
            val writtenHash = sha256Hex(targetFile)
            if (!writtenHash.equals(entry.sha256, ignoreCase = true)) {
                return "عدم تطابق SHA-256 بعد النسخ"
            }
            null
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            "استثناء نسخ: ${t.javaClass.simpleName}"
        }
    }

    private fun persistReport(context: Context, lines: List<String>) {
        runCatching {
            val reportFile = File(context.cacheDir, REPAIR_REPORT_FILE)
            reportFile.parentFile?.mkdirs()
            reportFile.writeText(lines.joinToString("\n"), Charsets.UTF_8)
        }
    }

    internal fun parseManifest(jsonText: String): RepairManifest {
        val obj = JSONObject(jsonText)
        val entriesArr = obj.getJSONArray("entries")
        val entries = ArrayList<RepairAssetEntry>(entriesArr.length())
        for (i in 0 until entriesArr.length()) {
            val item = entriesArr.getJSONObject(i)
            entries.add(
                RepairAssetEntry(
                    assetPath = item.getString("assetPath"),
                    scope = item.getString("scope"),
                    targetRelative = item.getString("targetRelative"),
                    sourceRelative = item.getString("sourceRelative"),
                    size = item.getLong("size"),
                    sha256 = item.getString("sha256")
                )
            )
        }
        val missingArr = obj.optJSONArray("missingInReference")
        val missing = mutableListOf<String>()
        if (missingArr != null) {
            for (i in 0 until missingArr.length()) {
                val m = missingArr.getJSONObject(i)
                val name = m.getString("name")
                val note = m.optString("note", "")
                missing.add(if (note.isNotBlank()) "$name ($note)" else name)
            }
        }
        val skippedArr = obj.optJSONArray("skippedLargeFiles")
        val skipped = mutableListOf<SkippedLargeEntry>()
        if (skippedArr != null) {
            for (i in 0 until skippedArr.length()) {
                val s = skippedArr.getJSONObject(i)
                skipped.add(
                    SkippedLargeEntry(
                        sourceRelative = s.getString("sourceRelative"),
                        size = s.getLong("size"),
                        sha256 = s.optString("sha256", ""),
                        reason = s.optString("reason", "")
                    )
                )
            }
        }
        return RepairManifest(
            version = obj.optInt("version", 1),
            voiceId = obj.optString("voiceId", "salma"),
            referenceIniSize = obj.optLong("referenceIniSize", 1047L),
            maxBundledFileBytes = obj.optLong(
                "maxBundledFileBytes",
                MAX_BUNDLED_FILE_BYTES
            ),
            entries = entries,
            missingInReference = missing,
            skippedLargeFiles = skipped
        )
    }

    internal fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        val digest = md.digest()
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
        }
        return sb.toString()
    }

    private fun canonicalOf(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
}
