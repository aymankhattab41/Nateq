package com.aymankhattab.nateq.core.audio.engine

import android.content.Context
import android.util.Log
import com.aymankhattab.nateq.core.audio.enginehost.HostLog
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.data.VoicePrefsProvider
import com.aymankhattab.nateq.core.engine.EngineMarkers
import com.aymankhattab.nateq.engine.EmojiSpeech
import com.aymankhattab.nateq.engine.SpeechPart
import com.aymankhattab.nateq.util.LanguageCode
import com.aymankhattab.nateq.util.TextLogFingerprint
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** مسجّل توجيه النطق في السجل وفي ملف التشخيص معاً. */
object SpeechRoutingLog {
    private const val FILE_NAME = "speech_routing_diagnostics.txt"
    private const val MAX_FILE_BYTES = 48_000L
    private val lock = Any()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun record(
        context: Context?,
        text: String,
        language: String,
        role: String,
        requestedVoice: String?,
        usedVoice: String?,
        engine: String?,
        substitutionReason: String? = null
    ) {
        val textDesc = TextLogFingerprint.describe(text)
        val reqV = requestedVoice?.ifBlank { null } ?: "default"
        val actV = usedVoice?.ifBlank { null } ?: "default"
        val eng = engine?.ifBlank { null } ?: "default"
        val sub = substitutionReason?.ifBlank { null } ?: "none"
        val line = "[SpeechRouting] النص=$textDesc اللغة='$language' " +
            "الدور='$role' المطلوب='$reqV' المستخدم='$actV' " +
            "المحرك='$eng' الاستبدال='$sub'"
        runCatching { Log.i("SpeechRouting", line) }
        runCatching { HostLog.i("speech_routing", line) }
        val cacheDir = context?.cacheDir ?: return
        runCatching {
            synchronized(lock) {
                val file = File(cacheDir, FILE_NAME)
                if (file.exists() && file.length() > MAX_FILE_BYTES) {
                    val kept = file.readLines().takeLast(120)
                        .joinToString("\n")
                    file.writeText(
                        if (kept.isEmpty()) "" else "$kept\n"
                    )
                }
                val ts = timeFmt.format(Date())
                file.appendText("[$ts] $line\n")
            }
        }
    }

    fun readRecentLines(
        context: Context,
        maxLines: Int = 150
    ): List<String> = runCatching {
        val file = File(context.cacheDir, FILE_NAME)
        if (!file.isFile) return emptyList()
        synchronized(lock) {
            file.readLines().takeLast(maxLines)
        }
    }.getOrDefault(emptyList())
}


/**
 * بند نطق فردي داخل خطة النطق الموحدة:
 * يحمل النص، والوسم اللغوي، والدور، والصوت/المحرك ومعاملات النطق المحلولة.
 */
data class SpeechPlanItem(
    val text: String,
    val languageTag: String,
    val role: SpeechRole,
    val engine: String?,
    val voiceId: String?,
    val rate: Float = 1.0f,
    val pitch: Float = 1.0f,
    val volume: Float = 1.0f,
    val rateUser: Float = rate,
    val ratePlanned: Float = rate,
    val rateSent: Float = SpeechRatePolicy.clamp(rate),
    val appliedFactor: Float = 1.0f,
    val factorSource: String = "none",
    val voiceSource: String = VoiceResolutionPolicy.SOURCE_LANGUAGE_DEFAULT,
    val voiceChangeReason: String? = null
)

/**
 * نتيجة حل الصوت والمحرك والأشرطة لمقطع محدد.
 */
data class VoiceResolution(
    val engine: String?,
    val voiceId: String?,
    val rate: Float = 1.0f,
    val pitch: Float = 1.0f,
    val volume: Float = 1.0f,
    val voiceSource: String = VoiceResolutionPolicy.SOURCE_LANGUAGE_DEFAULT
)

/**
 * مخطط النطق الموحّد المشترك بين مسار الخدمة ومسار الإعلانات (ع٤٢-8 و ع٤٢-9).
 * يضمن اتساق الأصوات والأدوار وتطبيق القاموس أولاً وحل الإيموجي والأرقام.
 */
object SpeechPlanner {
    private const val TAG = "SpeechPlanner"

    // مقسّم واحد يُعاد استخدامه في كل نداءات plan، ما لم يُحقن مقسّم مخصّص.
    // اللغة تُمرَّر صراحةً إلى segment لذا لا حالة متغيرة بين النداءات.
    private val sharedSegmenter = LanguageSegmenter()

