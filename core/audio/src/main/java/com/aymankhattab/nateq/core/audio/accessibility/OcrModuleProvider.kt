package com.aymankhattab.nateq.core.audio.accessibility

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.aymankhattab.nateq.core.audio.providers.DynamicModuleInstaller
import com.aymankhattab.nateq.core.audio.providers.DynamicModuleSpec
import com.aymankhattab.nateq.core.audio.providers.DynamicModuleStorage
import com.aymankhattab.nateq.core.common.AppDispatchers
import com.google.android.play.core.splitcompat.SplitCompat
import com.google.android.play.core.splitinstall.SplitInstallManagerFactory
import dalvik.system.DexClassLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * حالة تثبيت وحدة التعرّف الضوئي عند الطلب (`:ocr`).
 */
sealed class OcrModuleStatus {
    data object Available : OcrModuleStatus()
    data object NotInstalled : OcrModuleStatus()
}

/**
 * مسارات التخزين المحلي لوحدة `:ocr` وبيانات اللغتين العربية والإنجليزية.
 */
object OcrModuleStorage {
    const val MIN_DATA_BYTES = 100_000L
    const val MAX_DATA_BYTES = 15_000_000L
    const val TESS_LANG_ARG = "ara+eng"
    val REQUIRED_LANGUAGES = listOf("ara", "eng")

    private val REQUIRED_LIBS = listOf(
        "libtesseract.so",
        "libleptonica.so",
        "libpngx.so",
        "libjpeg.so"
    )

    val SPEC = DynamicModuleSpec(
        splitModuleName = OcrModuleProvider.MODULE_NAME,
        splitAltName = OcrModuleProvider.MODULE_NAME,
        storageDirName = "ocr_module",
        stagingDirName = "ocr_module_staging",
        backupDirName = "ocr_module_bak",
        dexCacheDirName = "ocr_module_dex",
        apkPrefix = "ocr-",
        apkUniversal = "ocr.apk",
        requiredLibs = REQUIRED_LIBS,
        displayTitleAr = "وحدة التعرف الضوئي",
        confirmRequestCode = 42074,
        requireModuleApk = true
    )

    fun baseDir(context: Context): File =
        DynamicModuleStorage.baseDir(context, SPEC)

    fun stagingDir(context: Context): File =
        DynamicModuleStorage.stagingDir(context, SPEC)

    fun moduleApk(context: Context): File =
        DynamicModuleStorage.moduleApk(context, SPEC)

    fun optimizedDexDir(context: Context): File =
        requireNotNull(DynamicModuleStorage.optimizedDexDir(context, SPEC))

    fun processAbi(): String = DynamicModuleStorage.processAbi()

    fun nativeLibDir(
        context: Context,
        abi: String = processAbi()
    ): File = DynamicModuleStorage.nativeLibDir(context, SPEC, abi)

    fun hasCompleteLocalModule(context: Context): Boolean =
        DynamicModuleStorage.hasCompleteLocalModule(context, SPEC)

    fun tessdataRoot(context: Context): File =
        context.applicationContext?.filesDir ?: context.filesDir

    fun tessdataDir(context: Context): File =
        File(tessdataRoot(context), "tessdata")

    fun languageDataFile(context: Context, lang: String): File =
        File(tessdataDir(context), "$lang.traineddata")

    fun hasLanguageData(context: Context, lang: String): Boolean {
        val f = languageDataFile(context, lang)
        return f.isFile && f.length() >= MIN_DATA_BYTES
    }

    fun hasAllLanguageData(context: Context): Boolean =
        REQUIRED_LANGUAGES.all { hasLanguageData(context, it) }

    fun languageUrl(lang: String): String =
        "https://github.com/tesseract-ocr/tessdata_fast/" +
            "raw/4.1.0/$lang.traineddata"
}

/**
 * واجهة خفيفة في الحزمة الأساسية للتحقق من وجود وحدة `:ocr`
 * وبيانات اللغتين (`ara` و`eng`) وتوفير منفّذ التعرّف الضوئي.
 */
interface OcrModuleProvider {
    fun status(context: Context): OcrModuleStatus
    fun isAvailable(context: Context): Boolean =
        status(context) is OcrModuleStatus.Available

    fun isReady(context: Context): Boolean =
        isAvailable(context) && OcrModuleStorage.hasAllLanguageData(context)

    fun createRecognizer(context: Context): OcrRecognizer?

