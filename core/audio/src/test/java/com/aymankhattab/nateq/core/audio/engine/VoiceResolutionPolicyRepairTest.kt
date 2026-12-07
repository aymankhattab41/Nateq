package com.aymankhattab.nateq.core.audio.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.providers.EmbeddedStorage
import com.aymankhattab.nateq.core.audio.providers.VocalizerEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerInstallationCache
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleStatus
import com.aymankhattab.nateq.core.common.VisibleEngines
import com.aymankhattab.nateq.core.data.SettingsRepository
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

/**
 * اختبارات حارسة لإصلاح صوت اللغة غير المثبّت، وثبات سرعة الطوارئ،
 * ومنع نطق الإنجليزية بالصوت العربي عند غياب صوتها.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class VoiceResolutionPolicyRepairTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        VocalizerModuleProvider.setTestStatusOverride(
            VocalizerModuleStatus.Available
        )
        VisibleEngines.resetForTest()
        VocalizerInstallationCache.resetForTest()
        VoiceResolutionPolicy.resetRepairLogForTest()
        SpeechFallbackTracker.clear()
        EmbeddedStorage.baseDir(
            context, EmbeddedStorage.Engine.VOCALIZER
        ).deleteRecursively()
        EmbeddedStorage.baseDir(
            context, EmbeddedStorage.Engine.ACAPELA
        ).deleteRecursively()
        EmbeddedStorage.bumpVersion()
        SettingsRepository.resetInstanceForTesting()
    }

    @After
    fun tearDown() {
        VocalizerModuleProvider.setTestStatusOverride(null)
        VocalizerModuleProvider.resetCache()
        VisibleEngines.resetForTest()
        VocalizerInstallationCache.resetForTest()
        EmbeddedStorage.baseDir(
            context, EmbeddedStorage.Engine.VOCALIZER
        ).deleteRecursively()
        EmbeddedStorage.baseDir(
            context, EmbeddedStorage.Engine.ACAPELA
        ).deleteRecursively()
        EmbeddedStorage.bumpVersion()
    }

    private fun installVocalizerEnglishVoice(voiceToken: String = "samantha") {
        val baseDir = EmbeddedStorage.baseDir(
            context, EmbeddedStorage.Engine.VOCALIZER
        ).apply { mkdirs() }
        File(
            baseDir,
            "ve_pipeline_enu_${voiceToken}_22_embedded-compact_1-0-0.hdr"
        ).writeBytes(ByteArray(3448))
        File(baseDir, "enu_${voiceToken}_embedded-compact_1-0-0.dat")
            .writeBytes(ByteArray(2 * 1024 * 1024))
        File(baseDir, "clm.dat").writeBytes(ByteArray(2 * 1024 * 1024))
        EmbeddedStorage.bumpVersion()
        VocalizerInstallationCache.resetForTest()
    }

    @Test
    fun repairLanguageVoice_blankVoiceId_returnedAsIs() {
        val (eng1, v1) = VoiceResolutionPolicy.repairLanguageVoice(
            context = context,
            languageTag = "en",
            engine = VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
            voiceId = null
        )
        assertEquals(VocalizerEmbeddedVoiceProvider.PROVIDER_ID, eng1)
        assertNull(v1)

        val (eng2, v2) = VoiceResolutionPolicy.repairLanguageVoice(
            context = context,
            languageTag = "en",
            engine = VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
            voiceId = "  "
        )
        assertEquals(VocalizerEmbeddedVoiceProvider.PROVIDER_ID, eng2)
        assertEquals("  ", v2)
    }

    @Test
    fun repairLanguageVoice_missingEnglishVoice_repairsAndPersists() {
        installVocalizerEnglishVoice("samantha")
        val repo = SettingsRepository.create(context)
        repo.setEnginePreferenceForLanguage(
            languageTag = "en",
            engine = VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
            voiceName = "en-US-aaron-premium-ios7",
            rate = 1.4f,
            pitch = 1.1f,
            volume = 0.9f
        )

        val (repEng, repVoice) = VoiceResolutionPolicy.repairLanguageVoice(
            context = context,
            languageTag = "en",
            engine = VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
            voiceId = "en-US-aaron-premium-ios7"
        )

        assertEquals(VocalizerEmbeddedVoiceProvider.PROVIDER_ID, repEng)
        assertEquals("Samantha", repVoice)

        // محاكاة إعادة تشغيل التطبيق والتأكد من حفظ الصوت البديل وبقاء الأشرطة
        SettingsRepository.resetInstanceForTesting()
        val reopened = SettingsRepository.create(context)
        assertEquals("Samantha", reopened.getVoiceForLanguage("en"))
        val prefs = reopened.getEnginePreferenceForLanguage("en")
        assertEquals(1.4f, prefs.rate, 0.01f)
        assertEquals(1.1f, prefs.pitch, 0.01f)
        assertEquals(0.9f, prefs.volume, 0.01f)
    }

    @Test
    fun repairLanguageVoice_noInstalledVoice_returnsEngineAndNull() {
        VisibleEngines.update(
            true,
            setOf(VocalizerEmbeddedVoiceProvider.PROVIDER_ID)
        )
        val repo = SettingsRepository.create(context)
        repo.setEnginePreferenceForLanguage(
            languageTag = "en",
            engine = VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
            voiceName = "en-US-aaron-premium-ios7",
            rate = 1.0f,
            pitch = 1.0f,
            volume = 1.0f
        )

        val (repEng, repVoice) = VoiceResolutionPolicy.repairLanguageVoice(
            context = context,
            languageTag = "en",
            engine = VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
            voiceId = "en-US-aaron-premium-ios7"
        )

        assertEquals(VocalizerEmbeddedVoiceProvider.PROVIDER_ID, repEng)
        assertNull(repVoice)
        assertFalse(
            reopenedOrSameVoice(context, "en")
                .equals("en-US-aaron-premium-ios7", ignoreCase = true)
        )
    }

    private fun reopenedOrSameVoice(ctx: Context, tag: String): String =
        SettingsRepository.create(ctx).getVoiceForLanguage(tag).orEmpty()

    @Test
    fun speechPlanner_repairsMissingEnglishVoiceBeforeResolving() {
        installVocalizerEnglishVoice("samantha")
        val repo = SettingsRepository.create(context)
        repo.setEnginePreferenceForLanguage(
            languageTag = "en",
            engine = VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
            voiceName = "en-US-aaron-premium-ios7",
            rate = 1.0f,
            pitch = 1.0f,
            volume = 1.0f
        )

        val res = SpeechPlanner.resolveVoiceForSegment(
            languageTag = "en",
            role = SpeechRole.TEXT,
            settings = repo
        )

        assertEquals(VocalizerEmbeddedVoiceProvider.PROVIDER_ID, res.engine)
        assertEquals("Samantha", res.voiceId)
    }

    @Test
    fun nateqTtsService_singleEmergencyKeepsFinalRateInsteadOfEmRate() {
        val svcPath = File(
            "core/audio/src/main/java/com/aymankhattab/nateq/core/audio/" +
                "engine/NateqTtsService.kt"
        ).takeIf { it.isFile } ?: File(
            "src/main/java/com/aymankhattab/nateq/core/audio/engine/" +
                "NateqTtsService.kt"
        )
        assertTrue(svcPath.isFile)
        val src = svcPath.readText()
        assertFalse(
            "يجب إزالة إسقاط effRate لسرعة الطوارئ المحفوظة",
            src.contains("effRate = if (em.isSaved) em.rate else finalRate")
        )
        assertTrue(
            "يجب وجود قياس [EmergencyRate] في المسار الأحادي",
            src.contains("[EmergencyRate] path=single")
        )
        assertNotNull(src)
    }
}
