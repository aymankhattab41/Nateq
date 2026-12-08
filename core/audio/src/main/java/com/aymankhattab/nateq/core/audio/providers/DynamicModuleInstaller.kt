package com.aymankhattab.nateq.core.audio.providers

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import com.aymankhattab.nateq.core.common.AppDispatchers
import com.aymankhattab.nateq.core.data.UpdateChecker
import com.aymankhattab.nateq.util.NateqJson
import com.aymankhattab.nateq.util.optArray
import com.aymankhattab.nateq.util.optLong
import com.aymankhattab.nateq.util.optMember
import com.aymankhattab.nateq.util.optObject
import com.aymankhattab.nateq.util.optString
import com.google.android.play.core.splitcompat.SplitCompat
import com.google.android.play.core.splitinstall.SplitInstallException
import com.google.android.play.core.splitinstall.SplitInstallManager
import com.google.android.play.core.splitinstall.SplitInstallManagerFactory
import com.google.android.play.core.splitinstall.SplitInstallRequest
import com.google.android.play.core.splitinstall.SplitInstallStateUpdatedListener
import com.google.android.play.core.splitinstall.model.SplitInstallErrorCode
import com.google.android.play.core.splitinstall.model.SplitInstallSessionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * مواصفات وحدة Dynamic Feature قابلة للتنزيل عند الطلب أو عبر GitHub Releases.
 */
data class DynamicModuleSpec(
    val splitModuleName: String,
    val splitAltName: String,
    val storageDirName: String,
    val stagingDirName: String,
    val backupDirName: String,
    val dexCacheDirName: String? = null,
    val apkPrefix: String,
    val apkUniversal: String,
    val requiredLibs: List<String>,
    val assetDirPrefix: String? = null,
    val requiredAssets: List<String> = emptyList(),
    val displayTitleAr: String,
    val confirmRequestCode: Int,
    val requireModuleApk: Boolean = true,
    val tempSubDirName: String = "${storageDirName}_dl_tmp",
    val writeModuleStamp: Boolean = false
)

data class ModuleStamp(
    val versionCode: Long,
    val fileName: String,
    val sizeBytes: Long,
    val downloadedAt: String,
    val rawText: String
)

/**
 * مساعد مشترك لإدارة مسارات التخزين المحلي لحزم الوحدات الديناميكية.
 */
object DynamicModuleStorage {
    const val MODULE_APK_NAME = "module.apk"
    const val MODULE_STAMP_FILE_NAME = "module_stamp.txt"

    private fun appFilesRoot(context: Context): File =
        context.applicationContext?.filesDir ?: context.filesDir

    fun baseDir(context: Context, spec: DynamicModuleSpec): File =
        File(appFilesRoot(context), spec.storageDirName)

    fun stagingDir(context: Context, spec: DynamicModuleSpec): File =
        File(appFilesRoot(context), spec.stagingDirName)

    fun backupDir(context: Context, spec: DynamicModuleSpec): File =
        File(appFilesRoot(context), spec.backupDirName)

    fun moduleApk(context: Context, spec: DynamicModuleSpec): File =
        File(baseDir(context, spec), MODULE_APK_NAME)

    fun optimizedDexDir(context: Context, spec: DynamicModuleSpec): File? {
        val dirName = spec.dexCacheDirName ?: return null
        val cache = context.applicationContext?.codeCacheDir
            ?: context.codeCacheDir
        return File(cache, dirName)
    }

    fun moduleStampFile(context: Context, spec: DynamicModuleSpec): File =
        File(baseDir(context, spec), MODULE_STAMP_FILE_NAME)

    fun currentAppVersionCode(context: Context): Long {
        return runCatching {
            val app = context.applicationContext ?: context
            val info = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ) {
                app.packageManager.getPackageInfo(
                    app.packageName,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                app.packageManager.getPackageInfo(app.packageName, 0)
            }
            PackageInfoCompat.getLongVersionCode(info)
        }.getOrDefault(-1L)
    }

