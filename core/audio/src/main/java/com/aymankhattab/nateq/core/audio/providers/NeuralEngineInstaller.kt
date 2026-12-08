package com.aymankhattab.nateq.core.audio.providers

import android.app.Activity
import android.content.Context
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import java.io.File

/**
 * مثبّت وحدة المحرك العصبي (`:neural-engine`) عند الطلب:
 * يعتمد على [DynamicModuleInstaller] لتنزيل الوحدة من Google Play
 * أو من `Nateq-Releases` خارج المتجر.
 */
object NeuralEngineInstaller {

    const val CONFIRM_REQUEST_CODE = 42071

    private val delegate = DynamicModuleInstaller(
        spec = NeuralEngineStorage.SPEC,
        isAvailable = { ctx -> NeuralEngineProvider.isAvailable(ctx) },
        onResetCache = { NeuralEngineProvider.resetCache() }
    )

    fun addListener(listener: DynamicModuleInstaller.StateListener) {
        delegate.addListener(listener)
    }

    fun removeListener(listener: DynamicModuleInstaller.StateListener) {
        delegate.removeListener(listener)
    }

    fun getState(): DynamicModuleInstaller.InstallState = delegate.getState()

    fun isInProgress(): Boolean = delegate.isInProgress()

    fun isInstalledFromPlayStore(context: Context): Boolean =
        DynamicModuleInstaller.isInstalledFromPlayStore(context)

    internal fun shouldFallbackToGitHub(
        isPlayStoreInstalled: Boolean,
        errorCode: Int
    ): Boolean = DynamicModuleInstaller.shouldFallbackToGitHub(
        isPlayStoreInstalled,
        errorCode
    )

    internal fun candidateAssetNames(
        processAbi: String = NeuralEngineStorage.processAbi()
    ): List<String> = delegate.candidateAssetNames(processAbi)

    internal fun pickModuleAsset(
        releaseJson: String,
        processAbi: String = NeuralEngineStorage.processAbi()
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
        abi: String = NeuralEngineStorage.processAbi()
    ) {
        delegate.installApkToStorage(context, apkFile, abi)
    }

    /**
     * البند 5 — التحقق عند كل تشغيل من `files/neural_engine/module_stamp.txt`:
     * إن غاب الختم أو اختلف versionCode أو حجم module.apk عن المسجل، تُحذف
     * `module.apk` والمجلدات المشتقة منها (مع إبقاء `files/Microsoft` دون مساس)
     * ويُعاد تنزيل الوحدة من رابط الإصدار الحالي.
     */
    fun verifyOrRefreshModuleAtStartup(
        context: Context,
        autoRedownload: Boolean = true
    ): Boolean {
        val appCtx = context.applicationContext ?: context
        NeuralEngineStorage.recordStampStatus(
            appCtx,
            prefix = "startup moduleStamp"
        )
        val apk = NeuralEngineStorage.moduleApk(appCtx)
        val libDir = File(NeuralEngineStorage.baseDir(appCtx), "lib")
        val optDir = NeuralEngineStorage.optimizedDexDir(appCtx)
        val hasLocalArtifacts =
            apk.exists() || libDir.exists() || optDir.exists()
        if (!hasLocalArtifacts) return false

        if (DynamicModuleStorage.isModuleStampValid(
                appCtx,
                NeuralEngineStorage.SPEC
            )
        ) {
            return false
        }

        MicrosoftStagesLog.recordStage(
            appCtx,
            "startup moduleStamp invalid/missing -> cleaning derived dirs " +
                "(preserving files/Microsoft)"
        )
        DynamicModuleStorage.deleteModuleApkAndDerivedDirs(
            appCtx,
            NeuralEngineStorage.SPEC
        )
        NeuralEngineProvider.resetCache()
        EngineHostClient.onStorageChanged()
        EnginePicker.invalidateAfterStorageChange(appCtx)
        if (autoRedownload && !isInstalledFromPlayStore(appCtx)) {
            startInstall(appCtx, null)
        }
        return true
    }
}
