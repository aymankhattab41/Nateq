package com.aymankhattab.nateq.core.audio.enginehost

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.aymankhattab.nateq.core.audio.engine.AudioPathWait
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceDiagnostics
import com.aymankhattab.nateq.core.audio.providers.MicrosoftStagesLog
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * تقرير تشخيص انهيار العملية المضيفة HOST_EOF (إصدار 10712).
 *
 * يسجل: كود خروج العملية المضيفة (:engine_host)، الإشارة المنتهية بها
 * (SIGSEGV / SIGABRT)، سجل stderr، مدة بقائها حية، معمارية 64-بت، أسطر
 * crash/DEBUG/libc من logcat، وآخر نداء وإطار وصل عبر الأنبوب.
 */
object HostCrashDiagnostics {

    private const val TAG = "HostCrashDiagnostics"
    internal const val CRASH_LAST_DIR = "Acapela"
    internal const val CRASH_LAST_FILE = "crash_last.txt"
    internal const val HOST_CRASH_DIR = "host_crash"
    internal const val MAX_BACKTRACE_LINES = 15
    internal const val MAX_JAVA_STACK_LINES = 60
    internal const val MICROSOFT_STAGE_TAIL_LINES = 20

    @VisibleForTesting
    @Volatile
    internal var processNameOverrideForTesting: String? = null

    @VisibleForTesting
    @Volatile
    internal var logcatReaderOverrideForTesting:
        ((deadPid: Int) -> List<String>)? = null

    fun crashLastFile(context: Context): File = File(
        File(context.filesDir, CRASH_LAST_DIR),
        CRASH_LAST_FILE
    )

