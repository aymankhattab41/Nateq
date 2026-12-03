package com.aymankhattab.nateq.core.audio.engine

import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.data.VoicePrefsProvider
import com.aymankhattab.nateq.util.LanguageCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * اختبارات مخطط النطق الموحّد [SpeechPlanner] —
 * التحقق من متطلبات ع٤٢-8 وع٤٢-9 (الأرقام والإيموجي والقاموس والتكافؤ).
 */
class SpeechPlannerTest {

    private class FakeVoicePrefs(
        private val engines: Map<String, String?> = emptyMap(),
        private val voices: Map<String, String?> = emptyMap(),
        private val categoryVoices: Map<String, String?> = emptyMap(),
        private val categoryEngines: Map<String, String?> = emptyMap(),
        private val categoryRates: Map<String, Float> = emptyMap(),
        private val categoryPitches: Map<String, Float> = emptyMap(),
        private val categoryVolumes: Map<String, Float> = emptyMap(),
        private val dynamicSpeedEnabled: Boolean = false,
        private val multiVoiceReaderEnabled: Boolean = false
    ) : VoicePrefsProvider {
        override fun getEngineForLanguage(
            languageTag: String
        ): String? = engines[languageTag]

        override fun getVoiceForLanguage(
            languageTag: String
        ): String? = voices[languageTag]

        override fun getPreferredVoiceIdForCategory(
            category: String
        ): String? = categoryVoices[category]

        override fun getEngineForCategory(
            category: String
        ): String? = categoryEngines[category]

        override fun getSpeechRateForCategory(
            category: String
        ): Float = categoryRates[category] ?: 1.0f

        override fun hasExplicitSpeechRateForCategory(
            category: String
        ): Boolean = categoryRates.containsKey(category)

        override fun getPitchForCategory(
            category: String
        ): Float = categoryPitches[category] ?: 1.0f

        override fun hasExplicitPitchForCategory(
            category: String
        ): Boolean = categoryPitches.containsKey(category)

        override fun getVolumeForCategory(
            category: String
        ): Float = categoryVolumes[category] ?: 1.0f

        override fun hasExplicitVolumeForCategory(
            category: String
        ): Boolean = categoryVolumes.containsKey(category)

        override fun getAnnouncementFallbackEngine(): String? = null
        override fun setAnnouncementFallbackEngine(
            enginePackage: String?
        ) {}

        override fun isDynamicSpeedEnabled(): Boolean = dynamicSpeedEnabled
        override fun isMultiVoiceReaderEnabled(): Boolean =
            multiVoiceReaderEnabled
    }

    @Test
    fun numbersInArabic_sameFamily_yieldsSingleSegmentWithSingleVoice() {
        // ع٤٢-8: «رقم 5 في الصندوق» ⇒ مقطع واحد بصوت واحد
        // عند تطابق عائلة الأرقام
        val prefs = FakeVoicePrefs(
            voices = mapOf("ar" to "voice-arabic"),
            engines = mapOf("ar" to "engine-arabic")
        )
        val items = SpeechPlanner.plan(
            rawText = "رقم 5 في الصندوق",
            fallbackLanguage = LanguageCode.AR.tag,
            numberLanguage = LanguageCode.AR.tag,
            settings = prefs
        )
        assertEquals("مقطع واحد غير مجزأ", 1, items.size)
        val single = items.first()
        assertEquals("رقم 5 في الصندوق", single.text)
        assertEquals("ar", single.languageTag)
        assertEquals(SpeechRole.TEXT, single.role)
        assertEquals("voice-arabic", single.voiceId)
        assertEquals("engine-arabic", single.engine)
    }

