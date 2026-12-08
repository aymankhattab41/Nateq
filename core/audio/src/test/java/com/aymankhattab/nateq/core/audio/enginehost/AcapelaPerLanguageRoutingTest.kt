package com.aymankhattab.nateq.core.audio.enginehost

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.engine.LanguageSegmenter
import com.aymankhattab.nateq.core.audio.engine.LatinLanguageDetector
import com.aymankhattab.nateq.core.audio.engine.SpeechPlanner
import com.aymankhattab.nateq.core.audio.engine.SpeechRole
import com.aymankhattab.nateq.core.audio.providers.AcapelaEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceImporter
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceManifest
import com.aymankhattab.nateq.core.audio.providers.EmbeddedStorage
import com.aymankhattab.nateq.core.common.VisibleLanguages
import com.aymankhattab.nateq.core.data.VoicePrefsProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AcapelaPerLanguageRoutingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        VisibleLanguages.setFilter(false, emptySet())
    }

    private fun fakePrefs(
        voices: Map<String, String> = emptyMap(),
        engines: Map<String, String> = emptyMap()
    ): VoicePrefsProvider = object : VoicePrefsProvider {
        override fun getEngineForLanguage(
            languageTag: String
        ): String? = engines[languageTag]

        override fun getVoiceForLanguage(
            languageTag: String
        ): String? = voices[languageTag]

        override fun getPreferredVoiceIdForCategory(
            category: String
        ): String? = null

        override fun getEngineForCategory(category: String): String? = null
        override fun getSpeechRateForCategory(category: String): Float = 1.0f
        override fun hasExplicitSpeechRateForCategory(
            category: String
        ): Boolean = false

        override fun getPitchForCategory(category: String): Float = 1.0f
        override fun hasExplicitPitchForCategory(
            category: String
        ): Boolean = false

        override fun getVolumeForCategory(category: String): Float = 1.0f
        override fun hasExplicitVolumeForCategory(
            category: String
        ): Boolean = false

        override fun getAnnouncementFallbackEngine(): String? = null
        override fun setAnnouncementFallbackEngine(enginePackage: String?) {}
        override fun isDynamicSpeedEnabled(): Boolean = false
        override fun isMultiVoiceReaderEnabled(): Boolean = false
    }

    @Test
    fun pureArabic_plansArabicWithArabicVoice() {
        val prefs = fakePrefs(
            voices = mapOf("ar" to "Leila"),
            engines = mapOf("ar" to AcapelaEmbeddedVoiceProvider.PROVIDER_ID)
        )
        val items = SpeechPlanner.plan(
            rawText = "مرحبا بكم في تطبيق ناطق",
            fallbackLanguage = "ar",
            settings = prefs
        )
        assertEquals(1, items.size)
        assertEquals("ar", items[0].languageTag)
        assertEquals("Leila", items[0].voiceId)
    }

    @Test
    fun pureEnglish_plansEnglishWithEnglishVoiceNotArabic() {
        val prefs = fakePrefs(
            voices = mapOf("ar" to "Mehdi", "en" to "Ryan"),
            engines = mapOf(
                "ar" to AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                "en" to AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            )
        )
        val items = SpeechPlanner.plan(
            rawText = "Welcome to Nateq reader",
            fallbackLanguage = "ar",
            settings = prefs
        )
        assertEquals(1, items.size)
        assertEquals("en", items[0].languageTag)
        assertEquals("Ryan", items[0].voiceId)
    }

    @Test
    fun arabicWithSingleEnglishWord_splitsAndDetectsSingleAsciiWord() {
        assertEquals("en", LatinLanguageDetector.detect("hello"))
        val prefs = fakePrefs(
            voices = mapOf("ar" to "Leila", "en" to "WillSad"),
            engines = mapOf(
                "ar" to AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                "en" to AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            )
        )
        val items = SpeechPlanner.plan(
            rawText = "كلمة hello في الجملة",
            fallbackLanguage = "ar",
            settings = prefs
        )
        assertTrue(items.size >= 3)
        val enItem = items.first { it.text.contains("hello") }
        assertEquals("en", enItem.languageTag)
        assertEquals("WillSad", enItem.voiceId)
        val arItem = items.first { it.text.contains("كلمة") }
        assertEquals("ar", arItem.languageTag)
        assertEquals("Leila", arItem.voiceId)
    }

    @Test
    fun arabicPlusNumbers_followsArabicUnderDefaultAuto() {
        val segs = LanguageSegmenter().segment(
            text = "عندي 25 كتاب",
            fallbackLanguage = "ar"
        )
        assertEquals(listOf("ar"), segs.map { it.languageTag })
    }

    @Test
    fun standaloneNumber_withEnglishFallback_usesEnglishNotArabic() {
        val segs = LanguageSegmenter().segment(
            text = "2026",
            fallbackLanguage = "en"
        )
        assertEquals(1, segs.size)
        assertEquals("en", segs[0].languageTag)
        assertEquals(SpeechRole.NUMBER, segs[0].role)
    }

    @Test
    fun englishPlusNumbers_evenWhenNumberSettingIsAr_followsEnglishSentence() {
        val segs = LanguageSegmenter().segment(
            text = "Chapter 12 verse 5",
            fallbackLanguage = "ar",
            numberLanguage = "ar"
        )
        assertEquals(listOf("Chapter 12 verse 5"), segs.map { it.text })
        assertEquals(listOf("en"), segs.map { it.languageTag })
    }

    @Test
    fun hiddenLanguage_isNotRewrittenToArabicInSegmenter() {
        VisibleLanguages.setFilter(true, setOf("ar"))
        val segs = LanguageSegmenter().segment(
            text = "hello",
            fallbackLanguage = "ar"
        )
        assertEquals(1, segs.size)
        assertEquals("en", segs[0].languageTag)
    }

    @Test
    fun unknownLocaleVoice_rejectedInManifestAndHostSession() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val baseDir = tempFolder.newFolder("Acapela")
        val unknownDir = File(baseDir, "custom_voice_x").apply { mkdirs() }
        File(unknownDir, "custom_voice_x.bvcu")
            .writeBytes(ByteArray(2048) { 1 })
        File(unknownDir, "custom_voice_x.ini").writeText(
            "SLV \"custom_voice_x.bvcu\"\nVOICE \"custom_voice_x\"\n"
        )
        File(unknownDir, "custom_voice_x.inf").writeText(
            "speaker = \"custom_voice_x\"\nfreq = \"22050\""
        )
        EmbeddedStorage.bumpVersion()
        val parsed = AcapelaVoiceManifest.parseVoice(unknownDir)
        assertFalse(parsed.languageKnown)
        assertEquals(Locale.ROOT, parsed.locale)

        val session = AcapelaHostSession(context)
        assertNull(session.iso3Of(Locale.ROOT))

        val (resolved, err) = session.resolveAndValidateVoice(
            voiceId = "custom_voice_x",
            languageTag = "en",
            dir = baseDir
        )
        assertNull(resolved)
        assertNotNull(err)
        assertEquals("VOICE_LANGUAGE_UNKNOWN", err?.code)

        val provider = AcapelaEmbeddedVoiceProvider(context, baseDir)
        val arList = runBlocking {
            provider.listVoices(Locale.forLanguageTag("ar"))
        }
        assertFalse(arList.any { it.id == parsed.id })
    }

    @Test
    fun acapelaManifest_parsesExtendedIsoKeysAndLeilaFilename() {
        val baseDir = tempFolder.newFolder("Acapela")
        val leilaDir = File(baseDir, "leila22k_hq").apply { mkdirs() }
        File(leilaDir, "leila.bvcu").writeBytes(ByteArray(32) { 1 })
        File(leilaDir, "leila.inf").writeText(
            "speaker = \"leila\"\nLanguage_Tag = \"ara-SAU\"\nfreq = \"22050\""
        )
        val parsed = AcapelaVoiceManifest.parseVoice(leilaDir)
        assertTrue(parsed.languageKnown)
        assertEquals("ar", parsed.locale.language)
        assertEquals("SA", parsed.locale.country)
    }

    @Test
    fun resolveAndValidateVoice_detectsNotFoundAndMismatch() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val baseDir = tempFolder.newFolder("Acapela")
        val arDir = File(baseDir, "ar_sa_leila").apply { mkdirs() }
        File(arDir, "leila.bvcu").writeBytes(ByteArray(2048) { 1 })
        File(arDir, "leila.ini").writeText(
            "SLV \"leila.bvcu\"\nVOICE \"Leila\"\n"
        )
        File(arDir, "leila.inf").writeText(
            "speaker = \"Leila\"\nISOCode = \"ar-SA\"\nfreq = \"22050\""
        )
        EmbeddedStorage.bumpVersion()
        val session = AcapelaHostSession(context)

        val missing = session.resolveVoice("NonExistent", baseDir)
        assertNull(missing)

        val (_, notFoundErr) = session.resolveAndValidateVoice(
            voiceId = "NonExistent",
            languageTag = "en",
            dir = baseDir
        )
        assertEquals("VOICE_NOT_FOUND", notFoundErr?.code)

        val (_, mismatchErr) = session.resolveAndValidateVoice(
            voiceId = "Leila",
            languageTag = "en",
            dir = baseDir
        )
        assertEquals("VOICE_LANGUAGE_MISMATCH", mismatchErr?.code)
    }

    @Test
    fun existingValidLic_isPreservedByDefaultAndEmptyUserdicoCreated() {
        val voiceDir = tempFolder.newFolder("willsad22k")
        val iniFile = File(voiceDir, "willsad.bvcu.ini").apply {
            writeText("USERDICO = \"../userdicos/eng-usa.userdico\"\n")
        }
        val origBytes = byteArrayOf(10, 20, 30, 40)
        val licFile = File(voiceDir, "willsad.bvcu.lic").apply {
            writeBytes(origBytes)
        }
        val hexFile = File(voiceDir, "0x12345678").apply {
            writeBytes(byteArrayOf(99, 98, 97, 96))
        }

        val outcome = AcapelaVoiceImporter.ensureEngineLicenseFileWithReport(
            voiceDir = voiceDir,
            iniFile = iniFile,
            licenseFile = hexFile,
            voiceLabel = "WillSad"
        )
        assertTrue(outcome.writeOk)
        assertTrue(outcome.existsAfter)
        assertEquals(origBytes.size.toLong(), outcome.sizeAfter)
        assertEquals("preserved_existing", outcome.reason)
        assertEquals(origBytes.toList(), licFile.readBytes().toList())

        AcapelaVoiceManifest.reconcileVoiceTreeWithIniDirectives(voiceDir)
        val createdDico = File(voiceDir, "userdicos/eng-usa.userdico")
        assertTrue(createdDico.isFile)
    }
}
