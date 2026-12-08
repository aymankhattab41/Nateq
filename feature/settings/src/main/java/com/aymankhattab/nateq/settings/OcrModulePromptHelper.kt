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
import com.aymankhattab.nateq.core.audio.accessibility.OcrModuleInstaller
import com.aymankhattab.nateq.core.audio.accessibility.OcrModuleProvider
import com.aymankhattab.nateq.feature.settings.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * حوار ومساعد تنزيل وحدة التعرّف الضوئي (`:ocr`) وبيانات اللغتين العربية
 * والإنجليزية مع شريط تقدّم ظاهر بالعربية وإمكانية الإلغاء.
 */
internal object OcrModulePromptHelper {

    fun formatStateLabel(
        context: Context,
        state: OcrModuleInstaller.OcrInstallState =
            OcrModuleInstaller.getState()
    ): String {
        if (OcrModuleProvider.isReady(context)) {
            return context.getString(R.string.ocr_module_ready)
        }
        return when (state) {
            is OcrModuleInstaller.OcrInstallState.DownloadingModule ->
                context.getString(
                    R.string.ocr_module_downloading,
                    state.overallPercent
                )
            is OcrModuleInstaller.OcrInstallState.InstallingModule ->
                context.getString(R.string.ocr_module_installing)
            is OcrModuleInstaller.OcrInstallState.DownloadingLanguage -> {
                val res = if (state.langCode == "eng") {
                    R.string.ocr_lang_eng_downloading
                } else {
                    R.string.ocr_lang_ara_downloading
                }
                context.getString(res, state.overallPercent)
            }
            is OcrModuleInstaller.OcrInstallState.Ready ->
                context.getString(R.string.ocr_module_ready)
            is OcrModuleInstaller.OcrInstallState.Failed ->
                context.getString(
                    R.string.ocr_module_install_failed,
                    state.message
                )
            OcrModuleInstaller.OcrInstallState.Cancelled,
            OcrModuleInstaller.OcrInstallState.Idle ->
                context.getString(
                    R.string.ocr_module_not_installed_tap_to_download
                )
        }
    }

    fun promptOrInstall(
        context: Context,
        activity: Activity?,
        onReady: () -> Unit = {},
        onDeclined: () -> Unit = {},
        onStatusTextChanged: (String) -> Unit = {}
    ) {
        if (OcrModuleProvider.isReady(context)) {
            onStatusTextChanged(context.getString(R.string.ocr_module_ready))
            onReady()
            return
        }
        val promptMsg =
            context.getString(R.string.ocr_module_not_installed_tap_to_download)
        onStatusTextChanged(promptMsg)
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.ocr_button_title)
            .setMessage(promptMsg)
            .setPositiveButton(R.string.neural_module_download_btn) { _, _ ->
                startInstallWithProgress(
                    context = context,
                    activity = activity,
                    onReady = onReady,
                    onCancelled = onDeclined,
                    onStatusTextChanged = onStatusTextChanged
                )
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                onStatusTextChanged(promptMsg)
                onDeclined()
            }
            .setOnCancelListener {
                onStatusTextChanged(promptMsg)
                onDeclined()
            }
            .show()
    }

    fun startInstallWithProgress(
        context: Context,
        activity: Activity?,
        onReady: () -> Unit = {},
        onCancelled: () -> Unit = {},
        onStatusTextChanged: (String) -> Unit = {}
    ) {
        if (OcrModuleProvider.isReady(context)) {
            onStatusTextChanged(context.getString(R.string.ocr_module_ready))
            onReady()
            return
        }
        val handler = Handler(Looper.getMainLooper())
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val statusView = TextView(context).apply {
            text = context.getString(R.string.ocr_module_downloading, 0)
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
        lateinit var listener: OcrModuleInstaller.StateListener
        listener = OcrModuleInstaller.StateListener { state ->
            handler.post {
                val label = formatStateLabel(context, state)
                statusView.text = label
                onStatusTextChanged(label)
                when (state) {
                    is OcrModuleInstaller.OcrInstallState.DownloadingModule -> {
                        progress.isIndeterminate = false
                        progress.progress = state.overallPercent
                    }
                    is OcrModuleInstaller.OcrInstallState.InstallingModule -> {
                        progress.isIndeterminate = true
                    }
                    is OcrModuleInstaller.OcrInstallState.DownloadingLanguage
                    -> {
                        progress.isIndeterminate = false
                        progress.progress = state.overallPercent
                    }
                    is OcrModuleInstaller.OcrInstallState.Ready -> {
                        OcrModuleInstaller.removeListener(listener)
                        runCatching { dialog?.dismiss() }
                        Toast.makeText(
                            context,
                            R.string.ocr_module_installed,
                            Toast.LENGTH_SHORT
                        ).show()
                        onReady()
                    }
                    is OcrModuleInstaller.OcrInstallState.Failed -> {
                        OcrModuleInstaller.removeListener(listener)
                        runCatching { dialog?.dismiss() }
                        Toast.makeText(
                            context,
                            label,
                            Toast.LENGTH_LONG
                        ).show()
                        onCancelled()
                    }
                    is OcrModuleInstaller.OcrInstallState.Cancelled -> {
                        OcrModuleInstaller.removeListener(listener)
                        runCatching { dialog?.dismiss() }
                        onStatusTextChanged(
                            context.getString(
                                R.string
                                    .ocr_module_not_installed_tap_to_download
                            )
                        )
                        onCancelled()
                    }
                    OcrModuleInstaller.OcrInstallState.Idle -> Unit
                }
            }
        }

        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.ocr_button_title)
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                OcrModuleInstaller.removeListener(listener)
                OcrModuleInstaller.cancel()
                onStatusTextChanged(
                    context.getString(
                        R.string.ocr_module_not_installed_tap_to_download
                    )
                )
                onCancelled()
            }
            .create()
        dialog.setOnDismissListener {
            OcrModuleInstaller.removeListener(listener)
        }
        OcrModuleInstaller.addListener(listener)
        dialog.show()
        OcrModuleInstaller.startInstall(context, activity)
    }
}