    /**
     * حلّ الصوت في دالة واحدة مشتركة لكل المسارات (الخدمة والإعلانات).
     * يُعاد بها نفس المحرك والصوت لكل مقاطع العائلة الواحدة (ع٤٢-8).
     */
    fun resolveVoiceForSegment(
        languageTag: String,
        role: SpeechRole,
        settings: VoicePrefsProvider?,
        defaultEngine: String? = null,
        defaultVoiceId: String? = null,
        defaultRate: Float = 1.0f,
        defaultPitch: Float = 1.0f,
        defaultVolume: Float = 1.0f
    ): VoiceResolution {
        val canonicalTag = when {
            LanguageCode.isArabic(languageTag) -> LanguageCode.AR.tag
            LanguageCode.isEnglish(languageTag) -> LanguageCode.EN.tag
            else -> languageTag.substringBefore('-')
                .substringBefore('_').trim().lowercase()
        }

        val categoryVoice = when (role) {
            SpeechRole.EMOJI -> runCatching {
                settings?.getPreferredVoiceIdForCategory(
                    SettingsRepository.VOICE_CATEGORY_EMOJI
                )
            }.getOrNull()
            SpeechRole.NUMBER -> runCatching {
                settings?.getPreferredVoiceIdForCategory(
                    SettingsRepository.VOICE_CATEGORY_NUMBERS
                )
            }.getOrNull()
            SpeechRole.DIALOGUE -> runCatching {
                settings?.getPreferredVoiceIdForCategory(
                    SettingsRepository.VOICE_CATEGORY_DIALOGUE
                )
            }.getOrNull()
            SpeechRole.NARRATION -> runCatching {
                settings?.getPreferredVoiceIdForCategory(
                    SettingsRepository.VOICE_CATEGORY_NARRATION
                )
            }.getOrNull()
            SpeechRole.TEXT -> null
        }

        val rawLangVoice = runCatching {
            settings?.getVoiceForLanguage(languageTag)
                ?: settings?.getVoiceForLanguage(canonicalTag)
        }.getOrNull()

        val rawLangEngine = runCatching {
            settings?.getEngineForLanguage(languageTag)
                ?: settings?.getEngineForLanguage(canonicalTag)
        }.getOrNull()

        val repairCtx = settings?.resolveAppContext()
            ?: VoiceResolutionPolicy.currentContext()
        val (langEngine, langVoice) = if (repairCtx != null &&
            !rawLangVoice.isNullOrBlank()
        ) {
            VoiceResolutionPolicy.repairLanguageVoice(
                context = repairCtx,
                languageTag = languageTag,
                engine = rawLangEngine,
                voiceId = rawLangVoice
            )
        } else {
            Pair(rawLangEngine, rawLangVoice)
        }

        val categoryEngine = when (role) {
            SpeechRole.EMOJI -> runCatching {
                settings?.getEngineForCategory(
                    SettingsRepository.VOICE_CATEGORY_EMOJI
                )
            }.getOrNull()
            SpeechRole.NUMBER -> runCatching {
                settings?.getEngineForCategory(
                    SettingsRepository.VOICE_CATEGORY_NUMBERS
                )
            }.getOrNull()
            SpeechRole.DIALOGUE -> runCatching {
                settings?.getEngineForCategory(
                    SettingsRepository.VOICE_CATEGORY_DIALOGUE
                )
            }.getOrNull()
            SpeechRole.NARRATION -> runCatching {
                settings?.getEngineForCategory(
                    SettingsRepository.VOICE_CATEGORY_NARRATION
                )
            }.getOrNull()
            SpeechRole.TEXT -> null
        }

        val resolved = VoiceResolutionPolicy.resolve(
            role = role,
            languageTag = languageTag,
            categoryVoice = categoryVoice,
            appVoice = defaultVoiceId,
            contactVoice = null,
            languageDefaultVoice = langVoice,
            categoryEngine = categoryEngine
        )

        val targetEngine = when (resolved.source) {
            VoiceResolutionPolicy.SOURCE_CATEGORY_EMOJI -> runCatching {
                settings?.getEngineForCategory(
                    SettingsRepository.VOICE_CATEGORY_EMOJI
                )
            }.getOrNull() ?: defaultEngine
            VoiceResolutionPolicy.SOURCE_CATEGORY_NUMBER -> runCatching {
                settings?.getEngineForCategory(
                    SettingsRepository.VOICE_CATEGORY_NUMBERS
                )
            }.getOrNull() ?: defaultEngine
            VoiceResolutionPolicy.SOURCE_CATEGORY_DIALOGUE -> runCatching {
                settings?.getEngineForCategory(
                    SettingsRepository.VOICE_CATEGORY_DIALOGUE
                )
            }.getOrNull() ?: defaultEngine
            VoiceResolutionPolicy.SOURCE_CATEGORY_NARRATION -> runCatching {
                settings?.getEngineForCategory(
                    SettingsRepository.VOICE_CATEGORY_NARRATION
                )
            }.getOrNull() ?: defaultEngine
            else -> defaultEngine ?: langEngine
        }

        val isDialogueOrNarration = role == SpeechRole.DIALOGUE ||
            role == SpeechRole.NARRATION ||
            resolved.source == VoiceResolutionPolicy.SOURCE_CATEGORY_DIALOGUE ||
            resolved.source == VoiceResolutionPolicy.SOURCE_CATEGORY_NARRATION

        val categoryForSource = when (resolved.source) {
            VoiceResolutionPolicy.SOURCE_CATEGORY_EMOJI ->
                SettingsRepository.VOICE_CATEGORY_EMOJI
            VoiceResolutionPolicy.SOURCE_CATEGORY_NUMBER,
            VoiceResolutionPolicy.SOURCE_CATEGORY_NUMBER_PARAMS ->
                SettingsRepository.VOICE_CATEGORY_NUMBERS
            VoiceResolutionPolicy.SOURCE_CATEGORY_DIALOGUE ->
                SettingsRepository.VOICE_CATEGORY_DIALOGUE
            VoiceResolutionPolicy.SOURCE_CATEGORY_NARRATION ->
                SettingsRepository.VOICE_CATEGORY_NARRATION
            else -> null
        }

        // عند تمييز السرد والحوار: يختلف الصوت فقط وتثبت السرعة والارتفاع
        // ومستوى الصوت تماماً كالنص العادي دون تطبيق معدلات الفئة المتفاوتة
        val rate = if (!isDialogueOrNarration && categoryForSource != null) {
            if (settings?.hasExplicitSpeechRateForCategory(
                    categoryForSource
                ) == true
            ) {
                settings?.getSpeechRateForCategory(categoryForSource)
                    ?: defaultRate
            } else {
                defaultRate
            }
        } else {
            val langRate = settings?.getSpeechRateOrNull(languageTag)
                ?: settings?.getSpeechRateOrNull(canonicalTag)
            langRate ?: defaultRate
        }

        val pitch = if (!isDialogueOrNarration && categoryForSource != null) {
            if (settings?.hasExplicitPitchForCategory(
                    categoryForSource
                ) == true
            ) {
                settings?.getPitchForCategory(categoryForSource)
                    ?: defaultPitch
            } else {
                defaultPitch
            }
        } else {
            val langPitch = settings?.getPitchOrNull(languageTag)
                ?: settings?.getPitchOrNull(canonicalTag)
            langPitch ?: defaultPitch
        }

        val volume = if (!isDialogueOrNarration && categoryForSource != null) {
            if (settings?.hasExplicitVolumeForCategory(
                    categoryForSource
                ) == true
            ) {
                settings?.getVolumeForCategory(categoryForSource)
                    ?: defaultVolume
            } else {
                defaultVolume
            }
        } else {
            val langVol = settings?.getVolumeOrNull(languageTag)
                ?: settings?.getVolumeOrNull(canonicalTag)
            langVol ?: defaultVolume
        }

        return VoiceResolution(
            engine = targetEngine,
            voiceId = resolved.voiceId,
            rate = rate,
            pitch = pitch,
            volume = volume,
            voiceSource = resolved.source
        )
    }

