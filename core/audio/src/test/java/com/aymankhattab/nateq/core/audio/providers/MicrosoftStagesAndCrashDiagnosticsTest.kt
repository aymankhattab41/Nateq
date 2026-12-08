package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.enginehost.EmbeddedEngineHostService
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import com.aymankhattab.nateq.core.audio.enginehost.HostCrashDiagnostics
import com.aymankhattab.nateq.core.audio.enginehost.HostEngineSession
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.enginehost.HostResult
import com.aymankhattab.nateq.core.audio.enginehost.IEmbeddedEngineHost
import com.aymankhattab.nateq.core.audio.enginehost.PcmSink
import com.aymankhattab.nateq.core.audio.enginehost.SpeakRequest
import android.os.ParcelFileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class MicrosoftStagesAndCrashDiagnosticsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        MicrosoftStagesLog.resetForTesting(context)
        NeuralEngineProvider.nativeLibraryLoaderForTesting = null
        NeuralEngineProvider.setTestStatusOverride(null)
        NeuralEngineProvider.resetCache()
        NeuralEngineStorage.baseDir(context).deleteRecursively()
        HostCrashDiagnostics.processNameOverrideForTesting =
            "com.aymankhattab.nateq"
        HostCrashDiagnostics.logcatReaderOverrideForTesting = null
        File(context.filesDir, "host_crash").deleteRecursively()
        File(context.filesDir, "Acapela").deleteRecursively()
        File(context.filesDir, "Microsoft").deleteRecursively()
        HostProtocol.clearMarker(
            context.filesDir,
            HostProtocol.ENGINE_MICROSOFT
        )
    }

    @After
    fun tearDown() {
        MicrosoftStagesLog.resetForTesting(context)
        NeuralEngineProvider.nativeLibraryLoaderForTesting = null
        NeuralEngineProvider.setTestStatusOverride(null)
        NeuralEngineProvider.resetCache()
        NeuralEngineStorage.baseDir(context).deleteRecursively()
        HostCrashDiagnostics.processNameOverrideForTesting = null
        HostCrashDiagnostics.logcatReaderOverrideForTesting = null
        File(context.filesDir, "host_crash").deleteRecursively()
        File(context.filesDir, "Acapela").deleteRecursively()
        File(context.filesDir, "Microsoft").deleteRecursively()
        HostProtocol.clearMarker(
            context.filesDir,
            HostProtocol.ENGINE_MICROSOFT
        )
        EngineHostClient.endActiveCall("acapela")
    }

    @Test
    fun stagesLog_writesWithFlush_andReadsLastStageAndTail() {
        for (i in 1..120) {
            MicrosoftStagesLog.recordStage(context, "stage_$i")
        }
        MicrosoftStagesLog.recordLoadedLibrary(
            context,
            "libSample.so",
            "/data/app/libSample.so"
        )

        val file = MicrosoftStagesLog.stagesFile(context)
        assertTrue(file.isFile)
        assertEquals("stage_120", MicrosoftStagesLog.readLastStageName(context))

        val tail100 = MicrosoftStagesLog.readTailLines(context, 100).lines()
        assertEquals(100, tail100.size)
        assertFalse(tail100.any { it.endsWith("| stage_1") })
        assertTrue(tail100.any { it.contains("stage_120") })
        assertTrue(tail100.last().contains("LOADED_LIBS_ORDER:"))
    }

    @Test
    fun loadMicrosoftNativeLibs_loadsExactFourLibsInOrder_independently() {
        val libDir = NeuralEngineStorage.nativeLibDir(context).apply {
            mkdirs()
        }
        for (lib in NeuralEngineProvider.MICROSOFT_NATIVE_LIBS_ORDER) {
            File(libDir, lib).writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
        }

        val attemptedPaths = mutableListOf<String>()
        NeuralEngineProvider.nativeLibraryLoaderForTesting = { fullPath ->
            attemptedPaths += fullPath
            if (fullPath.endsWith("embedded.tts.runtime.so")) {
                throw UnsatisfiedLinkError("simulated runtime load error")
            }
        }

        NeuralEngineProvider.loadMicrosoftNativeLibs(context)

        val expectedOrder = listOf(
            "libMicrosoft.CognitiveServices.Speech.core.so",
            "libMicrosoft.CognitiveServices.Speech.extension." +
                "embedded.tts.runtime.so",
            "libMicrosoft.CognitiveServices.Speech.extension.onnxruntime.so",
            "libMicrosoft.CognitiveServices.Speech.java.bindings.so"
        )
        assertEquals(expectedOrder, attemptedPaths.map { File(it).name })

        val stagesText = MicrosoftStagesLog.stagesFile(context)
            .readText(StandardCharsets.UTF_8)
        assertTrue(
            stagesText.contains("before System.load ${expectedOrder[0]}")
        )
        assertTrue(
            stagesText.contains("after System.load ok ${expectedOrder[0]}")
        )
        assertTrue(
            stagesText.contains("after System.load failed ${expectedOrder[1]}")
        )
        assertTrue(
            stagesText.contains("after System.load ok ${expectedOrder[3]}")
        )
        assertTrue(stagesText.contains("LOADED_LIBS_ORDER:"))
        val loadedLine = stagesText.lines().last {
            it.contains("LOADED_LIBS_ORDER:")
        }
        assertTrue(loadedLine.contains(File(libDir, expectedOrder[0]).path))
        assertFalse(loadedLine.contains(expectedOrder[1]))
        assertTrue(loadedLine.contains(File(libDir, expectedOrder[2]).path))
        assertTrue(loadedLine.contains(File(libDir, expectedOrder[3]).path))
    }

    @Test
    fun captureDeadHostCrash_writesPerEngineMicrosoftFile_keepsAcapelaIntact() {
        val acapelaFile = HostCrashDiagnostics.crashLastFile(context)
        acapelaFile.parentFile?.mkdirs()
        acapelaFile.writeText(
            "ORIGINAL_ACAPELA_CRASH\n",
            StandardCharsets.UTF_8
        )

        for (i in 1..25) {
            MicrosoftStagesLog.recordStage(context, "ms_stage_$i")
        }

        val deadPid = 55110
        val fakeLogcat = buildList {
            add(
                "12-08 18:10:01.100 55110 55110 F libc    : " +
                    "Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) " +
                    "in tid 55110"
            )
            add(
                "12-08 18:10:01.101 55110 55110 F DEBUG   : " +
                    "Abort message: 'onnxruntime failed init'"
            )
            add(
                "12-08 18:10:01.102 55110 55110 F DEBUG   : backtrace:"
            )
            for (i in 0 until 20) {
                val hex = "%02d".format(i)
                add(
                    "12-08 18:10:01.103 55110 55110 F DEBUG   : " +
                        "#$hex pc 000010$hex /lib/libMicrosoft.so"
                )
            }
        }
        HostCrashDiagnostics.logcatReaderOverrideForTesting = { fakeLogcat }

        val exitInfo = HostCrashDiagnostics.HostExitInfo(
            found = true,
            pid = deadPid,
            reasonCode = 5,
            reasonString = "REASON_CRASH_NATIVE (5)",
            statusCode = 6,
            statusString = "6 (SIGABRT)",
            description = "native signal abort",
            timestamp = 1_700_000_000_000L
        )
        val report = HostCrashDiagnostics.captureAndSaveDeadHostCrash(
            context = context,
            deadPidHint = deadPid,
            exitInfoHint = exitInfo,
            engineId = HostProtocol.ENGINE_MICROSOFT
        )
        assertNotNull(report)

        val msCrashFile = HostCrashDiagnostics.hostCrashFileForEngine(
            context,
            "microsoft_embedded"
        )
        assertEquals(
            File(
                context.filesDir,
                "host_crash/microsoft_embedded_crash_last.txt"
            ).absolutePath,
            msCrashFile.absolutePath
        )
        assertTrue(msCrashFile.isFile)
        val saved = msCrashFile.readText(StandardCharsets.UTF_8)
        assertTrue(saved.contains("engineId: microsoft_embedded"))
        assertTrue(saved.contains("deadHostPid: $deadPid"))
        assertTrue(saved.contains("REASON_CRASH_NATIVE (5)"))
        assertTrue(saved.contains("6 (SIGABRT)"))
        assertTrue(saved.contains("native signal abort"))
        assertTrue(saved.contains("1700000000000"))
        assertTrue(saved.contains("Fatal signal 6 (SIGABRT)"))
        assertTrue(saved.contains("Abort message: 'onnxruntime failed init'"))
        for (i in 0..14) {
            assertTrue(saved.contains("#%02d pc".format(i)))
        }
        assertFalse(saved.contains("#15 pc"))
        assertTrue(saved.contains("ms_stage_6"))
        assertTrue(saved.contains("ms_stage_25"))
        assertFalse(saved.contains("ms_stage_5\n"))

        // ملف Acapela لم يُمس أو يتغير
        assertEquals(
            "ORIGINAL_ACAPELA_CRASH\n",
            acapelaFile.readText(StandardCharsets.UTF_8)
        )
    }

    @Test
    fun hostServiceInit_writesMarkerBeforeSessionForWithLastStage() {
        MicrosoftStagesLog.recordStage(context, "before_last_known_stage")
        val controller = Robolectric.buildService(
            EmbeddedEngineHostService::class.java
        ).create()
        val service = controller.get()
        try {
            val binder = IEmbeddedEngineHost.Stub.asInterface(
                service.onBind(null)
            )
            var markerDuringSessionFor = ""
            MicrosoftStagesLog.onStageRecordedForTesting = { stage ->
                if (stage == "before NeuralEngineProvider.createSession") {
                    markerDuringSessionFor = HostProtocol.readMarker(
                        service.filesDir,
                        HostProtocol.ENGINE_MICROSOFT
                    )
                }
            }
            binder.init(HostProtocol.ENGINE_MICROSOFT, "/tmp/ms_voice", false)
            assertTrue(markerDuringSessionFor.contains("phase=sessionFor"))
            assertTrue(
                markerDuringSessionFor.contains(
                    "lastStage=before_last_known_stage"
                )
            )
            assertFalse(
                HostProtocol.hasMarker(
                    service.filesDir,
                    HostProtocol.ENGINE_MICROSOFT
                )
            )

            // محاكاة الجلسة المثبتة والتحقق من خلو synthesize من أي marker
            val sessionsField = EmbeddedEngineHostService::class.java
                .getDeclaredField("sessions")
            sessionsField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val sessions = sessionsField.get(service)
                as ConcurrentHashMap<String, HostEngineSession>
            val speakRan = CountDownLatch(1)
            var markerDuringSpeak = true
            sessions[HostProtocol.ENGINE_MICROSOFT] = object :
                HostEngineSession {
                override fun init(dataDir: String): HostResult =
                    HostResult(ok = true)

                override suspend fun speak(
                    req: SpeakRequest,
                    sink: PcmSink,
                    cancelled: AtomicBoolean
                ): HostResult {
                    markerDuringSpeak = HostProtocol.hasMarker(
                        service.filesDir,
                        HostProtocol.ENGINE_MICROSOFT
                    )
                    sink.writeHeader(24000, 1)
                    sink.end(0, "", "")
                    speakRan.countDown()
                    return HostResult(ok = true)
                }

                override fun stop() = Unit
                override fun shutdown() = Unit
            }

            val pipe = ParcelFileDescriptor.createPipe()
            try {
                binder.synthesize(
                    HostProtocol.ENGINE_MICROSOFT,
                    "Abdullah",
                    "مرحبا",
                    1.0f,
                    1.0f,
                    1.0f,
                    pipe[1]
                )
                assertTrue(speakRan.await(3L, TimeUnit.SECONDS))
            } finally {
                runCatching { pipe[0].close() }
                runCatching { pipe[1].close() }
            }
            assertFalse(markerDuringSpeak)
            assertFalse(
                HostProtocol.hasMarker(
                    service.filesDir,
                    HostProtocol.ENGINE_MICROSOFT
                )
            )
        } finally {
            MicrosoftStagesLog.onStageRecordedForTesting = null
            controller.destroy()
        }
    }

    @Test
    fun catalogCompare_detectsSizeMismatchesWithoutDeletingOrRewriting() {
        val msBase = File(context.cacheDir, "ms_catalog_check").apply {
            mkdirs()
        }
        try {
            val abdullahDir = File(msBase, "Abdullah-ar-OMi23ekscc.wwk").apply {
                mkdirs()
            }
            val iniFile = File(abdullahDir, "3073.INI").apply {
                writeBytes(ByteArray(833))
            }
            val versionFile = File(abdullahDir, "version.txt").apply {
                writeText("bad")
            }

            val mismatches = MicrosoftModelCatalog.compareVoiceFilesWithCatalog(
                context = context,
                baseDirOverride = msBase,
                saveReport = true
            )
            val versionMismatch = mismatches.firstOrNull {
                it.fileName.endsWith("version.txt")
            }
            assertNotNull(versionMismatch)
            assertEquals(11L, versionMismatch!!.expectedBytes)
            assertEquals(3L, versionMismatch.actualBytes)
            assertFalse(mismatches.any { it.fileName.endsWith("3073.INI") })

            val report = MicrosoftModelCatalog.formatCatalogSizeMismatches(
                mismatches
            )
            assertTrue(report.contains("version.txt"))
            assertTrue(report.contains("11 بايت"))
            assertTrue(report.contains("3 بايت"))

            // التحقق الصارم من عدم حذف أو تعديل أي ملف
            assertTrue(iniFile.isFile)
            assertEquals(833L, iniFile.length())
            assertTrue(versionFile.isFile)
            assertEquals("bad", versionFile.readText(StandardCharsets.UTF_8))
        } finally {
            msBase.deleteRecursively()
        }
    }

    @Test
    fun restartHostProcess_refusesWhenAnyEngineHasActiveCall() = runBlocking {
        EngineHostClient.beginActiveCall(HostProtocol.ENGINE_ACAPELA)
        try {
            val allowed = EngineHostClient.restartHostProcess(
                context,
                HostProtocol.ENGINE_MICROSOFT
            )
            assertFalse(allowed)
        } finally {
            EngineHostClient.endActiveCall(HostProtocol.ENGINE_ACAPELA)
        }
    }
}
