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
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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
        NeuralEngineStorage.optimizedDexDir(context).deleteRecursively()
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
        NeuralEngineStorage.optimizedDexDir(context).deleteRecursively()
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
    fun loadMicrosoftNativeLibs_loadsFiveRequiredFirst_thenOptionalNonFatal() {
        val libDir = NeuralEngineStorage.nativeLibDir(context).apply {
            mkdirs()
        }
        val expectedOrder = listOf(
            "libMicrosoft.CognitiveServices.Speech.core.so",
            "libMicrosoft.CognitiveServices.Speech.extension.onnxruntime.so",
            "libMicrosoft.CognitiveServices.Speech.extension." +
                "embedded.tts.runtime.so",
            "libMicrosoft.CognitiveServices.Speech.extension." +
                "embedded.tts.so",
            "libMicrosoft.CognitiveServices.Speech.java.bindings.so",
            "libMicrosoft.CognitiveServices.Speech.extension.codec.so",
            "libMicrosoft.CognitiveServices.Speech.extension.silk_codec.so",
            "libMicrosoft.CognitiveServices.Speech.extension.audio.sys.so",
            "libMicrosoft.CognitiveServices.Speech.extension.telemetry.so",
            "libMicrosoft.CognitiveServices.Speech.extension.zcustom.so"
        )
        // تخطي silk_codec.so وإفشال codec.so اختيارياً مع وجود zcustom.so
        for (lib in expectedOrder) {
            if (!lib.endsWith("silk_codec.so")) {
                File(libDir, lib).writeBytes(
                    byteArrayOf(0x7F, 0x45, 0x4C, 0x46)
                )
            }
        }

        val attemptedPaths = mutableListOf<String>()
        val optErr = "dlopen failed: optional symbol missing"
        NeuralEngineProvider.nativeLibraryLoaderForTesting = { fullPath ->
            attemptedPaths += fullPath
            if (fullPath.endsWith("extension.codec.so")) {
                throw UnsatisfiedLinkError(optErr)
            }
        }

        val firstRes = NeuralEngineProvider.loadMicrosoftNativeLibs(context)
        assertEquals(NativeLibLoadResult.Success, firstRes)

        val expectedLoaded = expectedOrder.filterNot {
            it.endsWith("silk_codec.so")
        }
        assertEquals(expectedLoaded, attemptedPaths.map { File(it).name })

        // منع إعادة محاولة تحميل المكتبة نفسها في العملية
        val callsBeforeRetry = attemptedPaths.size
        val secondRes = NeuralEngineProvider.loadMicrosoftNativeLibs(context)
        assertEquals(NativeLibLoadResult.Success, secondRes)
        assertEquals(callsBeforeRetry, attemptedPaths.size)

        val stagesText = MicrosoftStagesLog.stagesFile(context)
            .readText(StandardCharsets.UTF_8)
        assertTrue(stagesText.contains("optional System.load failed"))
        assertTrue(stagesText.contains(optErr))
        val orderLine =
            MicrosoftStagesLog.readLatestLoadedLibsOrderLine(context)
        assertTrue(orderLine.contains("core.so (مطلوبة/محمّلة"))
        assertTrue(
            orderLine.contains("extension.codec.so (اختيارية/فشلت: $optErr")
        )
        assertTrue(
            orderLine.contains("silk_codec.so (غير موجودة/تم تخطيها)")
        )
        assertTrue(orderLine.contains("extension.zcustom.so (اختيارية/محمّلة"))
    }

    @Test
    fun hostInit_returnsNativeLibLoadFailed_andSkipsCreateSessionOnDlopenErr() {
        val libDir = NeuralEngineStorage.nativeLibDir(context).apply {
            mkdirs()
        }
        val core = "libMicrosoft.CognitiveServices.Speech.core.so"
        val onnx =
            "libMicrosoft.CognitiveServices.Speech.extension.onnxruntime.so"
        val runtime = "libMicrosoft.CognitiveServices.Speech.extension." +
            "embedded.tts.runtime.so"
        File(libDir, core).writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
        File(libDir, onnx).writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
        File(libDir, runtime).writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
        NeuralEngineProvider.setTestStatusOverride(NeuralEngineStatus.Available)
        NeuralEngineProvider.canLoadFactoryOverrideForTesting = { true }

        val dlopenMsg = "dlopen failed: library \"libonnx.so\" not found"
        NeuralEngineProvider.nativeLibraryLoaderForTesting = { fullPath ->
            if (fullPath.endsWith("onnxruntime.so")) {
                throw UnsatisfiedLinkError(dlopenMsg)
            }
        }

        val controller = Robolectric.buildService(
            EmbeddedEngineHostService::class.java
        ).create()
        try {
            val binder = IEmbeddedEngineHost.Stub.asInterface(
                controller.get().onBind(null)
            )
            val raw = binder.init(
                HostProtocol.ENGINE_MICROSOFT,
                "/tmp/ms_voice",
                false
            )
            val parsed = HostProtocol.decodeResult(raw)
            assertFalse(parsed.ok)
            assertEquals("NATIVE_LIB_LOAD_FAILED", parsed.code)
            assertTrue(parsed.message.orEmpty().contains(onnx))
            assertTrue(parsed.message.orEmpty().contains(dlopenMsg))

            val stagesText = MicrosoftStagesLog.stagesFile(context)
                .readText(StandardCharsets.UTF_8)
            assertTrue(stagesText.contains(dlopenMsg))
            assertFalse(
                stagesText.contains("before NeuralEngineProvider.createSession")
            )
        } finally {
            controller.destroy()
        }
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

    @Test
    fun hostOnCreate_installsUncaughtHandler_andInitReturnsInitThrew() {
        val prevDefault = Thread.getDefaultUncaughtExceptionHandler()
        var prevCalled = false
        Thread.setDefaultUncaughtExceptionHandler { _, _ ->
            prevCalled = true
        }
        val controller = Robolectric.buildService(
            EmbeddedEngineHostService::class.java
        ).create()
        val service = controller.get()
        try {
            MicrosoftStagesLog.recordStage(context, "stage_before_java_crash")
            service.currentActiveEngineId = HostProtocol.ENGINE_MICROSOFT
            val installed = Thread.getDefaultUncaughtExceptionHandler()
            assertNotNull(installed)
            val cause = IllegalArgumentException("bad native arg")
            val top = IllegalStateException("outer failure", cause)
            installed!!.uncaughtException(Thread.currentThread(), top)

            assertTrue(prevCalled)
            val crashFiles = File(service.filesDir, "host_crash")
                .listFiles { f ->
                    f.name.startsWith("host_java_") && f.name.endsWith(".txt")
                }.orEmpty()
            assertTrue(crashFiles.isNotEmpty())
            val crashText = crashFiles.first().readText(StandardCharsets.UTF_8)
            assertTrue(crashText.contains(Thread.currentThread().name))
            assertTrue(crashText.contains("java.lang.IllegalStateException"))
            assertTrue(crashText.contains("outer failure"))
            assertTrue(crashText.contains("bad native arg"))
            assertTrue(crashText.contains("activeEngineId: microsoft"))
            assertTrue(crashText.contains("stage_before_java_crash"))

            // التحقق من CATCH في init لإرجاع INIT_THREW وكتابة host_java
            val sessionsField = EmbeddedEngineHostService::class.java
                .getDeclaredField("sessions")
            sessionsField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val sessions = sessionsField.get(service)
                as ConcurrentHashMap<String, HostEngineSession>
            sessions[HostProtocol.ENGINE_MICROSOFT] = object :
                HostEngineSession {
                override fun init(dataDir: String): HostResult {
                    throw RuntimeException("simulated init boom")
                }

                override suspend fun speak(
                    req: SpeakRequest,
                    sink: PcmSink,
                    cancelled: AtomicBoolean
                ): HostResult = HostResult(ok = true)

                override fun stop() = Unit
                override fun shutdown() = Unit
            }

            val binder = IEmbeddedEngineHost.Stub.asInterface(
                service.onBind(null)
            )
            val rawInit = binder.init(
                HostProtocol.ENGINE_MICROSOFT,
                "/tmp/dir",
                false
            )
            val resInit = HostProtocol.decodeResult(rawInit)
            assertFalse(resInit.ok)
            assertEquals("INIT_THREW", resInit.code)
            assertTrue(
                resInit.message.orEmpty().contains("simulated init boom")
            )
            assertFalse(
                HostProtocol.hasMarker(
                    service.filesDir,
                    HostProtocol.ENGINE_MICROSOFT
                )
            )
        } finally {
            controller.destroy()
            Thread.setDefaultUncaughtExceptionHandler(prevDefault)
        }
    }

    @Test
    fun logcatExtractor_includesFatalExceptionAndUpTo60AndroidRuntimeLines() {
        val deadPid = 77112
        val fakeLogcat = buildList {
            add(
                "12-08 20:00:01.000 77112 77112 E AndroidRuntime: " +
                    "FATAL EXCEPTION: engine-host-synth"
            )
            add(
                "12-08 20:00:01.001 77112 77112 E AndroidRuntime: " +
                    "Process: com.aymankhattab.nateq:engine_host, PID: 77112"
            )
            for (i in 1..70) {
                add(
                    "12-08 20:00:01.002 77112 77112 E AndroidRuntime: " +
                        "at com.example.Fake.frame$i(Fake.kt:$i)"
                )
            }
        }
        HostCrashDiagnostics.logcatReaderOverrideForTesting = { fakeLogcat }
        val exitInfo = HostCrashDiagnostics.HostExitInfo(
            found = true,
            pid = deadPid,
            reasonCode = 4,
            reasonString = "REASON_CRASH (4)",
            statusCode = 0,
            statusString = "0",
            description = "java crash",
            timestamp = 1_700_000_000_000L
        )
        val report = HostCrashDiagnostics.captureAndSaveDeadHostCrash(
            context = context,
            deadPidHint = deadPid,
            exitInfoHint = exitInfo,
            engineId = HostProtocol.ENGINE_MICROSOFT
        )
        assertNotNull(report)
        assertTrue(report!!.contains("FATAL EXCEPTION: engine-host-synth"))
        assertTrue(report.contains("frame1(Fake.kt:1)"))
        assertTrue(report.contains("frame58(Fake.kt:58)"))
        assertFalse(report.contains("frame59(Fake.kt:59)"))
    }

    @Test
    fun createSession_logsInstalledModuleIdentityInStagesFile() {
        NeuralEngineProvider.resetCache()
        NeuralEngineProvider.createSession(context)
        val stagesText = MicrosoftStagesLog.stagesFile(context)
            .readText(StandardCharsets.UTF_8)
        assertTrue(stagesText.contains("moduleIdentity apk="))
        assertTrue(stagesText.contains("moduleIdentity archive versionName="))
        assertTrue(stagesText.contains("MicrosoftHostSessionSrc="))
        assertTrue(stagesText.contains("MicrosoftVoiceRepositorySrc="))
        assertTrue(stagesText.contains("moduleIdentity abi processAbi="))
    }

    @Test
    fun moduleStamp_detectsStaleModuleAndCleansWithoutTouchingVoices() {
        val abi = NeuralEngineStorage.processAbi()
        val fakeApk = File(context.cacheDir, "fake-stamp-$abi.apk")
        ZipOutputStream(FileOutputStream(fakeApk)).use { zip ->
            for (lib in NeuralEngineProvider.REQUIRED_MICROSOFT_NATIVE_LIBS
                .take(3)
            ) {
                zip.putNextEntry(ZipEntry("lib/$abi/$lib"))
                zip.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(byteArrayOf(1, 2, 3, 4))
            zip.closeEntry()
        }

        val voiceFile = File(context.filesDir, "Microsoft/Abdullah/version.txt")
            .apply {
                parentFile?.mkdirs()
                writeText("12345678901")
            }

        try {
            NeuralEngineInstaller.installApkToStorage(context, fakeApk, abi)
            val stampFile = DynamicModuleStorage.moduleStampFile(
                context,
                NeuralEngineStorage.SPEC
            )
            assertTrue(stampFile.isFile)
            assertTrue(NeuralEngineStorage.hasCompleteLocalModule(context))
            assertFalse(
                NeuralEngineInstaller.verifyOrRefreshModuleAtStartup(
                    context,
                    autoRedownload = false
                )
            )

            // محاكاة ختم قديم (versionCode مختلف) + وجود dex مؤقت
            val dexDir = NeuralEngineStorage.optimizedDexDir(context)
                .apply { mkdirs() }
            File(dexDir, "cached.odex").writeText("old")
            DynamicModuleStorage.writeModuleStampToDir(
                targetDir = NeuralEngineStorage.baseDir(context),
                versionCode = 99999L,
                fileName = "module.apk",
                sizeBytes = NeuralEngineStorage.moduleApk(context).length()
            )

            val refreshed =
                NeuralEngineInstaller.verifyOrRefreshModuleAtStartup(
                    context,
                    autoRedownload = false
                )
            assertTrue(refreshed)
            assertFalse(NeuralEngineStorage.moduleApk(context).exists())
            assertFalse(stampFile.exists())
            assertFalse(NeuralEngineStorage.nativeLibDir(context).exists())
            assertFalse(dexDir.exists())
            assertTrue(voiceFile.isFile)
            assertEquals("12345678901", voiceFile.readText())
            val stages = MicrosoftStagesLog.stagesFile(context)
                .readText(StandardCharsets.UTF_8)
            assertTrue(stages.contains("startup moduleStamp"))
        } finally {
            fakeApk.delete()
        }
    }

    private class ProvenanceFakeSession(
        private val onInitCalled: () -> Unit
    ) : HostEngineSession {
        @Suppress("unused")
        class InnerHelper(val token: Int)

        override fun init(dataDir: String): HostResult {
            onInitCalled()
            return HostResult(ok = true)
        }

        override suspend fun speak(
            req: SpeakRequest,
            sink: PcmSink,
            cancelled: AtomicBoolean
        ): HostResult = HostResult(ok = true)

        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    @Test
    fun hostServiceInit_logsPreInitProvenanceAndDeclaredClasses() {
        val controller = Robolectric.buildService(
            EmbeddedEngineHostService::class.java
        ).create()
        val service = controller.get()
        try {
            val sessionsField = EmbeddedEngineHostService::class.java
                .getDeclaredField("sessions")
            sessionsField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val sessions = sessionsField.get(service)
                as ConcurrentHashMap<String, HostEngineSession>
            var stagesDuringInit = ""
            sessions[HostProtocol.ENGINE_MICROSOFT] = ProvenanceFakeSession {
                stagesDuringInit = MicrosoftStagesLog.stagesFile(context)
                    .readText(StandardCharsets.UTF_8)
            }

            val binder = IEmbeddedEngineHost.Stub.asInterface(
                service.onBind(null)
            )
            val raw = binder.init(
                HostProtocol.ENGINE_MICROSOFT,
                "/tmp/ms",
                false
            )
            assertTrue(HostProtocol.decodeResult(raw).ok)
            assertTrue(stagesDuringInit.contains("preInit provenance class="))
            assertTrue(stagesDuringInit.contains("codeSource="))
            assertTrue(stagesDuringInit.contains("classLoader="))
            assertTrue(stagesDuringInit.contains("InnerHelper"))
            assertTrue(
                stagesDuringInit.contains("NeuralEngineSessionFactory=")
            )
            assertTrue(stagesDuringInit.contains("HostResult="))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun createSession_dexPath_neverCallsSystemLoad_andRecordsDexOwner() {
        val abi = NeuralEngineStorage.processAbi()
        val fakeApk = File(context.cacheDir, "fake-dex-owner-$abi.apk")
        ZipOutputStream(FileOutputStream(fakeApk)).use { zip ->
            for (lib in NeuralEngineProvider.REQUIRED_MICROSOFT_NATIVE_LIBS) {
                zip.putNextEntry(ZipEntry("lib/$abi/$lib"))
                zip.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(byteArrayOf(1, 2, 3, 4))
            zip.closeEntry()
        }

        val systemLoadCalls = mutableListOf<String>()
        NeuralEngineProvider.nativeLibraryLoaderForTesting = { path ->
            systemLoadCalls += path
        }
        try {
            NeuralEngineInstaller.installApkToStorage(context, fakeApk, abi)
            NeuralEngineProvider.dexClassLoaderFactoryForTesting = {
                java.net.URLClassLoader(emptyArray(), null)
            }
            NeuralEngineProvider.createSession(context)

            assertEquals(0, systemLoadCalls.size)
            val stages = MicrosoftStagesLog.stagesFile(context)
                .readText(StandardCharsets.UTF_8)
            assertFalse(stages.contains("before System.load "))
            assertTrue(
                stages.contains(
                    "native_lib_owner lib=" +
                        "libMicrosoft.CognitiveServices.Speech.core.so " +
                        "loader=dex"
                )
            )
        } finally {
            fakeApk.delete()
        }
    }

    @Test
    fun crossLoaderOwnership_blocksSecondLoaderSystemLoad_andLogsWarning() {
        val libDir = NeuralEngineStorage.nativeLibDir(context).apply {
            mkdirs()
        }
        for (lib in NeuralEngineProvider.REQUIRED_MICROSOFT_NATIVE_LIBS) {
            File(libDir, lib).writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
        }
        val loadCalls = mutableListOf<String>()
        NeuralEngineProvider.nativeLibraryLoaderForTesting = { path ->
            loadCalls += path
        }

        // خطوة 1: DexClassLoader يملك المكتبات الخمس أولاً
        NeuralEngineProvider.verifyDexNativeLibsWithoutLoading(context)
        assertEquals(0, loadCalls.size)

        // خطوة 2: محاولة مسار app أن يحمّل نفس المكتبات بالـ System.load
        val res = NeuralEngineProvider.loadMicrosoftNativeLibs(context)
        assertEquals(NativeLibLoadResult.Success, res)
        assertEquals(0, loadCalls.size)

        val stages = MicrosoftStagesLog.stagesFile(context)
            .readText(StandardCharsets.UTF_8)
        assertTrue(stages.contains("WARN:"))
        assertTrue(stages.contains("already loaded by loader=dex"))
        assertTrue(stages.contains("blocking System.load in loader=app"))
    }
}
