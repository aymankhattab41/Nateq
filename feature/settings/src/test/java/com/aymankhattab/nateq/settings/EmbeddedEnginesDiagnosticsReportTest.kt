package com.aymankhattab.nateq.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.EmbeddedStorage
import com.aymankhattab.nateq.core.audio.providers.EngineStatusRegistry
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
}