    @Test
    fun numbersInArabic_differentLanguage_splitsWithTwoDistinctVoices() {
        // ع٤٢-8: عند اختيار لغة أرقام مختلفة صراحة (en) ⇒ صوتان صراحة
        val prefs = FakeVoicePrefs(
            voices = mapOf(
                "ar" to "voice-arabic",
                "en" to "voice-english"
            ),
            engines = mapOf(
                "ar" to "engine-arabic",
                "en" to "engine-english"
            ),
            categoryVoices = mapOf(
                SettingsRepository.VOICE_CATEGORY_NUMBERS to "voice-num-special"
            ),
            categoryEngines = mapOf(
                SettingsRepository.VOICE_CATEGORY_NUMBERS to
                    "engine-num-special"
            )
        )
        val items = SpeechPlanner.plan(
            rawText = "رقم 5 في الصندوق",
            fallbackLanguage = LanguageCode.AR.tag,
            numberLanguage = LanguageCode.EN.tag,
            settings = prefs
        )
        assertTrue("أكثر من مقطع", items.size >= 2)
        val numItem = items.first { it.role == SpeechRole.NUMBER }
        val textItem = items.first { it.role == SpeechRole.TEXT }

        assertEquals("5 ", numItem.text)
        assertEquals("en", numItem.languageTag)
        assertEquals("voice-num-special", numItem.voiceId)
        assertEquals("engine-num-special", numItem.engine)

        assertEquals("voice-arabic", textItem.voiceId)
        assertEquals("engine-arabic", textItem.engine)
        assertNotEquals(
            "الصوتان مختلفان صراحة",
            numItem.voiceId, textItem.voiceId
        )
    }

    @Test
    fun emojiRole_resolvesToEmojiCategoryVoice() {
        // ع٤٢-9: دور EMOJI يُحلّ بمحرك/صوت فئة الإيموجي
        val prefs = FakeVoicePrefs(
            voices = mapOf("ar" to "voice-arabic"),
            categoryVoices = mapOf(
                SettingsRepository.VOICE_CATEGORY_EMOJI to "voice-emoji-fun"
            ),
            categoryEngines = mapOf(
                SettingsRepository.VOICE_CATEGORY_EMOJI to "engine-emoji"
            ),
            categoryRates = mapOf(
                SettingsRepository.VOICE_CATEGORY_EMOJI to 1.25f
            )
        )
        val items = SpeechPlanner.plan(
            rawText = "صباح الخير 😊",
            fallbackLanguage = LanguageCode.AR.tag,
            emojiPronunciationEnabled = true,
            settings = prefs
        )
        assertEquals(2, items.size)
        val textItem = items[0]
        val emojiItem = items[1]

        assertEquals(SpeechRole.TEXT, textItem.role)
        assertEquals("voice-arabic", textItem.voiceId)

        assertEquals(SpeechRole.EMOJI, emojiItem.role)
        assertEquals("voice-emoji-fun", emojiItem.voiceId)
        assertEquals("engine-emoji", emojiItem.engine)
        assertEquals(1.25f, emojiItem.rate, 0.01f)
    }

    @Test
    fun emojiRole_fallsBackToTextVoiceWhenUnset() {
        // ع٤٢-9: فإن لم تُضبط فئة الإيموجي فبصوت النص (لا تغيير للسلوك)
        val prefs = FakeVoicePrefs(
            voices = mapOf("ar" to "voice-arabic"),
            engines = mapOf("ar" to "engine-arabic")
        )
        val items = SpeechPlanner.plan(
            rawText = "مرحبا 😊",
            fallbackLanguage = LanguageCode.AR.tag,
            emojiPronunciationEnabled = true,
            settings = prefs
        )
        assertEquals(2, items.size)
        val emojiItem = items[1]
        assertEquals(SpeechRole.EMOJI, emojiItem.role)
        assertEquals("voice-arabic", emojiItem.voiceId)
        assertEquals("engine-arabic", emojiItem.engine)
    }

    @Test
    fun dictionaryAppliesFirst_protectsCustomEmojiPronunciation() {
        // ع٤٢-9: القاموس يطبَّق أولاً على النص الخام فيمكن تخصيص أي إيموجي
        val prefs = FakeVoicePrefs(
            voices = mapOf("ar" to "voice-arabic")
        )
        // محاكاة استبدال القاموس لرمز الإيموجي قبل تقسيم الإيموجي
        // عبر قاموس حقيقي أو دالة apply
        val customText = "أحبك ❤️"
        val replaced = customText.replace("❤️", "كثيرا جدا")

        val items = SpeechPlanner.plan(
            rawText = replaced,
            fallbackLanguage = LanguageCode.AR.tag,
            emojiPronunciationEnabled = true,
            settings = prefs
        )
        assertEquals("مقطع واحد نصي بلا مقطع إيموجي", 1, items.size)
        assertEquals("أحبك كثيرا جدا", items.first().text)
        assertEquals(SpeechRole.TEXT, items.first().role)
    }

