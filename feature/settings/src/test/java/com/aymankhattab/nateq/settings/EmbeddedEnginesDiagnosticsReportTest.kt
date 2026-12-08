package com.aymankhattab.nateq.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaModuleProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaModuleStatus
import com.aymankhattab.nateq.core.audio.providers.EmbeddedStorage
import com.aymankhattab.nateq.core.audio.providers.EngineStatusRegistry
import com.aymankhattab.nateq.core.audio.providers.MicrosoftDownloader
import com.aymankhattab.nateq.core.audio.providers.MicrosoftStagesLog
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * حارس اختبار تقرير تشخيص المحركات المدمجة:
 * يثبت عدم كتابة "جاهز" عند فشل أصوات Acapela المدمجة كلها أو بعضها.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class EmbeddedEnginesDiagnosticsReportTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun buildReport_whenAcapelaVoiceFails_doesNotReportReady() =
        kotlinx.coroutines.runBlocking {
            val baseDir = EmbeddedStorage.baseDir(
                context,
                EmbeddedStorage.Engine.ACAPELA
            )
            baseDir.mkdirs()
            val voiceDir = File(baseDir, "Salma").apply { mkdirs() }
            File(voiceDir, "Salma.inf").writeText("[Voice]\nSpeaker=Salma\n")
            File(voiceDir, "config.yaml").writeText(
                "param: Salma,a@b.com,123456\n"
            )

            EngineStatusRegistry.noteReady(
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            )
            EngineStatusRegistry.recordVoiceStatus(
                engineId = AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                voiceId = "Salma",
                isReady = false,
                code = "MULTIPLE_CANDIDATES",
                errorMessage = "تعدد ملفات الترخيص السداسية"
            )

            val report = buildEmbeddedEnginesDiagnosticsSection(context)

            val acapelaSection = report.substringAfter("محرك: Acapela")
            assertTrue(report.contains("محرك: Acapela"))
            val acapelaId = AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            assertFalse(
                "لا يجوز كتابة جاهز للمحرك عند فشل الصوت",
                acapelaSection.contains("الحالة: جاهز")
            )
            assertTrue(
                "يجب أن يذكر التقرير عدد الأصوات الفاشلة والسبب",
                acapelaSection.contains(
                    "فشل 1 من 1 أصوات: تعدد ملفات الترخيص السداسية"
                )
            )
            assertFalse(
                "لا يجوز كتابة آخر خطأ: لا يوجد عند وقوع الفشل",
                acapelaSection.contains("آخر خطأ: لا يوجد")
            )
        }

    @Test
    fun discoverVoices_nestedBvcuPackages_excludesGenericVoiceRoot() =
        kotlinx.coroutines.runBlocking {
            val baseDir = EmbeddedStorage.baseDir(
                context,
                EmbeddedStorage.Engine.ACAPELA
            )
            baseDir.mkdirs()
            val generic = File(baseDir, "voice").apply { mkdirs() }
            val leila = File(generic, "ara-sau-Leila").apply { mkdirs() }
            val salma = File(generic, "ara-egy-Salma").apply { mkdirs() }
            listOf(leila, salma).forEach { dir ->
                val name = dir.name.substringAfterLast('-')
                File(dir, "$name.inf").writeText(
                    "[Voice]\nSpeaker=$name\nLanguage=arabic\n"
                )
                File(dir, "$name.bvcu").writeBytes(byteArrayOf(1, 2, 3))
                File(dir, "config.yaml").writeText(
                    "param: $name,user@example.com,abcdef1234567890\n"
                )
            }

            val dirs = discoverAcapelaDiagnosticVoiceDirs(listOf(baseDir))

            assertEquals(
                "يجب عدّ الصوتين الحقيقيين لا مجلد voice العام",
                2,
                dirs.size
            )
            assertTrue(dirs.any { it.name == "ara-sau-Leila" })
            assertTrue(dirs.any { it.name == "ara-egy-Salma" })
            assertTrue(dirs.none { it.name == "voice" })
        }

    @Test
    fun bvcuInventory_doesNotReportFixedListPhantomFiles() {
        val dir = java.nio.file.Files.createTempDirectory("bvcu_inventory")
            .toFile()
        try {
            File(dir, "Leila.inf").writeText("[Voice]\nSpeaker=Leila\n")
            File(dir, "Leila.bvcu").writeBytes(byteArrayOf(1, 2, 3))
            File(dir, "config.yaml").writeText(
                "param: Leila,user@example.com,abcdef1234567890\n"
            )

            val compared = com.aymankhattab.nateq.core.audio.providers
                .AcapelaVoiceManifest
                .compareVoiceFilesWithActualFormat(dir, "Leila")

            assertEquals(3, compared.expectedCount)
            assertTrue(compared.missingFiles.isEmpty())
            assertEquals(3, compared.presentCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fileInventory_keepsRelativeNames_hidesAbsolutePathsAndRegistrations() {
        val relative = "Leila.bvcu"
        val absolute = "/data/user/0/com.example/voices/Leila.bvcu"
        val shown = com.aymankhattab.nateq.core.audio.providers
            .AcapelaVoiceDiagnostics.safeRelativeFileName(absolute)

        assertEquals(relative, shown)
        assertEquals(
            relative,
            com.aymankhattab.nateq.core.audio.providers
                .AcapelaVoiceDiagnostics.safeRelativeFileName(relative)
        )
        assertEquals(
            "[محجوب]",
            com.aymankhattab.nateq.core.audio.providers
                .AcapelaVoiceDiagnostics.safeRelativeFileName(
                    "abcdef0123456789abcdef0123456789"
                )
        )
    }

    @Test
    fun independentTtsLine_onlyPrintedWhenClientWasReallyCreated() {
        val unused = independentTtsExceptionLine(false)
        val used = independentTtsExceptionLine(true)

        assertEquals("", unused)
        assertFalse(unused.contains("استثناء مستقل"))
        assertTrue(used.contains("استثناء مستقل"))
        assertTrue(used.contains("VocalizerEmbeddedVoiceProvider"))

        val provider = com.aymankhattab.nateq.core.audio.providers
            .VocalizerEmbeddedVoiceProvider
        provider.resetIndependentFailureTtsForTest()
        assertFalse(provider.independentFailureTtsWasUsed())
        provider.markIndependentFailureTtsUsed()
        assertTrue(provider.independentFailureTtsWasUsed())
        provider.resetIndependentFailureTtsForTest()
    }

    @Test
    fun discoverAndReport_countsActualVoicesAndNoGenericUnsupportedFormat() =
        kotlinx.coroutines.runBlocking {
            val baseDir = EmbeddedStorage.baseDir(
                context,
                EmbeddedStorage.Engine.ACAPELA
            )
            baseDir.deleteRecursively()
            baseDir.mkdirs()

            // إنشاء 3 أصوات مع مجلدات فرعية وحاوية NLP لا تُحسب أصواتاً إضافية
            File(baseDir, "NLP").apply { mkdirs() }
            val speakers = listOf("Mehdi", "Salma", "Nizar")
            for (spk in speakers) {
                val vDir = File(baseDir, "ar_sa_${spk.lowercase()}")
                    .apply { mkdirs() }
                val sub = File(vDir, "${spk.lowercase()}_ns")
                    .apply { mkdirs() }
                File(sub, "${spk.lowercase()}_22k.bvcu")
                    .writeBytes(ByteArray(32))
                val spkLow = spk.lowercase()
                File(vDir, "$spkLow.ini").writeText(
                    "SLV \"${spkLow}_ns/${spkLow}_22k.bvcu\"\n" +
                        "VOICE \"$spk\"\n"
                )
                File(sub, "${spk.lowercase()}.ini").writeText(
                    "SLV \"${spk.lowercase()}_22k.bvcu\"\n" +
                        "VOICE \"$spk\"\n"
                )
                File(vDir, "${spk.lowercase()}.inf").writeText(
                    "[Voice]\nSpeaker=$spk\nLanguage=arabic\n"
                )
                File(vDir, "0x00112233").writeText("$spk license")
            }

            val discovered = discoverAcapelaDiagnosticVoiceDirs(listOf(baseDir))
            assertEquals(
                "عدد الأصوات المكتشفة يجب أن يكون 3 لا 5 أو 6",
                3,
                discovered.size
            )

            // التأكد من عدم إسناد UNSUPPORTED_FORMAT لجذر عام مثل voice
            val genericRoot = File(baseDir, "voice").apply { mkdirs() }
            val genericRes = com.aymankhattab.nateq.core.audio.providers
                .AcapelaPackageResolver.resolvePackage(
                    voiceDir = genericRoot,
                    expectedSpeakerHint = "Mehdi"
                )
            assertFalse(
                genericRes.status == com.aymankhattab.nateq.core.audio.providers
                    .AcapelaPackageResolver.ResolutionStatus.UNSUPPORTED_FORMAT
            )
            assertTrue(genericRes.diagnosticReason.contains("Mehdi"))

            val report = buildEmbeddedEnginesDiagnosticsSection(context)
            val acapelaSection = report.substringAfter("محرك: Acapela")
            assertTrue(acapelaSection.contains("الأصوات المكتشفة: 3"))
            assertFalse(acapelaSection.contains("UNSUPPORTED_FORMAT"))
        }

    @Test
    fun compareVoiceFilesWithActualFormat_32Files_expectedNeverBelowPresent() {
        val dir = java.nio.file.Files.createTempDirectory(
            "ar_sa_mehdi_32"
        ).toFile()
        try {
            File(dir, "ar_sa_mehdi_22k_ns.bvcu.ini").writeText(
                "PRO \"NLP/ar_sa.oso\" [ PROSODY ]\n" +
                    "SLV \"mehdi_ns/mehdi_22k_ns.bvcu\" [ FILE ]\n"
            )
            File(dir, "ar_sa_mehdi_22k_ns.bvcu.inf").writeText(
                "[Voice]\nSpeaker=Mehdi\nSampleRate=22050\n"
            )
            File(dir, "config.yaml").writeText(
                "param: \"mehdi22k_ns,user@example.com,0123456789abcdef\"\n"
            )
            File(dir, "0x00425df5").writeText("license")
            val nlpDir = File(dir, "NLP").apply { mkdirs() }
            File(nlpDir, "ar_sa.oso").writeBytes(ByteArray(32))
            val sub = File(dir, "mehdi_ns").apply { mkdirs() }
            File(sub, "mehdi_22k_ns.bvcu").writeBytes(ByteArray(64))
            // إضافة 26 ملف حزمة ليكون الإجمالي 32 ملفاً فعلياً
            for (i in 1..26) {
                File(nlpDir, "ar_sa_part_$i.bnx").writeBytes(ByteArray(16))
            }

            val inv = com.aymankhattab.nateq.core.audio.providers
                .AcapelaVoiceManifest.compareVoiceFilesWithActualFormat(
                    dir,
                    "Mehdi"
                )
            assertEquals(32, inv.presentCount)
            assertTrue(
                "العدد المتوقع يجب ألا يقل عن الموجود (32)",
                inv.expectedCount >= inv.presentCount
            )
            assertEquals(32, inv.expectedCount)
            assertTrue(inv.missingFiles.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun diagnosticsReport_printsLanguageInstallationAndRepairStatus() {
        val repo = com.aymankhattab.nateq.core.data.SettingsRepository
            .create(context)
        val acaBase = EmbeddedStorage.baseDir(
            context, EmbeddedStorage.Engine.ACAPELA
        ).apply { mkdirs() }
        val arDir = File(acaBase, "ar_sa_mehdi_22k_ns").apply { mkdirs() }
        AcapelaModuleProvider.setTestStatusOverride(
            AcapelaModuleStatus.Available
        )
        try {
            File(arDir, "ar_sa_mehdi_22k_ns.bvcu.ini").writeText(
                "SLV \"mehdi_22k_ns.bvcu\"\nVOICE \"Mehdi\"\n"
            )
            File(arDir, "ar_sa_mehdi_22k_ns.bvcu.inf").writeText(
                "[Voice]\nSpeaker=Mehdi\nLanguage=arabic\nSampleRate=22050\n"
            )
            File(arDir, "mehdi_22k_ns.bvcu").writeBytes(ByteArray(128))
            File(arDir, "0x004481f9").writeText("mehdi")
            EmbeddedStorage.bumpVersion()

            repo.setEnginePreferenceForLanguage(
                languageTag = "ar",
                engine = AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                voiceName = "Mehdi",
                rate = 1.0f,
                pitch = 1.0f,
                volume = 1.0f
            )
            repo.setEnginePreferenceForLanguage(
                languageTag = "en",
                engine = "vocalizer_embedded",
                voiceName = "en-US-aaron-premium-ios7",
                rate = 1.0f,
                pitch = 1.0f,
                volume = 1.0f
            )

            val sb = StringBuilder()
            appendLanguageRepairStatusLines(sb, context, repo)
            val report = sb.toString()
            assertTrue(
                "يجب عرض سطر ar مع مثبت=نعم",
                report.lines().any {
                    it.startsWith("لغة ar:") && it.contains("مثبت=نعم")
                }
            )
            assertTrue(
                "يجب عرض سطر en مع مثبت=لا وصوت بعد الإصلاح",
                report.lines().any {
                    it.startsWith("لغة en:") &&
                        it.contains("صوت محفوظ=en-US-aaron-premium-ios7") &&
                        it.contains("مثبت=لا") &&
                        it.contains("صوت بعد الإصلاح=")
                }
            )
        } finally {
            AcapelaModuleProvider.setTestStatusOverride(null)
            AcapelaModuleProvider.resetCache()
            acaBase.deleteRecursively()
            EmbeddedStorage.bumpVersion()
        }
    }

    @Test
    fun buildDiagnostics_includesMicrosoftCrashStagesAndCatalogMismatch() =
        kotlinx.coroutines.runBlocking {
            val msBase = MicrosoftDownloader.getMicrosoftBaseDir(context)
                .apply { mkdirs() }
            val crashDir = File(context.filesDir, "host_crash")
            val stagesDir = File(context.filesDir, "Microsoft")
            try {
                val abdullahDir = File(
                    msBase,
                    "Abdullah-ar-OMi23ekscc.wwk"
                ).apply { mkdirs() }
                File(abdullahDir, "version.txt").writeText("12345")

                crashDir.mkdirs()
                File(crashDir, "microsoft_embedded_crash_last.txt").writeText(
                    "engineId: microsoft_embedded\ndeadHostPid: 9876\n",
                    StandardCharsets.UTF_8
                )
                File(crashDir, "host_java_20261208_210000.txt").writeText(
                    "exceptionClass: java.lang.IllegalStateException\n",
                    StandardCharsets.UTF_8
                )
                MicrosoftStagesLog.recordLibraryStatus(
                    context,
                    "libMicrosoft.CognitiveServices.Speech.core.so",
                    "مطلوبة/محمّلة",
                    "/data/lib/core.so",
                    flushSummary = false
                )
                MicrosoftStagesLog.recordLibraryStatus(
                    context,
                    "libMicrosoft.CognitiveServices.Speech.extension.codec.so",
                    "اختيارية/فشلت: dlopen missing",
                    "/data/lib/codec.so",
                    flushSummary = true
                )
                for (i in 1..115) {
                    MicrosoftStagesLog.recordStage(context, "diag_stage_$i")
                }

                val extra = buildMicrosoftExtraDiagnostics(context)
                assertTrue(extra.contains("LOADED_LIBS_ORDER:"))
                assertTrue(extra.contains("مطلوبة/محمّلة"))
                assertTrue(extra.contains("اختيارية/فشلت: dlopen missing"))
                assertTrue(extra.contains("deadHostPid: 9876"))
                assertTrue(
                    extra.contains("java.lang.IllegalStateException")
                )
                assertTrue(extra.contains("diag_stage_115"))
                assertTrue(extra.contains("diag_stage_16"))
                assertFalse(extra.contains("diag_stage_15\n"))
                assertTrue(extra.contains("version.txt"))
                assertTrue(extra.contains("11 بايت"))
                assertTrue(extra.contains("5 بايت"))

                val fullBundle =
                    buildEmbeddedEnginesDiagnosticsSection(context)
                assertTrue(fullBundle.contains("deadHostPid: 9876"))
                assertTrue(
                    fullBundle.contains("java.lang.IllegalStateException")
                )
                assertTrue(fullBundle.contains("diag_stage_115"))
            } finally {
                MicrosoftStagesLog.stagesFile(context).delete()
                crashDir.deleteRecursively()
                stagesDir.deleteRecursively()
                msBase.deleteRecursively()
                EmbeddedStorage.bumpVersion()
            }
        }
}
