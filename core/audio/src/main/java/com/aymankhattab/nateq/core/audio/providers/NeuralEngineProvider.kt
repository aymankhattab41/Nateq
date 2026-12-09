package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.content.pm.PackageInfoCompat
import com.aymankhattab.nateq.core.audio.enginehost.HostEngineSession
import com.google.android.play.core.splitcompat.SplitCompat
import com.google.android.play.core.splitinstall.SplitInstallManagerFactory
import dalvik.system.DexClassLoader
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * حالة تثبيت وحدة المحرك العصبي عند الطلب (`:neural-engine`).
 */
sealed class NeuralEngineStatus {
    data object Available : NeuralEngineStatus()
    data object NotInstalled : NeuralEngineStatus()
}

/** نتيجة تحميل مكتبات وحدة المحرك العصبي الأصلية بالترتيب الصريح. */
sealed class NativeLibLoadResult {
    data object Success : NativeLibLoadResult()
    data class Failed(
        val libName: String,
        val fullPath: String,
        val rawError: String
    ) : NativeLibLoadResult()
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
        requireModuleApk = true,
        writeModuleStamp = true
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

    fun hasCompleteLocalModule(context: Context): Boolean {
        if (!DynamicModuleStorage.hasCompleteLocalModule(context, SPEC)) {
            return false
        }
        if (DynamicModuleStorage.isModuleStampValid(context, SPEC)) {
            return true
        }
        recordStampStatus(context, prefix = "hasCompleteLocalModule_invalid")
        DynamicModuleStorage.deleteModuleApkAndDerivedDirs(context, SPEC)
        return false
    }