    companion object : OcrModuleProvider {
        private const val TAG = "OcrModuleProvider"
        const val MODULE_NAME = "ocr"
        const val RECOGNIZER_CLASS =
            "com.aymankhattab.nateq.ocr.TesseractOcrRecognizer"

        const val PROMPT_NOT_INSTALLED =
            "ميزة التعرف الضوئي وبيانات اللغتين العربية والإنجليزية " +
                "غير منزّلة، اضغط للتنزيل."
        const val SERVICE_NOT_READY =
            "التعرف الضوئي غير منزّل، افتح الإعدادات واضغط للتنزيل"

        @Volatile
        private var cachedClassLoader: ClassLoader? = null

        @Volatile
        private var cachedStatus: OcrModuleStatus? = null

        @Volatile
        private var testStatusOverride: OcrModuleStatus? = null

        @Volatile
        private var testRecognizerOverride: OcrRecognizer? = null

        @VisibleForTesting
        fun setTestStatusOverride(status: OcrModuleStatus?) {
            testStatusOverride = status
        }

        @VisibleForTesting
        fun setTestRecognizerOverride(recognizer: OcrRecognizer?) {
            testRecognizerOverride = recognizer
        }

        fun resetCache() {
            cachedClassLoader = null
            cachedStatus = null
        }

        override fun status(context: Context): OcrModuleStatus {
            testStatusOverride?.let { return it }
            cachedStatus?.let { return it }
            val appCtx = context.applicationContext ?: context
            val resolved = when {
                canLoadRecognizer(appCtx.classLoader) ->
                    OcrModuleStatus.Available
                OcrModuleStorage.hasCompleteLocalModule(appCtx) ->
                    OcrModuleStatus.Available
                isPlaySplitInstalled(appCtx) -> {
                    runCatching { SplitCompat.install(appCtx) }
                    OcrModuleStatus.Available
                }
                else -> OcrModuleStatus.NotInstalled
            }
            cachedStatus = resolved
            return resolved
        }

        override fun createRecognizer(context: Context): OcrRecognizer? {
            testRecognizerOverride?.let { return it }
            val appCtx = context.applicationContext ?: context
            runCatching { SplitCompat.install(appCtx) }

            if (canLoadRecognizer(appCtx.classLoader)) {
                return instantiate(appCtx.classLoader)
            }
            if (!OcrModuleStorage.hasCompleteLocalModule(appCtx)) {
                return null
            }
            val loader = getOrCreateDexClassLoader(appCtx) ?: return null
            return instantiate(loader)
        }

        private fun isPlaySplitInstalled(context: Context): Boolean {
            if (!DynamicModuleInstaller.isInstalledFromPlayStore(context)) {
                return false
            }
            val installed = runCatching {
                SplitInstallManagerFactory.create(context).installedModules
            }.getOrNull() ?: return false
            return MODULE_NAME in installed
        }

        private fun canLoadRecognizer(loader: ClassLoader?): Boolean {
            if (loader == null) return false
            return runCatching {
                Class.forName(RECOGNIZER_CLASS, false, loader)
            }.isSuccess
        }

        @Synchronized
        private fun getOrCreateDexClassLoader(context: Context): ClassLoader? {
            cachedClassLoader?.let { return it }
            return runCatching {
                val apk = OcrModuleStorage.moduleApk(context)
                val optDir = OcrModuleStorage.optimizedDexDir(context)
                val libDir = OcrModuleStorage.nativeLibDir(context)
                optDir.mkdirs()
                apk.setReadOnly()
                val loader = DexClassLoader(
                    apk.absolutePath,
                    optDir.absolutePath,
                    libDir.absolutePath,
                    context.classLoader
                )
                cachedClassLoader = loader
                loader
            }.onFailure { t ->
                Log.e(TAG, "فشل تجهيز محمّل وحدة التعرف الضوئي", t)
            }.getOrNull()
        }

        private fun instantiate(loader: ClassLoader?): OcrRecognizer? {
            if (loader == null) return null
            return runCatching {
                val cls = Class.forName(RECOGNIZER_CLASS, true, loader)
                cls.getDeclaredConstructor().newInstance() as OcrRecognizer
            }.onFailure { t ->
                Log.e(TAG, "فشل إنشاء منفّذ التعرف الضوئي", t)
            }.getOrNull()
        }
    }
}

