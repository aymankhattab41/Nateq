package com.aymankhattab.nateq.settings

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import com.aymankhattab.nateq.core.audio.providers.AcapelaModuleInstaller
import com.aymankhattab.nateq.core.audio.providers.AcapelaModuleProvider
import com.aymankhattab.nateq.core.audio.providers.DynamicModuleInstaller
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineInstaller
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleInstaller
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleProvider
import com.aymankhattab.nateq.feature.settings.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * حوار ومساعد تنزيل وحدات المحركات الديناميكية عند غيابها
 * (`:neural-engine` و `:vocalizer-engine`).
 */
internal object NeuralModulePromptHelper {

    private data class PromptUiSpec(
        @param:StringRes val titleRes: Int,
        @param:StringRes val notInstalledRes: Int,
        @param:StringRes val downloadingRes: Int,
        @param:StringRes val installingRes: Int,
        @param:StringRes val installedRes: Int,
        @param:StringRes val failedRes: Int,
        val isAvailable: (Context) -> Boolean,
        val startInstall: (Context, Activity?) -> Unit,
        val cancelInstall: () -> Unit,
        val addListener: (DynamicModuleInstaller.StateListener) -> Unit,
        val removeListener: (DynamicModuleInstaller.StateListener) -> Unit
    )

    private val neuralSpec = PromptUiSpec(
        titleRes = R.string.embedded_engine_microsoft,
        notInstalledRes = R.string.neural_module_not_installed_tap_to_download,
        downloadingRes = R.string.neural_module_downloading,
        installingRes = R.string.neural_module_installing,
        installedRes = R.string.neural_module_installed,
        failedRes = R.string.neural_module_install_failed,
        isAvailable = { NeuralEngineProvider.isAvailable(it) },
        startInstall = { ctx, act ->
            NeuralEngineInstaller.startInstall(ctx, act)
        },
        cancelInstall = { NeuralEngineInstaller.cancel() },
        addListener = { NeuralEngineInstaller.addListener(it) },
        removeListener = { NeuralEngineInstaller.removeListener(it) }
    )

    private val vocalizerSpec = PromptUiSpec(
        titleRes = R.string.embedded_engine_vocalizer,
        notInstalledRes =
            R.string.vocalizer_module_not_installed_tap_to_download,
        downloadingRes = R.string.vocalizer_module_downloading,
        installingRes = R.string.vocalizer_module_installing,
        installedRes = R.string.vocalizer_module_installed,
        failedRes = R.string.vocalizer_module_install_failed,
        isAvailable = { VocalizerModuleProvider.isAvailable(it) },
        startInstall = { ctx, act ->
            VocalizerModuleInstaller.startInstall(ctx, act)
        },
        cancelInstall = { VocalizerModuleInstaller.cancel() },
        addListener = { VocalizerModuleInstaller.addListener(it) },
        removeListener = { VocalizerModuleInstaller.removeListener(it) }
    )

    private val acapelaSpec = PromptUiSpec(
        titleRes = R.string.embedded_engine_acapela,
        notInstalledRes =
            R.string.acapela_module_not_installed_tap_to_download,
        downloadingRes = R.string.acapela_module_downloading,
        installingRes = R.string.acapela_module_installing,
        installedRes = R.string.acapela_module_installed,
        failedRes = R.string.acapela_module_install_failed,
        isAvailable = { AcapelaModuleProvider.isAvailable(it) },
        startInstall = { ctx, act ->
            AcapelaModuleInstaller.startInstall(ctx, act)
        },
        cancelInstall = { AcapelaModuleInstaller.cancel() },
        addListener = { AcapelaModuleInstaller.addListener(it) },
        removeListener = { AcapelaModuleInstaller.removeListener(it) }
    )

    fun promptOrInstall(
        context: Context,
        activity: Activity?,
        onInstalled: () -> Unit = {}
    ) {
        promptOrInstallSpec(neuralSpec, context, activity, onInstalled)
    }