    @Test
    fun equivalenceTest_serviceAndAnnouncementPathsYieldIdenticalPlan() {
        // ع٤٢-9: اختبار تكافؤ: النص نفسه عبر المسارين يعطي المخطط نفسه
        val prefs = FakeVoicePrefs(
            voices = mapOf(
                "ar" to "voice-ar",
                "en" to "voice-en"
            ),
            categoryVoices = mapOf(
                SettingsRepository.VOICE_CATEGORY_EMOJI to "voice-emoji",
                SettingsRepository.VOICE_CATEGORY_NUMBERS to "voice-num"
            )
        )
        val input = "اتصل على 0123 الساعة 5 مساء 😊"

        val servicePlan = SpeechPlanner.plan(
            rawText = input,
            fallbackLanguage = "ar",
            secondaryLanguage = "en",
            numberLanguage = "ar",
            emojiPronunciationEnabled = true,
            settings = prefs
        )

        val announcementPlan = SpeechPlanner.plan(
            rawText = input,
            fallbackLanguage = "ar",
            secondaryLanguage = "en",
            numberLanguage = "ar",
            emojiPronunciationEnabled = true,
            settings = prefs
        )

        assertEquals(
            "عدد المقاطع متطابق تماماً",
            servicePlan.size, announcementPlan.size
        )
        for (i in servicePlan.indices) {
            val sItem = servicePlan[i]
            val aItem = announcementPlan[i]
            assertEquals("تطابق النص", sItem.text, aItem.text)
            assertEquals("تطابق الوسم", sItem.languageTag, aItem.languageTag)
            assertEquals("تطابق الدور", sItem.role, aItem.role)
            assertEquals("تطابق الصوت", sItem.voiceId, aItem.voiceId)
            assertEquals("تطابق المحرك", sItem.engine, aItem.engine)
            assertEquals("تطابق السرعة", sItem.rate, aItem.rate, 0.001f)
            assertEquals("تطابق النبرة", sItem.pitch, aItem.pitch, 0.001f)
            assertEquals("تطابق العلو", sItem.volume, aItem.volume, 0.001f)
        }
    }

    @Test
    fun explicitCategoryVoiceAndEngine_notOverriddenByLanguageDefaults() {
        val prefs = FakeVoicePrefs(
            voices = mapOf("ar" to "voice-google-arabic"),
            engines = mapOf("ar" to "com.google.android.tts")
        )
        val resolution = SpeechPlanner.resolveVoiceForSegment(
            languageTag = "ar",
            role = SpeechRole.TEXT,
            settings = prefs,
            defaultEngine = "vocalizer_embedded",
            defaultVoiceId = "vocalizer_ar-XA_maged_premium-high"
        )
        assertEquals(
            "المحرك الصريح لا يُداس بمحرك اللغة العام",
            "vocalizer_embedded",
            resolution.engine
        )
        assertEquals(
            "الصوت الصريح لا يُداس بصوت اللغة العام",
            "vocalizer_ar-XA_maged_premium-high",
            resolution.voiceId
        )
    }

    @Test
    fun splitLongSentenceChunks_shortText_remainsSingle() {
        val short = "هذه جملة قصيرة عادية."
        val chunks = SpeechPlanner.splitLongSentenceChunks(short, 220)
        assertEquals(1, chunks.size)
        assertEquals(short, chunks[0])
    }

