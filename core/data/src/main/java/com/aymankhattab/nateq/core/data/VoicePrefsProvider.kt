package com.aymankhattab.nateq.core.data

import android.content.Context

/**
 * موفِّر تفضيلات الأصوات/النُطق التي تحتاجها طبقة الصوت (مزوّدو الأصوات
 * والمتحدث) — يفصلها عن مستودع الإعدادات لتفكيك الوحدات (البند 4).
 * ينفّذها SettingsRepository.
 */
interface VoicePrefsProvider {

    /** محرك TTS الصريح للغةٍ معيّنة (null = بلا تفضيل لغة) — يسري في
     *  النطق العام حتى مع تعطيل التحويل التلقائي. */
    fun getEngineForLanguage(languageTag: String): String?

    /** صوت المحرك الصريح (داخل محرك اللغة) للغةٍ معيّنة، null إن لم يُحدَّد. */
    fun getVoiceForLanguage(languageTag: String): String?

    /** الصوت المفضّل لمجموعة صوتية معيّنة (مثل VOICE_CATEGORY_EMOJI). */
    fun getPreferredVoiceIdForCategory(category: String): String?

    /** المحرك المخصص لمجموعة صوتية معينة (null = تلقائي). */
    fun getEngineForCategory(category: String): String? = null

    /** معدل الكلام لمجموعة صوتية معيّنة (نسبة من الطبيعي). */
    fun getSpeechRateForCategory(category: String): Float

    /** هل للمجموعة الصوتية معدل كلام صريح مخصص؟ */
    fun hasExplicitSpeechRateForCategory(category: String): Boolean = false

    /** درجة الصوت لمجموعة صوتية معيّنة (نصف نغمة). */
    fun getPitchForCategory(category: String): Float

    /** هل للمجموعة الصوتية درجة صوت صريحة مخصصة؟ */
    fun hasExplicitPitchForCategory(category: String): Boolean = false

    /** مستوى الصوت لمجموعة صوتية معيّنة (0..1). */
    fun getVolumeForCategory(category: String): Float

    /** هل للمجموعة الصوتية مستوى صوت صريح مخصص؟ */
    fun hasExplicitVolumeForCategory(category: String): Boolean = false

    /** معدل الكلام للغة معيّنة أو null إن لم يُضبط صراحةً. */
    fun getSpeechRateOrNull(languageTag: String): Float? = null

    /** درجة الصوت للغة معيّنة أو null إن لم تُضبط صراحةً. */
    fun getPitchOrNull(languageTag: String): Float? = null

    /** مستوى الصوت للغة معيّنة أو null إن لم يُضبط صراحةً. */
    fun getVolumeOrNull(languageTag: String): Float? = null

    /** معايرة RMS المحفوظة لمحرك (كسب التطبيع المستقر) — null إن لم توجد
     *  (بند الأوامر د.3.3). الافتراضي بلا ثبات لموفّرٍ لا يدعم الحفظ. */
    fun getEngineRmsCalibration(enginePackage: String): Float? = null

    /** حفظ معايرة RMS لمحرك — الافتراضي بلا أثر. */
    fun saveEngineRmsCalibration(enginePackage: String, gain: Float) {}

    /** مسح معايرة RMS لمحرك (إعادة معايرة) — الافتراضي بلا أثر. */
    fun clearEngineRmsCalibration(enginePackage: String) {}

    /** كسب معادِل الصوت (EQ) المخصص لمحركٍ معيّن (بالديسيبل لكل نطاق). */
    fun getEngineEqualizerGains(enginePackage: String): FloatArray? = null

    /** حفظ كسب معادِل الصوت لمحرك. */
    fun saveEngineEqualizerGains(
        enginePackage: String,
        gains: FloatArray
    ) {}

    /** مسح كسب معادِل الصوت لمحرك. */
    fun clearEngineEqualizerGains(enginePackage: String) {}

    /** محرك TTS الاحتياطي للإعلانات (اختياري، مختار يدوياً من قائمة
     *  المحركات المثبّتة) — يستخدم فقط عندما لا يوجد محرك للفئة
     *  ولا محرك للغة، وهو آخر محاولة قبل الفشل التام. null = لا يوجد. */
    fun getAnnouncementFallbackEngine(): String?

    /** حفظ محرك TTS الاحتياطي للإعلانات (null = حذف). */
    fun setAnnouncementFallbackEngine(enginePackage: String?)

    /** لغة نطق أسماء الإيموجي: "AUTO", "AR", "EN" (الافتراضي "AUTO"). */
    fun getEmojiPronunciationLanguage(): String = "AUTO"

    /** تفعيل تشخيصات اللغات في Logcat (الأمر 3). */
    fun isLanguageDiagnosticsEnabled(): Boolean = false

    /** تحويل كلمات الفترة في إعلانات الوقت لنون صريحة (الافتراضي true). */
    fun isDayPeriodExplicitNunEnabled(): Boolean = true

    /** طريقة صياغة فترة اليوم في إعلان الوقت (الجولة 53 - الأمر 5). */
    fun getDayPeriodStyle(): String = "explicit_nun_comma"

    /** طريقة عرض المكالمة الواردة (الجولة 53 - الأمر 6). */
    fun getIncomingCallUiMode(): String = "auto"

    /** محرك صوت الطوارئ (الأمر 1). */
    fun getEmergencyEngine(): String? = null

    /** معرّف صوت الطوارئ. */
    fun getEmergencyVoice(): String? = null

    /** سرعة صوت الطوارئ (0.5..3.0). */
    fun getEmergencyRate(): Float = 1.0f

    /** نبرة صوت الطوارئ (0.5..2.0). */
    fun getEmergencyPitch(): Float = 1.0f

    /** مستوى صوت الطوارئ (0.0..1.0). */
    fun getEmergencyVolume(): Float = 1.0f

    /** هل تم حفظ صوت الطوارئ صراحةً؟ */
    fun isEmergencySaved(): Boolean = false

    /** تفعيل السرعة الديناميكية حسب طول الجملة/المحتوى (افتراضي مقفول). */
    fun isDynamicSpeedEnabled(): Boolean = false

    /** تفعيل القارئ متعدد الأصوات للحوار/السرد (افتراضي مقفول). */
    fun isMultiVoiceReaderEnabled(): Boolean = false

    /** إتاحة سياق التطبيق للمُخطّط عند ربطه بـ SettingsRepository. */
    fun resolveAppContext(): Context? = null
}