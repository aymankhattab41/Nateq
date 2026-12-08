package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.aymankhattab.nateq.core.audio.enginehost.HostEngineSession
import com.google.android.play.core.splitcompat.SplitCompat
import com.google.android.play.core.splitinstall.SplitInstallManagerFactory
import dalvik.system.DexClassLoader
import java.io.File

/**
 * حالة تثبيت وحدة المحرك العصبي عند الطلب (`:neural-engine`).
 */
sealed class NeuralEngineStatus {
    data object Available : NeuralEngineStatus()
    data object NotInstalled : NeuralEngineStatus()
}

/**
 * مصنع جلسة المحرك العصبي داخل `:neural-engine`.
 */
interface NeuralEngineSessionFactory {
    fun createSession(context: Context): HostEngineSession
}

/**
 * مسارات التخزين المحلي لحزمة `:neural-engine` عند التنزيل من GitHub.
 */
object NeuralEngineStorage {
    const val MODULE_APK_NAME = DynamicModuleStorage.MODULE_APK_NAME

    private val REQUIRED_LIBS = listOf(
        "libMicrosoft.CognitiveServices.Speech.core.so",
        "libMicrosoft.CognitiveServices.Speech.extension.onnxruntime.so",
        "libMicrosoft.CognitiveServices.Speech.extension." +
            "embedded.tts.runtime.so"
    )

    val SPEC = DynamicModuleSpec(
        splitModuleName = NeuralEngineProvider.MODULE_NAME,
        splitAltName = NeuralEngineProvider.MODULE_SPLIT_ALT,
        storageDirName = "neural_engine",
        stagingDirName = "neural_engine_staging",
        backupDirName = "neural_engine_bak",
        dexCacheDirName = "neural_engine_dex",
        apkPrefix = "neural-engine-",
        apkUniversal = "neural-engine.apk",
        requiredLibs = REQUIRED_LIBS,
        displayTitleAr = "وحدة المحرك العصبي",
        confirmRequestCode = 42071,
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
}

/**
 * واجهة خفيفة في الحزمة الأساسية للتحقق من وجود وحدة المحرك العصبي
 * (`Available` أو `NotInstalled`) وإنشاء جلستها عند توفّرها.
 */
interface NeuralEngineProvider {
    fun status(context: Context): NeuralEngineStatus
    fun isAvailable(context: Context): Boolean =
        status(context) is NeuralEngineStatus.Available

    fun createSession(context: Context): HostEngineSession?