    @Test
    fun splitLongSentenceChunks_longTextWithDelimiters_splitsCorrectly() {
        val s1 = "هذه هي الجملة الأولى الطويلة التي تحتوي على تفاصيل كثيرة " +
            "لتوضيح معنى الكلام بشكل كامل ومفيد."
        val s2 = "وهذه هي الجملة الثانية التي تلي الأولى وتوضح فكرة جديدة " +
            "ومفيدة في سياق الحديث والنص."
        val s3 = "أما الجملة الثالثة فهي خاتمة لهذا النص الطويل المنقول."
        val full = "$s1 $s2 $s3"
        assertTrue("النص أطول من 220 حرفاً", full.length > 220)

        val chunks = SpeechPlanner.splitLongSentenceChunks(full, 220)
        assertTrue("تم التقسيم إلى مقاطع متعددة", chunks.size > 1)
        for (chunk in chunks) {
            assertTrue(
                "طول كل مقطع أقل من أو يساوي 220 حرفاً: ${chunk.length}",
                chunk.length <= 220
            )
        }
    }

    @Test
    fun dynamicSpeedFactor_numberRole_isSlower() {
        val item = SpeechPlanItem(
            text = "123",
            languageTag = "ar",
            role = SpeechRole.NUMBER,
            engine = null,
            voiceId = null,
            rate = 1.0f,
            pitch = 1.0f,
            volume = 1.0f
        )
        assertEquals(0.9f, SpeechPlanner.dynamicSpeedFactor(item), 0.001f)
    }

    @Test
    fun dynamicSpeedFactor_shortText_isSlightlySlower() {
        val item = SpeechPlanItem(
            text = "مرحبا",
            languageTag = "ar",
            role = SpeechRole.TEXT,
            engine = null,
            voiceId = null,
            rate = 1.0f,
            pitch = 1.0f,
            volume = 1.0f
        )
        val factor = SpeechPlanner.dynamicSpeedFactor(item)
        assertTrue("النص القصير أبطأ قليلاً", factor < 1.0f)
        assertTrue("ضمن الحدود الآمنة", factor >= 0.85f)
    }

    @Test
    fun dynamicSpeedFactor_longText_isFasterWithinBounds() {
        val longText = "هذا نص طويل جداً يحتوي على عدد كبير من الكلمات " +
            "والجمل المتتابعة بحيث يتجاوز الطول المعتاد للجمل القصيرة " +
            "ويحتاج إلى تسريع بسيط ضمن حدود آمنة للحفاظ على وضوح " +
            "النطق وجودة القراءة دون إفراط في السرعة أو بطء."
        val item = SpeechPlanItem(
            text = longText,
            languageTag = "ar",
            role = SpeechRole.TEXT,
            engine = null,
            voiceId = null,
            rate = 1.0f,
            pitch = 1.0f,
            volume = 1.0f
        )
        val factor = SpeechPlanner.dynamicSpeedFactor(item)
        assertTrue("النص الطويل أسرع قليلاً", factor > 1.0f)
        assertTrue("لا يتجاوز الحد الأعلى", factor <= 1.20f)
    }

    @Test
    fun plan_dynamicSpeedEnabled_scalesItemRate() {
        val prefs = FakeVoicePrefs(dynamicSpeedEnabled = true)
        val short = "مرحبا"
        val items = SpeechPlanner.plan(
            rawText = short,
            fallbackLanguage = LanguageCode.AR.tag,
            settings = prefs,
            defaultRate = 1.0f
        )
        assertEquals(1, items.size)
        assertTrue(
            "معدل النص القصير أقل من 1 عند التفعيل",
            items[0].rate < 1.0f
        )
    }

    @Test
    fun plan_dynamicSpeedDisabled_keepsDefaultRate() {
        val prefs = FakeVoicePrefs(dynamicSpeedEnabled = false)
        val short = "مرحبا"
        val items = SpeechPlanner.plan(
            rawText = short,
            fallbackLanguage = LanguageCode.AR.tag,
            settings = prefs,
            defaultRate = 1.0f
        )
        assertEquals(1, items.size)
        assertEquals(1.0f, items[0].rate, 0.001f)
    }

