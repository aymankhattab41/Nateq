package com.aymankhattab.nateq.core.audio.providers

import android.app.Activity
import android.content.Context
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
}