/**
 * مثبّت مرحلي لوحدة `:ocr` ثم بيانات اللغتين العربية والإنجليزية (`ara` و`eng`)
 * مع تقارير تقدّم ظاهرة بالعربية ودعم الإلغاء الفوري دون أي تحميل في الخلفية.
 */
object OcrModuleInstaller {

    private const val TAG = "OcrModuleInstaller"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    sealed class OcrInstallState {
        data object Idle : OcrInstallState()
        data class DownloadingModule(
            val overallPercent: Int
        ) : OcrInstallState()
        data object InstallingModule : OcrInstallState()
        data class DownloadingLanguage(
            val langCode: String,
            val overallPercent: Int
        ) : OcrInstallState()

        data object Ready : OcrInstallState()
        data object Cancelled : OcrInstallState()
        data class Failed(val message: String) : OcrInstallState()
    }

    fun interface StateListener {
        fun onStateChanged(state: OcrInstallState)
    }

    private val scope = CoroutineScope(SupervisorJob() + AppDispatchers.io)
    private val listeners = CopyOnWriteArraySet<StateListener>()
    private val active = AtomicBoolean(false)

    @Volatile
    private var langJob: Job? = null

    @Volatile
    private var moduleListener: DynamicModuleInstaller.StateListener? = null

    @Volatile
    private var currentState: OcrInstallState = OcrInstallState.Idle

    private val moduleDelegate = DynamicModuleInstaller(
        spec = OcrModuleStorage.SPEC,
        isAvailable = { ctx -> OcrModuleProvider.isAvailable(ctx) },
        onResetCache = { OcrModuleProvider.resetCache() },
        onActivated = { OcrModuleProvider.resetCache() }
    )

    fun addListener(listener: StateListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: StateListener) {
        listeners.remove(listener)
    }

    fun getState(): OcrInstallState = currentState

    private fun publish(state: OcrInstallState) {
        currentState = state
        listeners.forEach { listener ->
            runCatching { listener.onStateChanged(state) }
        }
    }

    internal fun candidateAssetNames(
        processAbi: String = OcrModuleStorage.processAbi()
    ): List<String> = moduleDelegate.candidateAssetNames(processAbi)

    internal fun pickModuleAsset(
        releaseJson: String,
        processAbi: String = OcrModuleStorage.processAbi()
    ): DynamicModuleInstaller.ModuleAsset? =
        moduleDelegate.pickModuleAsset(releaseJson, processAbi)

    internal fun installApkToStorage(
        context: Context,
        apkFile: File,
        abi: String = OcrModuleStorage.processAbi()
    ) {
        moduleDelegate.installApkToStorage(context, apkFile, abi)
    }

    fun startInstall(
        context: Context,
        activity: Activity? = null
    ) {
        val appCtx = context.applicationContext ?: context
        if (OcrModuleProvider.isReady(appCtx)) {
            publish(OcrInstallState.Ready)
            return
        }
        if (!active.compareAndSet(false, true)) {
            return
        }

        if (OcrModuleProvider.isAvailable(appCtx)) {
            publish(OcrInstallState.DownloadingLanguage("ara", 50))
            startLanguagesStage(appCtx)
            return
        }

        publish(OcrInstallState.DownloadingModule(0))
        lateinit var listener: DynamicModuleInstaller.StateListener
        listener = DynamicModuleInstaller.StateListener { state ->
            when (state) {
                is DynamicModuleInstaller.InstallState.Downloading -> {
                    val mapped = (state.percent / 2).coerceIn(0, 50)
                    publish(OcrInstallState.DownloadingModule(mapped))
                }
                is DynamicModuleInstaller.InstallState.Installing -> {
                    publish(OcrInstallState.InstallingModule)
                }
                is DynamicModuleInstaller.InstallState.Installed -> {
                    moduleDelegate.removeListener(listener)
                    moduleListener = null
                    if (OcrModuleStorage.hasAllLanguageData(appCtx)) {
                        active.set(false)
                        publish(OcrInstallState.Ready)
                    } else {
                        startLanguagesStage(appCtx)
                    }
                }
                is DynamicModuleInstaller.InstallState.Cancelled -> {
                    moduleDelegate.removeListener(listener)
                    moduleListener = null
                    active.set(false)
                    publish(OcrInstallState.Cancelled)
                }
                is DynamicModuleInstaller.InstallState.Failed -> {
                    moduleDelegate.removeListener(listener)
                    moduleListener = null
                    active.set(false)
                    publish(OcrInstallState.Failed(state.message))
                }
                DynamicModuleInstaller.InstallState.Idle -> Unit
            }
        }
        moduleListener = listener
        moduleDelegate.addListener(listener)
        moduleDelegate.startInstall(appCtx, activity)
    }