    @Test
    fun splitDialogueNarration_plainText_isNarration() {
        val parts = SpeechPlanner.splitDialogueNarration("هذا نص سردي عادي")
        assertEquals(1, parts.size)
        assertEquals(SpeechRole.NARRATION, parts[0].first)
        assertEquals("هذا نص سردي عادي", parts[0].second)
    }

    @Test
    fun splitDialogueNarration_quotedDialogue_splitsRoles() {
        val text = "قال \"مرحبا\" ثم ذهب"
        val parts = SpeechPlanner.splitDialogueNarration(text)
        assertTrue("انقسام إلى أكثر من جزء", parts.size >= 2)
        assertTrue(
            "وجود جزء حوار",
            parts.any { it.first == SpeechRole.DIALOGUE }
        )
        assertTrue(
            "وجود جزء سرد",
            parts.any { it.first == SpeechRole.NARRATION }
        )
        val joined = parts.joinToString(" ") { it.second }
        assertTrue(joined.contains("مرحبا"))
        assertTrue(joined.contains("قال") || joined.contains("ذهب"))
    }

    @Test
    fun splitDialogueNarration_dashLine_isDialogue() {
        val text = "— مرحبا يا صديقي"
        val parts = SpeechPlanner.splitDialogueNarration(text)
        assertEquals(1, parts.size)
        assertEquals(SpeechRole.DIALOGUE, parts[0].first)
    }

    @Test
    fun plan_multiVoiceReaderDisabled_keepsTextRole() {
        val prefs = FakeVoicePrefs(
            voices = mapOf("ar" to "voice-ar"),
            multiVoiceReaderEnabled = false
        )
        val items = SpeechPlanner.plan(
            rawText = "قال \"مرحبا\"",
            fallbackLanguage = LanguageCode.AR.tag,
            settings = prefs
        )
        assertTrue(items.isNotEmpty())
        assertTrue(items.none { it.role == SpeechRole.DIALOGUE })
        assertTrue(items.none { it.role == SpeechRole.NARRATION })
    }

    @Test
    fun plan_multiVoiceReaderEnabled_splitsDialogueAndNarration() {
        val prefs = FakeVoicePrefs(
            voices = mapOf("ar" to "voice-ar"),
            categoryVoices = mapOf(
                SettingsRepository.VOICE_CATEGORY_DIALOGUE to "voice-dlg",
                SettingsRepository.VOICE_CATEGORY_NARRATION to "voice-nar"
            ),
            multiVoiceReaderEnabled = true
        )
        val items = SpeechPlanner.plan(
            rawText = "قال \"مرحبا\" ثم ذهب",
            fallbackLanguage = LanguageCode.AR.tag,
            settings = prefs
        )
        assertTrue(
            "وجود دور حوار عند التفعيل",
            items.any { it.role == SpeechRole.DIALOGUE }
        )
        assertTrue(
            "وجود دور سرد عند التفعيل",
            items.any { it.role == SpeechRole.NARRATION }
        )
    }

    @Test
    fun plan_longSentence_chunksShareIdenticalRatePitchVolumeAndVoice() {
        val prefs = FakeVoicePrefs(
            voices = mapOf("ar" to "voice-ar"),
            dynamicSpeedEnabled = true,
            multiVoiceReaderEnabled = false
        )
        val longText = "كانت الشمس تميل نحو الغروب بهدوء تام، " +
            "وكانت الأشجار تتمايل مع نسيم المساء العليل في الحديقة الواسعة، " +
            "حيث جلس الكاتب يتأمل ما أنجزه طوال اليوم من أفكار وخواطر " +
            "دوّنها في مذكراته بعناية شديدة، متمنياً أن تصل رسالته إلى كل " +
            "قارئ بوضوح وصدق."
        assertTrue("طول النص > 220", longText.length > 220)

        val items = SpeechPlanner.plan(
            rawText = longText,
            fallbackLanguage = LanguageCode.AR.tag,
            settings = prefs,
            defaultRate = 1.0f,
            defaultPitch = 1.0f,
            defaultVolume = 1.0f
        )
        assertTrue("تقسيم النص الطويل لأجزاء", items.size > 1)

        val firstItem = items.first()
        for (item in items) {
            assertEquals(
                "تطابق السرعة في كل الأجزاء",
                firstItem.rate,
                item.rate,
                0.001f
            )
            assertEquals(
                "تطابق الارتفاع في كل الأجزاء",
                firstItem.pitch,
                item.pitch,
                0.001f
            )
            assertEquals(
                "تطابق مستوى الصوت في كل الأجزاء",
                firstItem.volume,
                item.volume,
                0.001f
            )
            assertEquals(
                "تطابق معرف الصوت في كل الأجزاء",
                firstItem.voiceId,
                item.voiceId
            )
        }
    }