    /**
     * يخطط النطق بالكامل:
     * 1. القاموس مطبَّق قبل هذا المستوى عبر TextProcessor وDictionaryStep،
     *    فالنص المستلم هنا نهائي ولا يوجد معامل قاموس ميت هنا.
     * 2. تقسيم الإيموجي إن كان مفعلاً.
     * 3. تقسيم المقاطع اللغوية والأرقام عبر LanguageSegmenter.
     * 4. حل الأصوات والمحركات موحداً.
     * 5. تسجيل debug تفصيلي لكل مقطع.
     */
    fun plan(
        rawText: String,
        fallbackLanguage: String = LanguageCode.AR.tag,
        secondaryLanguage: String = LanguageCode.EN.tag,
        numberLanguage: String = LanguageSegmenter.NUMBER_LANG_AUTO,
        emojiPronunciationEnabled: Boolean = false,
        settings: VoicePrefsProvider? = null,
        defaultEngine: String? = null,
        defaultVoiceId: String? = null,
        defaultRate: Float = 1.0f,
        defaultPitch: Float = 1.0f,
        defaultVolume: Float = 1.0f,
        segmenter: LanguageSegmenter? = null,
        diagnosticsEnabled: Boolean? = null
    ): List<SpeechPlanItem> {
        if (rawText.isEmpty()) return emptyList()

        val emojiSetting = runCatching {
            settings?.getEmojiPronunciationLanguage()
        }.getOrNull()
        val emojiVoice = runCatching {
            settings?.getPreferredVoiceIdForCategory(
                SettingsRepository.VOICE_CATEGORY_EMOJI
            )
        }.getOrNull()
        val resolvedEmojiLang = EmojiLanguageResolver.resolve(
            emojiSetting = emojiSetting,
            contextLanguage = fallbackLanguage,
            emojiVoiceId = emojiVoice,
            fallbackLanguage = fallbackLanguage
        )
        val isArabicEmoji = LanguageCode.isArabic(resolvedEmojiLang)

        // خطوة 2: تقسيم الإيموجي إن كان مفعلاً
        val parts = if (emojiPronunciationEnabled) {
            runCatching {
                EmojiSpeech.split(rawText, isArabicEmoji)
            }.getOrDefault(listOf(SpeechPart(rawText, false)))
        } else {
            listOf(SpeechPart(rawText, false))
        }

        val activeSegmenter = segmenter ?: sharedSegmenter
        val diagnostics = diagnosticsEnabled ?: runCatching {
            settings?.isLanguageDiagnosticsEnabled() ?: false
        }.getOrDefault(false)
        val multiVoiceEnabled = runCatching {
            settings?.isMultiVoiceReaderEnabled() == true
        }.getOrDefault(false)
        LanguageSegmenter.diagnosticsEnabled = diagnostics
        LatinLanguageDetector.diagnosticsEnabled = diagnostics

        val items = ArrayList<SpeechPlanItem>()

        for (part in parts) {
            if (part.isEmojiName) {
                val emojiLang = resolvedEmojiLang
                val resolved = resolveVoiceForSegment(
                    languageTag = emojiLang,
                    role = SpeechRole.EMOJI,
                    settings = settings,
                    defaultEngine = defaultEngine,
                    defaultVoiceId = defaultVoiceId,
                    defaultRate = defaultRate,
                    defaultPitch = defaultPitch,
                    defaultVolume = defaultVolume
                )
                val cleanEmoji = part.text
                    .replace(EngineMarkers.NUMBER_MARK_START, "")
                    .replace(EngineMarkers.NUMBER_MARK_END, "")
                items.add(
                    SpeechPlanItem(
                        text = cleanEmoji,
                        languageTag = emojiLang,
                        role = SpeechRole.EMOJI,
                        engine = resolved.engine,
                        voiceId = resolved.voiceId,
                        rate = resolved.rate,
                        pitch = resolved.pitch,
                        volume = resolved.volume,
                        voiceSource = resolved.voiceSource
                    )
                )
            } else {
                val segs = activeSegmenter.segment(
                    text = part.text,
                    fallbackLanguage = fallbackLanguage,
                    secondaryLanguage = secondaryLanguage,
                    numberLanguage = numberLanguage
                )
                val routingCtx = settings?.resolveAppContext()
                    ?: VoiceResolutionPolicy.currentContext()
                val textNeighborLang = segs.firstOrNull {
                    it.role == SpeechRole.TEXT && it.languageTag.isNotBlank()
                }?.languageTag
                for (seg in segs) {
                    val isNumCandidate = seg.role == SpeechRole.NUMBER ||
                        seg.isNumericOnly()
                    val cleanSegText = seg.text
                        .replace(EngineMarkers.NUMBER_MARK_START, "")
                        .replace(EngineMarkers.NUMBER_MARK_END, "")
                    if (isNumCandidate) {
                        val sentenceLang = textNeighborLang ?: fallbackLanguage
                        runCatching {
                            Log.i(
                                TAG,
                                "NUMBER_LANG value=$numberLanguage " +
                                    "sentenceLang=$sentenceLang " +
                                    "tag=${seg.languageTag}"
                            )
                        }
                        val numRes = resolveVoiceForSegment(
                            languageTag = seg.languageTag,
                            role = SpeechRole.NUMBER,
                            settings = settings,
                            defaultEngine = defaultEngine,
                            defaultVoiceId = defaultVoiceId,
                            defaultRate = defaultRate,
                            defaultPitch = defaultPitch,
                            defaultVolume = defaultVolume
                        )
                        val textRes = resolveVoiceForSegment(
                            languageTag = seg.languageTag,
                            role = SpeechRole.TEXT,
                            settings = settings,
                            defaultEngine = defaultEngine,
                            defaultVoiceId = defaultVoiceId,
                            defaultRate = defaultRate,
                            defaultPitch = defaultPitch,
                            defaultVolume = defaultVolume
                        )
                        val role = if (numRes != textRes) {
                            SpeechRole.NUMBER
                        } else {
                            SpeechRole.TEXT
                        }
                        val resolved = if (role == SpeechRole.NUMBER) {
                            numRes
                        } else {
                            textRes
                        }
                        SpeechRoutingLog.record(
                            context = routingCtx,
                            text = cleanSegText,
                            language = seg.languageTag,
                            role = role.name,
                            requestedVoice = defaultVoiceId,
                            usedVoice = resolved.voiceId,
                            engine = resolved.engine
                        )
                        items.add(
                            SpeechPlanItem(
                                text = cleanSegText,
                                languageTag = seg.languageTag,
                                role = role,
                                engine = resolved.engine,
                                voiceId = resolved.voiceId,
                                rate = resolved.rate,
                                pitch = resolved.pitch,
                                volume = resolved.volume,
                                voiceSource = resolved.voiceSource
                            )
                        )
                    } else if (multiVoiceEnabled) {
                        val roleChunks = splitDialogueNarration(cleanSegText)
                        for ((chunkRole, chunkText) in roleChunks) {
                            if (chunkText.isBlank()) continue
                            val resolved = resolveVoiceForSegment(
                                languageTag = seg.languageTag,
                                role = chunkRole,
                                settings = settings,
                                defaultEngine = defaultEngine,
                                defaultVoiceId = defaultVoiceId,
                                defaultRate = defaultRate,
                                defaultPitch = defaultPitch,
                                defaultVolume = defaultVolume
                            )
                            SpeechRoutingLog.record(
                                context = routingCtx,
                                text = chunkText,
                                language = seg.languageTag,
                                role = chunkRole.name,
                                requestedVoice = defaultVoiceId,
                                usedVoice = resolved.voiceId,
                                engine = resolved.engine
                            )
                            items.add(
                                SpeechPlanItem(
                                    text = chunkText,
                                    languageTag = seg.languageTag,
                                    role = chunkRole,
                                    engine = resolved.engine,
                                    voiceId = resolved.voiceId,
                                    rate = resolved.rate,
                                    pitch = resolved.pitch,
                                    volume = resolved.volume,
                                    voiceSource = resolved.voiceSource
                                )
                            )
                        }
                    } else {
                        val resolved = resolveVoiceForSegment(
                            languageTag = seg.languageTag,
                            role = SpeechRole.TEXT,
                            settings = settings,
                            defaultEngine = defaultEngine,
                            defaultVoiceId = defaultVoiceId,
                            defaultRate = defaultRate,
                            defaultPitch = defaultPitch,
                            defaultVolume = defaultVolume
                        )
                        SpeechRoutingLog.record(
                            context = routingCtx,
                            text = cleanSegText,
                            language = seg.languageTag,
                            role = SpeechRole.TEXT.name,
                            requestedVoice = defaultVoiceId,
                            usedVoice = resolved.voiceId,
                            engine = resolved.engine
                        )
                        items.add(
                            SpeechPlanItem(
                                text = cleanSegText,
                                languageTag = seg.languageTag,
                                role = SpeechRole.TEXT,
                                engine = resolved.engine,
                                voiceId = resolved.voiceId,
                                rate = resolved.rate,
                                pitch = resolved.pitch,
                                volume = resolved.volume,
                                voiceSource = resolved.voiceSource
                            )
                        )
                    }
                }
            }
        }

        // توحيد الصوت ضمن اللغة الواحدة عند تعطيل القارئ متعدد الأصوات،
        // وتسجيل سبب ومصدر أي تغيّر صوتي داخل النطق الواحد.
        val anchorByLang = HashMap<String, SpeechPlanItem>()
        val voiceCheckedItems = ArrayList<SpeechPlanItem>(items.size)
        for (item in items) {
            val langFamily = when {
                LanguageCode.isArabic(item.languageTag) -> LanguageCode.AR.tag
                LanguageCode.isEnglish(item.languageTag) -> LanguageCode.EN.tag
                else -> item.languageTag.substringBefore('-')
                    .substringBefore('_').lowercase()
            }
            val normalizedItem = if (!multiVoiceEnabled &&
                item.role == SpeechRole.TEXT
            ) {
                val anchor = anchorByLang.getOrPut(langFamily) { item }
                if (anchor.voiceId != null && item.voiceId != anchor.voiceId) {
                    item.copy(
                        engine = anchor.engine,
                        voiceId = anchor.voiceId,
                        voiceSource = anchor.voiceSource
                    )
                } else {
                    item
                }
            } else {
                item
            }
            val prev = voiceCheckedItems.lastOrNull()
            val withReason = if (prev != null &&
                prev.voiceId != normalizedItem.voiceId
            ) {
                val reason = when {
                    normalizedItem.role == SpeechRole.DIALOGUE ||
                        normalizedItem.role == SpeechRole.NARRATION ->
                        "multi_voice_role"
                    normalizedItem.role == SpeechRole.EMOJI ||
                        normalizedItem.role == SpeechRole.NUMBER ->
                        "category_override"
                    prev.languageTag != normalizedItem.languageTag ->
                        "language_switch"
                    else -> "voice_resolution"
                }
                Log.i(
                    TAG,
                    "[VoiceChangeInsideUtterance] " +
                        "from='${prev.voiceId ?: "default"}' " +
                        "to='${normalizedItem.voiceId ?: "default"}' " +
                        "reason='$reason' " +
                        "source='${normalizedItem.voiceSource}' " +
                        "multiVoice=$multiVoiceEnabled"
                )
                normalizedItem.copy(voiceChangeReason = reason)
            } else {
                normalizedItem
            }
            voiceCheckedItems.add(withReason)
        }

        // دمج المقاطع المتجاورة التي تتطابق كل إعداداتها (الجولة 50 - الأمر 3)
        // مع عدم دمج أدوار الحوار/السرد المختلفة في القارئ متعدد الأصوات.
        val mergedItems = ArrayList<SpeechPlanItem>()
        for (item in voiceCheckedItems) {
            val last = mergedItems.lastOrNull()
            val rolesCompatible = last?.role == item.role ||
                (last?.role != SpeechRole.EMOJI &&
                    item.role != SpeechRole.EMOJI &&
                    last?.role != SpeechRole.DIALOGUE &&
                    item.role != SpeechRole.DIALOGUE &&
                    last?.role != SpeechRole.NARRATION &&
                    item.role != SpeechRole.NARRATION)
            if (last != null &&
                rolesCompatible &&
                last.engine == item.engine &&
                last.voiceId == item.voiceId &&
                last.languageTag == item.languageTag &&
                last.rate == item.rate &&
                last.pitch == item.pitch &&
                last.volume == item.volume
            ) {
                val mergedText = when {
                    last.text.isEmpty() -> item.text
                    item.text.isEmpty() -> last.text
                    else -> "${last.text} ${item.text}"
                }
                mergedItems[mergedItems.size - 1] = last.copy(
                    text = mergedText
                )
            } else {
                mergedItems.add(item)
            }
        }

        // تقسيم أرقام الهاتف الطويلة (> 40 حرفاً بعد تحويلها إلى كلمات)
        // إلى مجموعات من 3 إلى 4 أرقام لتخرج بالترتيب فور جاهزيتها
        // (الجولة 50 - الأمر 3 البند 5)
        val phoneSplitItems = ArrayList<SpeechPlanItem>()
        for (item in mergedItems) {
            val chunks = splitPhoneNumberWords(item.text)
            if (chunks.size > 1) {
                for (chunk in chunks) {
                    phoneSplitItems.add(item.copy(text = chunk))
                }
            } else {
                phoneSplitItems.add(item)
            }
        }

        // 1. حساب معامل السرعة الديناميكية على المقاطع الأصلية قبل التقسيم
        // لضمان عدم تباين السرعة بين أجزاء الجملة الطويلة الواحدة،
        // مع استثناء مقاطع السرد والحوار كلياً من المعامل المتغير.
        val dynamicSpeedEnabled = runCatching {
            settings?.isDynamicSpeedEnabled() == true
        }.getOrDefault(false)

        val rateAdjustedItems = ArrayList<SpeechPlanItem>(phoneSplitItems.size)
        for (item in phoneSplitItems) {
            val rawFactor = if (dynamicSpeedEnabled) {
                dynamicSpeedFactor(item)
            } else {
                1.0f
            }
            val ratePlan = SpeechRatePolicy.planRate(
                userRate = item.rate,
                dynamicSpeedEnabled = dynamicSpeedEnabled,
                dynamicFactor = rawFactor,
                boost = 1.0f,
                role = item.role
            )
            rateAdjustedItems.add(
                item.copy(
                    rate = ratePlan.ratePlanned,
                    rateUser = ratePlan.rateUser,
                    ratePlanned = ratePlan.ratePlanned,
                    rateSent = ratePlan.rateSent,
                    appliedFactor = ratePlan.appliedFactor,
                    factorSource = ratePlan.factorSource
                )
            )
        }

        // 2. تقسيم المقاطع الطويلة (> 220 حرفاً) عند الحدود اللغوية
        // مع وراثة جميع الأجزاء لنفس rate و volume و pitch والصوت تماماً
        val finalItems = ArrayList<SpeechPlanItem>()
        for (item in rateAdjustedItems) {
            if (item.text.length > 220) {
                val sentenceChunks = splitSentenceChunks(item.text, 220)
                if (sentenceChunks.size > 1) {
                    for (chunk in sentenceChunks) {
                        finalItems.add(item.copy(text = chunk))
                    }
                } else {
                    finalItems.add(item)
                }
            } else {
                finalItems.add(item)
            }
        }

        // تسجيل كل مقطع في سجل التشخيص
        for (item in finalItems) {
            recordPlannedSegment(item)
        }

        // خطوة 5: تسجيل debug تفصيلي لكل مقطع (ع٤٢-8)
        if (diagnostics) {
            for (item in finalItems) {
                Log.d(
                    "NateqLang",
                    "[SpeechPlanner] seg: " +
                        "text=${TextLogFingerprint.describe(item.text)}, " +
                        "tag='${item.languageTag}', role=${item.role}, " +
                        "engine='${item.engine}', voice='${item.voiceId}'"
                )
            }
        }

        return finalItems
    }

