package com.aymankhattab.nateq.core.audio.providers

import android.app.Activity
import android.content.Context
import androidx.annotation.VisibleForTesting
import com.aymankhattab.nateq.core.audio.engine.VoiceReadinessCoordinator
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import com.google.android.play.core.splitcompat.SplitCompat
import com.google.android.play.core.splitinstall.SplitInstallManagerFactory
import java.io.File

/**
 * حالة تثبيت وحدة محرك Acapela عند الطلب (`:acapela_engine`).
 */
sealed class AcapelaModuleStatus {
    data object Available : AcapelaModuleStatus()
    data object NotInstalled : AcapelaModuleStatus()
}

/**
 * مسارات التخزين المحلي لحزمة `:acapela_engine` عند التنزيل من GitHub.
 */
object AcapelaModuleStorage {
    const val LIB_CLASSIC = "libacattsandroid.so"
    const val LIB_EXTENDED = "libttsacattsandroidextended.so"
    const val LIB_LOG = "libalclog.so"
    const val LIB_CXX = "libc++_shared.so"
    const val RUNTIME_ASSET_PATH = "acapela/runtime.dat"
    const val CODEC_ASSET_PATH = "acapela/package-codec.dat"

    val SPEC = DynamicModuleSpec(
        splitModuleName = AcapelaModuleProvider.MODULE_NAME,
        splitAltName = AcapelaModuleProvider.MODULE_SPLIT_ALT,
        storageDirName = "acapela_engine",
        stagingDirName = "acapela_engine_staging",
        backupDirName = "acapela_engine_bak",
        dexCacheDirName = null,
        apkPrefix = "acapela-engine-",
        apkUniversal = "acapela-engine.apk",
        requiredLibs = listOf(LIB_CLASSIC, LIB_EXTENDED, LIB_LOG, LIB_CXX),
        assetDirPrefix = "acapela/",
        requiredAssets = listOf(RUNTIME_ASSET_PATH, CODEC_ASSET_PATH),
        displayTitleAr = "محرك Acapela",
        confirmRequestCode = 42073,
        requireModuleApk = false
    )

    fun baseDir(context: Context): File =
        DynamicModuleStorage.baseDir(context, SPEC)

    fun processAbi(): String = DynamicModuleStorage.processAbi()

    fun nativeLibDir(
        context: Context,
        abi: String = processAbi()
    ): File = DynamicModuleStorage.nativeLibDir(context, SPEC, abi)

    fun nativeLibFile(
        context: Context,
        fileName: String,
        abi: String = processAbi()
    ): File? = DynamicModuleStorage.nativeLibFile(
        context,
        SPEC,
        fileName,
        abi
    )

    fun assetsDir(context: Context): File =
        DynamicModuleStorage.assetsDir(context, SPEC)

    fun assetFile(context: Context, relativePath: String): File? =
        DynamicModuleStorage.assetFile(context, SPEC, relativePath)

    fun hasCompleteLocalModule(context: Context): Boolean =
        DynamicModuleStorage.hasCompleteLocalModule(context, SPEC)

    fun uninstallLocalModule(context: Context) {
        DynamicModuleStorage.uninstallLocalModule(context, SPEC)
    }
}

/**
 * واجهة خفيفة في الحزمة الأساسية للتحقق من وجود وحدة Acapela
 * (`Available` أو `NotInstalled`) دون شحن مكتبات Acapela أو أصول الترخيص.
 */
interface AcapelaModuleProvider {
    fun status(context: Context): AcapelaModuleStatus
    fun isAvailable(context: Context): Boolean =
        status(context) is AcapelaModuleStatus.Available