    companion object : NeuralEngineProvider {
        private const val TAG = "NeuralEngineProvider"
        const val MODULE_NAME = "neural_engine"
        const val MODULE_SPLIT_ALT = "neural-engine"
        const val FACTORY_CLASS =
            "com.aymankhattab.nateq.neural.MicrosoftNeuralEngineFactory"
        private const val CONTEXT_HOLDER_CLASS =
            "com.microsoft.cognitiveservices.speech.util.ContextHolder"

        /** ترتيب تحميل مكتبات وحدة neural-engine صراحةً قبل أي نداء SDK. */
        internal val MICROSOFT_NATIVE_LIBS_ORDER = listOf(
            "libMicrosoft.CognitiveServices.Speech.core.so",
            "libMicrosoft.CognitiveServices.Speech.extension." +
                "embedded.tts.runtime.so",
            "libMicrosoft.CognitiveServices.Speech.extension.onnxruntime.so",
            "libMicrosoft.CognitiveServices.Speech.java.bindings.so"
        )

        @VisibleForTesting
        @Volatile
        internal var nativeLibraryLoaderForTesting: ((String) -> Unit)? = null

        @Volatile
        private var cachedClassLoader: ClassLoader? = null

        @Volatile
        private var cachedStatus: NeuralEngineStatus? = null

        @Volatile
        private var testStatusOverride: NeuralEngineStatus? = null

        @VisibleForTesting
        fun setTestStatusOverride(status: NeuralEngineStatus?) {
            testStatusOverride = status
        }

        fun resetCache() {
            cachedClassLoader = null
            cachedStatus = null
        }

        override fun status(context: Context): NeuralEngineStatus {
            testStatusOverride?.let { return it }
            cachedStatus?.let { return it }
            val appCtx = context.applicationContext ?: context
            val resolved = when {
                canLoadFactory(appCtx.classLoader) ->
                    NeuralEngineStatus.Available
                NeuralEngineStorage.hasCompleteLocalModule(appCtx) ->
                    NeuralEngineStatus.Available
                isPlaySplitInstalled(appCtx) -> {
                    runCatching { SplitCompat.install(appCtx) }
                    NeuralEngineStatus.Available
                }
                else -> NeuralEngineStatus.NotInstalled
            }
            cachedStatus = resolved
            return resolved
        }

        override fun createSession(context: Context): HostEngineSession? {
            val appCtx = context.applicationContext ?: context
            MicrosoftStagesLog.recordStage(
                appCtx,
                "before NeuralEngineProvider.createSession"
            )
            runCatching { SplitCompat.install(appCtx) }

            if (canLoadFactory(appCtx.classLoader)) {
                loadMicrosoftNativeLibs(appCtx)
                initSpeechContextHolder(appCtx.classLoader, appCtx)
                val session = instantiateFactory(appCtx.classLoader, appCtx)
                MicrosoftStagesLog.recordStage(
                    appCtx,
                    "after NeuralEngineProvider.createSession " +
                        "(ok=${session != null})"
                )
                MicrosoftStagesLog.writeLoadedLibrariesSummaryLine(appCtx)
                return session
            }

            if (!NeuralEngineStorage.hasCompleteLocalModule(appCtx)) {
                MicrosoftStagesLog.recordStage(
                    appCtx,
                    "after NeuralEngineProvider.createSession " +
                        "(ok=false, not_installed)"
                )
                return null
            }

            val loader = getOrCreateDexClassLoader(appCtx) ?: run {
                MicrosoftStagesLog.recordStage(
                    appCtx,
                    "after NeuralEngineProvider.createSession " +
                        "(ok=false, loader_null)"
                )
                return null
            }
            loadMicrosoftNativeLibs(appCtx)
            initSpeechContextHolder(loader, appCtx)
            val session = instantiateFactory(loader, appCtx)
            MicrosoftStagesLog.recordStage(
                appCtx,
                "after NeuralEngineProvider.createSession " +
                    "(ok=${session != null})"
            )
            MicrosoftStagesLog.writeLoadedLibrariesSummaryLine(appCtx)
            return session
        }

        /**
         * تحميل مكتبات مايكروسوفت الأصلية صراحةً بالترتيب المحدد قبل أول نداء
         * لأي صنف من `com.microsoft.cognitiveservices.speech`.
         */
        @Synchronized
        internal fun loadMicrosoftNativeLibs(context: Context) {
            val appCtx = context.applicationContext ?: context
            val moduleLibDir = NeuralEngineStorage.nativeLibDir(appCtx)
            val appNativeDir = appCtx.applicationInfo?.nativeLibraryDir
                ?.let { File(it) }
            val loader = nativeLibraryLoaderForTesting
                ?: { path: String -> System.load(path) }

            for (libName in MICROSOFT_NATIVE_LIBS_ORDER) {
                val moduleCandidate = File(moduleLibDir, libName)
                val resolved = when {
                    moduleCandidate.isFile -> moduleCandidate
                    appNativeDir != null &&
                        File(appNativeDir, libName).isFile ->
                        File(appNativeDir, libName)
                    else -> moduleCandidate
                }
                val fullPath = resolved.absolutePath
                MicrosoftStagesLog.recordStage(
                    appCtx,
                    "before System.load $libName path=$fullPath"
                )
                try {
                    loader(fullPath)
                    MicrosoftStagesLog.recordLoadedLibrary(
                        appCtx,
                        libName,
                        fullPath
                    )
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "after System.load ok $libName path=$fullPath"
                    )
                } catch (t: Throwable) {
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "after System.load failed $libName path=$fullPath " +
                            "err=${t.javaClass.simpleName}: ${t.message}"
                    )
                }
            }
        }

        private fun isPlaySplitInstalled(context: Context): Boolean {
            if (!NeuralEngineInstaller.isInstalledFromPlayStore(context)) {
                return false
            }
            val installed = runCatching {
                SplitInstallManagerFactory.create(context).installedModules
            }.getOrNull() ?: return false
            return MODULE_NAME in installed ||
                MODULE_SPLIT_ALT in installed
        }

        private fun canLoadFactory(loader: ClassLoader?): Boolean {
            if (loader == null) return false
            return runCatching {
                Class.forName(FACTORY_CLASS, false, loader)
            }.isSuccess
        }

        @Synchronized
        private fun getOrCreateDexClassLoader(context: Context): ClassLoader? {
            cachedClassLoader?.let { return it }
            return runCatching {
                val apk = NeuralEngineStorage.moduleApk(context)
                val optDir = NeuralEngineStorage.optimizedDexDir(context)
                val libDir = NeuralEngineStorage.nativeLibDir(context)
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
                Log.e(TAG, "فشل تجهيز محمّل وحدة المحرك العصبي", t)
            }.getOrNull()
        }

        private fun initSpeechContextHolder(
            loader: ClassLoader,
            context: Context
        ) {
            MicrosoftStagesLog.recordStage(
                context,
                "before ContextHolder.setContext"
            )
            val res = runCatching {
                val cls = Class.forName(CONTEXT_HOLDER_CLASS, true, loader)
                val holder = cls.getMethod("getInstance").invoke(null)
                cls.getMethod("setContext", Context::class.java)
                    .invoke(holder, context)
            }
            val status = if (res.isSuccess) {
                "ok"
            } else {
                "failed:${res.exceptionOrNull()?.javaClass?.simpleName}"
            }
            MicrosoftStagesLog.recordStage(
                context,
                "after ContextHolder.setContext ($status)"
            )
        }

        private fun instantiateFactory(
            loader: ClassLoader?,
            context: Context
        ): HostEngineSession? {
            if (loader == null) return null
            return runCatching {
                val cls = Class.forName(FACTORY_CLASS, true, loader)
                val factory = cls.getDeclaredConstructor()
                    .newInstance() as NeuralEngineSessionFactory
                factory.createSession(context)
            }.onFailure { t ->
                Log.e(TAG, "فشل إنشاء جلسة المحرك العصبي", t)
            }.getOrNull()
        }
    }
}