    private val DIGIT_WORDS = setOf(
        "صفر", "واحد", "اثنان", "اثنين", "ثلاثة", "أربعة", "خمسة",
        "ستة", "سبعة", "ثمانية", "تسعة", "عشرة",
        "zero", "one", "two", "three", "four", "five",
        "six", "seven", "eight", "nine", "ten", "plus", "موجب"
    )
    private val WHITESPACE_REGEX = Regex("\\s+")

    private fun isDigitWord(word: String): Boolean {
        val clean = word.trim().lowercase().removePrefix("+")
        return clean.all { it.isDigit() || it in '\u0660'..'\u0669' } ||
            clean in DIGIT_WORDS
    }

    internal fun splitPhoneNumberWords(text: String): List<String> {
        if (text.length <= 40) return listOf(text)
        val words = text.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        if (words.size < 6) return listOf(text)
        val digitWordCount = words.count { isDigitWord(it) }
        if (digitWordCount < words.size * 0.7) return listOf(text)

        val result = ArrayList<String>()
        val chunkSize = if (words.size % 4 == 0) 4 else 3
        for (group in words.chunked(chunkSize)) {
            result.add(group.joinToString(" "))
        }
        return result
    }

    /** تقسيم تقريبي إلى حوار/سرد حسب علامات الاقتباس والشرطات (إرشادي). */
    internal fun splitDialogueNarration(
        text: String
    ): List<Pair<SpeechRole, String>> {
        if (text.isBlank()) return listOf(SpeechRole.NARRATION to text)
        val result = ArrayList<Pair<SpeechRole, String>>()
        val sb = StringBuilder()
        var currentRole = SpeechRole.NARRATION
        var inQuote = false
        var quoteChar: Char? = null
        var i = 0
        fun flush() {
            if (sb.isNotEmpty()) {
                val chunk = sb.toString()
                if (chunk.isNotBlank()) {
                    result.add(currentRole to chunk.trim())
                }
                sb.setLength(0)
            }
        }

        // سطر يبدأ بشرطة حوار يُعامل كحوار كامل (إرشادي)
        val trimmedStart = text.trimStart()
        if (trimmedStart.isNotEmpty() &&
            isDialogueDash(trimmedStart.first())
        ) {
            return listOf(SpeechRole.DIALOGUE to text.trim())
        }

        while (i < text.length) {
            val c = text[i]
            when {
                isOpeningQuote(c) -> {
                    if (!inQuote) {
                        flush()
                        inQuote = true
                        quoteChar = matchingCloseQuote(c)
                        currentRole = SpeechRole.DIALOGUE
                        sb.append(c)
                    } else {
                        sb.append(c)
                    }
                }
                inQuote && c == quoteChar -> {
                    sb.append(c)
                    flush()
                    inQuote = false
                    quoteChar = null
                    currentRole = SpeechRole.NARRATION
                }
                inQuote && isAnyClosingQuote(c) && c != quoteChar -> {
                    // إغلاق غير متوقع، أغلِق الحوار
                    sb.append(c)
                    flush()
                    inQuote = false
                    quoteChar = null
                    currentRole = SpeechRole.NARRATION
                }
                c == '\n' -> {
                    // شرطة حوار بعد سطر جديد
                    var j = i + 1
                    while (j < text.length &&
                        text[j].isWhitespace() &&
                        text[j] != '\n'
                    ) j++
                    if (j < text.length && isDialogueDash(text[j])) {
                        flush()
                        inQuote = false
                        quoteChar = null
                        currentRole = SpeechRole.DIALOGUE
                        sb.append(c)
                    } else {
                        if (inQuote) {
                            sb.append(c)
                        } else {
                            sb.append(c)
                        }
                    }
                }
                else -> sb.append(c)
            }
            i++
        }
        flush()
        if (result.isEmpty()) {
            return listOf(SpeechRole.NARRATION to text.trim())
        }
        return result
    }