    companion object : AcapelaModuleProvider {
        const val MODULE_NAME = "acapela_engine"
        const val MODULE_SPLIT_ALT = "acapela-engine"

        @Volatile
        private var cachedStatus: AcapelaModuleStatus? = null

        @Volatile
        private var testStatusOverride: AcapelaModuleStatus? = null

        @VisibleForTesting
        fun setTestStatusOverride(status: AcapelaModuleStatus?) {
            testStatusOverride = status
        }

        fun resetCache() {
            cachedStatus = null
        }

        override fun status(context: Context): AcapelaModuleStatus {
            testStatusOverride?.let { return it }
            cachedStatus?.let { return it }
            val appCtx = context.applicationContext ?: context
            val resolved = when {
                AcapelaModuleStorage.hasCompleteLocalModule(appCtx) ->
                    AcapelaModuleStatus.Available
                isPlaySplitInstalled(appCtx) -> {
                    runCatching { SplitCompat.install(appCtx) }
                    AcapelaModuleStatus.Available
                }
                hasBundledAcapelaAssets(appCtx) ->
                    AcapelaModuleStatus.Available
                else -> AcapelaModuleStatus.NotInstalled
            }
            cachedStatus = resolved
            return resolved
        }

        fun nativeLibFile(context: Context, fileName: String): File? =
            AcapelaModuleStorage.nativeLibFile(context, fileName)

        fun assetFile(context: Context?, relativePath: String): File? {
            if (context == null) return null
            return AcapelaModuleStorage.assetFile(context, relativePath)
        }

        /**
         * يحمّل تبعيات المكتبة الممتدة (`libc++_shared.so` ثم `libalclog.so`)
         * من مجلد الوحدة عند تثبيتها خارج المتجر.
         */
        fun ensureSupportLibsLoaded(
            context: Context?,
            loadByPath: (String) -> Unit
        ) {
            if (context == null) return
            for (dep in listOf(
                AcapelaModuleStorage.LIB_CXX,
                AcapelaModuleStorage.LIB_LOG
            )) {
                val f = nativeLibFile(context, dep) ?: continue
                runCatching { loadByPath(f.absolutePath) }
            }
        }

        /**
         * يحمّل المكتبة الكلاسيكية `libacattsandroid.so` من وحدة التنزيل
         * أو عبر `SplitCompat` عند التثبيت من المتجر.
         */
        fun loadClassicLibrary(context: Context) {
            val localClassic = nativeLibFile(
                context,
                AcapelaModuleStorage.LIB_CLASSIC
            )
            if (localClassic != null) {
                System.load(localClassic.absolutePath)
                return
            }
            val appCtx = context.applicationContext ?: context
            runCatching { SplitCompat.install(appCtx) }
            System.loadLibrary("acattsandroid")
        }

        /**
         * رسالة عربية موحّدة توضّح سبب عدم جاهزية محرك Acapela.
         */
        fun unavailableReasonAr(
            context: Context,
            loadFailed: Boolean = false
        ): String {
            val hasVoices = runCatching {
                EmbeddedStorage.inventory(
                    context,
                    EmbeddedStorage.Engine.ACAPELA
                ).isCompleteVoicePresent
            }.getOrDefault(false)
            val moduleOk = isAvailable(context)
            return when {
                loadFailed ->
                    "تعذر تحميل مكتبة Acapela: وحدة المحرك غير منزّلة أو تالفة"
                !moduleOk && !hasVoices ->
                    "محرك Acapela غير متاح: الوحدة غير منزّلة " +
                        "وحزمة الصوت غير مستوردة"
                !moduleOk && hasVoices ->
                    "محرك Acapela غير متاح: الوحدة غير منزّلة، اضغط للتنزيل"
                !hasVoices ->
                    "محرك Acapela غير متاح: حزمة الصوت غير مستوردة"
                else -> "تعذر تحميل مكتبة Acapela"
            }
        }

        private fun isPlaySplitInstalled(context: Context): Boolean {
            if (!DynamicModuleInstaller.isInstalledFromPlayStore(context)) {
                return false
            }
            val installed = runCatching {
                SplitInstallManagerFactory.create(context).installedModules
            }.getOrNull() ?: return false
            return MODULE_NAME in installed ||
                MODULE_SPLIT_ALT in installed
        }

        private fun hasBundledAcapelaAssets(context: Context): Boolean {
            return runCatching {
                context.assets.open(AcapelaModuleStorage.RUNTIME_ASSET_PATH)
                    .use { true }
            }.getOrDefault(false)
        }
    }
}

/**
 * مثبّت وحدة Acapela (`:acapela_engine`) عند الطلب:
 * يستدعي `SplitInstallManager` أولاً ويتراجع إلى `Nateq-Releases`.
 */
object AcapelaModuleInstaller {

    const val CONFIRM_REQUEST_CODE = 42073

    private val delegate = DynamicModuleInstaller(
        spec = AcapelaModuleStorage.SPEC,
        isAvailable = { ctx -> AcapelaModuleProvider.isAvailable(ctx) },
        onResetCache = { AcapelaModuleProvider.resetCache() },
        onActivated = { ctx ->
            AcapelaModuleProvider.resetCache()
            EngineHostClient.onStorageChanged()
            EnginePicker.invalidateAfterStorageChange(ctx)
            runCatching {
                VoiceReadinessCoordinator.prepareActiveVoices(ctx)
            }
        }
    )

    fun addListener(listener: DynamicModuleInstaller.StateListener) {
        delegate.addListener(listener)
    }

    fun removeListener(listener: DynamicModuleInstaller.StateListener) {
        delegate.removeListener(listener)
    }

    fun getState(): DynamicModuleInstaller.InstallState = delegate.getState()

    fun isInProgress(): Boolean = delegate.isInProgress()

    internal fun candidateAssetNames(
        processAbi: String = AcapelaModuleStorage.processAbi()
    ): List<String> = delegate.candidateAssetNames(processAbi)

    internal fun pickModuleAsset(
        releaseJson: String,
        processAbi: String = AcapelaModuleStorage.processAbi()
    ): DynamicModuleInstaller.ModuleAsset? =
        delegate.pickModuleAsset(releaseJson, processAbi)

    fun startInstall(
        context: Context,
        activity: Activity? = null
    ) {
        delegate.startInstall(context, activity)
    }

    fun cancel() {
        delegate.cancel()
    }

    internal fun installApkToStorage(
        context: Context,
        apkFile: File,
        abi: String = AcapelaModuleStorage.processAbi()
    ) {
        delegate.installApkToStorage(context, apkFile, abi)
    }
}
