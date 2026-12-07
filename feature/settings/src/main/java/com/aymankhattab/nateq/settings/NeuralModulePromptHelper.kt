package com.aymankhattab.nateq.settings

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineInstaller
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineProvider
import com.aymankhattab.nateq.feature.settings.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * حوار ومساعد تنزيل وحدة الصوت العصبي عند غيابها (`:neural-engine`).
 */
internal object NeuralModulePromptHelper {

    fun promptOrInstall(
        context: Context,
        activity: Activity?,
        onInstalled: () -> Unit = {}
    ) {
        if (NeuralEngineProvider.isAvailable(context)) {
            onInstalled()
            return
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.embedded_engine_microsoft)
            .setMessage(R.string.neural_module_not_installed_tap_to_download)
            .setPositiveButton(R.string.neural_module_download_btn) { _, _ ->
                startInstallWithProgress(context, activity, onInstalled)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun startInstallWithProgress(
        context: Context,
        activity: Activity?,
        onInstalled: () -> Unit = {}
    ) {
        if (NeuralEngineProvider.isAvailable(context)) {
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
            text = context.getString(R.string.neural_module_downloading, 0)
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
        lateinit var listener: NeuralEngineInstaller.StateListener
        listener = NeuralEngineInstaller.StateListener { state ->
            handler.post {
                when (state) {
                    is NeuralEngineInstaller.InstallState.Downloading -> {
                        progress.isIndeterminate = false
                        progress.progress = state.percent
                        statusView.text = context.getString(
                            R.string.neural_module_downloading,
                            state.percent
                        )
                    }
                    is NeuralEngineInstaller.InstallState.Installing -> {
                        progress.isIndeterminate = true
                        statusView.text = context.getString(
                            R.string.neural_module_installing
                        )
                    }
                    is NeuralEngineInstaller.InstallState.Installed -> {
                        NeuralEngineInstaller.removeListener(listener)
                        runCatching { dialog?.dismiss() }
                        Toast.makeText(
                            context,
                            R.string.neural_module_installed,
                            Toast.LENGTH_SHORT
                        ).show()
                        onInstalled()
                    }
                    is NeuralEngineInstaller.InstallState.Failed -> {
                        NeuralEngineInstaller.removeListener(listener)
                        runCatching { dialog?.dismiss() }
                        Toast.makeText(
                            context,
                            context.getString(
                                R.string.neural_module_install_failed,
                                state.message
                            ),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is NeuralEngineInstaller.InstallState.Cancelled -> {
                        NeuralEngineInstaller.removeListener(listener)
                        runCatching { dialog?.dismiss() }
                    }
                    NeuralEngineInstaller.InstallState.Idle -> Unit
                }
            }
        }

        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.embedded_engine_microsoft)
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                NeuralEngineInstaller.removeListener(listener)
                NeuralEngineInstaller.cancel()
            }
            .create()
        dialog.setOnDismissListener {
            NeuralEngineInstaller.removeListener(listener)
        }
        NeuralEngineInstaller.addListener(listener)
        dialog.show()
        NeuralEngineInstaller.startInstall(context, activity)
    }
}