    fun startInstallWithProgress(
        context: Context,
        activity: Activity?,
        onInstalled: () -> Unit = {}
    ) {
        startInstallSpecWithProgress(neuralSpec, context, activity, onInstalled)
    }

    fun promptOrInstallVocalizer(
        context: Context,
        activity: Activity?,
        onInstalled: () -> Unit = {}
    ) {
        promptOrInstallSpec(vocalizerSpec, context, activity, onInstalled)
    }

    fun startVocalizerInstallWithProgress(
        context: Context,
        activity: Activity?,
        onInstalled: () -> Unit = {}
    ) {
        startInstallSpecWithProgress(
            vocalizerSpec,
            context,
            activity,
            onInstalled
        )
    }

    fun promptOrInstallAcapela(
        context: Context,
        activity: Activity?,
        onInstalled: () -> Unit = {}
    ) {
        promptOrInstallSpec(acapelaSpec, context, activity, onInstalled)
    }

    fun startAcapelaInstallWithProgress(
        context: Context,
        activity: Activity?,
        onInstalled: () -> Unit = {}
    ) {
        startInstallSpecWithProgress(
            acapelaSpec,
            context,
            activity,
            onInstalled
        )
    }

    private fun promptOrInstallSpec(
        spec: PromptUiSpec,
        context: Context,
        activity: Activity?,
        onInstalled: () -> Unit
    ) {
        if (spec.isAvailable(context)) {
            onInstalled()
            return
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(spec.titleRes)
            .setMessage(spec.notInstalledRes)
            .setPositiveButton(R.string.neural_module_download_btn) { _, _ ->
                startInstallSpecWithProgress(
                    spec, context, activity, onInstalled
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startInstallSpecWithProgress(
        spec: PromptUiSpec,
        context: Context,
        activity: Activity?,
        onInstalled: () -> Unit
    ) {
        if (spec.isAvailable(context)) {
            onInstalled()
            return
        }
        val handler = Handler(Looper.getMainLooper())
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val statusView = TextView(context).apply {
            text = context.getString(spec.downloadingRes, 0)
        }
        val progress = ProgressBar(
            context,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            this.progress = 0
            isIndeterminate = false
            setPadding(0, pad / 2, 0, 0)
        }
        container.addView(statusView)
        container.addView(progress)

        var dialog: AlertDialog? = null
        lateinit var listener: DynamicModuleInstaller.StateListener
        listener = DynamicModuleInstaller.StateListener { state ->
            handler.post {
                when (state) {
                    is DynamicModuleInstaller.InstallState.Downloading -> {
                        progress.isIndeterminate = false
                        progress.progress = state.percent
                        statusView.text = context.getString(
                            spec.downloadingRes,
                            state.percent
                        )
                    }
                    is DynamicModuleInstaller.InstallState.Installing -> {
                        progress.isIndeterminate = true
                        statusView.text = context.getString(spec.installingRes)
                    }
                    is DynamicModuleInstaller.InstallState.Installed -> {
                        spec.removeListener(listener)
                        runCatching { dialog?.dismiss() }
                        Toast.makeText(
                            context,
                            spec.installedRes,
                            Toast.LENGTH_SHORT
                        ).show()
                        onInstalled()
                    }
                    is DynamicModuleInstaller.InstallState.Failed -> {
                        spec.removeListener(listener)
                        runCatching { dialog?.dismiss() }
                        Toast.makeText(
                            context,
                            context.getString(spec.failedRes, state.message),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is DynamicModuleInstaller.InstallState.Cancelled -> {
                        spec.removeListener(listener)
                        runCatching { dialog?.dismiss() }
                    }
                    DynamicModuleInstaller.InstallState.Idle -> Unit
                }
            }
        }

        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(spec.titleRes)
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                spec.removeListener(listener)
                spec.cancelInstall()
            }
            .create()
        dialog.setOnDismissListener {
            spec.removeListener(listener)
        }
        spec.addListener(listener)
        dialog.show()
        spec.startInstall(context, activity)
    }
}
