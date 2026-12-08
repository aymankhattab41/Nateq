package com.aymankhattab.nateq.core.audio.enginehost

import com.aymankhattab.nateq.core.audio.providers.AcapelaPackageResolver
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceDiagnostics
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceImporter
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceManifest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * حارس تحميل مكتبة Acapela الممتدة وفحص رمز nInit قبل الاستدعاء.
 *
 * يثبت أن غياب المكتبة أو رمز JNI يُبلَّغ برمزه الأصلي، وأن قرار
 * المسار الممتد موحّد بين التهيئة والتجربة، وأن المزوّد لا يستبدل
 * السبب الأصلي برمز عام.
 */
class AcapelaExtendedLibraryGuardTest {

    @After
    fun tearDown() {
        AcapelaHostSession.installLibraryLoaderForTests(null)
        com.aymankhattab.nateq.core.audio.providers.AcapelaModuleProvider
            .resetLoadedLibrariesForTesting()
    }

    @Test
    fun ensureExtendedLibraryLoaded_missingLibrary_reportsExplicitFailure() {
        AcapelaHostSession.installLibraryLoaderForTests { name ->
            throw UnsatisfiedLinkError("$name غير موجود")
        }

        val result = AcapelaHostSession.ensureExtendedLibraryLoaded()

        assertFalse(result.ok)
        assertTrue(result.detail.contains("UnsatisfiedLinkError"))
        assertTrue(result.detail.contains("ttsacattsandroidextended"))
        assertFalse(AcapelaHostSession.isExtendedLibraryLoadedForTests())
    }

    @Test
    fun ensureExtendedLibraryLoaded_successSetsFlagOnlyOnce() {
        var calls = 0
        AcapelaHostSession.installLibraryLoaderForTests { calls++ }

        val first = AcapelaHostSession.ensureExtendedLibraryLoaded()
        val second = AcapelaHostSession.ensureExtendedLibraryLoaded()

        assertTrue(first.ok)
        assertTrue(second.ok)
        assertTrue(AcapelaHostSession.isExtendedLibraryLoadedForTests())
        assertEquals(1, calls)
    }

    @Test
    fun nativeInitFailure_unsatisfiedLinkError_mapsToSymbolMissing() {
        val mapped = AcapelaHostSession.nativeInitFailure(
            UnsatisfiedLinkError("nInit غير موجود")
        )

        assertNotNull(mapped)
        assertEquals("NATIVE_SYMBOL_MISSING", mapped!!.first)
        assertTrue(mapped.second.contains("AcattsandroidService"))
        assertTrue(mapped.second.contains("nInit"))
        assertNull(
            AcapelaHostSession.nativeInitFailure(
                IllegalStateException("خطأ آخر")
            )
        )
    }

    @Test
    fun importer_keepsOriginalNativeCodeAndMessage() {
        val reason = AcapelaVoiceImporter.nativeVerificationReason(
            "NATIVE_SYMBOL_MISSING",
            "غياب الرمز الأصلي في المكتبة الممتدة"
        )

        assertTrue(reason.contains("NATIVE_SYMBOL_MISSING"))
        assertTrue(reason.contains("غياب الرمز الأصلي في المكتبة الممتدة"))
        assertFalse(reason.contains("VOICE_LOAD_FAILED"))
        assertTrue(
            AcapelaVoiceImporter.isUnverifiableCode("NATIVE_LOAD_ERROR")
        )
        assertTrue(
            AcapelaVoiceImporter.isUnverifiableCode("NATIVE_SYMBOL_MISSING")
        )
    }

    @Test
    fun hasRegisteredVoices_hexWithoutField_matchesExtendedPath() {
        val dir = Files.createTempDirectory("acapela_guard").toFile()
        try {
            File(dir, "0x00169729").writeText("ملف ترخيص للاختبار")
            val voice = AcapelaVoiceManifest.VoiceInfo(
                id = "salma",
                voiceName = "salma22k",
                displayName = "Salma",
                locale = java.util.Locale.forLanguageTag("ar-SA"),
                sampleRate = 22050,
                dir = dir,
                rawSpeaker = "salma22k"
            )

            val voiceDecision =
                AcapelaHostSession.voiceUsesExtendedEngine(voice)
            val initDecision =
                AcapelaHostSession.hasRegisteredVoices(listOf(voice))
            val resolved = AcapelaPackageResolver.resolvePackage(
                dir,
                "salma22k"
            )

            assertTrue(voiceDecision)
            assertTrue(initDecision)
            assertNotNull(resolved.hexFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun nativeLibrariesSection_reportsLoadAndSymbolCheck() {
        AcapelaHostSession.installLibraryLoaderForTests { }
        AcapelaHostSession.ensureExtendedLibraryLoaded()

        val section = AcapelaVoiceDiagnostics.nativeLibrariesSection(null)

        assertTrue(section.contains("المكتبات الأصلية المحمّلة"))
        assertTrue(section.contains("ensureExtendedLibraryLoaded"))
        assertTrue(section.contains("نتيجة فحص الرمز"))
        assertTrue(section.contains("nInit"))
    }
}