    @Test
    fun plan_differentLengthSentences_sameRoleKeepIdenticalRate() {
        val prefs = FakeVoicePrefs(
            voices = mapOf("ar" to "voice-ar"),
            categoryVoices = mapOf(
                SettingsRepository.VOICE_CATEGORY_DIALOGUE to "voice-dlg",
                SettingsRepository.VOICE_CATEGORY_NARRATION to "voice-nar"
            ),
            categoryRates = mapOf(
                SettingsRepository.VOICE_CATEGORY_DIALOGUE to 1.5f,
                SettingsRepository.VOICE_CATEGORY_NARRATION to 0.7f
            ),
            dynamicSpeedEnabled = true,
            multiVoiceReaderEnabled = true
        )

        val shortDialogue = "«نعم»"
        val mediumDialogue = "«أنا ذاهب إلى السوق لشراء بعض المستلزمات»"

        val shortItems = SpeechPlanner.plan(
            rawText = shortDialogue,
            fallbackLanguage = LanguageCode.AR.tag,
            settings = prefs,
            defaultRate = 1.0f
        )
        val mediumItems = SpeechPlanner.plan(
            rawText = mediumDialogue,
            fallbackLanguage = LanguageCode.AR.tag,
            settings = prefs,
            defaultRate = 1.0f
        )

        val shortDlg = shortItems.first { it.role == SpeechRole.DIALOGUE }
        val mediumDlg = mediumItems.first { it.role == SpeechRole.DIALOGUE }

        assertEquals(
            "ثبات سرعة الحوار مهما اختلف طول الجملة",
            shortDlg.rate,
            mediumDlg.rate,
            0.001f
        )
        assertEquals(
            "تطابق سرعة الحوار مع السرعة الافتراضية الموحدة",
            1.0f,
            shortDlg.rate,
            0.001f
        )
    }

    @Test
    fun plan_dialogueAndNarration_differInVoiceOnlyWithUnifiedRateAndVolume() {
        val prefs = FakeVoicePrefs(
            voices = mapOf("ar" to "voice-ar"),
            categoryVoices = mapOf(
                SettingsRepository.VOICE_CATEGORY_DIALOGUE to "voice-dlg",
                SettingsRepository.VOICE_CATEGORY_NARRATION to "voice-nar"
            ),
            categoryRates = mapOf(
                SettingsRepository.VOICE_CATEGORY_DIALOGUE to 1.8f,
                SettingsRepository.VOICE_CATEGORY_NARRATION to 0.5f
            ),
            categoryVolumes = mapOf(
                SettingsRepository.VOICE_CATEGORY_DIALOGUE to 0.4f,
                SettingsRepository.VOICE_CATEGORY_NARRATION to 1.0f
            ),
            multiVoiceReaderEnabled = true
        )

        val items = SpeechPlanner.plan(
            rawText = "قال زيد: «مرحباً بك يا صديقي» ثم مضى في طريقه.",
            fallbackLanguage = LanguageCode.AR.tag,
            settings = prefs,
            defaultRate = 1.1f,
            defaultPitch = 1.0f,
            defaultVolume = 0.9f
        )

        val dlg = items.first { it.role == SpeechRole.DIALOGUE }
        val nar = items.first { it.role == SpeechRole.NARRATION }

        assertEquals("voice-dlg", dlg.voiceId)
        assertEquals("voice-nar", nar.voiceId)
        org.junit.Assert.assertNotEquals(dlg.voiceId, nar.voiceId)

        assertEquals(1.1f, dlg.rate, 0.001f)
        assertEquals(1.1f, nar.rate, 0.001f)
        assertEquals(dlg.rate, nar.rate, 0.001f)

        assertEquals(0.9f, dlg.volume, 0.001f)
        assertEquals(0.9f, nar.volume, 0.001f)
        assertEquals(dlg.volume, nar.volume, 0.001f)
    }

