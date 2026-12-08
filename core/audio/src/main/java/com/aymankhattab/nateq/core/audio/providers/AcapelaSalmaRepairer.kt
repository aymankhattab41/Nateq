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
 * - يحذف شجرات سلمى المكررة تحت `files/Acapela/voice/acapela/` ويُبقي
 *   التي تحتوي على `salma_22k_lf.bvcu`.
 * - يحذف أي ملف `ar_sa_hd_salma_22k_lf.bvcu.ini` مكسور بحجم 61 بايت.
 * - يستبدل الأصول الصغيرة المفقودة أو المخالفة للحجم/SHA-256 من حزمة الإصلاح
 *   المضمّنة عبر `acapela/repair/salma/repair.json` (بلا bvcu و<=256KB)،
 *   ثم يتحقق بعد النسخ، ويمسح أي حكم سلبي مسجّل، ويعيد تشغيل `:engine_host`.
 */
object AcapelaSalmaRepairer {

    private const val TAG = "AcapelaSalmaRepairer"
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
        val deletedDuplicates = deduplicateSalmaTrees(acapelaVoiceRoot, lines)
        val voiceDir = findPrimarySalmaDir(
            acapelaVoiceRoot = acapelaVoiceRoot,
            baseDir = baseDir
        )
        if (voiceDir == null || !voiceDir.isDirectory) {
            val summary = "إصلاح الأصول: نُسخ 0، سليم 0، فشل 0 " +
                "(صوت سلمى غير مثبت)"
            lines.add(summary)
            persistReport(context, lines)
            return RepairResult(
                foundSalma = false,
                salmaVoiceDir = null,
                copiedCount = 0,
                intactCount = 0,
                failedCount = 0,
                deletedBrokenIniPaths = emptyList(),
                deletedDuplicateDirs = deletedDuplicates,
                restartedHost = false,
                reportLines = lines,
                summaryLine = summary
            )
        }

        val parentDir = voiceDir.parentFile ?: voiceDir
        val deletedInis = cleanupBrokenSalmaIni(
            roots = listOf(voiceDir, parentDir, acapelaVoiceRoot).distinct(),
            lines = lines
        )

