package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.os.Process
import androidx.annotation.VisibleForTesting
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * سجل مراحل تنفيذ محرك مايكروسوفت في عملية `:engine_host` (البند 1):
 * يُكتب بالإلحاق إلى `files/Microsoft/ms_stages.txt` مع `flush()` بعد كل سطر
 * كي لا يضيع آخر سطر عند انهيار العملية الفجائي.
 */
object MicrosoftStagesLog {

    internal const val DIR_NAME = "Microsoft"
    internal const val FILE_NAME = "ms_stages.txt"
    private const val LOADED_LIBS_PREFIX = "LOADED_LIBS_ORDER:"

    private data class NativeLibOrderEntry(
        val libName: String,
        val statusLabel: String,
        val detail: String = ""
    )

    private val fileLock = Any()
    private val libLoadOrder = linkedMapOf<String, NativeLibOrderEntry>()

    @VisibleForTesting
    @Volatile
    internal var onStageRecordedForTesting: ((String) -> Unit)? = null

    fun stagesFile(context: Context): File =
        File(File(context.filesDir, DIR_NAME), FILE_NAME)

    private fun timestampNow(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
            .format(Date())

    /** فتح الملف للإضافة وكتابة سطر المرحلة مع flush فوري بعد كل سطر. */
    fun recordStage(context: Context, stage: String) {
        val app = context.applicationContext ?: context
        val line = "${timestampNow()} | pid=${Process.myPid()} | $stage"
        appendLineFlushed(app, line)
        onStageRecordedForTesting?.invoke(stage)
    }

    /** تسجيل حالة مكتبة بالترتيب (مطلوبة/اختيارية/محمّلة/فشلت/تم تخطيها). */
    fun recordLibraryStatus(
        context: Context,
        libName: String,
        statusLabel: String,
        detail: String = "",
        flushSummary: Boolean = false
    ) {
        synchronized(fileLock) {
            val shortName = File(libName).name
            libLoadOrder[shortName] = NativeLibOrderEntry(
                libName = shortName,
                statusLabel = statusLabel,
                detail = detail
            )
        }
        if (flushSummary) {
            writeLoadedLibrariesSummaryLine(context)
        }
    }

    /** تسجيل مكتبة محمّلة بالترتيب مع مسارها الكامل داخل العملية. */
    fun recordLoadedLibrary(
        context: Context,
        libName: String,
        fullPath: String
    ) {
        recordLibraryStatus(
            context = context,
            libName = libName,
            statusLabel = "مطلوبة/محمّلة",
            detail = fullPath,
            flushSummary = true
        )
    }

    /** كتابة سطر واحد في نهاية الملف يوضّح ترتيب وحالة كل مكتبة. */
    fun writeLoadedLibrariesSummaryLine(context: Context) {
        val line = buildLoadedLibrariesSummaryPayload() ?: return
        val app = context.applicationContext ?: context
        appendLineFlushed(
            app,
            "${timestampNow()} | $LOADED_LIBS_PREFIX $line"
        )
    }

    private fun buildLoadedLibrariesSummaryPayload(): String? {
        val snapshot = synchronized(fileLock) { libLoadOrder.values.toList() }
        if (snapshot.isEmpty()) return null
        return snapshot.mapIndexed { idx, entry ->
            val extra = if (entry.detail.isNotBlank()) {
                " | ${entry.detail}"
            } else {
                ""
            }
            "[${idx + 1}] ${entry.libName} (${entry.statusLabel}$extra)"
        }.joinToString(" -> ")
    }

    /** قراءة أحدث سطر لترتيب التحميل لعرضه في شاشة تشخيص Microsoft Neural. */
    fun readLatestLoadedLibsOrderLine(context: Context): String {
        val file = stagesFile(context.applicationContext ?: context)
        if (file.isFile && file.length() > 0L) {
            val fromFile = synchronized(fileLock) {
                runCatching {
                    file.readLines(StandardCharsets.UTF_8)
                        .lastOrNull { it.contains(LOADED_LIBS_PREFIX) }
                        ?.trim()
                }.getOrNull()
            }
            if (!fromFile.isNullOrBlank()) return fromFile
        }
        val inMem = buildLoadedLibrariesSummaryPayload() ?: return ""
        return "$LOADED_LIBS_PREFIX $inMem"
    }

    private fun appendLineFlushed(context: Context, line: String) {
        synchronized(fileLock) {
            runCatching {
                val file = stagesFile(context)
                file.parentFile?.mkdirs()
                FileOutputStream(file, true).use { fos ->
                    fos.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                        writer.write(line)
                        writer.write("\n")
                        writer.flush()
                    }
                }
            }
        }
    }

    /** استخراج اسم آخر مرحلة مسجلة (لاستخدامها في علامة الانهيار — البند 4). */
    fun readLastStageName(context: Context): String {
        val file = stagesFile(context.applicationContext ?: context)
        if (!file.isFile || file.length() <= 0L) return ""
        val lines = runCatching {
            file.readLines(StandardCharsets.UTF_8)
        }.getOrDefault(emptyList())
        val last = lines.lastOrNull { line ->
            line.isNotBlank() && !line.contains(LOADED_LIBS_PREFIX)
        } ?: lines.lastOrNull { it.isNotBlank() } ?: return ""
        return last.substringAfterLast('|').trim().ifBlank { last.trim() }
    }

    /** قراءة آخر [maxLines] سطراً من `files/Microsoft/ms_stages.txt`. */
    fun readTailLines(context: Context, maxLines: Int = 100): String {
        if (maxLines <= 0) return ""
        val file = stagesFile(context.applicationContext ?: context)
        if (!file.isFile || file.length() <= 0L) return ""
        return synchronized(fileLock) {
            runCatching {
                val lines = file.readLines(StandardCharsets.UTF_8)
                    .filter { it.isNotBlank() }
                if (lines.isEmpty()) "" else {
                    lines.takeLast(maxLines).joinToString("\n")
                }
            }.getOrDefault("")
        }
    }

    @VisibleForTesting
    internal fun resetForTesting(context: Context? = null) {
        synchronized(fileLock) {
            onStageRecordedForTesting = null
            libLoadOrder.clear()
            val app = context?.applicationContext ?: context
            if (app != null) {
                runCatching { stagesFile(app).delete() }
            }
        }
    }
}