    fun cancel() {
        moduleListener?.let { moduleDelegate.removeListener(it) }
        moduleListener = null
        moduleDelegate.cancel()
        langJob?.cancel()
        langJob = null
        if (active.compareAndSet(true, false)) {
            publish(OcrInstallState.Cancelled)
        }
    }

    private fun startLanguagesStage(appCtx: Context) {
        langJob = scope.launch {
            try {
                downloadAllLanguages(appCtx)
                active.set(false)
                publish(OcrInstallState.Ready)
            } catch (_: CancellationException) {
                cleanupTempFiles(appCtx)
                active.set(false)
                publish(OcrInstallState.Cancelled)
            } catch (t: Throwable) {
                Log.w(TAG, "فشل تنزيل بيانات لغات التعرف الضوئي", t)
                cleanupTempFiles(appCtx)
                active.set(false)
                publish(
                    OcrInstallState.Failed(
                    t.message
                        ?: "تعذر تنزيل بيانات اللغة العربية والإنجليزية"
                    )
                )
            } finally {
                langJob = null
            }
        }
    }

    private suspend fun downloadAllLanguages(
        context: Context
    ) = withContext(AppDispatchers.io) {
        val tessdata = OcrModuleStorage.tessdataDir(context).apply { mkdirs() }
        val langs = OcrModuleStorage.REQUIRED_LANGUAGES
        for ((index, lang) in langs.withIndex()) {
            coroutineContext.ensureActive()
            val basePct = 50 + index * 25
            if (OcrModuleStorage.hasLanguageData(context, lang)) {
                publish(OcrInstallState.DownloadingLanguage(lang, basePct + 25))
                continue
            }
            val target = OcrModuleStorage.languageDataFile(context, lang)
            val temp = File(tessdata, "$lang.traineddata.tmp")
            temp.delete()
            downloadLanguageFile(
                urlStr = OcrModuleStorage.languageUrl(lang),
                dest = temp
            ) { stagePct ->
                val totalPct = (basePct + (stagePct * 25) / 100)
                    .coerceIn(50, 99)
                publish(OcrInstallState.DownloadingLanguage(lang, totalPct))
            }
            if (!moveIntoPlace(temp, target)) {
                error("تعذر حفظ بيانات اللغة $lang")
            }
            publish(OcrInstallState.DownloadingLanguage(lang, basePct + 25))
        }
    }

    private suspend fun downloadLanguageFile(
        urlStr: String,
        dest: File,
        onStagePercent: (Int) -> Unit
    ) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("خطأ HTTP $code أثناء تنزيل اللغة")
            val len = conn.contentLengthLong
            if (len > OcrModuleStorage.MAX_DATA_BYTES) {
                error("تجاوز ملف اللغة الحد الأقصى المسموح")
            }
            var total = 0L
            var lastPct = -1
            val buf = ByteArray(16 * 1024)
            conn.inputStream.use { input ->
                dest.outputStream().use { out ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            total += n
                            if (total > OcrModuleStorage.MAX_DATA_BYTES) {
                                error("تجاوز تدفق البيانات الحد الأقصى")
                            }
                            out.write(buf, 0, n)
                            if (len > 0L) {
                                val pct = ((total * 100L) / len)
                                    .toInt()
                                    .coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onStagePercent(pct)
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
        if (dest.length() < OcrModuleStorage.MIN_DATA_BYTES) {
            error("ملف بيانات اللغة غير مكتمل")
        }
    }

    private fun moveIntoPlace(temp: File, target: File): Boolean {
        if (target.exists()) target.delete()
        if (temp.renameTo(target)) return true
        return runCatching {
            temp.copyTo(target, overwrite = true)
            temp.delete()
            true
        }.getOrDefault(false)
    }

    private fun cleanupTempFiles(context: Context) {
        val dir = OcrModuleStorage.tessdataDir(context)
        OcrModuleStorage.REQUIRED_LANGUAGES.forEach { lang ->
            runCatching { File(dir, "$lang.traineddata.tmp").delete() }
        }
    }
}
