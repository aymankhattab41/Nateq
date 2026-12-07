package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.os.Process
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
    private const val DIR_NAME = "neural_engine"
    private const val STAGING_DIR = "neural_engine_staging"
    private const val DEX_CACHE_DIR = "neural_engine_dex"
    const val MODULE_APK_NAME = "module.apk"

    private val REQUIRED_LIBS = listOf(
        "libMicrosoft.CognitiveServices.Speech.core.so",
        "libMicrosoft.CognitiveServices.Speech.extension.onnxruntime.so",
        "libMicrosoft.CognitiveServices.Speech.extension." +
            "embedded.tts.runtime.so"
    )

    fun baseDir(context: Context): File {
        val root = context.applicationContext?.filesDir ?: context.filesDir
        return File(root, DIR_NAME)
    }

    fun stagingDir(context: Context): File {
        val root = context.applicationContext?.filesDir ?: context.filesDir
        return File(root, STAGING_DIR)
    }

    fun moduleApk(context: Context): File =
        File(baseDir(context), MODULE_APK_NAME)

    fun optimizedDexDir(context: Context): File {
        val cache = context.applicationContext?.codeCacheDir
            ?: context.codeCacheDir
        return File(cache, DEX_CACHE_DIR)
    }

    fun processAbi(): String =
        if (runCatching { Process.is64Bit() }.getOrDefault(true)) {
            "arm64-v8a"
        } else {
            "armeabi-v7a"
        }

    fun nativeLibDir(
        context: Context,
        abi: String = processAbi()
    ): File = File(File(baseDir(context), "lib"), abi)

    fun hasCompleteLocalModule(context: Context): Boolean {
        val apk = moduleApk(context)
        if (!apk.isFile || apk.length() <= 0L) return false
        val libDir = nativeLibDir(context)
        if (!libDir.isDirectory) return false
        return REQUIRED_LIBS.all { name ->
            val f = File(libDir, name)
            f.isFile && f.length() > 0L
        }
    }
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
            runCatching { SplitCompat.install(appCtx) }

            if (canLoadFactory(appCtx.classLoader)) {
                return instantiateFactory(appCtx.classLoader, appCtx)
            }

            if (!NeuralEngineStorage.hasCompleteLocalModule(appCtx)) {
                return null
            }

            val loader = getOrCreateDexClassLoader(appCtx) ?: return null
            initSpeechContextHolder(loader, appCtx)
            return instantiateFactory(loader, appCtx)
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
            runCatching {
                val cls = Class.forName(CONTEXT_HOLDER_CLASS, true, loader)
                val holder = cls.getMethod("getInstance").invoke(null)
                cls.getMethod("setContext", Context::class.java)
                    .invoke(holder, context)
            }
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
