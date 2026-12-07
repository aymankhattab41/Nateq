package com.aymankhattab.nateq.core.audio.providers

import android.app.Activity
import android.content.Context
import android.os.Build
import android.util.Log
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
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * مثبّت وحدة المحرك العصبي (`:neural-engine`) عند الطلب:
 * 1. يبدأ دائماً عبر Google Play `SplitInstallManager`.
 * 2. إن لم يكن التطبيق منشوراً على Play أو تعذّرت خدمة Play، يتراجع
 *    تلقائياً لتنزيل حزمة الوحدة من مستودع `Nateq-Releases` وتثبيتها.
 */
object NeuralEngineInstaller {

    private const val TAG = "NeuralInstaller"
    private const val REPO = "aymankhattab41/Nateq-Releases"
    private const val PLAY_STORE_PKG = "com.android.vending"
    private const val MODULE_APK_PREFIX = "neural-engine-"
    private const val MODULE_APK_UNIVERSAL = "neural-engine.apk"
    const val CONFIRM_REQUEST_CODE = 42071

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

    internal fun shouldFallbackToGitHub(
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

    internal fun candidateAssetNames(
        processAbi: String = NeuralEngineStorage.processAbi()
    ): List<String> = listOf(
        "$MODULE_APK_PREFIX$processAbi.apk",
        MODULE_APK_UNIVERSAL
    )

    internal fun pickModuleAsset(
        releaseJson: String,
        processAbi: String = NeuralEngineStorage.processAbi()
    ): ModuleAsset? {
        val root = NateqJson.parseObject(releaseJson) ?: return null
        val assets = root.optArray("assets") ?: return null
        val body = root.optString("body")
        val uploaded = mutableListOf<ModuleAsset>()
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
            if (!name.startsWith("neural-engine", ignoreCase = true) ||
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
        if (NeuralEngineProvider.isAvailable(appCtx)) {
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
            .addModule(NeuralEngineProvider.MODULE_NAME)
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
                        InstallState.Downloading(
                            pct,
                            InstallSource.PLAY_STORE
                        )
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
                    activateModule(appCtx)
                    installing.set(false)
                    publish(InstallState.Installed)
                }
                SplitInstallSessionStatus.REQUIRES_USER_CONFIRMATION -> {
                    if (activity != null) {
                        runCatching {
                            manager.startConfirmationDialogForResult(
                                state,
                                activity,
                                CONFIRM_REQUEST_CODE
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
                    InstallState.Downloading(
                        0,
                        InstallSource.GITHUB_RELEASES
                    )
                )
                installFromGitHubReleases(appCtx)
                activateModule(appCtx)
                installing.set(false)
                publish(InstallState.Installed)
            } catch (_: CancellationException) {
                installing.set(false)
                publish(InstallState.Cancelled)
            } catch (t: Throwable) {
                Log.e(TAG, "فشل تنزيل وحدة المحرك العصبي من GitHub", t)
                installing.set(false)
                publish(
                    InstallState.Failed(
                        t.message ?: "تعذر تنزيل وحدة الصوت العصبي"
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
        val abi = NeuralEngineStorage.processAbi()
        val asset = resolveReleaseAsset(context, abi)
            ?: throw IllegalStateException(
                "لم يُعثر على حزمة المحرك العصبي في Nateq-Releases"
            )

        val tmpDir = File(context.cacheDir, "neural_dl_tmp").apply {
            mkdirs()
        }
        val partFile = File(tmpDir, "neural-engine.apk.part")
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
                    "فشل التحقق من بصمة SHA-256 لحزمة المحرك العصبي"
                )
            }

            if (!UpdateChecker.verifyApkPackageAndSignature(
                    context,
                    partFile
                )
            ) {
                throw SecurityException(
                    "فشل التحقق من توقيع حزمة المحرك العصبي"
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
                    "Nateq/NeuralEngineInstaller"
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
        conn.setRequestProperty("User-Agent", "Nateq/NeuralEngineInstaller")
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
        abi: String = NeuralEngineStorage.processAbi()
    ) {
        val staging = NeuralEngineStorage.stagingDir(context)
        if (staging.exists()) staging.deleteRecursively()
        val stagingLibDir = File(File(staging, "lib"), abi)
        stagingLibDir.mkdirs()

        val prefix = "lib/$abi/"
        var extractedCount = 0
        ZipFile(apkFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                if (name.startsWith(prefix) && name.endsWith(".so")) {
                    val fileName = name.substringAfterLast('/')
                    if (fileName.contains("..")) continue
                    val dest = File(stagingLibDir, fileName)
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(dest).use { out ->
                            input.copyTo(out)
                        }
                    }
                    dest.setReadOnly()
                    extractedCount++
                }
            }
        }
        if (extractedCount == 0) {
            staging.deleteRecursively()
            throw IllegalStateException(
                "لا تحتوي الحزمة على مكتبات $abi"
            )
        }

        val stagedApk = File(staging, NeuralEngineStorage.MODULE_APK_NAME)
        apkFile.copyTo(stagedApk, overwrite = true)
        stagedApk.setReadOnly()

        val targetDir = NeuralEngineStorage.baseDir(context)
        val backupDir = File(targetDir.parentFile, "neural_engine_bak")
        if (backupDir.exists()) backupDir.deleteRecursively()
        if (targetDir.exists() && !targetDir.renameTo(backupDir)) {
            targetDir.deleteRecursively()
        }
        if (!staging.renameTo(targetDir)) {
            backupDir.renameTo(targetDir)
            staging.deleteRecursively()
            throw IllegalStateException("تعذر تفعيل حزمة المحرك العصبي")
        }
        if (backupDir.exists()) backupDir.deleteRecursively()

        val optDir = NeuralEngineStorage.optimizedDexDir(context)
        if (optDir.exists()) optDir.deleteRecursively()
        NeuralEngineProvider.resetCache()
    }

    private fun activateModule(context: Context) {
        NeuralEngineProvider.resetCache()
        EngineHostClient.onStorageChanged()
        EnginePicker.invalidateAfterStorageChange(context)
    }
}
