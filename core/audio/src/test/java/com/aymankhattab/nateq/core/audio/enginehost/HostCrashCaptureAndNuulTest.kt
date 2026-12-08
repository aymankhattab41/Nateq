package com.aymankhattab.nateq.core.audio.enginehost

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaSalmaRepairer
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceDiagnostics
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceImporter
import com.aymankhattab.nateq.core.audio.providers.EmbeddedStorage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class HostCrashCaptureAndNuulTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        HostCrashDiagnostics.processNameOverrideForTesting =
            "com.aymankhattab.nateq"
        HostCrashDiagnostics.logcatReaderOverrideForTesting = null
        HostCrashDiagnostics.crashLastFile(context).delete()
    }

    @After
    fun tearDown() {
        HostCrashDiagnostics.processNameOverrideForTesting = null
        HostCrashDiagnostics.logcatReaderOverrideForTesting = null
        HostCrashDiagnostics.crashLastFile(context).delete()
        File(context.filesDir, "Acapela").deleteRecursively()
        File(
            context.cacheDir,
            AcapelaVoiceDiagnostics.ACAPELA_FULL_DIAGNOSTIC_FILE
        ).delete()
    }

    @Test
    fun captureDeadHostCrash_runsOnlyInAppProcess_savesAndPrints15Frames() {
        val deadPid = 24680
        val fakeLogcat = buildList {
            add(
                "12-08 16:40:10.100 11111 11111 F DEBUG   : " +
                    "*** *** *** *** *** *** *** *** *** *** *** ***"
            )
            add(
                "12-08 16:40:10.101 11111 11111 F DEBUG   : " +
                    "pid: 99999, tid: 99999 >>> com.other.app <<<"
            )
            add(
                "12-08 16:40:10.102 11111 11111 F DEBUG   : " +
                    "Abort message: 'WRONG_PROCESS_ABORT'"
            )
            add(
                "12-08 16:40:12.300 24680 24711 F libc    : " +
                    "Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), " +
                    "fault addr 0x18 in tid 24711 (engine-host-sy), " +
                    "pid 24680 (engine_host)"
            )
            add(
                "12-08 16:40:12.320 24800 24800 F DEBUG   : " +
                    "*** *** *** *** *** *** *** *** *** *** *** ***"
            )
            add(
                "12-08 16:40:12.321 24800 24800 F DEBUG   : " +
                    "pid: 24680, tid: 24711, name: engine-host-sy " +
                    ">>> com.aymankhattab.nateq:engine_host <<<"
            )
            add(
                "12-08 16:40:12.322 24800 24800 F DEBUG   : " +
                    "Abort message: 'acatts native assert failed'"
            )
            add(
                "12-08 16:40:12.323 24800 24800 F DEBUG   : backtrace:"
            )
            for (idx in 0 until 20) {
                val frame = "#%02d pc 0000%04x /lib/libttsacatts.so".format(
                    idx, idx * 16
                )
                add("12-08 16:40:12.324 24800 24800 F DEBUG   :       $frame")
            }
        }
        HostCrashDiagnostics.logcatReaderOverrideForTesting = { fakeLogcat }

        // داخل :engine_host ممنوع الالتقاط تماماً
        HostCrashDiagnostics.processNameOverrideForTesting =
            "com.aymankhattab.nateq:engine_host"
        val fromHostProc = HostCrashDiagnostics.captureAndSaveDeadHostCrash(
            context = context,
            deadPidHint = deadPid
        )
        assertNull(fromHostProc)
        assertFalse(HostCrashDiagnostics.crashLastFile(context).exists())

        // في عملية التطبيق يلتقط ويحفظ في files/Acapela/crash_last.txt
        HostCrashDiagnostics.processNameOverrideForTesting =
            "com.aymankhattab.nateq"
        val captured = HostCrashDiagnostics.captureAndSaveDeadHostCrash(
            context = context,
            deadPidHint = deadPid
        )
        assertNotNull(captured)
        val savedFile = HostCrashDiagnostics.crashLastFile(context)
        assertTrue(savedFile.isFile)
        assertEquals(
            File(context.filesDir, "Acapela/crash_last.txt").absolutePath,
            savedFile.absolutePath
        )
        val savedText = savedFile.readText(StandardCharsets.UTF_8).trimEnd()
        assertEquals(captured, savedText)
        assertTrue(savedText.contains("Fatal signal 11 (SIGSEGV)"))
        assertTrue(
            savedText.contains("Abort message: 'acatts native assert failed'")
        )
        assertFalse(savedText.contains("WRONG_PROCESS_ABORT"))
        for (i in 0..14) {
            assertTrue(savedText.contains("#%02d pc".format(i)))
        }
        assertFalse(savedText.contains("#15 pc"))
        assertFalse(savedText.contains("#19 pc"))

        // نفس النص يظهر في تقرير شاشة تشخيص Acapela
        val fullReport = AcapelaVoiceDiagnostics.buildAcapelaFullReport(context)
        assertTrue(fullReport.contains(savedText))
    }

    @Test
    fun salmaNuulFileSize_isPrintedWithExpected1215248_andNeverDeleted() {
        val acapelaDir = EmbeddedStorage.baseDir(
            context,
            EmbeddedStorage.Engine.ACAPELA
        )
        val salmaLf = File(acapelaDir, "Salma/salma_lf").apply { mkdirs() }
        val nuulFile = File(salmaLf, "salma_22k_lf.bvcu.nuul216vqfp").apply {
            writeBytes(ByteArray(1_215_248))
        }

        val line =
            AcapelaVoiceDiagnostics.formatSalmaNuulFileSizeReport(context)
        assertTrue(line.contains("salma_22k_lf.bvcu.nuul216vqfp"))
        assertTrue(line.contains("1,215,248 بايت"))
        assertTrue(line.contains("مطابق"))
        assertTrue(nuulFile.isFile)
        assertEquals(1_215_248L, nuulFile.length())

        val fullReport = AcapelaVoiceDiagnostics.buildAcapelaFullReport(context)
        assertTrue(fullReport.contains("1,215,248 بايت"))

        // وجود شجرة مكررة مع ملف nuul لا يحذفه إذا كان المجلد الهدف أفرغ
        val acapelaRoot = File(acapelaDir, "voice/acapela").apply { mkdirs() }
        val dupDir = File(acapelaRoot, "dup_salma").apply { mkdirs() }
        val dupNuul = File(dupDir, "salma_22k_lf.bvcu.nuul216vqfp").apply {
            writeBytes(ByteArray(1_215_248))
        }
        val emptyKeeper = File(acapelaRoot, "keeper_salma").apply { mkdirs() }
        File(emptyKeeper, "ar_sa_hd_salma_22k_lf.bvcu").writeBytes(ByteArray(4))
        AcapelaSalmaRepairer.deduplicateSalmaTrees(acapelaRoot)
        assertTrue("ممنوع حذف salma_22k_lf.bvcu.nuul216vqfp", dupNuul.isFile)
        assertTrue("ممنوع حذف ملف سلمى الأصلي", nuulFile.isFile)
    }

    @Test
    fun licenseFileWrite_remainsDisabledLike106208() {
        val voiceDir = File(context.cacheDir, "lic_disabled_check").apply {
            mkdirs()
        }
        try {
            val ini = File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.ini").apply {
                writeText("VOICE \"Salma\"\n")
            }
            val hex = File(voiceDir, "0x00169729").apply {
                writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            val outcome =
                AcapelaVoiceImporter.ensureEngineLicenseFileWithReport(
                    voiceDir = voiceDir,
                    iniFile = ini,
                    licenseFile = hex,
                    voiceLabel = "Salma",
                    overwriteExisting = true
                )
            assertFalse(outcome.writeOk)
            assertFalse(outcome.existsAfter)
            assertEquals("license_file_write_disabled", outcome.reason)
            assertFalse(
                File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.lic").exists()
            )
        } finally {
            voiceDir.deleteRecursively()
        }
    }
}