        val manifest = runCatching {
            openAsset(REPAIR_MANIFEST_ASSET).use { stream ->
                parseManifest(stream.bufferedReader(Charsets.UTF_8).readText())
            }
        }.getOrElse { t ->
            val msg = "فشل قراءة بيان الإصلاح ($REPAIR_MANIFEST_ASSET): " +
                "${t.javaClass.simpleName}"
            Log.e(TAG, msg, t)
            lines.add(msg)
            val summary = "إصلاح الأصول: نُسخ 0، سليم 0، فشل 1"
            lines.add(summary)
            persistReport(context, lines)
            return RepairResult(
                foundSalma = true,
                salmaVoiceDir = voiceDir,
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
                Log.e(TAG, skipErr)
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
                Log.i(TAG, fixedLine)
                HostLog.i(HostProtocol.ENGINE_ACAPELA, fixedLine)
                lines.add(fixedLine)
            } else {
                failedCount++
                val errLine = "فشل إصلاح ${entry.targetRelative}: $copyError"
                Log.e(TAG, errLine)
                HostLog.e(HostProtocol.ENGINE_ACAPELA, errLine)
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
        val summary = "إصلاح الأصول: نُسخ $copiedCount، سليم $intactCount، " +
            "فشل $failedCount"
        lines.add(summary)
        Log.i(TAG, summary)
        HostLog.i(HostProtocol.ENGINE_ACAPELA, summary)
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
            Log.i(
                TAG,
                "إعادة فتح Acapela بعد الإصلاح: restartedHost=$restarted"
            )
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
                root.walkTopDown().maxDepth(4).forEach { file ->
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
                    val canon = runCatching { file.canonicalPath }
                        .getOrDefault(file.absolutePath)
                    if (!seen.add(canon)) return@forEach
                    if (file.delete()) {
                        deleted.add(canon)
                        val msg = "حُذف ملف ini المكسور (61 بايت): $canon"
                        Log.i(TAG, msg)
                        HostLog.i(HostProtocol.ENGINE_ACAPELA, msg)
                        lines?.add(msg)
                    }
                }
            }
        }
        return deleted
    }

    /**
     * إذا وُجد أكثر من مجلد صوت لسلمى تحت `files/Acapela/voice/acapela/`،
     * يحتفظ بواحد فقط (الذي يضم `salma_22k_lf.bvcu` الأكبر / 27+ ميغابايت)
     * ويحذف الشجرات المكررة الأخرى.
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
                .thenByDescending { hasValid1047Ini(it) }
                .thenByDescending { countFilesInTree(it) }
                .thenBy { it.absolutePath }
        )
        val keeper = sorted.first()
        val keeperCanon = canonicalOf(keeper)
        val deleted = mutableListOf<String>()

        Log.i(
            TAG,
            "الإبقاء على مجلد سلمى الرئيسي: $keeperCanon " +
                "(bvcu=${bvcuSizeInTree(keeper)} بايت)"
        )

        for (dup in sorted.drop(1)) {
            val dupCanon = canonicalOf(dup)
            if (dupCanon == keeperCanon) continue
            if (keeperCanon.startsWith(dupCanon + File.separator) ||
                dupCanon.startsWith(keeperCanon + File.separator)
            ) {
                continue
            }
            val dupBvcu = bvcuSizeInTree(dup)
            val ok = runCatching { dup.deleteRecursively() }.getOrDefault(false)
            if (ok) {
                deleted.add(dupCanon)
                val msg = "حُذف مجلد سلمى المكرر: $dupCanon " +
                    "(bvcu=$dupBvcu بايت)"
                Log.i(TAG, msg)
                HostLog.i(HostProtocol.ENGINE_ACAPELA, msg)
                lines?.add(msg)
            }
        }
        return deleted
    }

    internal fun collectSalmaVoiceDirs(acapelaVoiceRoot: File): List<File> {
        if (!acapelaVoiceRoot.isDirectory) return emptyList()
        val rawDirs = linkedMapOf<String, File>()
        runCatching {
            acapelaVoiceRoot.walkTopDown().maxDepth(4).forEach { dir ->
                if (!dir.isDirectory) return@forEach
                if (canonicalOf(dir) == canonicalOf(acapelaVoiceRoot)) {
                    return@forEach
                }
                if (isSalmaVoicePackageDir(dir, acapelaVoiceRoot)) {
                    val normalized = normalizeSalmaPackageRoot(
                        dir,
                        acapelaVoiceRoot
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
        acapelaVoiceRoot: File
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
                    canonicalOf(it) != canonicalOf(acapelaVoiceRoot)
                } == true
            if (!isDirectLeaf) return true
            return children.any { it.isFile }
        }
        return false
    }

    private fun normalizeSalmaPackageRoot(
        dir: File,
        acapelaVoiceRoot: File
    ): File {
        if (dir.name.equals("salma_lf", ignoreCase = true)) {
            val parent = dir.parentFile
            if (parent != null &&
                canonicalOf(parent) != canonicalOf(acapelaVoiceRoot)
            ) {
                return parent
            }
        }
        return dir
    }

    internal fun findPrimarySalmaDir(
        acapelaVoiceRoot: File,
        baseDir: File
    ): File? {
        val fromVoiceRoot = collectSalmaVoiceDirs(acapelaVoiceRoot)
        val candidates = if (fromVoiceRoot.isNotEmpty()) {
            fromVoiceRoot
        } else {
            collectSalmaVoiceDirs(baseDir)
        }
        if (candidates.isEmpty()) return null
        return candidates.maxWithOrNull(
            compareBy<File> { bvcuSizeInTree(it) >= MIN_REAL_BVCU_BYTES }
                .thenBy { bvcuSizeInTree(it) }
                .thenBy { hasValid1047Ini(it) }
                .thenBy { countFilesInTree(it) }
        )
    }

    private fun bvcuSizeInTree(dir: File): Long {
        var best = 0L
        runCatching {
            dir.walkTopDown().maxDepth(3).forEach { f ->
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
            dir.walkTopDown().maxDepth(3).forEach { if (it.isFile) count++ }
        }
        return count
    }

    private fun resolveTargetFile(
        entry: RepairAssetEntry,
        voiceDir: File,
        parentDir: File
    ): File {
        val parentNameLow = parentDir.name.lowercase(Locale.ROOT)
        val isGenericSharedParent = parentNameLow in setOf(
            "acapela", "voice", "voices", "files", "data"
        )
        val rootDir = when (entry.scope) {
            "voice" -> voiceDir
            "parent" -> parentDir
            "package_or_voice" ->
                if (isGenericSharedParent) voiceDir else parentDir
            else -> voiceDir
        }
        return File(rootDir, entry.targetRelative)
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