    fun currentProcessName(context: Context): String {
        processNameOverrideForTesting?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val name = runCatching { Application.getProcessName() }.getOrNull()
            if (!name.isNullOrBlank()) return name
        }
        val pid = Process.myPid()
        val cmdline = runCatching {
            File("/proc/$pid/cmdline")
                .readText(StandardCharsets.UTF_8)
                .trim('\u0000', ' ', '\n', '\r')
        }.getOrNull()
        if (!cmdline.isNullOrBlank()) return cmdline
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? ActivityManager
        return am?.runningAppProcesses?.firstOrNull { it.pid == pid }
            ?.processName.orEmpty()
    }

    fun isEngineHostProcess(context: Context): Boolean =
        currentProcessName(context).endsWith(":engine_host")

    fun readLastCrashText(context: Context): String {
        return readFileTrimmed(crashLastFile(context))
    }

    internal fun canonicalCrashEngineId(engineId: String): String {
        val trimmed = engineId.trim().lowercase(Locale.ROOT)
        return when (trimmed) {
            "", "acapela" -> trimmed
            HostProtocol.ENGINE_MICROSOFT,
            "microsoft_embedded" -> "microsoft_embedded"
            else -> trimmed.replace(Regex("[^a-z0-9_.-]"), "_")
        }
    }

    fun hostCrashFileForEngine(context: Context, engineId: String): File {
        val canonical = canonicalCrashEngineId(engineId).ifBlank { "unknown" }
        return File(
            File(context.filesDir, HOST_CRASH_DIR),
            "${canonical}_crash_last.txt"
        )
    }

    fun readLastCrashTextForEngine(
        context: Context,
        engineId: String
    ): String {
        return readFileTrimmed(hostCrashFileForEngine(context, engineId))
    }

    fun readAllHostCrashFilesText(context: Context): String {
        val dir = File(context.filesDir, HOST_CRASH_DIR)
        if (!dir.isDirectory) return ""
        val files = dir.listFiles { f ->
            f.isFile && f.name.endsWith(".txt", ignoreCase = true)
        }?.sortedWith(
            compareByDescending<File> { it.lastModified() }
                .thenBy { it.name }
        ).orEmpty()
        if (files.isEmpty()) return ""
        return buildString {
            for (file in files) {
                val body = readFileTrimmed(file)
                if (body.isNotBlank()) {
                    if (isNotEmpty()) appendLine()
                    appendLine("=== files/$HOST_CRASH_DIR/${file.name} ===")
                    appendLine(body)
                }
            }
        }.trimEnd()
    }

    /**
     * كتابة تقرير انهيار Java/Kotlin غير معالَج في `:engine_host` إلى
     * `files/host_crash/host_java_<yyyyMMdd_HHmmss>.txt` مع flush و sync
     * على واصف الملف لضمان عدم فقدانه قبل استدعاء المعالج السابق.
     */
    fun writeHostJavaCrashReport(
        context: Context,
        thread: Thread,
        throwable: Throwable,
        activeEngineId: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): File? {
        val dir = File(context.filesDir, HOST_CRASH_DIR)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            .format(Date(nowMs))
        val outFile = File(dir, "host_java_${stamp}.txt")
        val content = buildHostJavaCrashText(
            context = context,
            thread = thread,
            throwable = throwable,
            activeEngineId = activeEngineId,
            nowMs = nowMs
        )
        return runCatching {
            dir.mkdirs()
            FileOutputStream(outFile, false).use { fos ->
                val writer = fos.bufferedWriter(StandardCharsets.UTF_8)
                writer.write(content)
                writer.write("\n")
                writer.flush()
                fos.flush()
                fos.fd.sync()
            }
            outFile
        }.onFailure { err ->
            Log.e(TAG, "تعذر كتابة ${outFile.name}: ${err.message}")
        }.getOrNull()
    }

    /**
     * يُبني نص تقرير انهيار Java. `Thread.id` أُهمل في Java 19 لصالح
     * `threadId()`، لكن البديل متاح في Android 36+ فقط بينما minSdk=24 —
     * فيبقى `id` الطريق الصحيح الوحيد على النطاق المدعوم، وكتم التحذير
     * هنا مقصود لا إهمال.
     */
    @Suppress("DEPRECATION")
    private fun buildHostJavaCrashText(
        context: Context,
        thread: Thread,
        throwable: Throwable,
        activeEngineId: String?,
        nowMs: Long
    ): String {
        val causes = mutableListOf<String>()
        val seen = Collections.newSetFromMap(
            IdentityHashMap<Throwable, Boolean>()
        )
        var cur: Throwable? = throwable
        var idx = 0
        while (cur != null && seen.add(cur)) {
            causes.add(
                "  cause[$idx]: ${cur.javaClass.name}: ${cur.message}"
            )
            cur = cur.cause
            idx++
        }
        val stackSw = StringWriter()
        throwable.printStackTrace(PrintWriter(stackSw))
        val stagesTail = runCatching {
            MicrosoftStagesLog.readTailLines(
                context,
                MICROSOFT_STAGE_TAIL_LINES
            )
        }.getOrDefault("")
        val engineLabel = activeEngineId?.takeIf { it.isNotBlank() } ?: "(none)"
        return buildString {
            appendLine(
                "=== انهيار Java في مضيف المحرك [${formatTime(nowMs)}] ==="
            )
            appendLine("thread: ${thread.name} (id=${thread.id})")
            appendLine("activeEngineId: $engineLabel")
            appendLine("exceptionClass: ${throwable.javaClass.name}")
            appendLine("exceptionMessage: ${throwable.message ?: "(null)"}")
            appendLine("causeChain:")
            causes.forEach { appendLine(it) }
            appendLine("stackTrace:")
            appendLine(stackSw.toString().trimEnd())
            appendLine(
                "--- آخر $MICROSOFT_STAGE_TAIL_LINES سطراً من " +
                    "files/Microsoft/ms_stages.txt ---"
            )
            if (stagesTail.isNotBlank()) {
                appendLine(stagesTail)
            } else {
                appendLine("(ملف ms_stages.txt غير موجود أو فارغ)")
            }
        }.trimEnd()
    }

    private fun readFileTrimmed(file: File): String {
        if (!file.isFile || file.length() <= 0L) return ""
        return runCatching {
            file.readText(StandardCharsets.UTF_8).trimEnd()
        }.getOrDefault("")
    }

    /**
     * التقاط انهيار `:engine_host` بدون adb من عملية التطبيق الأم:
     * يحفظ ملف Acapela التقليدي `files/Acapela/crash_last.txt` كما هو،
     * وعند تمرير معرف محرك يحفظ تقريراً مفصلاً للمحرك في
     * `files/host_crash/<engineId>_crash_last.txt`.
     */
    fun captureAndSaveDeadHostCrash(
        context: Context,
        deadPidHint: Int = -1,
        exitInfoHint: HostExitInfo? = null,
        engineId: String = ""
    ): String? {
        if (isEngineHostProcess(context)) return null
        val exitInfo = exitInfoHint ?: collectExitInfo(context)
        val deadPid = exitInfo.pid.takeIf { it > 0 } ?: deadPidHint
        val nowMs = exitInfo.timestamp.takeIf { it > 0L }
            ?: System.currentTimeMillis()

        val logcatLines = readDeadHostLogcatLines(deadPid)
        var fields = extractDeadPidCrashFields(logcatLines, deadPid)
        if (fields == null && exitInfo.trace.isNotBlank()) {
            fields = extractDeadPidCrashFields(
                exitInfo.trace.lines(),
                deadPid
            )
        }
        val legacySummary = fields?.let {
            formatLegacyDeadPidSummary(it, deadPid, nowMs)
        } ?: formatLegacyExitFallback(exitInfo, nowMs)

        val canonicalEngine = canonicalCrashEngineId(engineId)
        val shouldWriteAcapela = canonicalEngine.isBlank() ||
            canonicalEngine == "acapela"
        if (shouldWriteAcapela && !legacySummary.isNullOrBlank()) {
            writeAtomicTextFile(
                outFile = crashLastFile(context),
                content = legacySummary,
                logLabel = "crash_last.txt"
            )
        }
        if (canonicalEngine.isBlank()) {
            return legacySummary
        }

        val perEngineReport = buildPerEngineCrashReport(
            context = context,
            engineId = canonicalEngine,
            deadPid = deadPid,
            exitInfo = exitInfo,
            fields = fields,
            capturedAtMs = nowMs
        )
        val perEngineFile = hostCrashFileForEngine(context, canonicalEngine)
        writeAtomicTextFile(
            outFile = perEngineFile,
            content = perEngineReport,
            logLabel = perEngineFile.name
        )
        return if (canonicalEngine == "acapela") {
            legacySummary ?: perEngineReport
        } else {
            perEngineReport
        }
    }

    private fun writeAtomicTextFile(
        outFile: File,
        content: String,
        logLabel: String
    ) {
        runCatching {
            outFile.parentFile?.mkdirs()
            val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
            tmp.writeText(content + "\n", StandardCharsets.UTF_8)
            if (!tmp.renameTo(outFile)) {
                outFile.writeText(content + "\n", StandardCharsets.UTF_8)
                tmp.delete()
            }
            Log.e(TAG, "حُفظ تقرير انهيار المضيف في ${outFile.absolutePath}")
        }.onFailure { t ->
            Log.w(TAG, "تعذر حفظ $logLabel: ${t.message}")
        }
    }

    private fun formatLegacyExitFallback(
        exitInfo: HostExitInfo,
        nowMs: Long
    ): String? {
        if (!exitInfo.found || exitInfo.reasonCode !in setOf(2, 4, 5)) {
            return null
        }
        return buildString {
            appendLine(
                "=== انهيار المضيف (:engine_host pid=${exitInfo.pid}) " +
                    "[${formatTime(nowMs)}] ==="
            )
            appendLine("سبب الخروج: ${exitInfo.reasonString}")
            appendLine("الإشارة: ${exitInfo.statusString}")
            if (exitInfo.description.isNotBlank()) {
                appendLine("الوصف: ${exitInfo.description}")
            }
            appendLine(
                "لم يظهر Fatal signal أو Abort message في " +
                    "logcat للـ pid ${exitInfo.pid}."
            )
        }.trimEnd()
    }

    fun readDeadHostLogcatLines(deadPid: Int): List<String> {
        logcatReaderOverrideForTesting?.let { reader ->
            return runCatching { reader(deadPid) }.getOrDefault(emptyList())
        }
        val combined = mutableListOf<String>()
        if (deadPid > 0) {
            combined += execLogcatCommand(
                arrayOf(
                    "logcat", "-d", "--pid=$deadPid",
                    "-v", "threadtime", "-t", "500"
                )
            )
        }
        combined += execLogcatCommand(
            arrayOf("logcat", "-d", "-v", "threadtime", "-t", "2500")
        )
        return combined
    }

    private fun execLogcatCommand(cmd: Array<String>): List<String> {
        return runCatching {
            val proc = Runtime.getRuntime().exec(cmd)
            val lines = proc.inputStream
                .bufferedReader(StandardCharsets.UTF_8)
                .readLines()
            val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proc.waitFor(3L, TimeUnit.SECONDS)
            } else {
                proc.waitFor()
                true
            }
            if (!finished) {
                runCatching { proc.destroyForcibly() }
            }
            lines
        }.getOrDefault(emptyList())
    }

    private data class DeadPidCrashFields(
        val fatalSignalLine: String?,
        val abortMessageLine: String?,
        val backtraceLines: List<String>,
        val fatalExceptionLines: List<String> = emptyList()
    )

    internal fun extractDeadPidCrashReport(
        lines: List<String>,
        deadPid: Int,
        capturedAtMs: Long = System.currentTimeMillis()
    ): String? {
        val fields = extractDeadPidCrashFields(lines, deadPid) ?: return null
        return formatLegacyDeadPidSummary(fields, deadPid, capturedAtMs)
    }

    private fun extractDeadPidCrashFields(
        lines: List<String>,
        deadPid: Int
    ): DeadPidCrashFields? {
        if (lines.isEmpty()) return null
        val pidRegex = if (deadPid > 0) {
            Regex("""(?i)\bpid\s*:?\s*$deadPid\b""")
        } else {
            null
        }
        val backtraceFrameRegex = Regex("""#\d{2}\s+""")

        fun matchesDeadPid(line: String): Boolean {
            if (deadPid <= 0) {
                return line.contains(":engine_host")
            }
            val headerPid =
                AcapelaVoiceDiagnostics.extractPidFromLogcatLine(line)
            return headerPid == deadPid ||
                pidRegex?.containsMatchIn(line) == true
        }

        // تجميع كتل الانهيار (*** *** ***) مع سطر Fatal signal يسبقها
        val blocks = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        for (idx in lines.indices) {
            val line = lines[idx]
            if (line.contains("*** *** ***")) {
                if (current.isNotEmpty()) {
                    blocks += current
                    current = mutableListOf()
                }
                val startBack = maxOf(0, idx - 10)
                for (j in startBack until idx) {
                    val prev = lines[j]
                    if (prev.contains("Fatal signal", ignoreCase = true) &&
                        (deadPid <= 0 || matchesDeadPid(prev))
                    ) {
                        current.add(prev)
                    }
                }
                current.add(line)
            } else if (current.isNotEmpty()) {
                val lower = line.lowercase(Locale.ROOT)
                val isSectionEnd = lower.contains("tombstone written") ||
                    (current.size > 200)
                current.add(line)
                if (isSectionEnd) {
                    blocks += current
                    current = mutableListOf()
                }
            }
        }
        if (current.isNotEmpty()) {
            blocks += current
        }

        val matchingBlock = blocks.lastOrNull { block ->
            block.any { matchesDeadPid(it) }
        }
        val scopeLines = matchingBlock ?: lines.filter { line ->
            val low = line.lowercase(Locale.ROOT)
            val isCrashLine = low.contains("fatal signal") ||
                low.contains("abort message") ||
                low.contains("backtrace:") ||
                backtraceFrameRegex.containsMatchIn(line) ||
                low.contains("signal ")
            isCrashLine && matchesDeadPid(line)
        }
        val fatalExceptionLines = extractDeadPidJavaCrashLines(
            lines = lines,
            matchesDeadPid = ::matchesDeadPid
        )
        if (scopeLines.isEmpty() && fatalExceptionLines.isEmpty()) {
            return null
        }

        val fatalSignalLine = scopeLines.firstOrNull { line ->
            line.contains("Fatal signal", ignoreCase = true) ||
                Regex("""(?i)\bsignal\s+\d+\s*\(SIG""")
                    .containsMatchIn(line)
        }?.let { redactCrashLine(it) }

        val abortMessageLine = scopeLines.firstOrNull { line ->
            line.contains("Abort message", ignoreCase = true)
        }?.let { redactCrashLine(it) }

        val backtraceHeaderIdx = scopeLines.indexOfFirst { line ->
            line.contains("backtrace:", ignoreCase = true)
        }
        val frameStart = if (backtraceHeaderIdx >= 0) {
            backtraceHeaderIdx + 1
        } else {
            scopeLines.indexOfFirst { line ->
                backtraceFrameRegex.containsMatchIn(line)
            }
        }
        val backtraceLines = mutableListOf<String>()
        if (frameStart in scopeLines.indices) {
            for (k in frameStart until scopeLines.size) {
                val candidate = scopeLines[k]
                if (candidate.contains("*** *** ***")) break
                if (backtraceFrameRegex.containsMatchIn(candidate)) {
                    backtraceLines.add(redactCrashLine(candidate))
                    if (backtraceLines.size >= MAX_BACKTRACE_LINES) break
                } else if (backtraceLines.isNotEmpty()) {
                    break
                }
            }
        }

        if (fatalSignalLine == null &&
            abortMessageLine == null &&
            backtraceLines.isEmpty() &&
            fatalExceptionLines.isEmpty()
        ) {
            return null
        }

        return DeadPidCrashFields(
            fatalSignalLine = fatalSignalLine,
            abortMessageLine = abortMessageLine,
            backtraceLines = backtraceLines,
            fatalExceptionLines = fatalExceptionLines
        )
    }

    private fun extractDeadPidJavaCrashLines(
        lines: List<String>,
        matchesDeadPid: (String) -> Boolean
    ): List<String> {
        val matchingIndices = mutableListOf<Int>()
        for (idx in lines.indices) {
            val line = lines[idx]
            val isJavaCrash = line.contains(
                "FATAL EXCEPTION",
                ignoreCase = true
            ) || line.contains("AndroidRuntime", ignoreCase = true)
            if (isJavaCrash && matchesDeadPid(line)) {
                matchingIndices.add(idx)
            }
        }
        if (matchingIndices.isEmpty()) return emptyList()
        val fatalStartPos = matchingIndices.indexOfLast { idx ->
            lines[idx].contains("FATAL EXCEPTION", ignoreCase = true)
        }
        val slice = if (fatalStartPos >= 0) {
            matchingIndices.subList(fatalStartPos, matchingIndices.size)
        } else {
            matchingIndices
        }
        val collected = mutableListOf<String>()
        for (idx in slice) {
            val cleaned = redactCrashLine(lines[idx])
            if (cleaned.isNotEmpty()) {
                collected.add(cleaned)
                if (collected.size >= MAX_JAVA_STACK_LINES) break
            }
        }
        return collected
    }

    private fun formatLegacyDeadPidSummary(
        fields: DeadPidCrashFields,
        deadPid: Int,
        capturedAtMs: Long
    ): String {
        return buildString {
            val pidLabel = if (deadPid > 0) "$deadPid" else "unknown"
            appendLine(
                "=== آخر انهيار لمضيف Acapela (:engine_host pid=$pidLabel) " +
                    "[${formatTime(capturedAtMs)}] ==="
            )
            if (fields.fatalSignalLine != null) {
                appendLine("Fatal signal: ${fields.fatalSignalLine}")
            }
            if (fields.abortMessageLine != null) {
                appendLine("Abort message: ${fields.abortMessageLine}")
            }
            if (fields.backtraceLines.isNotEmpty()) {
                appendLine(
                    "backtrace (أول ${fields.backtraceLines.size} من " +
                        "$MAX_BACKTRACE_LINES سطر):"
                )
                fields.backtraceLines.forEach { frame ->
                    appendLine("  $frame")
                }
            } else if (fields.fatalExceptionLines.isEmpty()) {
                appendLine("backtrace: (لم يظهر في السجل)")
            }
            if (fields.fatalExceptionLines.isNotEmpty()) {
                appendLine(
                    "FATAL EXCEPTION / AndroidRuntime " +
                        "(${fields.fatalExceptionLines.size} من " +
                        "$MAX_JAVA_STACK_LINES سطر):"
                )
                fields.fatalExceptionLines.forEach { line ->
                    appendLine("  $line")
                }
            }
        }.trimEnd()
    }

    private fun buildPerEngineCrashReport(
        context: Context,
        engineId: String,
        deadPid: Int,
        exitInfo: HostExitInfo,
        fields: DeadPidCrashFields?,
        capturedAtMs: Long
    ): String {
        val pidLabel = if (deadPid > 0) "$deadPid" else "unknown"
        val exitTimeLabel = if (exitInfo.timestamp > 0L) {
            "${formatTime(exitInfo.timestamp)} (${exitInfo.timestamp})"
        } else {
            "غير متوفر"
        }
        val reasonLabel = if (exitInfo.found) {
            "code=${exitInfo.reasonCode} (${exitInfo.reasonString})"
        } else {
            "غير متوفر (${exitInfo.description.ifBlank { "no exit info" }})"
        }
        val statusLabel = if (exitInfo.found) {
            "code=${exitInfo.statusCode} (${exitInfo.statusString})"
        } else {
            "غير متوفر"
        }
        val stagesTail = runCatching {
            MicrosoftStagesLog.readTailLines(
                context,
                MICROSOFT_STAGE_TAIL_LINES
            )
        }.getOrDefault("")

        return buildString {
            appendLine(
                "=== انهيار مضيف المحرك engineId=$engineId " +
                    "(pid=$pidLabel) [${formatTime(capturedAtMs)}] ==="
            )
            appendLine("engineId: $engineId")
            appendLine("deadHostPid: $pidLabel")
            appendLine("exitReason: $reasonLabel")
            appendLine("exitStatus: $statusLabel")
            appendLine(
                "exitDescription: " +
                    exitInfo.description.ifBlank { "(فارغ)" }
            )
            appendLine("exitTimestamp: $exitTimeLabel")
            appendLine(
                "Fatal signal: " +
                    (fields?.fatalSignalLine ?: "(لم يظهر في logcat)")
            )
            appendLine(
                "Abort message: " +
                    (fields?.abortMessageLine ?: "(لم يظهر في logcat)")
            )
            val bt = fields?.backtraceLines.orEmpty()
            if (bt.isNotEmpty()) {
                appendLine(
                    "backtrace (أول ${bt.size} من $MAX_BACKTRACE_LINES سطر):"
                )
                bt.forEach { frame -> appendLine("  $frame") }
            } else {
                appendLine("backtrace: (لم يظهر في السجل)")
            }
            val javaLines = fields?.fatalExceptionLines.orEmpty()
            if (javaLines.isNotEmpty()) {
                appendLine(
                    "FATAL EXCEPTION / AndroidRuntime " +
                        "(${javaLines.size} من $MAX_JAVA_STACK_LINES سطر):"
                )
                javaLines.forEach { line -> appendLine("  $line") }
            }
            appendLine(
                "--- آخر $MICROSOFT_STAGE_TAIL_LINES سطراً من " +
                    "files/Microsoft/ms_stages.txt ---"
            )
            if (stagesTail.isNotBlank()) {
                appendLine(stagesTail)
            } else {
                appendLine("(ملف ms_stages.txt غير موجود أو فارغ)")
            }
        }.trimEnd()
    }

    private fun redactCrashLine(raw: String): String {
        return SpeechTextRedactor.redactQuotedText(
            AcapelaVoiceDiagnostics.redactSensitiveText(raw)
        ).trim()
    }

    data class HostExitInfo(
        val found: Boolean,
        val pid: Int = -1,
        val reasonCode: Int = -1,
        val reasonString: String = "",
        val statusCode: Int = -1,
        val statusString: String = "",
        val description: String = "",
        val timestamp: Long = 0L,
        val trace: String = ""
    )

    fun formatReason(reason: Int): String = when (reason) {
        1 -> "REASON_EXIT_SELF (1) - خرجت العملية بنفسها"
        2 -> "REASON_SIGNALED (2) - قُتلت العملية بإشارة نظام"
        3 -> "REASON_LOW_MEMORY (3) - إنهاء لنقص الذاكرة (LMK)"
        4 -> "REASON_CRASH (4) - انهيار Java/Kotlin غير مُعالج"
        5 -> "REASON_CRASH_NATIVE (5) - انهيار أصلي C/C++ (Native Crash)"
        6 -> "REASON_ANR (6) - تجمد التطبيق وعدم الاستجابة (ANR)"
        7 -> "REASON_INITIALIZATION_FAILURE (7) - فشل تهيئة العملية"
        8 -> "REASON_PERMISSION_CHANGE (8) - تغير الأذونات"
        9 -> "REASON_EXCESSIVE_RESOURCE_USAGE (9) - إفراط في الموارد"
        10 -> "REASON_USER_REQUESTED (10) - طلب المستخدم"
        11 -> "REASON_USER_STOPPED (11) - إيقاف المستخدم"
        12 -> "REASON_DEPENDENCY_DIED (12) - موت تبعية"
        13 -> "REASON_OTHER (13) - سبب آخر"
        else -> "REASON_UNKNOWN ($reason)"
    }

    fun formatSignal(status: Int): String = when (status) {
        1 -> "1 (SIGHUP - تعليق)"
        2 -> "2 (SIGINT - مقاطعة)"
        3 -> "3 (SIGQUIT - إنهاء مع تفريغ)"
        4 -> "4 (SIGILL - تعليمة غير صالحة Illegal Instruction)"
        5 -> "5 (SIGTRAP - مصيدة تتبع Trace Trap)"
        6 -> "6 (SIGABRT - إجهاض abort())"
        7 -> "7 (SIGBUS - خطأ ناقل محاذاة Bus Error)"
        8 -> "8 (SIGFPE - استثناء نقطة عائمة)"
        9 -> "9 (SIGKILL - قتل جبري من النظام)"
        11 -> "11 (SIGSEGV - وصول غير مصرح للذاكرة Segmentation Fault)"
        13 -> "13 (SIGPIPE - انكسار الأنبوب Broken Pipe)"
        15 -> "15 (SIGTERM - إنهاء اعتيادي)"
        else -> "$status"
    }

    fun collectExitInfo(context: Context): HostExitInfo {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return HostExitInfo(
                found = false,
                description = "getHistoricalProcessExitReasons غير مدعوم " +
                    "(أقل من API 30)"
            )
        }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? ActivityManager ?: return HostExitInfo(
            found = false,
            description = "تعذر الحصول على ActivityManager"
        )

        var hostExit: ApplicationExitInfo? = null
        for (poll in 0..2) {
            val reasons = runCatching {
                am.getHistoricalProcessExitReasons(context.packageName, 0, 15)
            }.getOrNull()
            hostExit = reasons?.firstOrNull {
                it.processName.endsWith(":engine_host")
            }
            if (hostExit != null) break
            // بند 10: نبضة انتظار على إشارتها بدل SystemClock.sleep.
            AudioPathWait.awaitTick(100L)
        }

        if (hostExit == null) {
            return HostExitInfo(
                found = false,
                description = "لم يُعثر على سجل خروج لـ :engine_host في النظام"
            )
        }

        val traceStr = runCatching {
            hostExit.traceInputStream?.use { stream ->
                stream.bufferedReader(StandardCharsets.UTF_8).readText()
            }
        }.getOrNull().orEmpty()

        return HostExitInfo(
            found = true,
            pid = hostExit.pid,
            reasonCode = hostExit.reason,
            reasonString = formatReason(hostExit.reason),
            statusCode = hostExit.status,
            statusString = formatSignal(hostExit.status),
            description = hostExit.description ?: "",
            timestamp = hostExit.timestamp,
            trace = traceStr
        )
    }

    /** بند ٩: عدد أسطر stderr المُرفقة عند HOST_EOF (آخر ٢٠ سطر). */
    const val STDERR_TAIL_LINES = 20

    fun collectStderr(context: Context, exitTrace: String): String {
        val stderrFile = File(context.cacheDir, "engine_host_stderr.log")
        if (stderrFile.exists() && stderrFile.length() > 0L) {
            val lines = runCatching {
                stderrFile.readLines(StandardCharsets.UTF_8)
                    .takeLast(STDERR_TAIL_LINES)
            }.getOrNull()
            if (!lines.isNullOrEmpty()) {
                return lines.joinToString("\n")
            }
        }
        if (exitTrace.isNotBlank()) {
            val lines = exitTrace.lines().takeLast(STDERR_TAIL_LINES)
            return lines.joinToString("\n")
        }
        return "(لم يُسجّل أي نص في stderr أو traceInputStream)"
    }

    /**
     * بند ٩: سطر HOST_EOF المختصر — رمز خروج العملية المضيفة مع آخر
     * ٢٠ سطر stderr بعد تنقيتها من النص المنطوق وقيم الترخيص/التسجيل.
     * يُسجَّل قبل إعادة المحاولة بجلسة جديدة كي يبقى سبب الانهيار مرئياً
     * حتى إن نجحت المحاولة الثانية.
     */
    fun hostEofBrief(exitInfo: HostExitInfo, stderr: String): String {
        val tail = stderr.lines()
            .takeLast(STDERR_TAIL_LINES)
            .map { line ->
                SpeechTextRedactor.redactQuotedText(
                    AcapelaVoiceDiagnostics.redactSensitiveText(line)
                )
            }
        return "HOST_EOF: رمز الخروج=${exitInfo.statusCode} " +
            "(${exitInfo.statusString}) | سبب=${exitInfo.reasonCode} " +
            "(${exitInfo.reasonString}) | " +
            "stderr[${tail.size}]={${tail.joinToString(" | ")}}"
    }

    fun getArchInfo(): String {
        val is64 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Process.is64Bit()
        } else {
            false
        }
        val primary = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        val supported64 = Build.SUPPORTED_64_BIT_ABIS
            .joinToString(", ")
            .ifBlank { "لا يوجد" }
        val supported32 = Build.SUPPORTED_32_BIT_ABIS
            .joinToString(", ")
            .ifBlank { "لا يوجد" }
        return "هل تعمل بنسخة 64 بت: " +
            "${if (is64) "نعم (64-bit)" else "لا (32-bit)"}\n" +
            "  - المعمارية الأساسية للعملية: $primary\n" +
            "  - معماريات 64-بت المدعومة: $supported64\n" +
            "  - معماريات 32-بت المدعومة: $supported32\n" +
            "  - طبيعة العملية المضيفة: :engine_host خدمة محلية منبثقة " +
            "من نفس حزمة التطبيق وتعمل بنفس معمارية العملية الأم"
    }

    fun collectCrashLogcat(maxLines: Int = 300): List<String> {
        return runCatching {
            val proc = Runtime.getRuntime().exec(
                arrayOf("logcat", "-d", "-v", "time", "-t", "1500")
            )
            val lines = proc.inputStream
                .bufferedReader(StandardCharsets.UTF_8)
                .readLines()
            proc.waitFor()
            val crashKeywords = listOf(
                "crash", "tombstone", "DEBUG", "crash_dump", "libc",
                "Fatal signal", "Abort message", "SIGSEGV", "SIGABRT",
                "SIGILL", "SIGBUS", "signal 11", "signal 6", "fault addr",
                "backtrace:", "engine_host", "acattsandroid", "tts_function",
                "BABILE", "terminating with", "eb=-"
            )
            val matched = lines.filter { line ->
                crashKeywords.any { kw ->
                    line.contains(kw, ignoreCase = true)
                }
            }
            if (matched.isNotEmpty()) {
                matched.takeLast(maxLines)
            } else {
                lines.takeLast(50)
            }
        }.getOrElse { t ->
            listOf("(تعذر جمع أسطر logcat: ${t.message})")
        }
    }

    fun formatTime(timeMs: Long): String {
        if (timeMs <= 0L) return "—"
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        return sdf.format(Date(timeMs))
    }

    fun buildHostReport(
        context: Context,
        engineId: String,
        synthResult: HostResult
    ): String {
        val exitInfo = collectExitInfo(context)
        val stderrText = SpeechTextRedactor.redactQuotedText(
            collectStderr(context, exitInfo.trace)
        )
        val logcatLines = collectCrashLogcat(300).map {
            SpeechTextRedactor.redactQuotedText(it)
        }

        val connectedWallMs = EngineHostClient.hostConnectedAtWallMs
        val connectedUptimeMs = EngineHostClient.hostConnectedAtUptimeMs
        val lifetimeMs = if (exitInfo.timestamp > 0L && connectedWallMs > 0L) {
            maxOf(0L, exitInfo.timestamp - connectedWallMs)
        } else if (connectedUptimeMs > 0L) {
            maxOf(0L, SystemClock.uptimeMillis() - connectedUptimeMs)
        } else {
            0L
        }
        val lifetimeStr = if (lifetimeMs > 0L) {
            val sec = String.format(Locale.US, "%.2f", lifetimeMs / 1000.0)
            "$lifetimeMs مللي ثانية ($sec ثانية)"
        } else {
            "(غير محدد بدقة / أقل من 1ms)"
        }

        // البند ١٥: تقارير الانهيار تُعرض للمستخدم، فتُنظَّف من أي نص
        // منطوق قبل إدراجها (كان breadcrumb يحتوي text='...' كاملاً).
        val lastAcapelaCall = SpeechTextRedactor.redactQuotedText(
            runCatching {
                val f = File(context.cacheDir, "last_acapela_call.txt")
                if (f.exists()) f.readText(StandardCharsets.UTF_8).trim()
                else "(لا يوجد نداء داخلي مسجل)"
            }.getOrNull() ?: "(تعذر قراءة نداء Acapela الداخلي)"
        )

        val trialsProgress = SpeechTextRedactor.redactQuotedText(
            runCatching {
                val f = File(context.cacheDir, "acapela_trials_progress.txt")
                if (f.exists()) f.readText(StandardCharsets.UTF_8).trim()
                else ""
            }.getOrNull().orEmpty()
        )

        val sb = StringBuilder()
        sb.appendLine(
            "=== [تقرير تشخيص انهيار العملية المضيفة " +
                "HOST_EOF (إصدار 10712)] ==="
        )
        sb.appendLine("")
        sb.appendLine("1) تحديد العملية والخيط والأنبوب:")
        sb.appendLine(
            "  - العملية المضيفة (HOST Process): " +
                "com.aymankhattab.nateq:engine_host"
        )
        sb.appendLine(
            "    (المعرّفة في AndroidManifest.xml كخدمة معزولة " +
                "EmbeddedEngineHostService)"
        )
        sb.appendLine(
            "  - خيط التنفيذ (HOST Thread): خيط executor المسَمّى " +
                "'engine-host-synth'"
        )
        sb.appendLine(
            "    داخل EmbeddedEngineHostService المنفّذ لنداء " +
                "session.speak(...)"
        )
        sb.appendLine(
            "  - الأنبوب (Pipe): ParcelFileDescriptor.createPipe() في " +
                "EngineHostClient.synthesize"
        )
        sb.appendLine(
            "    * طرف القراءة (readFd): في العملية الأمامية " +
                "(خيط 'engine-host-read')"
        )
        sb.appendLine(
            "    * طرف الكتابة (writeFd): سُلِّم عبر Binder إلى " +
                ":engine_host وربط بـ PcmSink"
        )
        val codePart = synthResult.code ?: "—"
        val msgPart = synthResult.message ?: "—"
        sb.appendLine(
            "  - نتيجة التوليد: ok=${synthResult.ok} " +
                "[$codePart]: $msgPart"
        )
        sb.appendLine("")

        sb.appendLine("2) كود خروج العملية المضيفة والإشارة المنتهية بها:")
        if (exitInfo.found) {
            sb.appendLine(
                "  - سبب الخروج (Exit Reason): ${exitInfo.reasonString}"
            )
            sb.appendLine(
                "  - كود الحالة / الإشارة (Status / Signal): " +
                    exitInfo.statusString
            )
            val descPart = exitInfo.description.ifBlank { "لا يوجد" }
            sb.appendLine("  - وصف النظام (Description): $descPart")
            sb.appendLine("  - PID العملية المنهارة: ${exitInfo.pid}")
            sb.appendLine(
                "  - وقت الخروج: ${formatTime(exitInfo.timestamp)}"
            )
        } else {
            sb.appendLine("  - حالة السجل: ${exitInfo.description}")
        }
        sb.appendLine("")

        sb.appendLine("3) مدة بقاء العملية المضيفة حية:")
        sb.appendLine("  - مدة البقاء: $lifetimeStr")
        sb.appendLine(
            "  - وقت الاتصال بالمضيف: ${formatTime(connectedWallMs)}"
        )
        sb.appendLine("")

        sb.appendLine("4) معمارية التشغيل (64 بت / 32 بت):")
        sb.appendLine("  ${getArchInfo()}")
        sb.appendLine("")

        sb.appendLine("5) آخر ما كتبته العملية إلى stderr:")
        sb.appendLine(stderrText.prependIndent("  "))
        sb.appendLine("")

        sb.appendLine("6) آخر نداء أُرسل عبر الأنبوب وآخر إطار وصل:")
        sb.appendLine("  - آخر نداء أُرسل للمضيف:")
        sb.appendLine("    ${EngineHostClient.lastCallSent}")
        sb.appendLine(
            "  - وقت إرسال النداء: " +
                formatTime(EngineHostClient.lastCallSentTimeMs)
        )
        sb.appendLine(
            "  - آخر إطار وصل عبر الأنبوب: " +
                EngineHostClient.lastFrameReceived
        )
        sb.appendLine(
            "  - إجمالي الإطارات المستلمة عبر الأنبوب: " +
                EngineHostClient.framesReceivedCount
        )
        sb.appendLine("  - آخر نداء Acapela داخلي قبل الانقطاع:")
        sb.appendLine("    $lastAcapelaCall")
        if (trialsProgress.isNotBlank()) {
            sb.appendLine("  - المحاولات المسجلة قبل الانقطاع:")
            sb.appendLine(trialsProgress.prependIndent("    "))
        }
        sb.appendLine("")

        sb.appendLine(
            "7) أسطر crash و tombstone و DEBUG و libc من logcat:"
        )
        if (logcatLines.isNotEmpty()) {
            logcatLines.forEach { sb.appendLine("  $it") }
        } else {
            sb.appendLine("  (لم يُعثر على أسطر مطابقة في logcat)")
        }

        return sb.toString()
    }
}