    internal fun writeModuleStampToDir(
        targetDir: File,
        versionCode: Long,
        fileName: String,
        sizeBytes: Long,
        nowMs: Long = System.currentTimeMillis()
    ): File {
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date(nowMs))
        val text = buildString {
            appendLine("versionCode=$versionCode")
            appendLine("fileName=$fileName")
            appendLine("sizeBytes=$sizeBytes")
            appendLine("downloadedAt=$dateStr")
            appendLine("downloadedAtMs=$nowMs")
        }
        targetDir.mkdirs()
        val stampFile = File(targetDir, MODULE_STAMP_FILE_NAME)
        stampFile.writeText(text, StandardCharsets.UTF_8)
        return stampFile
    }

    fun readModuleStamp(
        context: Context,
        spec: DynamicModuleSpec
    ): ModuleStamp? {
        val f = moduleStampFile(context, spec)
        if (!f.isFile || f.length() <= 0L) return null
        val raw = runCatching {
            f.readText(StandardCharsets.UTF_8).trim()
        }.getOrNull() ?: return null
        val map = mutableMapOf<String, String>()
        raw.lines().forEach { line ->
            val idx = line.indexOf('=')
            if (idx > 0) {
                map[line.substring(0, idx).trim()] =
                    line.substring(idx + 1).trim()
            }
        }
        val ver = map["versionCode"]?.toLongOrNull() ?: -1L
        val name = map["fileName"].orEmpty()
        val size = map["sizeBytes"]?.toLongOrNull() ?: -1L
        val date = map["downloadedAt"].orEmpty()
        if (ver < 0L || size <= 0L) return null
        return ModuleStamp(
            versionCode = ver,
            fileName = name,
            sizeBytes = size,
            downloadedAt = date,
            rawText = raw
        )
    }

    fun isModuleStampValid(
        context: Context,
        spec: DynamicModuleSpec
    ): Boolean {
        val apk = moduleApk(context, spec)
        if (!apk.isFile || apk.length() <= 0L) return false
        val stamp = readModuleStamp(context, spec) ?: return false
        val appVer = currentAppVersionCode(context)
        if (appVer >= 0L && stamp.versionCode != appVer) return false
        return stamp.sizeBytes == apk.length()
    }

    /**
     * حذف `module.apk` والمجلدات المشتقة منه (dex المؤقت ومجلد المكتبات
     * المستخرجة والختم) دون المساس بمجلدات الأصوات في `files/Microsoft`.
     */
    fun deleteModuleApkAndDerivedDirs(
        context: Context,
        spec: DynamicModuleSpec
    ) {
        runCatching { moduleApk(context, spec).delete() }
        runCatching { moduleStampFile(context, spec).delete() }
        runCatching { File(baseDir(context, spec), "lib").deleteRecursively() }
        runCatching { stagingDir(context, spec).deleteRecursively() }
        runCatching { backupDir(context, spec).deleteRecursively() }
        optimizedDexDir(context, spec)?.let { dir ->
            runCatching { dir.deleteRecursively() }
        }
    }

    fun processAbi(): String =
        if (runCatching { Process.is64Bit() }.getOrDefault(true)) {
            "arm64-v8a"
        } else {
            "armeabi-v7a"
        }

    fun nativeLibDir(
        context: Context,
        spec: DynamicModuleSpec,
        abi: String = processAbi()
    ): File = File(File(baseDir(context, spec), "lib"), abi)

    fun nativeLibFile(
        context: Context,
        spec: DynamicModuleSpec,
        libFileName: String,
        abi: String = processAbi()
    ): File? {
        val f = File(nativeLibDir(context, spec, abi), libFileName)
        return f.takeIf { it.isFile && it.length() > 0L }
    }

    fun assetsDir(context: Context, spec: DynamicModuleSpec): File =
        File(baseDir(context, spec), "assets")

    fun assetFile(
        context: Context,
        spec: DynamicModuleSpec,
        relativePath: String
    ): File? {
        val clean = relativePath.trimStart('/')
        if (clean.contains("..")) return null
        val f = File(assetsDir(context, spec), clean)
        return f.takeIf { it.isFile && it.length() > 0L }
    }

    fun hasCompleteLocalModule(
        context: Context,
        spec: DynamicModuleSpec
    ): Boolean {
        if (spec.requireModuleApk) {
            val apk = moduleApk(context, spec)
            if (!apk.isFile || apk.length() <= 0L) return false
        }
        if (spec.requiredLibs.isNotEmpty()) {
            val libDir = nativeLibDir(context, spec)
            if (!libDir.isDirectory) return false
            val libsOk = spec.requiredLibs.all { name ->
                val f = File(libDir, name)
                f.isFile && f.length() > 0L
            }
            if (!libsOk) return false
        }
        if (spec.requiredAssets.isNotEmpty()) {
            val assetsOk = spec.requiredAssets.all { rel ->
                assetFile(context, spec, rel) != null
            }
            if (!assetsOk) return false
        }
        return true
    }

    /**
     * يزيل ملفات الوحدة الديناميكية فقط دون المساس بمجلدات أصوات المستخدم.
     */
    fun uninstallLocalModule(context: Context, spec: DynamicModuleSpec) {
        runCatching { baseDir(context, spec).deleteRecursively() }
        runCatching { stagingDir(context, spec).deleteRecursively() }
        runCatching { backupDir(context, spec).deleteRecursively() }
        optimizedDexDir(context, spec)?.let { dir ->
            runCatching { dir.deleteRecursively() }
        }
    }
}