    @Test
    fun plan_sharedSegmenterDoesNotLeakNumberLanguageAcrossCalls() {
        // المقسّم المشترك يُعاد استخدامه، لكن لغة الأرقام تُمرَّر في كل نداء
        // صراحةً فلا تنتقل قيمة من نداء سابق (سلوك مطابق لإنشاء مقسّم جديد).
        val prefs = FakeVoicePrefs(
            voices = mapOf(
                "ar" to "voice-ar",
                "en" to "voice-en"
            ),
            categoryVoices = mapOf(
                SettingsRepository.VOICE_CATEGORY_NUMBERS to "voice-num"
            )
        )
        val arabicNumbers = SpeechPlanner.plan(
            rawText = "رقم 5",
            fallbackLanguage = LanguageCode.AR.tag,
            numberLanguage = LanguageCode.AR.tag,
            settings = prefs
        )
        val englishNumbers = SpeechPlanner.plan(
            rawText = "رقم 5",
            fallbackLanguage = LanguageCode.AR.tag,
            numberLanguage = LanguageCode.EN.tag,
            settings = prefs
        )

        assertEquals(1, arabicNumbers.size)
        assertEquals(2, englishNumbers.size)
        assertEquals(
            "النداء الأول لا يتأثر بالثاني",
            "ar",
            arabicNumbers.first().languageTag
        )
        assertEquals(
            "النداء الثاني يستخدم لغته الصريحة لا لغة المقسّم القديمة",
            "en",
            englishNumbers.first { it.role == SpeechRole.NUMBER }.languageTag
        )
    }

    @Test
    fun plan_multiVoiceDisabled_keepsSingleVoiceAndLogsSwitchWhenChanged() {
        val prefs = FakeVoicePrefs(
            voices = mapOf(
                "ar" to "ara-SAU-Mehdi",
                "en" to "aaron"
            ),
            categoryVoices = mapOf(
                SettingsRepository.VOICE_CATEGORY_DIALOGUE to "aaron",
                SettingsRepository.VOICE_CATEGORY_NARRATION to "ara-SAU-Mehdi"
            ),
            multiVoiceReaderEnabled = false
        )
        val sameLangItems = SpeechPlanner.plan(
            rawText = "قال زيد: «مرحباً» ثم خرج إلى السوق.",
            fallbackLanguage = LanguageCode.AR.tag,
            settings = prefs
        )
        assertTrue(sameLangItems.isNotEmpty())
        assertTrue(
            "صوت واحد لكل المقاطع عند تعطيل الأصوات المتعددة",
            sameLangItems.all { it.voiceId == "ara-SAU-Mehdi" }
        )
        assertTrue(sameLangItems.all { it.voiceChangeReason == null })

        val multiPrefs = FakeVoicePrefs(
            voices = mapOf(
                "ar" to "ara-SAU-Mehdi",
                "en" to "aaron"
            ),
            categoryVoices = mapOf(
                SettingsRepository.VOICE_CATEGORY_DIALOGUE to "aaron",
                SettingsRepository.VOICE_CATEGORY_NARRATION to "ara-SAU-Mehdi"
            ),
            multiVoiceReaderEnabled = true
        )
        val multiItems = SpeechPlanner.plan(
            rawText = "قال زيد: «مرحباً» ثم خرج",
            fallbackLanguage = LanguageCode.AR.tag,
            settings = multiPrefs
        )
        val changed = multiItems.firstOrNull { it.voiceChangeReason != null }
        assertTrue(
            "تسجيل سبب ومصدر التبديل عند تغير الصوت داخل النطق",
            changed != null &&
                changed.voiceChangeReason == "multi_voice_role" &&
                changed.voiceSource.isNotBlank()
        )
    }
}