    internal fun recordStampStatus(
        context: Context,
        prefix: String = "moduleStampCheck"
    ) {
        val appVer = DynamicModuleStorage.currentAppVersionCode(context)
        val apk = moduleApk(context)
        val stamp = DynamicModuleStorage.readModuleStamp(context, SPEC)
        val stampSummary = stamp?.rawText?.replace("\n", "; ") ?: "(missing)"
        val size = if (apk.isFile) apk.length() else -1L
        val mod = if (apk.isFile) apk.lastModified() else -1L
        MicrosoftStagesLog.recordStage(
            context,
            "$prefix appVersionCode=$appVer stamp=[$stampSummary] " +
                "moduleApkSize=$size lastModified=$mod"
        )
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

        private const val LIB_PREFIX = "libMicrosoft.CognitiveServices.Speech"
        internal const val OWNER_APP = "app"
        internal const val OWNER_DEX = "dex"

        /**
         * المكتبات الخمس المطلوبة بالترتيب الدقيق (`onnxruntime` قبل
         * `embedded.tts.runtime` دائماً): فشل أي منها يُعد قاتلاً.
         */
        internal val REQUIRED_MICROSOFT_NATIVE_LIBS = listOf(
            "libMicrosoft.CognitiveServices.Speech.core.so",
            "libMicrosoft.CognitiveServices.Speech.extension.onnxruntime.so",
            "libMicrosoft.CognitiveServices.Speech.extension." +
                "embedded.tts.runtime.so",
            "libMicrosoft.CognitiveServices.Speech.extension." +
                "embedded.tts.so",
            "libMicrosoft.CognitiveServices.Speech.java.bindings.so"
        )

        /** المكتبات الاختيارية المعروفة بترتيبها الثابت (فشلها غير قاتل). */
        private val KNOWN_OPTIONAL_MICROSOFT_LIBS = listOf(
            "libMicrosoft.CognitiveServices.Speech.extension.codec.so",
            "libMicrosoft.CognitiveServices.Speech.extension.silk_codec.so",
            "libMicrosoft.CognitiveServices.Speech.extension.audio.sys.so",
            "libMicrosoft.CognitiveServices.Speech.extension.telemetry.so"
        )

        internal val MICROSOFT_NATIVE_LIBS_ORDER =
            REQUIRED_MICROSOFT_NATIVE_LIBS + KNOWN_OPTIONAL_MICROSOFT_LIBS

        private sealed class AttemptOutcome {
            data object Skipped : AttemptOutcome()
            data object Loaded : AttemptOutcome()
            data class OptionalFailed(val rawError: String) : AttemptOutcome()
            data class RequiredFailed(
                val failure: NativeLibLoadResult.Failed
            ) : AttemptOutcome()
        }

        private data class LibOwnerRecord(
            val owner: String,
            val fullPath: String,
            val outcome: AttemptOutcome
        )

        @VisibleForTesting
        @Volatile
        internal var nativeLibraryLoaderForTesting: ((String) -> Unit)? = null

        @VisibleForTesting
        @Volatile
        internal var canLoadFactoryOverrideForTesting:
            ((ClassLoader?) -> Boolean)? = null

        @VisibleForTesting
        @Volatile
        internal var dexClassLoaderFactoryForTesting:
            ((Context) -> ClassLoader?)? = null

        @Volatile
        private var cachedClassLoader: ClassLoader? = null

        @Volatile
        private var cachedStatus: NeuralEngineStatus? = null

        @Volatile
        private var testStatusOverride: NeuralEngineStatus? = null

        @Volatile
        private var moduleIdentityLogged: Boolean = false

        private val attemptedLibsInProcess =
            LinkedHashMap<String, LibOwnerRecord>()

        @VisibleForTesting
        fun setTestStatusOverride(status: NeuralEngineStatus?) {
            testStatusOverride = status
        }

        fun resetCache() {
            cachedClassLoader = null
            cachedStatus = null
            moduleIdentityLogged = false
            canLoadFactoryOverrideForTesting = null
            dexClassLoaderFactoryForTesting = null
            synchronized(this) {
                attemptedLibsInProcess.clear()
            }
        }

        internal fun prepareNativeLibsForHostInit(
            context: Context
        ): NativeLibLoadResult {
            val appCtx = context.applicationContext ?: context
            if (!canLoadFactory(appCtx.classLoader)) {
                return NativeLibLoadResult.Success
            }
            return loadMicrosoftNativeLibs(appCtx)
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
            NeuralEngineStorage.recordStampStatus(
                appCtx,
                prefix = "createSession moduleStamp"
            )
            runCatching { SplitCompat.install(appCtx) }

            if (canLoadFactory(appCtx.classLoader)) {
                val loadRes = loadMicrosoftNativeLibs(appCtx)
                if (loadRes is NativeLibLoadResult.Failed) {
                    recordCreateSessionLoadAbort(appCtx, loadRes)
                    return null
                }
                logInstalledModuleIdentityOnce(appCtx, appCtx.classLoader)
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
                logInstalledModuleIdentityOnce(appCtx, null)
                MicrosoftStagesLog.recordStage(
                    appCtx,
                    "after NeuralEngineProvider.createSession " +
                        "(ok=false, not_installed)"
                )
                return null
            }

            val loader = getOrCreateDexClassLoader(appCtx) ?: run {
                logInstalledModuleIdentityOnce(appCtx, null)
                MicrosoftStagesLog.recordStage(
                    appCtx,
                    "after NeuralEngineProvider.createSession " +
                        "(ok=false, loader_null)"
                )
                return null
            }
            verifyDexNativeLibsWithoutLoading(appCtx)
            logInstalledModuleIdentityOnce(appCtx, loader)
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

        private fun recordCreateSessionLoadAbort(
            context: Context,
            failed: NativeLibLoadResult.Failed
        ) {
            MicrosoftStagesLog.recordStage(
                context,
                "after NeuralEngineProvider.createSession " +
                    "(ok=false, NATIVE_LIB_LOAD_FAILED lib=${failed.libName})"
            )
        }

        private fun logInstalledModuleIdentityOnce(
            context: Context,
            sessionClassLoader: ClassLoader?
        ) {
            if (moduleIdentityLogged) return
            moduleIdentityLogged = true

            val apk = NeuralEngineStorage.moduleApk(context)
            val exists = apk.isFile
            val size = if (exists) apk.length() else -1L
            val modMs = if (exists) apk.lastModified() else -1L
            val modStr = if (modMs > 0L) {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(Date(modMs))
            } else {
                "none"
            }
            MicrosoftStagesLog.recordStage(
                context,
                "moduleIdentity apk=${apk.absolutePath} exists=$exists " +
                    "size=$size lastModified=$modMs ($modStr)"
            )

            val pkgInfo = if (exists) {
                runCatching {
                    val pm = context.packageManager
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getPackageArchiveInfo(
                            apk.absolutePath,
                            PackageManager.PackageInfoFlags.of(0L)
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageArchiveInfo(apk.absolutePath, 0)
                    }
                }.getOrNull()
            } else {
                null
            }
            val verName = pkgInfo?.versionName ?: "unknown"
            val verCode = if (pkgInfo != null) {
                PackageInfoCompat.getLongVersionCode(pkgInfo)
            } else {
                -1L
            }
            MicrosoftStagesLog.recordStage(
                context,
                "moduleIdentity archive versionName=$verName " +
                    "versionCode=$verCode"
            )

            val sessionClsName =
                "com.aymankhattab.nateq.neural.MicrosoftHostSession"
            val hostSessionSrc = runCatching {
                val cls = Class.forName(
                    sessionClsName,
                    false,
                    sessionClassLoader ?: context.classLoader
                )
                cls.protectionDomain?.codeSource?.location?.toString()
            }.getOrNull() ?: "unknown"
            val repoSrc = runCatching {
                MicrosoftVoiceRepository::class.java
                    .protectionDomain?.codeSource?.location?.toString()
            }.getOrNull() ?: "unknown"
            MicrosoftStagesLog.recordStage(
                context,
                "moduleIdentity MicrosoftHostSessionSrc=$hostSessionSrc " +
                    "MicrosoftVoiceRepositorySrc=$repoSrc"
            )

            val is64 = Process.is64Bit()
            val procAbi = NeuralEngineStorage.processAbi()
            val supported = Build.SUPPORTED_ABIS.joinToString(",")
            MicrosoftStagesLog.recordStage(
                context,
                "moduleIdentity abi processAbi=$procAbi is64Bit=$is64 " +
                    "supported=[$supported]"
            )
        }

        /**
         * مسار `DexClassLoader`: التحقق من وجود المكتبات فقط بلا `System.load`.
         * يتولى `DexClassLoader` تحميلها ذاتياً عند بدء أول صنف SDK، مع ربط
         * الملكية في [attemptedLibsInProcess] بـ `dex` وكتابة المالك.
         */
        @Synchronized
        internal fun verifyDexNativeLibsWithoutLoading(context: Context) {
            val appCtx = context.applicationContext ?: context
            val moduleLibDir = NeuralEngineStorage.nativeLibDir(appCtx)
            val appNativeDir = appCtx.applicationInfo?.nativeLibraryDir
                ?.let { File(it) }
            val optionalOrdered = collectOptionalMicrosoftLibs(
                moduleLibDir = moduleLibDir,
                appNativeDir = appNativeDir
            )
            val allLibs = REQUIRED_MICROSOFT_NATIVE_LIBS + optionalOrdered
            val requiredSet = REQUIRED_MICROSOFT_NATIVE_LIBS.toSet()
            for (libName in allLibs) {
                val prev = attemptedLibsInProcess[libName]
                if (prev != null) {
                    warnIfOwnedByOtherLoader(appCtx, libName, prev, OWNER_DEX)
                    continue
                }
                val resolved = resolveNativeLibFile(
                    moduleLibDir = moduleLibDir,
                    appNativeDir = appNativeDir,
                    libName = libName
                )
                if (resolved == null) {
                    attemptedLibsInProcess[libName] = LibOwnerRecord(
                        owner = OWNER_DEX,
                        fullPath = "",
                        outcome = AttemptOutcome.Skipped
                    )
                    MicrosoftStagesLog.recordLibraryStatus(
                        appCtx,
                        libName,
                        "غير موجودة/تم تخطيها"
                    )
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "dex verify skipped missing $libName " +
                            "(not present in ${moduleLibDir.absolutePath})"
                    )
                    continue
                }
                val fullPath = resolved.absolutePath
                attemptedLibsInProcess[libName] = LibOwnerRecord(
                    owner = OWNER_DEX,
                    fullPath = fullPath,
                    outcome = AttemptOutcome.Loaded
                )
                MicrosoftStagesLog.recordStage(
                    appCtx,
                    "native_lib_owner lib=$libName loader=$OWNER_DEX " +
                        "path=$fullPath"
                )
                val label = if (libName in requiredSet) {
                    "مطلوبة/محمّلة"
                } else {
                    "اختيارية/محمّلة"
                }
                MicrosoftStagesLog.recordLibraryStatus(
                    appCtx,
                    libName,
                    "$label (loader=$OWNER_DEX)",
                    fullPath
                )
            }
            MicrosoftStagesLog.writeLoadedLibrariesSummaryLine(appCtx)
        }

        /**
         * تحميل مكتبات مايكروسوفت الأصلية في مسار `appCtx.classLoader` فقط:
         * 1. الخمس المطلوبة: فشل أي منها يُفشل (`NATIVE_LIB_LOAD_FAILED`).
         * 2. الاختيارية: كل مكتبة أخرى تبدأ بـ CognitiveServices.Speech؛
         *    فشلها يُسجّل بسطر واحد وتُستكمل بقية المكتبات بلا إعادة محاولة.
         */
        @Synchronized
        internal fun loadMicrosoftNativeLibs(
            context: Context
        ): NativeLibLoadResult {
            val appCtx = context.applicationContext ?: context
            val moduleLibDir = NeuralEngineStorage.nativeLibDir(appCtx)
            val appNativeDir = appCtx.applicationInfo?.nativeLibraryDir
                ?.let { File(it) }
            val loader = nativeLibraryLoaderForTesting
                ?: { path: String -> System.load(path) }

            for (libName in REQUIRED_MICROSOFT_NATIVE_LIBS) {
                val prev = attemptedLibsInProcess[libName]
                if (prev != null) {
                    warnIfOwnedByOtherLoader(appCtx, libName, prev, OWNER_APP)
                    val outcome = prev.outcome
                    if (outcome is AttemptOutcome.RequiredFailed) {
                        MicrosoftStagesLog.writeLoadedLibrariesSummaryLine(
                            appCtx
                        )
                        return outcome.failure
                    }
                    continue
                }
                val resolved = resolveNativeLibFile(
                    moduleLibDir = moduleLibDir,
                    appNativeDir = appNativeDir,
                    libName = libName
                )
                if (resolved == null) {
                    attemptedLibsInProcess[libName] = LibOwnerRecord(
                        owner = OWNER_APP,
                        fullPath = "",
                        outcome = AttemptOutcome.Skipped
                    )
                    MicrosoftStagesLog.recordLibraryStatus(
                        appCtx,
                        libName,
                        "غير موجودة/تم تخطيها"
                    )
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "skipped System.load $libName " +
                            "(not present in ${moduleLibDir.absolutePath})"
                    )
                    continue
                }
                val fullPath = resolved.absolutePath
                MicrosoftStagesLog.recordStage(
                    appCtx,
                    "before System.load $libName path=$fullPath"
                )
                try {
                    loader(fullPath)
                    attemptedLibsInProcess[libName] = LibOwnerRecord(
                        owner = OWNER_APP,
                        fullPath = fullPath,
                        outcome = AttemptOutcome.Loaded
                    )
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "native_lib_owner lib=$libName loader=$OWNER_APP " +
                            "path=$fullPath"
                    )
                    MicrosoftStagesLog.recordLibraryStatus(
                        appCtx,
                        libName,
                        "مطلوبة/محمّلة",
                        fullPath
                    )
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "after System.load ok $libName path=$fullPath"
                    )
                } catch (t: Throwable) {
                    val rawError = t.message?.takeIf { it.isNotBlank() }
                        ?: t.toString()
                    val failed = NativeLibLoadResult.Failed(
                        libName = libName,
                        fullPath = fullPath,
                        rawError = rawError
                    )
                    attemptedLibsInProcess[libName] = LibOwnerRecord(
                        owner = OWNER_APP,
                        fullPath = fullPath,
                        outcome = AttemptOutcome.RequiredFailed(failed)
                    )
                    MicrosoftStagesLog.recordLibraryStatus(
                        appCtx,
                        libName,
                        "مطلوبة/فشلت: $rawError",
                        fullPath
                    )
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "after System.load failed $libName path=$fullPath " +
                            "err=${t.javaClass.name}: $rawError"
                    )
                    MicrosoftStagesLog.writeLoadedLibrariesSummaryLine(appCtx)
                    return failed
                }
            }

            val optionalOrdered = collectOptionalMicrosoftLibs(
                moduleLibDir = moduleLibDir,
                appNativeDir = appNativeDir
            )
            for (libName in optionalOrdered) {
                val prev = attemptedLibsInProcess[libName]
                if (prev != null) {
                    warnIfOwnedByOtherLoader(appCtx, libName, prev, OWNER_APP)
                    continue
                }
                val resolved = resolveNativeLibFile(
                    moduleLibDir = moduleLibDir,
                    appNativeDir = appNativeDir,
                    libName = libName
                )
                if (resolved == null) {
                    attemptedLibsInProcess[libName] = LibOwnerRecord(
                        owner = OWNER_APP,
                        fullPath = "",
                        outcome = AttemptOutcome.Skipped
                    )
                    MicrosoftStagesLog.recordLibraryStatus(
                        appCtx,
                        libName,
                        "غير موجودة/تم تخطيها"
                    )
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "skipped optional System.load $libName " +
                            "(not present in ${moduleLibDir.absolutePath})"
                    )
                    continue
                }
                val fullPath = resolved.absolutePath
                MicrosoftStagesLog.recordStage(
                    appCtx,
                    "before optional System.load $libName path=$fullPath"
                )
                try {
                    loader(fullPath)
                    attemptedLibsInProcess[libName] = LibOwnerRecord(
                        owner = OWNER_APP,
                        fullPath = fullPath,
                        outcome = AttemptOutcome.Loaded
                    )
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "native_lib_owner lib=$libName loader=$OWNER_APP " +
                            "path=$fullPath"
                    )
                    MicrosoftStagesLog.recordLibraryStatus(
                        appCtx,
                        libName,
                        "اختيارية/محمّلة",
                        fullPath
                    )
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "after optional System.load ok $libName path=$fullPath"
                    )
                } catch (t: Throwable) {
                    val rawError = t.message?.takeIf { it.isNotBlank() }
                        ?: t.toString()
                    attemptedLibsInProcess[libName] = LibOwnerRecord(
                        owner = OWNER_APP,
                        fullPath = fullPath,
                        outcome = AttemptOutcome.OptionalFailed(rawError)
                    )
                    MicrosoftStagesLog.recordLibraryStatus(
                        appCtx,
                        libName,
                        "اختيارية/فشلت: $rawError",
                        fullPath
                    )
                    MicrosoftStagesLog.recordStage(
                        appCtx,
                        "optional System.load failed $libName dlopen=$rawError"
                    )
                }
            }

            MicrosoftStagesLog.writeLoadedLibrariesSummaryLine(appCtx)
            return NativeLibLoadResult.Success
        }

        private fun warnIfOwnedByOtherLoader(
            context: Context,
            libName: String,
            prev: LibOwnerRecord,
            requestedOwner: String
        ) {
            if (prev.owner != requestedOwner &&
                prev.outcome != AttemptOutcome.Skipped
            ) {
                MicrosoftStagesLog.recordStage(
                    context,
                    "WARN: $libName already loaded by " +
                        "loader=${prev.owner} path=${prev.fullPath}; " +
                        "blocking System.load in loader=$requestedOwner"
                )
            }
        }

        private fun resolveNativeLibFile(
            moduleLibDir: File,
            appNativeDir: File?,
            libName: String
        ): File? {
            val moduleCandidate = File(moduleLibDir, libName)
            if (moduleCandidate.isFile) return moduleCandidate
            if (appNativeDir != null) {
                val appCandidate = File(appNativeDir, libName)
                if (appCandidate.isFile) return appCandidate
            }
            return null
        }

        private fun collectOptionalMicrosoftLibs(
            moduleLibDir: File,
            appNativeDir: File?
        ): List<String> {
            val ordered = linkedSetOf<String>()
            val requiredSet = REQUIRED_MICROSOFT_NATIVE_LIBS.toSet()
            for (known in KNOWN_OPTIONAL_MICROSOFT_LIBS) {
                ordered.add(known)
            }
            val scanDirs = listOfNotNull(moduleLibDir, appNativeDir)
            val discovered = scanDirs
                .flatMap { dir ->
                    dir.listFiles { f ->
                        f.isFile &&
                            f.name.startsWith(LIB_PREFIX) &&
                            f.name.endsWith(".so") &&
                            f.name !in requiredSet &&
                            f.name !in ordered
                    }?.map { it.name }.orEmpty()
                }
                .distinct()
                .sorted()
            ordered.addAll(discovered)
            return ordered.toList()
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
            canLoadFactoryOverrideForTesting?.let { return it(loader) }
            if (loader == null) return false
            return runCatching {
                Class.forName(FACTORY_CLASS, false, loader)
            }.isSuccess
        }

        @Synchronized
        private fun getOrCreateDexClassLoader(context: Context): ClassLoader? {
            cachedClassLoader?.let { return it }
            dexClassLoaderFactoryForTesting?.let { factory ->
                val testLoader = runCatching { factory(context) }.getOrNull()
                if (testLoader != null) {
                    cachedClassLoader = testLoader
                }
                return testLoader
            }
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