/**
 * محرك تنزيل وتثبيت مشترك لأي وحدة Dynamic Feature عبر Play Store
 * مع التراجع التلقائي إلى `Nateq-Releases` عند التثبيت خارج المتجر.
 */
class DynamicModuleInstaller(
    val spec: DynamicModuleSpec,
    private val isAvailable: (Context) -> Boolean,
    private val onResetCache: () -> Unit,
    private val onActivated: (Context) -> Unit = { ctx ->
        onResetCache()
        EngineHostClient.onStorageChanged()
        EnginePicker.invalidateAfterStorageChange(ctx)
    }
) {
    companion object {
        private const val TAG = "DynamicModuleInstaller"
        private const val REPO = "aymankhattab41/Nateq-Releases"
        private const val PLAY_STORE_PKG = "com.android.vending"

        fun isInstalledFromPlayStore(context: Context): Boolean {
            val pm = context.packageManager
            val installer = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pm.getInstallSourceInfo(context.packageName)
                        .installingPackageName
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstallerPackageName(context.packageName)
                }
            }.getOrNull()
            return installer == PLAY_STORE_PKG
        }

        fun shouldFallbackToGitHub(
            isPlayStoreInstalled: Boolean,
            errorCode: Int
        ): Boolean {
            if (!isPlayStoreInstalled) return true
            return errorCode == SplitInstallErrorCode.API_NOT_AVAILABLE ||
                errorCode == SplitInstallErrorCode.MODULE_UNAVAILABLE ||
                errorCode == SplitInstallErrorCode.ACCESS_DENIED ||
                errorCode == SplitInstallErrorCode.APP_NOT_OWNED ||
                errorCode == SplitInstallErrorCode.PLAY_STORE_NOT_FOUND ||
                errorCode == SplitInstallErrorCode.INVALID_REQUEST
        }
    }

    enum class InstallSource {
        PLAY_STORE,
        GITHUB_RELEASES
    }

    sealed class InstallState {
        data object Idle : InstallState()
        data class Downloading(
            val percent: Int,
            val source: InstallSource
        ) : InstallState()

        data object Installing : InstallState()
        data object Installed : InstallState()
        data class Failed(val message: String) : InstallState()
        data object Cancelled : InstallState()
    }

    fun interface StateListener {
        fun onStateChanged(state: InstallState)
    }

    internal data class ModuleAsset(
        val name: String,
        val downloadUrl: String,
        val size: Long,
        val expectedSha256: String?
    )

    private val scope = CoroutineScope(SupervisorJob() + AppDispatchers.io)
    private val listeners = CopyOnWriteArraySet<StateListener>()
    private val installing = AtomicBoolean(false)

    @Volatile
    private var currentState: InstallState = InstallState.Idle

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeSessionId: Int = 0

    @Volatile
    private var activeManager: SplitInstallManager? = null

    fun addListener(listener: StateListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: StateListener) {
        listeners.remove(listener)
    }

    fun getState(): InstallState = currentState

    fun isInProgress(): Boolean = installing.get()

    private fun publish(state: InstallState) {
        currentState = state
        listeners.forEach { listener ->
            runCatching { listener.onStateChanged(state) }
        }
    }

    internal fun candidateAssetNames(
        processAbi: String = DynamicModuleStorage.processAbi()
    ): List<String> = listOf(
        "${spec.apkPrefix}$processAbi.apk",
        spec.apkUniversal
    )

    internal fun pickModuleAsset(
        releaseJson: String,
        processAbi: String = DynamicModuleStorage.processAbi()
    ): ModuleAsset? {
        val root = NateqJson.parseObject(releaseJson) ?: return null
        val assets = root.optArray("assets") ?: return null
        val body = root.optString("body")
        val uploaded = mutableListOf<ModuleAsset>()
        val barePrefix = spec.apkPrefix.removeSuffix("-")
        for (i in 0 until assets.size()) {
            val obj = assets.get(i).optObject() ?: continue
            val name = obj.optString("name")
            val state = obj.optString("state")
            val size = obj.optLong("size", 0L)
            val url = obj.optString("browser_download_url")
            if (!state.equals("uploaded", ignoreCase = true) ||
                size <= 0L ||
                url.isBlank()
            ) {
                continue
            }
            if (!name.startsWith(barePrefix, ignoreCase = true) ||
                !name.endsWith(".apk", ignoreCase = true)
            ) {
                continue
            }
            val digest = obj.optMember("digest")?.optString()
                ?.takeIf { it.startsWith("sha256:") }
                ?.removePrefix("sha256:")
                ?: UpdateChecker.extractSha256FromReleaseNote(body, name)
            uploaded.add(ModuleAsset(name, url, size, digest))
        }
        for (candidate in candidateAssetNames(processAbi)) {
            uploaded.firstOrNull {
                it.name.equals(candidate, ignoreCase = true)
            }?.let { return it }
        }
        return null
    }

    fun startInstall(
        context: Context,
        activity: Activity? = null
    ) {
        val appCtx = context.applicationContext ?: context
        if (isAvailable(appCtx)) {
            publish(InstallState.Installed)
            return
        }
        if (!installing.compareAndSet(false, true)) {
            return
        }
        publish(InstallState.Downloading(0, InstallSource.PLAY_STORE))
        val fromPlay = isInstalledFromPlayStore(appCtx)

        val manager = runCatching {
            SplitInstallManagerFactory.create(appCtx)
        }.getOrNull()

        if (manager == null) {
            startGitHubFallback(appCtx)
            return
        }
        activeManager = manager

        val request = SplitInstallRequest.newBuilder()
            .addModule(spec.splitModuleName)
            .build()

        lateinit var listener: SplitInstallStateUpdatedListener
        listener = SplitInstallStateUpdatedListener { state ->
            if (activeSessionId != 0 &&
                state.sessionId() != activeSessionId
            ) {
                return@SplitInstallStateUpdatedListener
            }
            when (state.status()) {
                SplitInstallSessionStatus.DOWNLOADING -> {
                    val total = state.totalBytesToDownload()
                    val pct = if (total > 0L) {
                        ((state.bytesDownloaded() * 100L) / total)
                            .toInt()
                            .coerceIn(0, 100)
                    } else {
                        0
                    }
                    publish(
                        InstallState.Downloading(pct, InstallSource.PLAY_STORE)
                    )
                }
                SplitInstallSessionStatus.INSTALLING -> {
                    publish(InstallState.Installing)
                }
                SplitInstallSessionStatus.INSTALLED -> {
                    runCatching { manager.unregisterListener(listener) }
                    runCatching { SplitCompat.install(appCtx) }
                    if (activity != null) {
                        runCatching { SplitCompat.installActivity(activity) }
                    }
                    onActivated(appCtx)
                    installing.set(false)
                    publish(InstallState.Installed)
                }
                SplitInstallSessionStatus.REQUIRES_USER_CONFIRMATION -> {
                    if (activity != null) {
                        runCatching {
                            manager.startConfirmationDialogForResult(
                                state,
                                activity,
                                spec.confirmRequestCode
                            )
                        }
                    }
                }
                SplitInstallSessionStatus.CANCELED -> {
                    runCatching { manager.unregisterListener(listener) }
                    installing.set(false)
                    publish(InstallState.Cancelled)
                }
                SplitInstallSessionStatus.FAILED -> {
                    runCatching { manager.unregisterListener(listener) }
                    val code = state.errorCode()
                    if (shouldFallbackToGitHub(fromPlay, code)) {
                        startGitHubFallback(appCtx)
                    } else {
                        installing.set(false)
                        publish(
                            InstallState.Failed(
                                "فشل تنزيل الوحدة من المتجر (رمز $code)"
                            )
                        )
                    }
                }
            }
        }

        manager.registerListener(listener)
        manager.startInstall(request)
            .addOnSuccessListener { sessionId ->
                activeSessionId = sessionId
            }
            .addOnFailureListener { ex ->
                runCatching { manager.unregisterListener(listener) }
                val code = (ex as? SplitInstallException)?.errorCode
                    ?: SplitInstallErrorCode.API_NOT_AVAILABLE
                if (shouldFallbackToGitHub(fromPlay, code)) {
                    startGitHubFallback(appCtx)
                } else {
                    installing.set(false)
                    publish(
                        InstallState.Failed(
                            ex.message ?: "تعذر بدء تنزيل الوحدة"
                        )
                    )
                }
            }
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        val sid = activeSessionId
        if (sid != 0) {
            runCatching { activeManager?.cancelInstall(sid) }
        }
        activeSessionId = 0
        if (installing.compareAndSet(true, false)) {
            publish(InstallState.Cancelled)
        }
    }

    private fun startGitHubFallback(appCtx: Context) {
        activeJob = scope.launch {
            try {
                publish(
                    InstallState.Downloading(0, InstallSource.GITHUB_RELEASES)
                )
                installFromGitHubReleases(appCtx)
                onActivated(appCtx)
                installing.set(false)
                publish(InstallState.Installed)
            } catch (_: CancellationException) {
                installing.set(false)
                publish(InstallState.Cancelled)
            } catch (t: Throwable) {
                Log.e(TAG, "فشل تنزيل ${spec.displayTitleAr} من GitHub", t)
                installing.set(false)
                publish(
                    InstallState.Failed(
                        t.message ?: "تعذر تنزيل ${spec.displayTitleAr}"
                    )
                )
            } finally {
                activeJob = null
            }
        }
    }

    private suspend fun installFromGitHubReleases(
        context: Context
    ) = withContext(AppDispatchers.io) {
        val abi = DynamicModuleStorage.processAbi()
        val asset = resolveReleaseAsset(context, abi)
            ?: throw IllegalStateException(
                "لم يُعثر على حزمة ${spec.displayTitleAr} في Nateq-Releases"
            )

        val tmpDir = File(context.cacheDir, spec.tempSubDirName).apply {
            mkdirs()
        }
        val partFile = File(tmpDir, "${spec.splitModuleName}.apk.part")
        if (partFile.exists()) partFile.delete()

        try {
            downloadFile(asset.downloadUrl, partFile, asset.size) { pct ->
                publish(
                    InstallState.Downloading(
                        pct,
                        InstallSource.GITHUB_RELEASES
                    )
                )
            }
            publish(InstallState.Installing)

            val expectedSha = asset.expectedSha256
            if (!expectedSha.isNullOrBlank() &&
                !UpdateChecker.verifyApkSha256(partFile, expectedSha)
            ) {
                throw SecurityException(
                    "فشل التحقق من بصمة SHA-256 لحزمة ${spec.displayTitleAr}"
                )
            }

            if (!verifyModuleApkSignature(context, partFile)) {
                throw SecurityException(
                    "فشل التحقق من توقيع حزمة ${spec.displayTitleAr}"
                )
            }

            installApkToStorage(context, partFile, abi)
        } finally {
            runCatching { partFile.delete() }
        }
    }

    private fun resolveReleaseAsset(
        context: Context,
        abi: String
    ): ModuleAsset? {
        val versionName = runCatching {
            context.packageManager.getPackageInfo(
                context.packageName, 0
            ).versionName
        }.getOrNull()?.trim().orEmpty()

        val urls = buildList {
            if (versionName.isNotBlank()) {
                val tag = if (versionName.startsWith("v")) {
                    versionName
                } else {
                    "v$versionName"
                }
                add("https://api.github.com/repos/$REPO/releases/tags/$tag")
            }
            add("https://api.github.com/repos/$REPO/releases/latest")
        }

        for (url in urls) {
            val json = fetchText(url) ?: continue
            val picked = pickModuleAsset(json, abi)
            if (picked != null) return picked
        }
        return null
    }

    private fun fetchText(urlStr: String): String? {
        return runCatching {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 12_000
                conn.readTimeout = 15_000
                conn.setRequestProperty(
                    "User-Agent",
                    "Nateq/DynamicModuleInstaller"
                )
                conn.setRequestProperty(
                    "Accept",
                    "application/vnd.github.v3+json"
                )
                if (conn.responseCode != 200) return null
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun downloadFile(
        urlStr: String,
        target: File,
        expectedBytes: Long,
        onPercent: (Int) -> Unit
    ) {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", "Nateq/DynamicModuleInstaller")
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("خطأ HTTP $code أثناء التنزيل")
            }
            val total = if (conn.contentLengthLong > 0L) {
                conn.contentLengthLong
            } else {
                expectedBytes
            }
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(target).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        if (read > 0) {
                            out.write(buf, 0, read)
                            downloaded += read
                            if (total > 0L) {
                                val pct = ((downloaded * 95L) / total)
                                    .toInt()
                                    .coerceIn(0, 95)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onPercent(pct)
                                }
                            }
                        }
                    }
                    out.flush()
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    internal fun installApkToStorage(
        context: Context,
        apkFile: File,
        abi: String = DynamicModuleStorage.processAbi()
    ) {
        val staging = DynamicModuleStorage.stagingDir(context, spec)
        if (staging.exists()) staging.deleteRecursively()
        val stagingLibDir = File(File(staging, "lib"), abi)
        stagingLibDir.mkdirs()

        val libPrefix = "lib/$abi/"
        val assetSub = spec.assetDirPrefix?.let { "assets/$it" }
        var extractedLibs = 0
        var extractedAssets = 0
        ZipFile(apkFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                if (name.contains("..")) continue
                when {
                    name.startsWith(libPrefix) && name.endsWith(".so") -> {
                        val fileName = name.substringAfterLast('/')
                        val dest = File(stagingLibDir, fileName)
                        copyZipEntry(zip, entry, dest)
                        extractedLibs++
                    }
                    assetSub != null && name.startsWith(assetSub) -> {
                        val rel = name.removePrefix("assets/")
                        val dest = File(File(staging, "assets"), rel)
                        dest.parentFile?.mkdirs()
                        copyZipEntry(zip, entry, dest)
                        extractedAssets++
                    }
                }
            }
        }
        if (spec.requiredLibs.isNotEmpty() && extractedLibs == 0) {
            staging.deleteRecursively()
            throw IllegalStateException(
                "لا تحتوي الحزمة على مكتبات $abi"
            )
        }
        if (spec.requiredAssets.isNotEmpty() && extractedAssets == 0) {
            staging.deleteRecursively()
            throw IllegalStateException(
                "لا تحتوي الحزمة على ملفات أصول ${spec.displayTitleAr}"
            )
        }

        if (spec.requireModuleApk) {
            val stagedApk = File(staging, DynamicModuleStorage.MODULE_APK_NAME)
            apkFile.copyTo(stagedApk, overwrite = true)
            stagedApk.setReadOnly()
            if (spec.writeModuleStamp) {
                DynamicModuleStorage.writeModuleStampToDir(
                    targetDir = staging,
                    versionCode = DynamicModuleStorage.currentAppVersionCode(
                        context
                    ),
                    fileName = apkFile.name,
                    sizeBytes = stagedApk.length()
                )
            }
        }

        val targetDir = DynamicModuleStorage.baseDir(context, spec)
        val backupDir = DynamicModuleStorage.backupDir(context, spec)
        if (backupDir.exists()) backupDir.deleteRecursively()
        if (targetDir.exists() && !targetDir.renameTo(backupDir)) {
            targetDir.deleteRecursively()
        }
        if (!staging.renameTo(targetDir)) {
            backupDir.renameTo(targetDir)
            staging.deleteRecursively()
            throw IllegalStateException(
                "تعذر تفعيل حزمة ${spec.displayTitleAr}"
            )
        }
        if (backupDir.exists()) backupDir.deleteRecursively()

        DynamicModuleStorage.optimizedDexDir(context, spec)?.let { optDir ->
            if (optDir.exists()) optDir.deleteRecursively()
        }
        onResetCache()
    }

    internal fun verifyModuleApkSignature(
        context: Context,
        apk: File
    ): Boolean {
        val signer: ByteArray? = runCatching {
            java.util.jar.JarFile(apk, true).use { jar ->
                val files = jar.entries().asSequence().filter {
                    !it.isDirectory && !it.name.startsWith("META-INF/")
                }.toList()
                val entry = files.firstOrNull { it.name.endsWith(".dex") }
                    ?: files.firstOrNull {
                        it.name == "AndroidManifest.xml"
                    }
                    ?: files.firstOrNull()
                    ?: return@use null
                jar.getInputStream(entry).use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (input.read(buf) >= 0) Unit
                }
                entry.certificates
                    ?.filterIsInstance<java.security.cert.X509Certificate>()
                    ?.firstOrNull()
                    ?.encoded
            }
        }.getOrNull()
        if (signer == null) return false
        val local = runCatching {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                ).signingInfo?.apkContentsSigners
                    ?.map { it.toByteArray() }.orEmpty()
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNATURES
                ).signatures?.map { it.toByteArray() }.orEmpty()
            }
        }.getOrDefault(emptyList())
        if (local.isEmpty()) return false
        return local.any { it.contentEquals(signer) }
    }

    private fun copyZipEntry(
        zip: ZipFile,
        entry: java.util.zip.ZipEntry,
        dest: File
    ) {
        zip.getInputStream(entry).use { input ->
            FileOutputStream(dest).use { out ->
                input.copyTo(out)
            }
        }
        dest.setReadOnly()
    }
}