    private fun isOpeningQuote(c: Char): Boolean =
        c == '«' || c == '"' || c == '\u201C' || c == '\u201E' ||
            c == '‹' || c == '\u300C'

    private fun matchingCloseQuote(c: Char): Char = when (c) {
        '«' -> '»'
        '‹' -> '›'
        '\u300C' -> '\u300D'
        '"' -> '"'
        '\u201C', '\u201E' -> '\u201D'
        else -> c
    }

    private fun isAnyClosingQuote(c: Char): Boolean =
        c == '»' || c == '"' || c == '\u201D' || c == '›' || c == '\u300D'

    private fun isDialogueDash(c: Char): Boolean =
        c == '—' || c == '–' || c == 'ـ' || c == '-'

    internal fun splitLongSentenceChunks(
        text: String,
        maxChars: Int = 220
    ): List<String> = splitSentenceChunks(text, maxChars)

    /**
     * معامل سرعة ديناميكي لكل مقطع (قصير/أرقام أبطأ، طويل أسرع) بحدود آمنة.
     * يُطبَّق فقط عند تفعيل السرعة الديناميكية ويتجاوز تسريع النص الطويل.
     */
    internal fun dynamicSpeedFactor(item: SpeechPlanItem): Float {
        if (item.role == SpeechRole.NUMBER) return 0.9f
        val text = item.text
        val len = text.length
        if (len == 0) return 1.0f
        var letters = 0
        var digits = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            when {
                Character.isLetter(cp) -> letters++
                Character.isDigit(cp) -> digits++
            }
            i += Character.charCount(cp)
        }
        val total = letters + digits
        val digitRatio = if (total > 0) digits.toFloat() / total else 0f
        if (digitRatio >= 0.5f) return 0.9f
        val factor = when {
            len <= 25 -> 0.92f
            len <= 60 -> 0.97f
            len <= 120 -> 1.0f
            len <= 220 -> 1.05f
            len <= 400 -> 1.10f
            else -> 1.15f
        }
        return factor.coerceIn(0.85f, 1.20f)
    }

    data class PlannedSegmentSummary(
        val role: SpeechRole,
        val textLength: Int,
        val rate: Float,
        val volume: Float,
        val pitch: Float,
        val voiceId: String?,
        val engine: String?,
        val rateUser: Float = rate,
        val ratePlanned: Float = rate,
        val rateSent: Float = SpeechRatePolicy.clamp(rate),
        val appliedFactor: Float = 1.0f,
        val factorSource: String = "none",
        val voiceSource: String = VoiceResolutionPolicy.SOURCE_LANGUAGE_DEFAULT,
        val voiceChangeReason: String? = null
    )

    private const val MAX_DIAG_SEGMENTS = 20
    private val recentPlannedSegments =
        java.util.concurrent.ConcurrentLinkedDeque<PlannedSegmentSummary>()

    fun recordPlannedSegment(item: SpeechPlanItem) {
        if (recentPlannedSegments.size >= MAX_DIAG_SEGMENTS) {
            recentPlannedSegments.pollFirst()
        }
        recentPlannedSegments.addLast(
            PlannedSegmentSummary(
                role = item.role,
                textLength = item.text.length,
                rate = item.rate,
                volume = item.volume,
                pitch = item.pitch,
                voiceId = item.voiceId,
                engine = item.engine,
                rateUser = item.rateUser,
                ratePlanned = item.ratePlanned,
                rateSent = item.rateSent,
                appliedFactor = item.appliedFactor,
                factorSource = item.factorSource,
                voiceSource = item.voiceSource,
                voiceChangeReason = item.voiceChangeReason
            )
        )
    }

    /** يحدّث ملخص آخر مقطع بالقيم الفعلية المحسومة قبل الإرسال للمحرك. */
    fun recordResolvedSegmentRates(
        role: SpeechRole,
        textLength: Int,
        rateUser: Float,
        ratePlanned: Float,
        rateSent: Float,
        appliedFactor: Float,
        factorSource: String,
        voiceId: String? = null,
        engine: String? = null,
        voiceSource: String? = null,
        voiceChangeReason: String? = null
    ) {
        val last = recentPlannedSegments.pollLast()
        val updated = if (last != null &&
            last.role == role &&
            last.textLength == textLength
        ) {
            last.copy(
                rate = rateSent,
                rateUser = rateUser,
                ratePlanned = ratePlanned,
                rateSent = rateSent,
                appliedFactor = appliedFactor,
                factorSource = factorSource,
                voiceId = voiceId ?: last.voiceId,
                engine = engine ?: last.engine,
                voiceSource = voiceSource ?: last.voiceSource,
                voiceChangeReason = voiceChangeReason ?: last.voiceChangeReason
            )
        } else {
            if (last != null) recentPlannedSegments.addLast(last)
            if (recentPlannedSegments.size >= MAX_DIAG_SEGMENTS) {
                recentPlannedSegments.pollFirst()
            }
            PlannedSegmentSummary(
                role = role,
                textLength = textLength,
                rate = rateSent,
                volume = 1.0f,
                pitch = 1.0f,
                voiceId = voiceId,
                engine = engine,
                rateUser = rateUser,
                ratePlanned = ratePlanned,
                rateSent = rateSent,
                appliedFactor = appliedFactor,
                factorSource = factorSource,
                voiceSource = voiceSource
                    ?: VoiceResolutionPolicy.SOURCE_LANGUAGE_DEFAULT,
                voiceChangeReason = voiceChangeReason
            )
        }
        recentPlannedSegments.addLast(updated)
    }

    fun getRecentPlannedSegments(): List<PlannedSegmentSummary> =
        recentPlannedSegments.toList()

    fun clearPlannedSegmentsForTest() {
        recentPlannedSegments.clear()
    }

    fun formatDialogueNarrationDiagnostics(
        settings: VoicePrefsProvider?
    ): String {
        val multiVoice = runCatching {
            settings?.isMultiVoiceReaderEnabled() == true
        }.getOrDefault(false)
        val dynSpeed = runCatching {
            settings?.isDynamicSpeedEnabled() == true
        }.getOrDefault(false)
        val sb = StringBuilder()
        sb.appendLine("--- تشخيص السرد والحوار وسرعة المقاطع ---")
        val statusText = if (multiVoice) "مفعّل" else "معطّل (افتراضي)"
        sb.appendLine("• مفتاح تمييز السرد والحوار: $statusText")
        val dynText = if (dynSpeed) "مفعّل" else "معطّل"
        sb.appendLine("• مفتاح السرعة الديناميكية: $dynText")
        val recent = getRecentPlannedSegments()
        if (recent.isNotEmpty()) {
            sb.appendLine("• معاملات المقاطع الأخيرة (${recent.size}):")
            for ((idx, seg) in recent.takeLast(10).withIndex()) {
                val ruStr = fmt2(seg.rateUser)
                val rpStr = fmt2(seg.ratePlanned)
                val rsStr = fmt2(seg.rateSent)
                val afStr = fmt2(seg.appliedFactor)
                val vStr = fmt2(seg.volume)
                val pStr = fmt2(seg.pitch)
                val vId = seg.voiceId ?: "default"
                val reasonSuffix = if (!seg.voiceChangeReason.isNullOrBlank()) {
                    "، سبب_تبديل=${seg.voiceChangeReason}"
                } else ""
                sb.appendLine(
                    "  [${idx + 1}] دور=${seg.role}، " +
                        "طول=${seg.textLength}، " +
                        "rateUser=$ruStr، ratePlanned=$rpStr، " +
                        "rateSent=$rsStr، المعامل=$afStr، " +
                        "المصدر=${seg.factorSource}، " +
                        "vol=$vStr، pitch=$pStr، " +
                        "صوت=$vId (${seg.voiceSource}$reasonSuffix)"
                )
            }
        } else {
            sb.appendLine("• لم تُسجل مقاطع بعد")
        }
        return sb.toString().trimEnd()
    }

    private fun fmt2(v: Float): String =
        String.format(java.util.Locale.ROOT, "%.2f", v)
}
