package com.aymankhattab.nateq.core.audio.announcement

import android.content.Context
import android.database.ContentObserver
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.FileObserver
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.aymankhattab.nateq.engine.EmojiSpeech
import com.aymankhattab.nateq.core.engine.EngineMarkers
import com.aymankhattab.nateq.engine.stripTashkeelFor
import com.aymankhattab.nateq.engine.PronunciationDictionary
import com.aymankhattab.nateq.core.audio.CategoryFailureTracker
import com.aymankhattab.nateq.core.audio.CrashGuard
import com.aymankhattab.nateq.core.audio.EmergencyVoice
import com.aymankhattab.nateq.core.audio.accessibility.RepeatSpellController
import com.aymankhattab.nateq.core.audio.engine.AudioEffectManager
import com.aymankhattab.nateq.core.audio.engine.AudioPathWait
import com.aymankhattab.nateq.core.audio.engine.LastSpokenTextsTracker
import com.aymankhattab.nateq.core.audio.engine.SalmaSpeechTracker
import com.aymankhattab.nateq.core.audio.engine.SharedTtsClient
import com.aymankhattab.nateq.core.audio.engine.SpeechEntryPoints
import com.aymankhattab.nateq.core.audio.engine.SpeechRatePolicy
import com.aymankhattab.nateq.core.audio.engine.SpeechChunker
import com.aymankhattab.nateq.core.audio.engine.SynthesisBudget
import com.aymankhattab.nateq.core.audio.engine.UnifiedSpeechTracker
import com.aymankhattab.nateq.core.audio.engine.EmojiLanguageResolver
import com.aymankhattab.nateq.core.audio.engine.LanguageSegmenter
import com.aymankhattab.nateq.core.audio.announcement.CueSynth
import com.aymankhattab.nateq.core.audio.announcement.CueType
import com.aymankhattab.nateq.core.audio.engine.Segment
import com.aymankhattab.nateq.core.audio.engine.SpeechPlanner
import com.aymankhattab.nateq.core.audio.engine.SpeechRole
import com.aymankhattab.nateq.core.audio.engine.isNumericOnly
import com.aymankhattab.nateq.core.audio.engine.quirks.EngineQuirks
import com.aymankhattab.nateq.engine.SpeechPart
import com.aymankhattab.nateq.engine.TextProcessor
import android.os.Bundle
import com.aymankhattab.nateq.core.audio.engine.SpeechFallbackTracker
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.common.VisibleEngines
import com.aymankhattab.nateq.core.audio.providers.AcapelaEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.EmbeddedProviders
import com.aymankhattab.nateq.core.audio.providers.EngineBindVerifier
import com.aymankhattab.nateq.core.audio.providers.EnginePicker
import com.aymankhattab.nateq.core.audio.providers.MicrosoftEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VoiceDescriptor
import com.aymankhattab.nateq.core.engine.SingleLetterGuard
import com.aymankhattab.nateq.core.data.SettingsChangeProvider
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.data.CategoryLoudnessConfig
import com.aymankhattab.nateq.core.data.SpeechLock
import com.aymankhattab.nateq.util.LanguageCode
import com.aymankhattab.nateq.util.LocaleUtils
import com.aymankhattab.nateq.util.TextLogFingerprint
import com.aymankhattab.nateq.util.VoiceIdContract
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * إعدادات نطق أسماء الإيموجي (فئة «نطق الإيموجي») — تُقرأ من الإعدادات مرة
 * واحدة لكل دورة نطق وتُطبق على مقاطع أسماء الإيموجي فقط.
 */
internal data class EmojiSpeechConfig(
    val voiceId: String?,
    val arabic: Boolean,
    val rate: Float,
    val pitch: Float,
    val volume: Float
)

/** البند 13: مفتاح قرار صوت/محرك الفئة. المحركُ الصريح يدخل الحساب فيجب
 *  أن يدخل المفتاح؛ ومعه اللغة لأن صوت «نظام لورد» يُحسم منها. */
internal data class CategoryVoiceKey(
    val category: String?,
    val language: String,
    val engineOverride: String?
)

/** القرارُ المخزَّن: صوت الفئة والمحرك المحسوم. */
internal data class CategoryVoiceDecision(
    val categoryVoice: String?,
    val resolvedEngine: String?
)

/** غلافٌ يميّز «الإيموجي معطّل» (config = null) عن «لم يُحسب بعد». */
internal data class EmojiConfigEntry(val config: EmojiSpeechConfig?)

/** مفتاحٌ وحيد لمعامل التركيز الصوتي (قيمةٌ واحدة لكل مراجعة). */
internal object SpeechBoostKey

/** إعدادات نطق فئة الأرقام للمقاطع الرقمية البحتة داخل الإعلانات —
 *  تُقرأ من الإعدادات مرة واحدة وتُطبق على الرقم فقط (نفس استعلامات فئة
 *  الأرقام في [TimeAnnouncementManager]). */
/**
 * متحدث مستقل يستخدمه التطبيق للإعلانات الصوتية التلقائية
 * (مستوى البطارية، اسم المتصل، الرسائل الواردة) دون المرور عبر خدمة النظام.
 * يربط مباشرةً بمحرك TTS المحدد (محرك اللغة المضبوط أو المحفوظ في
 * الإعدادات، وإلا محرك النظام الافتراضي)، وينطق عبر `speak()` ليعمل في
 * الخلفية حتى لو لم يُظهر النظام شاشة تخليق (على عكس
 * TextToSpeechService الذي يقود النظام).
 *
 * ليتفادى حلقة ربط النظام TextToSpeech → خدمة LORD نفسها (التي قد تُسقط
 * الصوت)، يستبعد دائماً حزمة التطبيق نفسه عند اختيار المحرك فيفوض النطق
 * لمحركٍ مثبّت خارجي (منهج MultiTTS).
 */

/**
 * **أيُّ قناةٍ يعبر عليها النطق فعلاً.**
 *
 * **ولماذا لا تكفي الفئة وحدها؟** لأن `isCallerCategory`
 * تخلط حالتين: رنينُ متصلٍ بلا مكالمة، ومكالمةُ انتظار ثمة
 * مكالمةٌ جارية. الأولى تُراد فوق الرنين فقناةُ الإشعار
 * مختارةٌ لها (النظام يخفض `STREAM_MUSIC` أثناء الرنين).
 * والثانية تُراد في جوف مكالمة المستخدم، فقناةُ الإشعار فيها
 * غلطان: ليست على مسار المكالمة — فمعالجةُ المسار الهاتفي
 * لا تسري عليها فيلتقطها الميكروفون — ويرفعها
 * [boostStreamVolume] إلى القمّة بلا منحنى صوت يخفضها.
 */
internal enum class SpeechRoute {
    /** فوق مكالمة جارية. */
    CALL,

    /** رنينُ متصلٍ بلا مكالمة. */
    NOTIFICATION,

    /** ما عداه. */
    MEDIA
}

/**
 * بُعدُ النعمة التي تبقى فيها قناةُ المكالمة مقفولةً بعد
 * انتهاء المكالمة.
 *
 * **لماذا نعمة؟** لأن `mode` قد يرجع إلى `MODE_NORMAL`
 * قبل إرسال آخر جزء، فنطبّق المسار الجديد في وسط الكلمة
 * فيسمع المستخدم نقلةَ قناة. فنعمةٌ قصيرة تكمل الذيل على
 * قناةٍ واحدة.
 */
internal const val CALL_ROUTE_GRACE_MS = 600L

/**
 * قفلُ قناةِ المكالمة: يعاين الحالة ويعيدُ ما إذا كانت
 * القناة مقفلةً بالإغلاق الطازج أو بميعاد النعمة.
 *
 * ابتدائيٌّ مفتوح — قفلٌ لم يرَ مكالمةً لا يدّعي أنه مقفل.
 */
internal class CallRouteLatch {
    private var latchedUntil = Long.MIN_VALUE

    fun observe(inCall: Boolean, nowMs: Long): Boolean {
        if (inCall) {
            latchedUntil = nowMs + CALL_ROUTE_GRACE_MS
        }
        return nowMs < latchedUntil
    }
}

/**
 * قرارُ المسار — خالصٌ بلا `Context` فيفحصُه اختبارُ الوحدة.
 *
 * **وفئاتُ غير المتصل لا تصل قناةَ المكالمة أبداً**
 * (بطارية/وقت/رسائل): خطفُ مسار مكالمة المستخدم لها أسوأُ
 * من التسريب نفسِه.
 */
class AnnouncementSpeaker(
    context: Context,
    private var voiceId: String? = null
) {

    /** سرعة الفئة كما طُلبت قبل أي استبدال بصوت محلول. */
    @Volatile
    private var categorySpeechRate: Float? = null

    /** سرعة الصوت المحلول إن وُجدت (قد تتجاوز سرعة الفئة). */
    @Volatile
    private var resolvedVoiceRate: Float? = null

    /** السرعة المحسومة لهذه الدورة بعد القصّ الوحيد. */
    @Volatile
    private var currentRateOutcome: SpeechRatePolicy.Outcome? = null

    /** معامل السرعة المقروء مرة واحدة لكل دورة نطق. */
    @Volatile
    private var currentRateBoost: Float = 1f

    companion object {
        private const val TAG = "NATEQ_TTS"

        // أدنى معامل للسرعة/النبرة مقبول لدى محركات TTS؛ دونها تتوقف بعض
        // المحركات عن الاستجابة (صمت تام). يُطبَّق هنا على كل مسار، حتى مع
        // قيم قديمة/خاطئة مخزنة من قبل.
        private const val MIN_RATE_OR_PITCH = 0.25f

        /** زمن آخر نغمة خطأ NO_ENGINE (للتخفيف من التكرار). */
        @Volatile
        var lastNoEngineCueTime: Long = 0

        /** تفويض القصّ إلى مصدر الحقيقة الوحيد [SpeechRatePolicy]. */
        fun clampedSpeechRate(rate: Float): Float =
            SpeechRatePolicy.clamp(rate)

        /** منفّذ تسلسلي لمعالجة نصوص الإعلانات الثقيلة خارج خيط الواجهة؛
         *  خيطه وصّي (daemon) فلا يحجب عمليات الإنصات، ويمنع تزاحمَ
         *  معالجات الإعلانات المتقاربة على نفسه (وقوف في الصف). */
        private val textProcessorExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "nateq-announce-process").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY - 1
                }
            }


        // **قفل النطق العابر:** مهلة قصوى لانتظار هدوء تخليق قارئ الشاشة
        // (رفعَهُ محركُ :tts عبر content://…/speaking) قبل نطق الإعلانات
        // المؤجلة — بعدها يُنطق الإعلان على أي حال (لا ضياع).
        private const val SPEAKING_WAIT_TIMEOUT_MS = 5000L

        /** بند 28: مهلة مخفضة لقفل النطق لإعلانات الأحداث العاجلة (1.5s). */
        private const val SPEAKING_WAIT_TIMEOUT_URGENT_MS = 1500L

        /** مهلة تهيئة TextToSpeech للإعلانات: إن لم يصل onInit يُفشل
         *  الربط ويُجرَّب المحرك الاحتياطي التالي (لا تعليق للأبد). */
        private const val INIT_TIMEOUT_MS = 8000L

        /** بند 25: سقف مسبح مثيلات TTS الدافئة (2-3 لتقليل ذاكرة المحركات). */
        private const val WARM_TTS_POOL_MAX = 3

        /** مهلة التركيز المؤجل الافتراضية للإعلانات العادية (3 ثوانٍ). */
        private const val FOCUS_DELAYED_TIMEOUT_MS = 3000L

        /** بند 29: مهلة مخفضة للتركيز المؤجل لإعلانات الأحداث (1.5 ثانية). */
        private const val FOCUS_DELAYED_EVENT_TIMEOUT_MS = 1500L

        // إعادة جدولة طلب التركيز المرفوض (AUDIOFOCUS_REQUEST_FAILED):
        // محاولات بفاصل وجيز، ثم إسقاطٌ صامت صريح (لا حلقة لا نهائية فوق
        // مشغّلٍ محجوز للمكالمة/الوسائط).
        private const val FOCUS_RETRY_DELAY_MS = 500L
        private const val MAX_FOCUS_RETRIES = 3
        val EVENT_CATEGORIES: Set<String> = setOf(
            SettingsRepository.VOICE_CATEGORY_TIME,
            SettingsRepository.VOICE_CATEGORY_BATTERY,
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER,
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR,
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN,
            SettingsRepository.ANNOUNCE_CATEGORY_SMS,
            SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS,
            SettingsRepository.VOICE_CATEGORY_LORD_SYSTEM
        )

        fun isEventCategory(category: String?): Boolean =
            category != null && category in EVENT_CATEGORIES

        /** بند 28: تحديد الأحداث العاجلة (مكالمة واردة أو بطارية حرجة). */
        fun isUrgentEventCategory(
            category: String?,
            text: String? = null
        ): Boolean {
            if (category == null) return false
            if (category == SettingsRepository.ANNOUNCE_CATEGORY_CALLER ||
                category == SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR ||
                category == SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN
            ) {
                return true
            }
            if (category == SettingsRepository.VOICE_CATEGORY_BATTERY) {
                if (text == null) return true
                return text.contains("10") || text.contains("عشرة") ||
                    text.contains("حرجة") ||
                    text.contains("critical", ignoreCase = true) ||
                    text.contains("20") || text.contains("عشرين") ||
                    text.contains("low", ignoreCase = true)
            }
            return false
        }

        fun isResumableCategory(category: String?): Boolean =
            category == SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS ||
                category == SettingsRepository.ANNOUNCE_CATEGORY_SMS

        /** فئاتُ إعلان المتصل (ثلاثها: افتراضية/عربية/إنجليزية) — وهي
         *  الفئةُ الوحيدة التي تُنطق **فوق مكالمةٍ جارية**، فتخضع
         *  لتخفيض النظام للوسائط أثناء المكالمة (Voice-call Ducking)،
         *  وهو ما جعل صوتها منخفضاً على أجهزةٍ مثل Pixel (أندرويد 17)
         *  بينما يعلو نطقُ البطارية والساعة اللذين لا يُخفضهما النظام.
         *  لذلك يُنطق المتصل على مسار الإشعار بدل مسار الوسائط —
         *  انظر [speechAudioAttributes]. */
        fun isCallerCategory(category: String?): Boolean =
            category == SettingsRepository.ANNOUNCE_CATEGORY_CALLER ||
                category == SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR ||
                category == SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN
        /**
         * قرارُ المسار — خالصٌ بلا `Context` فيفحصُه اختبارُ الوحدة.
         *
         * **وفئاتُ غير المتصل لا تصل قناةَ المكالمة أبداً**
         * (بطارية/وقت/رسائل): خطفُ مسار مكالمة المستخدم لها أسوأُ
         * من التسريب نفسِه.
         */
        internal fun speechRouteFor(
            category: String?,
            inCall: Boolean
        ): SpeechRoute = when {
            !isCallerCategory(category) -> SpeechRoute.MEDIA
            inCall -> SpeechRoute.CALL
            else -> SpeechRoute.NOTIFICATION
        }

        /**
         * قناةُ كلِّ مسار.
         *
         * **ومرادُها التامُّ لـ[speechAudioAttributes] شرطٌ لا يحتمل
         * كسرَه:** انظر تحذير `doSpeak` — فإن اختلفت، تجاهل
         * المحرّكُ السمةَ ورجع إلى `STREAM_MUSIC` فعاد العلة.
         */
        internal fun streamForRoute(route: SpeechRoute): Int = when (route) {
            SpeechRoute.CALL -> AudioManager.STREAM_VOICE_CALL
            SpeechRoute.NOTIFICATION -> AudioManager.STREAM_NOTIFICATION
            SpeechRoute.MEDIA -> AudioManager.STREAM_MUSIC
        }

        private fun isPeriodWordAtEnd(str: String): Boolean {
            val t = str.trimEnd()
            return t.endsWith("صباحاً") || t.endsWith("صباحا") ||
                t.endsWith("مساءً") || t.endsWith("مساءا") ||
                t.endsWith("مساء") || t.endsWith("ظهراً") ||
                t.endsWith("ظهرا") || t.endsWith("عصراً") ||
                t.endsWith("عصرا") || t.endsWith("ليلاً") ||
                t.endsWith("ليلا") || t.endsWith("فجراً") ||
                t.endsWith("فجرا") || t.endsWith("نهاراً") ||
                t.endsWith("نهارا") ||
                t.endsWith(EngineMarkers.TANWEEN_MARKER) ||
                t.endsWith(ArabicSpeechNormalizer.SABA_AN) ||
                t.endsWith(ArabicSpeechNormalizer.MASA_AN) ||
                t.endsWith(ArabicSpeechNormalizer.DHUHR_AN)
        }

        /** تجزئة نصوص الإشعارات والرسائل الطويلة إلى جمل طبيعية مستقلة
         *  لتمكين مقاطعتها بحدث آني واستئناف ما تبقى منها بسلاسة. */
        internal fun splitIntoSentences(text: String): List<String> {
            if (text.length <= 60) return listOf(text)
            val result = mutableListOf<String>()
            val current = StringBuilder()
            val delimiters = charArrayOf(
                '.', '!', '?', '؟', '،', '؛', '…', '\n', ':'
            )
            for (i in text.indices) {
                val c = text[i]
                current.append(c)
                if (c in delimiters && current.length >= 25) {
                    val before = current.substring(0, current.length - 1)
                    val nextChar = text.getOrNull(i + 1)
                    val isMarkerNext = nextChar ==
                        EngineMarkers.TANWEEN_MARKER.first()
                    if (!isPeriodWordAtEnd(before) && !isMarkerNext) {
                        val s = current.toString().trim()
                        if (s.isNotBlank()) result.add(s)
                        current.setLength(0)
                    }
                }
            }
            val remaining = current.toString().trim()
            if (remaining.isNotBlank()) {
                result.add(remaining)
            }
            return if (result.isEmpty()) listOf(text) else result
        }

        /** حلّ صوت وحدةٍ لغوية من صوت المحرك: يفضّل المعرّف الصريح
         *  ([partVoice] كاسم صوت مخصص في إعدادات اللغة)؛ وإلا أفضلَ صوتٍ
         *  لسانُه لسانُ الوحدة — تُرجَّح مطابقةُ رمز البلد، ثم أيُّ صوتٍ
         *  باللغة — بدل الاعتماد على `setLanguage` وحده الذي قد لا يبدّل
         *  لغةَ نطق المحرك فعلياً (بند 18). ترجيحُ البلد يمنح تغييرَ
         *  اللغة/المحرك أثراً حقيقياً بدل «أول صوتٍ» ثابت بلغة النظام
         *  (كان تبديل لغة النطق لا يغيّر الصوتَ على بعض المحركات).
         *  null إن لم يوجد صوت ملائم — يبقى `setLanguage` سقوطاً.
         *
         *  فُصل التنفيذ إلى [AnnouncementVoiceResolver] بلا تغيير سلوك؛
         *  هذا التابع هو نقطة الدخول القديمة التي يستدعيها الكود
         *  والاختبارات. */
        fun voiceFor(
            voices: Collection<Voice>?,
            partVoice: String?,
            locale: Locale
        ): Voice? = AnnouncementVoiceResolver.voiceFor(
            voices,
            partVoice,
            locale
        )

        /** صوتٌ عربي/نفسُ اللسان بديل عن صوتٍ مرفوض: بعض المحركات (ظاهرة
         *  Vocalizer) تعرض أصواتاً برموز مختلفة عن المعرّف المُخصَّص،
         *  فتنجح `setVoice` بغير الصوت المُفضَّل. يُستبعد المعرّضُ الفاشل
         *  ويُرجَّح صوتُ البلد المطابق ثم أيُّ صوتٍ باللغة (بلا صوتٌ
         *  أجنبيٍّ للوحدة)، وإلا null للرضى بالـ setLanguage. */
        internal fun fallbackVoiceFor(
            voices: Collection<Voice>?,
            locale: Locale,
            excludedName: String?
        ): Voice? = AnnouncementVoiceResolver.fallbackVoiceFor(
            voices,
            locale,
            excludedName
        )

        /** حل لسان بديل مدعوم بإقليم عند رفض المحرك اللسان المجرد (مثل
         *  رفض Vocalizer لـ Locale("ar") بدون بلد): يفضل إقليم أول صوت
         *  مطابق في المحرك، وإلا إقليماً قياسياً شهيراً باللسان ذاته. */
        internal fun resolveFallbackLocale(
            locale: Locale,
            voices: Collection<Voice>?
        ): Locale? = AnnouncementVoiceResolver.resolveFallbackLocale(
            locale,
            voices
        )

        // نطاق الإيموجي الشائع (بلوكات Unicode): رموز التباين (2600-27BF)،
        // الأسهم/الرموز الإضافية (2B00-2BFF) والبلوكات التكميلية الخاصة
        // بالإيموجي (1F000-1FBFF: الفقر والرموز والإيموجي والرموز
        // التصويرية)، إضافةً لمتغير التباين FE0F والرابط الصفري ZWJ (200D).
        // تنظيف الإيموجي برمجيٌّ بنقاط الكود (لا Regex فئات surrogate التي
        // تتذرّع في النمط العربي من البيئة) فيستبعد حروفاً ليست إيموجي مثل
        // امتداد CJK-B (U+20000) وOld Italic (U+10300) وامتداد الرموز
        // المكملة (U+2A6D6) — كانت تُبتلع سابقاً. يُستخدم لتنظيف النصوص
        // الخارجية (SMS/إشعارات/اسم المتصل) قبل النطق عبر المحرك الخارجي
        // حتى لا يُقرأ الإيموجي باسمه الإنجليزي (مثل بعض المحركات).
        fun stripEmojis(text: String): String {
            val sb = StringBuilder(text.length)
            var i = 0
            var emojiRun = false
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val isEmoji = cp in 0x2600..0x27BF || cp in 0x2B00..0x2BFF ||
                    cp in 0x1F000..0x1FBFF || cp == 0xFE0F || cp == 0x200D
                if (isEmoji) {
                    if (!emojiRun) {
                        emojiRun = true
                        sb.append(' ')
                    }
                    // يتم ابتلاع الركض المتواصل (مشكلة إيموجي متتابع) بمسافة
                    // واحدة، كخطوة التنظيف القديمة عبر Regex+.
                    i += Character.charCount(cp)
                } else {
                    emojiRun = false
                    sb.appendCodePoint(cp)
                    i += Character.charCount(cp)
                }
            }
            // ركض إيموجي في مستهل النص لا يترك مسافة افتتاحية (نفس ما كان
            // يفعله النمط القديم، فالركض يُستبدل بمسافة واحدة تبقى في
            // المقدمة). يُزيلها التنظيف شرطَ ألا يفقد كل المحتوى.
            val cleaned = sb.toString()
            return if (cleaned.startsWith(" ") && cleaned.length > 1) {
                cleaned.substring(1)
            } else {
                cleaned
            }
        }

        // مثيل واحد مشترك لكل عملية. تعدد المتحدثات (مثيل لكل مستقبِل) كان
        // يفتح محرك TTS منفصلاً في كل مرة فيتقاطع صوتان ويستنزف الذاكرة.
        @Volatile
        private var shared: AnnouncementSpeaker? = null

        /** الحصول على المتحدث المشترك الوحيد (محمي بالإنشاء المزدوج).
         *  يُحمَّل مسار المعالجة مسبقاً وقت الإنشاء على خيط خلفية
         *  [prewarm] (بند الأوامر د.1) — فعّالٌ مرةً واحدة لكل عملية. */
        @JvmStatic
        fun getInstance(context: Context): AnnouncementSpeaker {
            return shared ?: synchronized(this) {
                shared ?: AnnouncementSpeaker(context.applicationContext)
                    .also { shared = it }
                    .also { it.prewarm() }
                    .also { it.checkStartupCrashGuard() }
            }
        }

        @VisibleForTesting
        internal fun resetSharedForTesting() {
            synchronized(this) {
                shared?.shutdown()
                shared = null
            }
        }

/** هل معرّف الصوت إنجليزي؟ يقبل الصيغ القديمة
         *  (nateq-en…/en-local/ar-local) والموحّدة (en-US) و
         *  صوتَ محركٍ مكتشف (com.google.android.tts:eng-usa) عبر
         *  القارئ الموحّد [AnnouncementLanguageResolver]. */
        private fun isEnglishVoiceName(voiceId: String?): Boolean =
            AnnouncementLanguageResolver.languageOfVoiceId(voiceId) ==
                AnnouncementLanguageResolver.ENGLISH

        // عدّادٌ ذرّي لمعرّفات النطق — الزمن وحده كان يتكرر بين جزأين في
        // نفس المللي ثانية فيصدر onDone مبكراً ويفلتر أجزاء (بند [3]).
        private val utteranceCounter = AtomicLong(0L)

        /** معرّف نطق فريد لكل جزء يُرسَل إلى المحرك — الزمن + عدّادٍ ذرّي
         *  يضمنان التفرد حتى داخل نفس المللي ثانية. قابلةٌ للاختبار. */
        internal fun nextUtteranceId(): String =
            "nateq_announce_${System.currentTimeMillis()}_" +
                utteranceCounter.incrementAndGet()
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(
        Context.AUDIO_SERVICE
    ) as AudioManager
    private val mainHandler = android.os.Handler(
        android.os.Looper.getMainLooper()
    )
    /** منفّذ للاستطلاع المسبق (warmup polling) — خيط خلفي وحيد لكل
     *  مثيل لتجنب حجب Main thread وانتظار جاهزية المحرك. */
    private val warmupExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "nateq-warmup-poll").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }
    private var audioFocusRequest: AudioFocusRequest? = null
    private var lastFocusGain: Int? = null
    private var lastAudioAttributes: AudioAttributes? = null
    private var hasAudioFocus = false
    private var skippedFocusForMedia = false
    internal var speechDispatchedCount: Long = 0L
        private set
    @Volatile private var isEmergencySpeechActive = false

    internal fun checkStartupCrashGuard() {
        if (CrashGuard.checkOnStartup(appContext)) {
            val announcement = appContext.getString(
                com.aymankhattab.nateq.core.audio.R.string
                    .emergency_voice_mode_announcement
            )
            speak(
                announcement,
                Locale.forLanguageTag("ar"),
                1.0f,
                1.0f,
                1.0f
            )
        }
    }

    // **رفع حجم القناة الصوتية مؤقتاً لفئات النطق التي يشكو الصوتُ عليها
    // (نطق المتصل ونطق الساعة):** يُحفظ مستوى حجم القناة التي سيُنطق عليها
    // الإعلان (MUSIC أو ACCESSIBILITY) ثم تُرفع إلى قمتها طوال النطق
    // وتُستعاد بعده؛ فيصدر الإعلان بأقصى صوتٍ فعلي حتى لو كان مستوى تلك
    // القناة منخفضاً على الجهاز. يعمل أيضاً في الوضع الصامت لأن مفتاح
    // الصمت يُسكت قناة الرنين/الإشعارات لا قناتَي الوسائط أو الإتاحة
    // (بند رفع حجم نطق المتصل والساعة). -1 تعني عدم وجود رفعٍ قائم حالياً.
    private var boostedStream: Int = -1
    private var savedStreamVolume: Int = -1

    /**
     * قفلُ قناةِ المكالمة — يقرأ `mode` فيغلقُه، ويبقى مقفلاً بميعاد
     * [CALL_ROUTE_GRACE_MS] بعد انتهاء المكالمة.
     *
     * **و[nowMs] محقونٌ ليكون قابلاً للفحص:** ساعةٌ لا تتأثر
     * بتغيّر وقت الجهاز (فلو كان الحسابُ بتوقيت الجدار لقَصَرَت
     * النعمةُ أو طالت).
     */
    @VisibleForTesting
    internal fun speechRouteForNow(
        category: String?,
        nowMs: Long = SystemClock.elapsedRealtime()
    ): SpeechRoute {
        val inCall = runCatching {
            val mode = audioManager.mode
            mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION
        }.getOrDefault(false)
        return speechRouteFor(
            category,
            callRouteLatch.observe(inCall, nowMs)
        )
    }

    /**
     * ع٤٢-2: حل مسار الصوت والسمات
     * وقناة التدفق المطابقة وفق سياسة
     * جهارة الأحداث [EventLoudnessPolicy].
     */
    @VisibleForTesting
    internal fun resolvedRouteForNow(
        category: String?,
        nowMs: Long = SystemClock.elapsedRealtime()
    ): ResolvedAudioRoute {
        val inCall = runCatching {
            val mode = audioManager.mode
            mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION
        }.getOrDefault(false)
        val latchedInCall = callRouteLatch.observe(inCall, nowMs)
        val isSilent = runCatching {
            audioManager.ringerMode == AudioManager.RINGER_MODE_SILENT ||
                audioManager.ringerMode == AudioManager.RINGER_MODE_VIBRATE
        }.getOrDefault(false)
        val config = settings?.getCategoryLoudnessConfig(category)
            ?: CategoryLoudnessConfig.defaultForCategory(category)
        return EventLoudnessPolicy.resolveTargetStreamAndAttributes(
            category = category,
            config = config,
            inCall = latchedInCall,
            isSilentOrVibrate = isSilent
        )
    }

    private val callRouteLatch = CallRouteLatch()

    // **خفضُ نغمة الرنين أثناء إعلان المتصل (اختياريّ):** رفعُ قناة
    // الموسيقى لا يمسّ قناة الرنين في AOSP (وهي ليست ضمن الـducking)،
    // فيختفي اسمُ المتصل تحت الرنّة. فنخفضها استثناءً بالمقدار الذي
    // يختاره المستخدم ونعيدها بعد النطق — وهو [boostStreamVolume] في
    // الاتجاه المعاكس. -1 تعني «لا خفضٌ قائم» فلا تكرارَ ولا استرجاعَ
    // بلا سبب.
    private var duckedRingStream: Int = -1
    private var savedRingVolume: Int = -1

    @Volatile
    private var resumableAnnouncement: ResumableAnnouncement? = null
    private val pendingUnitsForResume =
        CopyOnWriteArrayList<Pair<String, SpeakUnit>>()

    // آخر سمات طُبّقت على المحرك: نتغير فقط عند الاختلاف الفعلي فلا نُعيد
    // setAudioAttributes بلا داعٍ (تبقى أغلى قليلاً من الفحص البسيط).
    private var lastAppliedAudioAttributes: AudioAttributes? = null

    // هل تم توجيه الصوت لسماعة الأذن على API 31+ لنطق مسار المكالمة
    private var communicationDeviceSet: Boolean = false

    // النطق المنتظر لحين وصول Audio Focus المؤجل (DELAYED): يُخزَّن الإجراء
    // ويُطلق فور استلام AUDIOFOCUS_GAIN، مع مؤقّت أمان يمنع ضياع الإعلان
    // إن لم يتحرر التركيز أبداً.
    private var pendingFocusAction: (() -> Unit)? = null
    private var pendingFocusTimer: Runnable? = null

    // **قفل النطق العابر (بند التنسيق مع قارئ الشاشة):** طابور الإعلانات
    // المؤجلة خلف قراءة نشطة لمحرك :tts (TalkBack وغيرها). تُسجَّل هنا
    // متى كان علم «نطق جارٍ» مرفوعاً (content://…/speaking)، وتُحرَّر كلها
    // عند هبوط العلم فوراً (ContentObserver) أو انقضاء مهلة الأمان القصوى
    // [SPEAKING_WAIT_TIMEOUT_MS] — فتتسلسل الإعلانات بعد القراءة بدل
    // تراكبها فوقها.
    private val deferredWhileSpeaking = ConcurrentLinkedQueue<() -> Unit>()
    private var speakingLockObserver: ContentObserver? = null
    private var dictionaryFileObserver: FileObserver? = null
    private var speakingLockTimeout: Runnable? = null
    private var speakingLockTimeoutDurationMs: Long = 0L
    private var simulatedAudioFocusResult: Int? = null

    // عدّاد جيل النطق: يزداد في كل دورة speak وينفي مسارات مؤجلة
    // من دورات سابقة — يمنع النطق القديم بعد stop()/speak جديد.
    private val speechGeneration = java.util.concurrent.atomic.AtomicLong(0)

    // عدّاد دورات النطق الفعلية: يزداد عند إرسال أول جزءٍ من دورةٍ جديدة
    // فعلياً (لا عند طلبها — التهيئة/التركيز قد يؤجلانها). يخدم
    // [currentSpeechCycle] ليُميّز صاحبُ الخطاف (ويدجت الساعة) اكتمالَ
    // دورته عن اكتمالِ دورةٍ سابقة (بند 5.1).
    private val speechCycle = AtomicLong(0L)

    private var tts: TextToSpeech? = null
    @Volatile
    private var embeddedSpeechJob: Job? = null
    @Volatile
    private var embeddedAudioTrack: AudioTrack? = null
    private var nowSpeaking = false
    @Volatile
    private var currentCategory: String? = null

    // مؤقّت أمان على Main (المحور السادس): إن علّق المحرك بلا onDone/onError
    // يُحرَّر التركيز الصوتي ويُرفع رصد الإسكات — فلا يبقى النظام محجوزاً
    // صامتاً إلى إشعارٍ لن يأتي. يُعاد فتحه/إلغاؤه مع كل دورة نطق.
    private var speechWatchdog: Runnable? = null

    /** المحرك المرتبط حالياً بالمتحدث — يُقارن قبل النطق بأي محركٍ صريح
     *  لفئةٍ معيّنة فيُعاد الربط عند الاختلاف (تبديل حي بين فئات الوظائف). */
    private var boundEngine: String? = null

    /** بند 25: مسبح مثيلات TextToSpeech دافئة لمحركات مختلفة (سقف 2-3)
     *  لتجنب كلفة shutdown/rebind عند تبديل محرك الإعلان بين الفئات. */
    private data class WarmTtsEntry(
        val engine: String,
        val tts: TextToSpeech,
        @Volatile var warmupDone: Boolean = false,
        @Volatile var lastUsedMs: Long = SystemClock.elapsedRealtime()
    )

    private val warmTtsPool = LinkedHashMap<String, WarmTtsEntry>()
    private val warmTtsPoolLock = Any()
    private val warmupReadyLanguages =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** مقسم النصوص المختلطة الكتابات داخل إعلانات
     * التطبيق (منطق نقي بلا حالة). */
    private val languageSegmenter = LanguageSegmenter()

    private val settings: SettingsRepository?
        get() = runCatching {
            (appContext as? AnnouncementAppContext)?.settingsRepository
                ?: SettingsRepository.create(appContext)
        }.getOrNull()

    // البند 13: قرارات تُقرأ من الإعدادات مرة واحدة لكل مراجعة، لا لكل إعلان.
    private val categoryVoiceCache =
        RevisionCache<CategoryVoiceKey, CategoryVoiceDecision>(64)
    private val emojiConfigCache = RevisionCache<String, EmojiConfigEntry>(8)
    private val speechBoostCache = RevisionCache<SpeechBoostKey, Float>(1)

    // **توحيد مسار الإعلانات مع مسار القراءة (بند الأوامر 1):** تمرُّ نصوص
    // الإعلانات (الإشعارات/الرسائل/البطارية/المتصل) عبر TextProcessor نفسه
    // الذي يُعالج نص القارئ — أرقام/أوقات/عملات/روابط/رموز تُحول لصيغة
    // نطق طبيعية قبل إرسالها للمحرك. الإعدادات تُحقَن عبر
    // AnnouncementAppContext إن وُجدت (Hilt) وإلا تُبنى محلياً —
    // قراءة لحظية للتشكيل/التهجئة/الإيموجي.
    //
    // **والقاموسُ محقونٌ حصراً بالمثّل المشترك** — وهذا كان عطل
    // «القاموس لا يعمل» بأكمله: بلا حقنٍ كان كلُّ نداءٍ يبني
    // `PronunciationDictionary(context)` جديدةً **فارغة**، فلا يرى نطقُ
    // الإعلانات ما كتبه المستخدمُ في الإعدادات إلا عبر استطلاعٍ للقرص
    // ينهار صامتاً (Keystore معطوب، أو طابعٌ لم يتغيّر، أو نافذةُ خنق).
    // فالمثّلُ الواحد يُسقطُ المزامنةَ من العملية الواحدة كلها.
    init {
        registerDictionaryObserver()
        // البند 13: مراقبُ إبطالٍ واحد لكل قرارات الصوت في هذه العملية.
        VoiceDecisionRevision.ensureObserver(appContext)
        settings?.let { repo ->
            EventLoudnessPolicy.restorePendingBoostIfAny(audioManager, repo)
        }
    }

    private val textProcessor: TextProcessor by lazy {
        TextProcessor(
            appContext,
            settings,
            PronunciationDictionary.shared(appContext)
        )
    }

    // **التحميل المسبق لمسار المعالجة (بند الأوامر د.1):** أول استخدامٍ فعلي
    // لـ [textProcessor] الكسول يبني PronunciationDictionary (قراءة قرص +
    // تفكيك JSON) وقد يقع عند استدعاء نطقٍ على الخيط الرئيسي (النطق التجريبي
    // من شاشة الإعدادات) فيجمّد الواجهة لحظياً. يُحمَّل مسبقاً على خيط خلفية
    // وقت إنشاء المتحدث ([getInstance]) ويبقى `by lazy` حارسَ أمانٍ لمن يسبق
    // التحميل (نادر) — فلا تُجمَّد الواجهة مطلقاً.
    private val prewarmScope = CoroutineScope(Dispatchers.IO)
    @Volatile
    private var prewarmLaunched = false

    /** يبني [textProcessor] (يلمس الخاصية الكسولة) على خيط خلفية —
     *  يُستدعى مرة واحدة من [getInstance] عند إنشاء المتحدث. */
    fun prewarm() {
        if (prewarmLaunched) return
        prewarmLaunched = true
        prewarmScope.launch {
            runCatching { warmTextProcessor() }
        }
    }

    /** يلمس [textProcessor] ليفرض التهيئة الفعلية لمسار المعالجة ويجيب عن
     *  جاهزيته — يُستخدم من [prewarm] ومن اختبارات التحميل المسبق. */
    @VisibleForTesting
    internal fun warmTextProcessor(): Boolean = runCatching {
        textProcessor
    }.isSuccess

    /** هل بُدئ التحميل المسبق فعلاً (بند الأوامر د.1)؟ تعرضها الاختبارات. */
    @VisibleForTesting
    internal fun isPrewarmStarted(): Boolean = prewarmLaunched

    // ===== VZ2 Test Helpers =====
    // تُستخدم فقط من الاختبارات لتحقّق من سلوك الاستطلاع وإعادة المحاولة

    @VisibleForTesting
    internal fun getTtsForTesting(): TextToSpeech? = tts

    @VisibleForTesting
    internal fun boundEngineForTesting(): String? = boundEngine

    @VisibleForTesting
    internal fun setBoundEngineForTesting(engine: String?) {
        boundEngine = engine
    }

    @VisibleForTesting
    internal fun enqueueWhileSpeakingForTesting(
        speakAction: () -> Unit,
        isUrgent: Boolean = false
    ) {
        enqueueWhileSpeaking(speechGeneration.get(), speakAction, isUrgent)
    }

    @VisibleForTesting
    internal fun setSimulatedAudioFocusResult(result: Int?) {
        simulatedAudioFocusResult = result
    }

    @VisibleForTesting
    internal fun onAudioFocusChangeForTesting(focusChange: Int) {
        onAudioFocusChange.onAudioFocusChange(focusChange)
    }

    @VisibleForTesting
    internal fun getOnAudioFocusChangeListenerForTesting():
        AudioManager.OnAudioFocusChangeListener = onAudioFocusChange

    @VisibleForTesting
    internal fun hasPendingFocusActionForTesting(): Boolean =
        pendingFocusAction != null

    @VisibleForTesting
    internal fun isSpeakingLockTimeoutScheduledForTesting(): Boolean =
        speakingLockTimeout != null

    @VisibleForTesting
    internal fun prewarmTtsForTesting(locale: Locale) {
        // محاكاة مثيل دافئ: تهيئة سريعة للاختبار.
        if (tts == null) {
            val engine = "com.google.android.tts"
            tts = SharedTtsClient.acquire(appContext, engine)
        }
    }

    @VisibleForTesting
    internal fun simulateOnErrorForTesting(
        utteranceId: String?,
        errorCode: Int
    ) {
        // محاكاة استدعاء onError في UtteranceProgressListener
        // للاختبار: نزيد عداد إعادة المحاولة
        if (utteranceId != null &&
            errorCode == TextToSpeech.ERROR_NOT_INSTALLED_YET
        ) {
            retryCountMap.compute(utteranceId) { _, v -> (v ?: 0) + 1 }
        }
    }

    private val retryCountMap = ConcurrentHashMap<String, Int>()

    // VZ2: خريطة تتبع عدد إعادة المحاولة لكل utteranceId
    // لخطأ ERROR_NOT_INSTALLED_YET
    private val errorRetryCountMap = ConcurrentHashMap<String, Int>()

    internal data class UtteranceData(
        val cleanText: String,
        val queueMode: Int,
        val params: Bundle?,
        val utteranceId: String
    )
    private val pendingUtteranceDataMap =
        ConcurrentHashMap<String, UtteranceData>()
    private val rebindAttemptMap = ConcurrentHashMap<String, Int>()

    @VisibleForTesting
    internal fun getRetryCountForTesting(utteranceId: String): Int {
        return retryCountMap.getOrDefault(utteranceId, 0)
    }

    // قائمة مستمعي اكتمال دورة النطق (آخر جملة تُتم أو تُخطئ). بدل خانة
    // الخطاف الوحيدة التي كانت تُطمس خطافات أدوات/مستقبلات أخرى (بند [8])
    // — كل مسجّل (أداة الساعة، مستقبل المتصل، مستقبل المنبه) يُستدعى عند
    // اكتمال آخر جملة دون أن يمسّ الآخرين. CopyOnWrite لتتحمل الاستدعاء
    // المتزامن مع الإضافة/الإزالة من خيوط النطق والبث معاً.
    private val completionListeners = CopyOnWriteArrayList<() -> Unit>()

    /** تسجيل خطاف يُستدعى عند اكتمال آخر جملة في دورة النطق الحالية
     *  (onDone/onError للـ lastQueuedUtteranceId فقط). تستخدمه أداة الساعة
     *  ومستقبِلات المتصل/المنبه لتحرير goAsync() وWakeLock المؤقت عقب
     *  اكتمال النطق فعلياً بدل التحرير المبكر (جمد العملية بعد onReceive
     *  على Android 14+ يقتطع ذيل الصوت). */
    fun addCompletionListener(listener: () -> Unit) {
        completionListeners.add(listener)
    }

    /** إلغاء تسجيل خطاف (غالباً في finally — فلا يُستدعى في دورة نطقٍ
     *  لاحقة لا تخص صاحبه). لا يؤثر إلغاء أحدهم على الآخرين. */
    fun removeCompletionListener(listener: () -> Unit) {
        completionListeners.remove(listener)
    }

    /** رقم دورة النطق الجارية (يزداد عند إرسال أول جزءٍ من دورةٍ جديدة
     *  فعلياً). يُلتقط قبل طلب النطق ثم يُقارن في خطاف الاكتمال: اكتمالٌ
     *  رقمُه ≤ الرقم الملتقط يخص دورةً سابقة ولا يُحسب لطلبنا — يمنع
     *  تحرير goAsync/WakeLock المبكر في ويدجت الساعة (بند 5.1). */
    fun currentSpeechCycle(): Long = speechCycle.get()

    /** استدعاء كل مستمعي الاكتمال (كلٌّ بمعزلٍ عن أخطاء غيره). */
    private fun notifySpeechComplete() {
        val listeners = ArrayList(completionListeners)
        listeners.forEach { cb ->
            runCatching { cb() }
        }
    }

    /**
     * معرّف آخر جزء أُرسل إلى المحرك في دورات النطق الحالية. يُقارن به عند
     * استقبال onDone/onError لنحرر التركيز الصوتي فقط عند اكتمال الجزء الأخير،
     * لا بعد أول جزء — فالإعلان متعدد المقاطع (نص + أسماء إيموجي متتابعة) يبقى
     * محمياً من تشويش التطبيقات الأخرى حتى ينتهي
     * كل النطق. Volatile لأن الكتابة
     * قد تأتي من خيط إرسال (Main أو IO) والقراءة من مستمع المحرك على Main.
     */
    @Volatile
    private var lastQueuedUtteranceId: String? = null

    // بند 1.1: السجلّ الصريح لمعرّفات الأجزاء المرسلة فعلياً إلى المحرك
    // وغيرِ معادٍ إشعارُها. غايةُ التتبع أن تُبطَل دفعةً واحدة في كل دورة
    // نطقٍ جديدة (FLUSH) وعند الإيقاف، فمستمعٌ قادمٌ متأخراً لمعرّفٍ قديم
    // يجد نفسه خارج السجل لا «معلّقاً» بلا هدف. لا يمسُّ مقارنةَ isFinal
    // (تبقى على lastQueuedUtteranceId كما هي إطلاقاً).
    private val activeUtteranceIds =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** تسجيل معرّفٍ وُضع فعلياً في طابور المحرك (بند 1.1). */
    internal fun trackUtterance(utteranceId: String) {
        activeUtteranceIds.add(utteranceId)
    }

    /** ما يزال المعرّف نشطاً (يُنتظَر إشعارُه)؟ تعرضها الاختبارات لإثبات أن
     *  FLUSHَ والإيقافَ يُبطلان الصراحةَ كل المعرّفات القديمة. */
    internal fun isActiveUtterance(utteranceId: String?): Boolean {
        return utteranceId != null && activeUtteranceIds.contains(utteranceId)
    }

    /** هل النطق جارٍ حالياً أو توجد مقاطع نشطة في طابور المتحدث؟ */
    fun isSpeaking(): Boolean {
        return activeUtteranceIds.isNotEmpty() || (tts?.isSpeaking == true)
    }

    /** إبطال صريح لكل المعرّفات النشطة (دورة FLUSH جديدة أو إيقاف/إغلاق). */
    internal fun invalidateActiveUtterances(
        clearLastQueued: Boolean = true
    ) {
        activeUtteranceIds.clear()
        pendingUtteranceDataMap.clear()
        if (clearLastQueued) {
            lastQueuedUtteranceId = null
        }
    }

    /** تغيير الصوت المفضّل لدورات النطق القادمة دون هدم اتصال المحرك */
    fun resetVoice(newVoiceId: String?) {
        if (newVoiceId == voiceId) return
        voiceId = newVoiceId
    }

    /** رصد الإسكات الفوري (هز/تقارب) أثناء النطق الجاري — معطّل افتراضياً
     *  حتى يفعّل المستخدم أحد المفتاحين في الإعدادات. */
    private var interruptionSensors: InterruptionSensors? = null

    /** بدء رصد الهز/التقارب قبل إرسال أول جزء في دورة النطق — يقرأ مفاتيح
     *  الإسكات الفوري من الإعدادات لحظياً، ولا يسجّل شيئاً إلا إذا فُعّل
     *  أحدهما وجهاز المستخدم يملك مستشعره (آمن للتكرار/Failed هذا لا شيء). */
    private fun startInterruptionMonitoring() {
        if (interruptionSensors != null) return
        val settings = runCatching {
            (appContext as? AnnouncementAppContext)?.settingsRepository
                ?: SettingsRepository.create(appContext)
        }.getOrNull() ?: return
        val shake = runCatching { settings.isShakeToStopEnabled() }
            .getOrDefault(false)
        val proximity = runCatching { settings.isProximitySilenceEnabled() }
            .getOrDefault(false)
        if (!shake && !proximity) return
        val sensors = InterruptionSensors(
            shakeEnabled = { shake },
            proximityEnabled = { proximity },
            onInterrupt = { stop() }
        )
        interruptionSensors = sensors
        sensors.start(appContext)
    }

    /** إيقاف رصد الهز/التقارب — يستدعى عند اكتمال/فشل النطق أو إيقافه. */
    private fun stopInterruptionMonitoring() {
        interruptionSensors?.stop()
        interruptionSensors = null
    }

    /** إلغاء مؤقّت حارس النطق (اكتمال/فشل/إيقاف أو دورة جديدة تستبدله). */
    private fun cancelSpeechWatchdog() {
        speechWatchdog?.let { mainHandler.removeCallbacks(it) }
        speechWatchdog = null
    }

/** فتح حارس انتهاء النطق بميزانيةٍ مشتقّة من وحدات النطق نفسها
     *  ([SynthesisBudget.unitsTimeoutMs]): إن لم يصل onDone/onError
     *  لدورة النطق الجارية خلالها — محرّكٌ علّق صامتاً — يُحرَّر
     *  التركيز ويُرفع رصد الإسكات (المحور السادس: لا «تركيز مكتوم»
     *  بلا مخرج أبداً). كان السقفُ ثابتاً (سابقاً 120 ثانية) بينما
     *  مجموعُ ميزانيات وحدات إعلانٍ طويل يتجاوزه، فيُقطع الإعلان
     *  في منتصفه — الانقطاعُ الجذري نفسه في مسار الإعلانات. وعند
     *  الاطلاق المتأخر للحدث النهائي يبقى المسار الطبيعي سالماً:
     *  [releaseAudioFocus] معفاةُ التكرار ومستعدّو الاكتمال
     *  يُستدعون من onDone فقط. */
    private fun armSpeechWatchdog(units: List<SpeakUnit>) {
        cancelSpeechWatchdog()
        val timeoutMs =
            SynthesisBudget.unitsTimeoutMs(units.map { it.text.length })
        val seconds = timeoutMs / 1000L
        val timer = Runnable {
            speechWatchdog = null
            Log.w(TAG,
                "[Watchdog] انقضت $seconds ث بلا onDone/onError" +
                " — تصفير الحالة وتحرير التركيز وهدم المحرك المعلّق")
            stopInterruptionMonitoring()
            releaseAudioFocus()
            nowSpeaking = false
            currentCategory = null
            notifySpeechComplete()
            invalidateActiveUtterances()
            shutdownSafely()
        }
        speechWatchdog = timer
        mainHandler.postDelayed(timer, timeoutMs)
    }

    /**
     * يهيّئ المحرك مرة واحدة؛ يعيد true عند الجاهزية.
     * يمنع سباق التهيئة المزدوج (Single-flight): الاستدعاءات المتزامنة أثناء
     * التهيئة تصطّف جميعها وتُستدعى بنتيجة واحدة عند اكتمال onInit.
     *
     * [requestedEngine] محرك صريح لفئةٍ معيّنة (متصل/بطارية/وقت): يُفضَّل إن
     * كان مثبّتاً، ويُعاد ربط المتحدث إن كان مربوطاً بمحركٍ مختلف (تبديل
     * حي بين الفئات)؛ null → محرك اللغة المضبوط أو محرك النظام الافتراضي.
     */
    private fun ensureInit(
        onReady: (Boolean) -> Unit,
        requestedEngine: String? = null,
        locale: Locale
    ) {
        val requested = requestedEngine
            ?.takeIf {
                it in EnginePicker.installedEnginePackages(appContext)
            }
        val languageEngine = runCatching {
            settings?.getEngineForLanguage(locale.language)
        }.getOrNull()
        val fallbackEngine = runCatching {
            settings?.getAnnouncementFallbackEngine()
        }.getOrNull()
        // صوت القراءة لكل لغة (محرك اللغة) كبديل عام بدلاً من فئة «الافتراضي»
        // المحذوفة
        val resolved = safeEngineForAnnouncement(
            appContext,
            requested,
            languageEngine,
            languageEngine,
            fallbackEngine
        )
        // مسارٌ جاهز: المثيل الحالي مرتبط فعلاً بنفس المحرك المحسوم
        val isWarm = if (HostProtocol.isEmbeddedEngine(resolved)) {
            boundEngine == resolved
        } else {
            tts != null && boundEngine != null && boundEngine == resolved
        }
        if (isWarm) {
            onReady(true)
            return
        }
        // خلاف ذلك يُحسم القرار عبر البوابة
        when (initGate.enqueue(requested, onReady)) {
            InitGate.Decision.JOIN -> return
            InitGate.Decision.START ->
                startInit(requested, languageEngine, fallbackEngine, locale)
        }
    }

    /** يبدأ تهيئة TextToSpeech لمحركٍ محسوم؛ عند الاكتمال تُصفّى البوابة
     *  خارجها (تخدم النداءات المطابقة وتُسلسل إعادة تهيئةٍ للمحرك
     *  المتبقي بمحركٍ مختلف).
     *
     * @param finalEngine المحرك الصريح المطلوب لهذه الفئة (قد يكون null)
     * @param languageEngine محرك اللغة المضبوط للُغة الحالية
     * @param fallbackEngine محرك TTS الاحتياطي للإعلانات
     *   (إعداد announcement_fallback_engine)
     */
    private fun startInit(
        finalEngine: String?,
        languageEngine: String?,
        fallbackEngine: String?,
        locale: Locale
    ) {
        val engine = safeEngineForAnnouncement(
            appContext,
            finalEngine,
            languageEngine,
            languageEngine,
            fallbackEngine
        )
        if (engine.isNullOrBlank()) {
            // ع٢٧-A1 بند 1: لا ربط بلا محرك صريح
            Log.w(
                TAG,
                "[Speaker] لا يوجد محرك صريح للإعلانات — إنهاء فوري ونغمة خطأ"
            )
            shutdownCurrentTts(removeFromPool = true)
            playNoEngineCue()
            val completion = initGate.complete(false)
            completion.served.forEach { cb -> cb(false) }
            if (completion.hasNext) {
                val nextLanguageEngine = runCatching {
                    settings?.getEngineForLanguage(locale.language)
                }.getOrNull()
                val nextFallbackEngine = runCatching {
                    settings?.getAnnouncementFallbackEngine()
                }.getOrNull()
                startInit(
                    completion.nextEngine,
                    nextLanguageEngine,
                    nextFallbackEngine,
                    locale
                )
            }
            return
        }
        // بند 25: تبديل محرك — احتفظ بالمثيل الدافئ الحالي في المسبح بدل
        // shutdown/rebind عند كل تبديل، وأعد استخدام مثيل دافئ إن وُجد.
        val currentNormalized = HostProtocol.normalizeEngineId(
            boundEngine.orEmpty()
        )
        val targetNormalized = HostProtocol.normalizeEngineId(engine)
        if (tts != null && currentNormalized != targetNormalized) {
            parkCurrentTtsForReuse()
        } else if (tts != null && currentNormalized == targetNormalized) {
            boundEngine = engine
            markWarmupDoneForEngine(engine, true)
            val completion = initGate.complete(true)
            completion.served.forEach { cb -> cb(true) }
            if (completion.hasNext) {
                val nextLanguageEngine = runCatching {
                    settings?.getEngineForLanguage(locale.language)
                }.getOrNull()
                val nextFallbackEngine = runCatching {
                    settings?.getAnnouncementFallbackEngine()
                }.getOrNull()
                startInit(
                    completion.nextEngine,
                    nextLanguageEngine,
                    nextFallbackEngine,
                    locale
                )
            }
            return
        }
        boundEngine = engine
        if (HostProtocol.isEmbeddedEngine(engine)) {
            tts = null
            val isReady = runCatching {
                val prov = when (
                    HostProtocol.normalizeEngineId(engine.orEmpty())
                ) {
                    HostProtocol.ENGINE_MICROSOFT ->
                        EmbeddedProviders.microsoft(appContext)
                    HostProtocol.ENGINE_ACAPELA ->
                        EmbeddedProviders.acapela(appContext)
                    else ->
                        EmbeddedProviders.vocalizer(appContext)
                }
                prov.isConfigured()
            }.getOrDefault(false)
            val completion = initGate.complete(isReady)
            completion.served.forEach { cb -> cb(isReady) }
            if (completion.hasNext) {
                val nextLanguageEngine = runCatching {
                    settings?.getEngineForLanguage(locale.language)
                }.getOrNull()
                val nextFallbackEngine = runCatching {
                    settings?.getAnnouncementFallbackEngine()
                }.getOrNull()
                startInit(
                    completion.nextEngine,
                    nextLanguageEngine,
                    nextFallbackEngine,
                    locale
                )
            }
            return
        }
        if (restoreTtsFromPool(engine)) {
            Log.d(
                TAG,
                "[Speaker] reused warm TTS engine=$engine " +
                    "poolSize=${warmTtsPoolSizeForTesting()}"
            )
            val completion = initGate.complete(true)
            completion.served.forEach { cb -> cb(true) }
            if (completion.hasNext) {
                val nextLanguageEngine = runCatching {
                    settings?.getEngineForLanguage(locale.language)
                }.getOrNull()
                val nextFallbackEngine = runCatching {
                    settings?.getAnnouncementFallbackEngine()
                }.getOrNull()
                startInit(
                    completion.nextEngine,
                    nextLanguageEngine,
                    nextFallbackEngine,
                    locale
                )
            }
            return
        }
        var newTts: TextToSpeech? = null
        val initSettled = AtomicBoolean(false)
        val initSuccess = AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (!initSettled.compareAndSet(false, true)) return@Runnable
            Log.w(TAG, "[Speaker] Engine $engine init timed out")
            SharedTtsClient.release(newTts)
            if (tts === newTts) tts = null
            if (boundEngine == engine) boundEngine = null
            removeFromWarmPool(engine)
            resetWarmupFlag(engine)
            val completion = initGate.complete(false)
            completion.served.forEach { cb -> cb(false) }
            val nextLanguageEngine = runCatching {
                settings?.getEngineForLanguage(locale.language)
            }.getOrNull()
            val nextFallbackEngine = runCatching {
                settings?.getAnnouncementFallbackEngine()
            }.getOrNull()
            val fallback = nextFallbackEngine
                ?.takeIf { it.isNotBlank() && it != engine }
                ?: fallbackEngine?.takeIf { it.isNotBlank() && it != engine }
            if (completion.hasNext) {
                val next = completion.nextEngine
                if (fallback != null && (next == null || next == engine)) {
                    startInit(
                        fallback,
                        nextLanguageEngine,
                        nextFallbackEngine,
                        locale
                    )
                } else {
                    startInit(
                        next,
                        nextLanguageEngine,
                        nextFallbackEngine,
                        locale
                    )
                }
            } else if (fallback != null) {
                // جرّب محرك الإعلانات الاحتياطي التالي بلا تعليق.
                startInit(
                    fallback,
                    nextLanguageEngine,
                    nextFallbackEngine,
                    locale
                )
            }
        }
        // استحواذ صريح على المحرك المحسوم عبر العميل المشترك: الربط
        // مباشر بحزمة المحرك نفسها فيمنع الحلقات الذاتية، ويمنع إغلاق
        // المثيل من مسار آخر ما دام هذا المتحدث لا يزال يستخدمه.
        newTts = SharedTtsClient.acquire(appContext, engine) { status ->
            if (!initSettled.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeoutRunnable)
                SharedTtsClient.release(newTts)
                return@acquire
            }
            mainHandler.removeCallbacks(timeoutRunnable)
            var success = status == TextToSpeech.SUCCESS
            // ع٢٧-A1 بند 3: فحص EngineBindVerifier بعد onInit
            if (success) {
                val actualVoices = runCatching {
                    newTts?.voices?.map { it.name } ?: emptyList()
                }.getOrDefault(emptyList())
                if (EngineBindVerifier.isWronglyBoundToGoogle(
                        engine,
                        actualVoices
                    )
                ) {
                    val retries = rebindAttemptMap.getOrDefault(engine, 0)
                    if (EngineBindVerifier.shouldRetryRebind(retries)) {
                        rebindAttemptMap[engine] = retries + 1
                        Log.w(
                            TAG,
                            "[Speaker] Engine $engine " +
                                "wrongly bound to Google" +
                                " — retry rebind once"
                        )
                        SharedTtsClient.release(newTts)
                        // إعادة الربط تحتاج مثيلاً جديداً، لا المثيل الذي
                        // ثبت أنه مُربط بالمحرك الخطأ.
                        SharedTtsClient.invalidate(engine)
                        tts = null
                        startInit(
                            finalEngine,
                            languageEngine,
                            fallbackEngine,
                            locale
                        )
                        return@acquire
                    } else {
                        Log.e(
                            TAG,
                            "[Speaker] Engine $engine " +
                                "wrongly bound to Google" +
                                " after retry — failing" +
                                " without fallback"
                        )
                        rebindAttemptMap.remove(engine)
                        success = false
                        playNoEngineCue()
                    }
                } else {
                    rebindAttemptMap.remove(engine)
                }
            }
            if (success) {
                // لا تُخزَّن إلا المثيلات الناجحة؛ المثيل الفاشل يُهمَل ولا
                // يظل "جاهزاً" للدورات اللاحقة (كان يفسد المتحدث مسبقاً).
                initSuccess.set(true)
                tts = newTts
                boundEngine = engine
                markWarmupDoneForEngine(engine, true)
            } else {
                if (tts === newTts) tts = null
                if (boundEngine == engine) boundEngine = null
                removeFromWarmPool(engine)
                resetWarmupFlag(engine)
                SharedTtsClient.release(newTts)
            }
            // تصفية البوابة خارجها: تُصرف النداءات المطابقة لمحرك هذه
            // التهيئة فقط، وما بقي بمحركٍ مختلف يُعاد تهيئته بعدها.
            val completion = initGate.complete(success)
            completion.served.forEach { cb -> cb(success) }
            if (completion.hasNext) {
                val nextLanguageEngine = runCatching {
                    settings?.getEngineForLanguage(locale.language)
                }.getOrNull()
                val nextFallbackEngine = runCatching {
                    settings?.getAnnouncementFallbackEngine()
                }.getOrNull()
                startInit(
                    completion.nextEngine,
                    nextLanguageEngine,
                    nextFallbackEngine,
                    locale
                )
            }
        }
        // Robolectric/بعض البيئات قد تستدعي onInit تزامناً أثناء المنشئ،
        // قبل إسناد newTts؛ أصلح مرجع tts الفعلي هنا إن نجحت التهيئة.
        if (initSettled.get() && initSuccess.get() && tts == null) {
            tts = newTts
            boundEngine = engine
            markWarmupDoneForEngine(engine, true)
        }
        newTts.apply {
            setOnUtteranceProgressListener(
                object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId != null &&
                            !activeUtteranceIds.contains(utteranceId)
                        ) {
                            return
                        }
                        nowSpeaking = true
                        // البند 13: أول عيّنةٍ صوتية لهذه الدورة (مرة واحدة).
                        AnnouncementLatencyTracker.noteFirstSample()
                    }

                    @Deprecated("Java Override")
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == null) return
                        val wasActive = activeUtteranceIds.remove(utteranceId)
                        pendingUtteranceDataMap.remove(utteranceId)
                        errorRetryCountMap.remove(utteranceId)
                        pendingUnitsForResume.removeAll {
                            it.first == utteranceId
                        }
                        if (pendingUnitsForResume.isEmpty() &&
                            isResumableCategory(currentCategory)
                        ) {
                            resumableAnnouncement = null
                        }
                        if (!wasActive) return
                        val isFinal =
                            utteranceId == lastQueuedUtteranceId ||
                                activeUtteranceIds.isEmpty()
                        try {
                            if (isFinal) {
                                cancelSpeechWatchdog()
                                stopInterruptionMonitoring()
                            }
                        } finally {
                            if (isFinal) releaseAudioFocus()
                        }
                        if (isFinal) {
                            currentCategory?.let {
                                CategoryFailureTracker.recordSuccess(it)
                            }
                            isEmergencySpeechActive = false
                            notifySpeechComplete()
                            nowSpeaking = false
                            currentCategory = null
                            checkAndResumeInterruptedSpeech()
                        }
                    }

                    override fun onError(
                        utteranceId: String?,
                        errorCode: Int
                    ) {
                        // VZ2 / ع٢٧-A1: معالجة ERROR_NOT_INSTALLED_YET (-9)
                        if (utteranceId != null &&
                            errorCode ==
                            TextToSpeech.ERROR_NOT_INSTALLED_YET &&
                            activeUtteranceIds.contains(utteranceId)
                        ) {
                            val retries =
                                errorRetryCountMap.getOrDefault(utteranceId, 0)
                            if (retries == 0) {
                                errorRetryCountMap[utteranceId] = 1
                                val data = pendingUtteranceDataMap[utteranceId]
                                mainHandler.postDelayed({
                                    val currentTts = tts
                                    if (currentTts != null &&
                                        data != null &&
                                        isActiveUtterance(utteranceId)
                                    ) {
                                        val status = currentTts.speak(
                                            data.cleanText,
                                            data.queueMode,
                                            data.params,
                                            data.utteranceId
                                        )
                                        if (status == TextToSpeech.ERROR) {
                                            handleFailure(utteranceId)
                                        }
                                    } else {
                                        handleFailure(utteranceId)
                                    }
                                }, 300)
                                return
                            }
                        }
                        handleFailure(utteranceId)
                    }

                    override fun onStop(
                        utteranceId: String?,
                        interrupted: Boolean
                    ) {
                        handleFailure(utteranceId)
                    }

                    @Deprecated("Java Override")
                    override fun onError(utteranceId: String?) {
                        handleFailure(utteranceId)
                    }

                    private fun handleFailure(utteranceId: String?) {
                        if (utteranceId == null) return
                        val wasActive = activeUtteranceIds.remove(utteranceId)
                        pendingUtteranceDataMap.remove(utteranceId)
                        errorRetryCountMap.remove(utteranceId)
                        if (!wasActive) return
                        val shouldClean =
                            utteranceId == lastQueuedUtteranceId ||
                                activeUtteranceIds.isEmpty()
                        try {
                            if (shouldClean) {
                                cancelSpeechWatchdog()
                                stopInterruptionMonitoring()
                            }
                        } finally {
                            if (shouldClean) releaseAudioFocus()
                        }
                        if (shouldClean) {
                            currentCategory?.let {
                                CategoryFailureTracker.recordFailure(it)
                            }
                            isEmergencySpeechActive = false
                            notifySpeechComplete()
                            nowSpeaking = false
                            currentCategory = null
                        }
                    }
                })

            // سمات نطق الإعلانات: مسار الوسائط افتراضياً (لا مسار إتاحة ولا
            // تبعية لحالة قارئ الشاشة بعد قفل النطق العابر) — تُطبَّق عند
            // الربط وتُعاد كل دورة فقط إذا اختلفت فعلياً. ولا فئةَ حالية
            // هنا، فيُمنح المسارُ الافتراضي ثم يُصحَّح في
            // [applySpeechAudioAttributes] عند أوّل نطقٍ فعلي.
            lastAppliedAudioAttributes = null
            applySpeechAudioAttributes(null)
            // يُربط المحرك مباشرةً عبر المنشئ الثلاثي أعلاه — لا داعٍ
            // لـ setEngineByPackageName (مُهملٍ ويُعاد ربطه بالكائن قسراً).
        }
        mainHandler.postDelayed(timeoutRunnable, INIT_TIMEOUT_MS)
    }

    /** معامل السرعة يُقرأ مرة واحدة لكل دورة نطق، ويُخزَّن حتى تغيير
     *  الإعدادات. */
    private fun readSpeechBoost(): Float {
        if (isEmergencySpeechActive) return 1.0f
        val repo = settings ?: return 1.0f
        return speechBoostCache.getOrCompute(SpeechBoostKey) {
            if (runCatching { repo.isSpeechBoostEnabled() }
                    .getOrDefault(false)
            ) {
                runCatching { repo.getSpeechBoostValue() }
                    .getOrDefault(1.0f)
            } else {
                1.0f
            }
        }
    }

    /** البند 13: قرار صوت/محرك الفئة مخزَّنٌ لكل (فئة، لغة، محرك صريح). */
    private fun categoryDecision(
        category: String?,
        locale: Locale,
        engineOverride: String?
    ): CategoryVoiceDecision {
        val repo = settings
        if (repo == null) {
            return computeCategoryDecision(
                null, category, locale, engineOverride
            )
        }
        val key = CategoryVoiceKey(category, locale.language, engineOverride)
        return categoryVoiceCache.getOrCompute(key) {
            computeCategoryDecision(repo, category, locale, engineOverride)
        }
    }

    private fun computeCategoryDecision(
        repo: SettingsRepository?,
        category: String?,
        locale: Locale,
        engineOverride: String?
    ): CategoryVoiceDecision {
        val isLordSys =
            category == SettingsRepository.VOICE_CATEGORY_LORD_SYSTEM
        val categoryVoice = if (category != null) {
            repo?.getPreferredVoiceIdForCategory(category)
                ?: if (isLordSys) {
                    repo?.getVoiceForLanguage(locale.language)
                        ?: repo?.getPreferredVoiceId(locale.language)
                } else null
        } else null
        val categoryEngine = if (category != null) {
            repo?.getEngineForCategory(category)
                ?: if (isLordSys) {
                    repo?.getEngineForLanguage(locale.language)
                } else null
        } else null
        // محركُ الدورة المحسوم: الفئة الصريحة أو محركُ اللغة المضبوط —
        // يُربط المتحدثُ به في كل الفئات (تغطية شكوى «أصوات محددة لا تتغير»).
        val resolvedEngine = resolveAnnouncementEngine(
            engineOverride ?: categoryEngine,
            runCatching {
                repo?.getEngineForLanguage(locale.language)
            }.getOrNull()
        )
        return CategoryVoiceDecision(categoryVoice, resolvedEngine)
    }

    /** السرعة النهائية لوحدة واحدة: تُعيد نتيجة الدورة كما هي، وتحسم
     *  وحدات الإيموجي المستقلة بنفس المعامل بلا تجاوز صوت محلول. */
    private fun effectiveRateForUnit(unitRate: Float): Float {
        val outcome = currentRateOutcome
        return if (outcome != null && unitRate == outcome.categoryRate) {
            outcome.finalRate
        } else {
            SpeechRatePolicy.resolve(
                unitRate, null, currentRateBoost
            ).finalRate
        }
    }

    /**
     * ينطق نصاً (يدفع طابور نطق جديد).
     * @param text النص المراد نطقه
     * @param locale لغة النص لتحديد صوت المحرك المناسب
     * @param speechRate سرعة النطق (1.0 = طبيعي)
     * @param pitch النبرة (1.0 = طبيعي)
     * @param volume مستوى الصوت (0.0..1.0) — يُطبّق عبر معامل الصوت إن أمكن
     * @param categorySpeechRate سرعة الفئة قبل أي استبدال بصوت محلول
     * @param resolvedVoiceRate سرعة الصوت المحلول إن وُجدت
     *
     * عند تفعيل «نطق الإيموجي» يُقسَّم النص تلقائياً إلى مقاطع، ويُنطق كل اسم
     * إيموجي بإعدادات فئة «نطق الإيموجي» المستقلة (صوت/سرعة/نبرة/مستوى صوت)
     * عبر جملة متتابعة بعده — فلا تُقرأ أسماء الإيموجي بالصوت الافتراضي.
     */
    fun speak(
        text: String,
        locale: Locale,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        engineOverride: String? = null,
        cue: AudioCue? = null,
        category: String? = null,
        source: SpeechEntryPoints.Source? = null,
        isPrepared: Boolean = false,
        isSensitive: Boolean = false,
        categorySpeechRate: Float? = null,
        resolvedVoiceRate: Float? = null
    ) {
        // البند 13: إن لم يُسجَّل وصولٌ من المنسّق (إعلانٌ مباشر) يبدأ
        // القياس من هنا؛ وإن سُجّل قبل تجهيز النص يُحتفظ به.
        AnnouncementLatencyTracker.markArrivalIfPending()
        this.categorySpeechRate = categorySpeechRate
        this.resolvedVoiceRate = resolvedVoiceRate
        val effectiveSource = source ?: when (category) {
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER ->
                SpeechEntryPoints.Source.CALLER
            SettingsRepository.VOICE_CATEGORY_TIME ->
                SpeechEntryPoints.Source.TIME_EVENT
            SettingsRepository.VOICE_CATEGORY_BATTERY ->
                SpeechEntryPoints.Source.BATTERY_EVENT
            SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS ->
                SpeechEntryPoints.Source.NOTIFICATION
            else -> SpeechEntryPoints.Source.LORD_SYSTEM
        }
        val dictText = if (isPrepared) {
            text
        } else {
            SpeechEntryPoints.prepare(
                text,
                effectiveSource,
                appContext
            )
        }
        // الخصوصية: لا يُكتب نص الإعلان في سجل إنتاجي. البصمة تكفي لربط
        // السجل بالطلب، والنص الكامل لا يظهر إلا بمفتاح التشخيص الصريح.
        val logText = if (isSensitive) {
            "[REDACTED]"
        } else {
            TextLogFingerprint.describe(
                dictText,
                includeFull = settings?.isLanguageDiagnosticsEnabled() == true
            )
        }
        Log.d(TAG, "[DICT] Announcement processed: $logText")

        // ع٤١-ب4: تسجيل النص النهائي للإعلان في سجلّ
        // «ما قيل» قبل أي معالجة خاصة بالمحرك
        // — مع استثناء فئة المكالمات ورموز OTP والحساسيات.
        RepeatSpellController.updateLastSpokenText(
            dictText,
            source = RepeatSpellController.Source.ANNOUNCEMENT,
            isCall = isCallerCategory(category),
            isSensitive = isSensitive
        )
        // إعدادات نطق الإيموجي تُحسم قبل طلب التركيز حتى تكون المقاطع جاهزة
        // للدورة (بلا قراءة متكررة للإعدادات عند كل عودة تركيز).
        val emojiCfg = resolveEmojiConfigCached(locale)
        val parts = if (emojiCfg != null) {
            EmojiSpeech.split(dictText, emojiCfg.arabic)
        } else {
            null
        }

        val effectiveCategory = if (category ==
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER
        ) {
            if (LanguageCode.isEnglish(locale.language)) {
                SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN
            } else {
                SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR
            }
        } else {
            category
        }
        // البند 13: صوت/محرك الفئة قرارٌ ثابت لكل (فئة، لغة، محرك صريح)
        // حتى كتابة إعدادات — بدل قراءته عند كل إعلان.
        val decision =
            categoryDecision(effectiveCategory, locale, engineOverride)
        var categoryVoice = decision.categoryVoice
        val originalCategoryVoice = categoryVoice
        val resolvedEngine = decision.resolvedEngine

        var fallbackVoiceReason: String? = null
        if (!categoryVoice.isNullOrBlank() &&
            !resolvedEngine.isNullOrBlank()
        ) {
            if (!VoiceIdContract.isVoiceBelongingToEngine(
                    resolvedEngine, categoryVoice
                )
            ) {
                fallbackVoiceReason = "صوت لا يتبع المحرك"
                categoryVoice = null
                voiceId = null
            }
        }

        if (categoryVoice != null &&
            (voiceId == null || category != currentCategory)
        ) {
            voiceId = categoryVoice
        }

        val isSafe = CrashGuard.isSafeModeActive(appContext)
        val isCatEmergency = category != null &&
            CategoryFailureTracker.isEmergencyActive(category)
        val fallbackNeeded = !originalCategoryVoice.isNullOrBlank() &&
            fallbackVoiceReason != null
        val isEmergency = isSafe || isCatEmergency || fallbackNeeded
        isEmergencySpeechActive = isEmergency

        val effEngine: String?
        val effRate: Float
        val effPitch: Float
        val effVolume: Float

        if (isEmergency) {
            val em = EmergencyVoice.load(appContext)
            effEngine = if (em.isSaved) em.engine else null
            voiceId = if (em.isSaved) em.voice else null
            // بلا صوت طوارئ محفوظ يبقى معدل الطلب كما هو، فلا يهبط
            // إلى 1.0 فيبدو النطق بطيئاً عند تعثّر المحرك.
            effRate = if (em.isSaved) em.rate else speechRate
            effPitch = if (em.isSaved) em.pitch else pitch
            effVolume = if (em.isSaved) em.volume else volume
        } else {
            effEngine = resolvedEngine
            effRate = speechRate
            effPitch = pitch
            effVolume = volume
        }

        // حسمُ السرعة مرةً واحدة هنا: نفس القيمة تصل إلى كل المزوّدين،
        // والقصّ يتم في SpeechRatePolicy وحده قبل أي إرسال للمحرك.
        val boost = readSpeechBoost()
        val rateOutcome = SpeechRatePolicy.resolve(
            categoryRate = effRate,
            resolvedVoiceRate = if (isEmergency) null else resolvedVoiceRate,
            boost = boost
        )
        currentRateBoost = boost
        currentRateOutcome = rateOutcome

        val snippet = if (
            category == SettingsRepository.VOICE_CATEGORY_TIME
        ) {
            EventVoiceTrace.formatWithTashkeelHex(dictText)
        } else {
            dictText
        }
        EventVoiceTrace.record(
            category = category ?: "default",
            savedVoiceId = originalCategoryVoice,
            resolvedEngine = effEngine,
            dispatchedVoiceId = voiceId ?: categoryVoice,
            fallbackReason = fallbackVoiceReason,
            textSnippet = snippet,
            categoryRate = rateOutcome.categoryRate,
            resolvedVoiceRate = rateOutcome.resolvedVoiceRate,
            boost = rateOutcome.boost,
            afterBoostRate = rateOutcome.afterBoostRate,
            finalRate = rateOutcome.finalRate,
            textLength = dictText.length
        )

        // نُفوض النطق دائماً لمحركٍ مثبّت (منهج MultiTTS):
        // يستبعد اختيار المحرك
        // حزمة LORD نفسها، فيمرّ `tts.speak()` عبر محركٍ خارجي مستقر بدل حلقة
        // ربط النظام TextToSpeech → خدمة LORD التي قد تُسقط الصوت على Samsung.

        // أندرويد 15+ يقيد صوت الخلفية: النطق من مستقبلات
        // المتصل/الرسائل/الإشعارات لا يُضمن دون خدمة أمامية.
        // نشغّل خدمة الإعلانات (specialUse) إن لم تكن قائمة
        // حتى تُحتسب العملية "أمامية" وتسمح للـ TTS الخارجي
        // بالنطق.
        try {
            if (!AnnouncementSchedulerService.isRunning) {
                AnnouncementSchedulerService.startIfNeeded(appContext)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "scheduler service start failed", t)
        }

        if (shouldPreemptCurrentSpeech(category)) {
            val remaining = pendingUnitsForResume.map { it.second }
            if (remaining.isNotEmpty()) {
                resumableAnnouncement = ResumableAnnouncement(
                    units = remaining,
                    engineOverride = boundEngine,
                    category = currentCategory,
                    voiceId = voiceId
                )
            }
        } else if (!isEventCategory(category) &&
            !isResumableCategory(category)
        ) {
            resumableAnnouncement = null
        }

        val gen = speechGeneration.incrementAndGet()
        currentCategory = category
        val isEvent = isEventCategory(category)
        val isUrgent = isUrgentEventCategory(category, dictText)
        val speakAction = {
            launchWithCue(
                gen, dictText, locale, effRate, effPitch, effVolume,
                emojiCfg, parts, effEngine, cue,
                immediate = isEvent
            )
        }
        // **قفل النطق العابر:** إن كان محرك التخليق (:tts) ينطق حالياً
        // (قراءة قارئ الشاشة فوق content://…/speaking) فلا ننطق فوقه —
        // نؤجل الإعلان حتى يهدأ القفل أو تنقضي مهلة الأمان. فئات الأحداث
        // (الساعة، البطارية، المتصل) تتجاوز القفل؛ والجميع يمر عبر
        // speakWithFocus احتراماً لنتائج التركيز (Delayed/Failed/Granted).
        if (!isEvent && SpeechLock.isSpeaking(appContext)) {
            enqueueWhileSpeaking(gen, speakAction, isUrgent)
            return
        }
        speakWithFocus(gen, speakAction)
    }

    /** يطلب Audio Focus ويتصرف حسب النتيجة (Delayed/Failed/Granted).
     *  [focusRetries] ما تبقى من محاولات إعادة الجدولة بعد رفضٍ للتركيز
     *  (لا ننطق فوق مشغّلٍ محجوز — المكالمة/الوسائط)؛ نفادُها إسقاطٌ صامت. */
    private fun speakWithFocus(
        gen: Long,
        speakAction: () -> Unit,
        focusRetries: Int = MAX_FOCUS_RETRIES
    ) {
        speechDispatchedCount++
        // نتيجة منح التركيز تُحترم: على أندرويد 17 قد يُنبّه النظام بطلبٍ
        // مؤجل (DELAYED) أو مرفوض (FAILED) بدل المنح الفوري.
        when (requestAudioFocus()) {
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                // التركيز سيُسلَّم لاحقاً عبر onAudioFocusChange؛ ننتظر وصول
                // AUDIOFOCUS_GAIN ثم ننطق. مؤقّت الأمان يحرّر الإعلان ما دام
                // التركيز قد تحرّر فعلاً (لا نطق أبداً والتركيز
                // ما يزال محجوزاً
                // لمشغّلٍ آخر — المكالمة الهاتفية أشهره — فيتداخل معه الصوت).
                pendingFocusAction = speakAction
                val timer = Runnable {
                    val action = pendingFocusAction
                    pendingFocusAction = null
                    pendingFocusTimer = null
                    // حارس المسار المؤجل: ننطق عند انقضاء المهلة فقط إن بلغنا
                    // التركيز فعلاً؛ وإلا إلغاءٌ صامت (بدل إجبار النطق فوق
                    // مكالمةٍ أو وسائطَ صارمةٍ حجزت التركيز، كما كان يحدث).
                    if (hasAudioFocus) {
                        action?.invoke()
                    } else if (isEventCategory(currentCategory) &&
                        audioManager.mode != AudioManager.MODE_IN_CALL &&
                        audioManager.mode !=
                            AudioManager.MODE_IN_COMMUNICATION
                    ) {
                        Log.w(
                            TAG,
                            "[Focus] DELAYED انقضت المهلة —" +
                            " نطق أفضل جهد"
                        )
                        releaseAudioFocus()
                        action?.invoke()
                    } else {
                        Log.w(
                            TAG,
                            "[Focus] DELAYED أُلغيت الصامتة:" +
                            " التركيز لم يُسلَّم"
                        )
                        // **تحرير التركيز عند المهلة:** طلبُنا المؤجل ما زال
                        // مسجلاً بالنظام؛ حين يحرر
                        // المشغّل الآخرُ الصوتَ لاحقاً
                        // سيُسلَّم drift إلينا فنحتجزه للأبد ونخفض موسيقاه
                        // (Ducking دائم). الإلغاء هنا يُخلّي الطلب ويمنع
                        // تسريب التركيز.
                        releaseAudioFocus()
                        notifySpeechComplete()
                    }
                }
                pendingFocusTimer = timer
                val delayTimeoutMs = if (isEventCategory(currentCategory)) {
                    FOCUS_DELAYED_EVENT_TIMEOUT_MS
                } else {
                    FOCUS_DELAYED_TIMEOUT_MS
                }
                mainHandler.postDelayed(timer, delayTimeoutMs)
            }
            AudioManager.AUDIOFOCUS_REQUEST_FAILED -> {
                // رفض التركيز (مشغّل آخر حجز الوسائط) — لا نطق فوقه؛ نعيد
                // الجدولة بفاصل وجيز مع التحقق من عدم تقادم دورة النطق،
                // حتى منحٍ أو نفاد المحاولات (ثم إسقاطٌ صامت صريح بدل حلقة
                // لا نهائية فوق الأغنية/المكالمة).
                if (focusRetries > 0) {
                    Log.w(
                        TAG,
                        "[Focus] FAILED — إعادة جدولة" +
                        " (تبقّى $focusRetries)"
                    )
                    mainHandler.postDelayed({
                        if (gen == speechGeneration.get()) {
                            speakWithFocus(gen, speakAction, focusRetries - 1)
                        }
                    }, FOCUS_RETRY_DELAY_MS)
                } else if (isEventCategory(currentCategory) &&
                    audioManager.mode != AudioManager.MODE_IN_CALL &&
                    audioManager.mode != AudioManager.MODE_IN_COMMUNICATION
                ) {
                    Log.w(
                        TAG,
                        "[Focus] FAILED — نطق أفضل جهد" +
                        " للحدث دون تركيز"
                    )
                    releaseAudioFocus()
                    speakAction()
                } else {
                    Log.w(
                        TAG,
                        "[Focus] FAILED — إسقاط صامت" +
                        " بعد نفاد إعادة الجدولة"
                    )
                    releaseAudioFocus()
                    notifySpeechComplete()
                }
            }
            else ->
                // AUDIOFOCUS_REQUEST_GRANTED:
                // التركيز مُنح فوراً — ننطق مباشرة.
                speakAction()
        }
    }

    /** إلحاق إعلانٍ بانتظار انتهاء قراءة قارئ الشاشة: يُحرَّر كلُّ الطابور
     *  عند هبوط علم «نطق جارٍ» (ContentObserver على content://…/speaking)
     *  أو عند انقضاء مهلة الأمان القصوى — مع التحقق من سلامة دورة النطق. */
    private fun enqueueWhileSpeaking(
        gen: Long,
        speakAction: () -> Unit,
        isUrgent: Boolean = isUrgentEventCategory(currentCategory)
    ) {
        deferredWhileSpeaking.add {
            speakWithFocus(speechGeneration.get(), speakAction)
        }
        registerSpeakingLockObserverIfNeeded()
        val targetTimeout = if (isUrgent) {
            SPEAKING_WAIT_TIMEOUT_URGENT_MS
        } else {
            SPEAKING_WAIT_TIMEOUT_MS
        }
        if (speakingLockTimeout == null) {
            val timer = Runnable {
                speakingLockTimeout = null
                speakingLockTimeoutDurationMs = 0L
                // المهلة القصوى انتهت — ننطق ما ينتظر على أي حال (لا ضياع
                // إعلان) حتى لو هَبَطَ القفل قبل انقضائها.
                flushDeferredWhileSpeaking(force = true)
            }
            speakingLockTimeout = timer
            speakingLockTimeoutDurationMs = targetTimeout
            mainHandler.postDelayed(timer, targetTimeout)
        } else if (isUrgent &&
            speakingLockTimeoutDurationMs > targetTimeout
        ) {
            speakingLockTimeout?.let { mainHandler.removeCallbacks(it) }
            val timer = Runnable {
                speakingLockTimeout = null
                speakingLockTimeoutDurationMs = 0L
                flushDeferredWhileSpeaking(force = true)
            }
            speakingLockTimeout = timer
            speakingLockTimeoutDurationMs = targetTimeout
            mainHandler.postDelayed(timer, targetTimeout)
        }
    }

    /** مراقب ملف القاموس على القرص لإبطال الكاش وتصفير الخنق فور تعديله. */
    private fun registerDictionaryObserver() {
        if (dictionaryFileObserver != null) return
        val prefsDir = java.io.File(
            appContext.filesDir?.parentFile,
            "shared_prefs"
        )
        if (!prefsDir.exists()) {
            prefsDir.mkdirs()
        }
        @Suppress("DEPRECATION")
        val observer = object : FileObserver(
            prefsDir.absolutePath,
            CLOSE_WRITE or MODIFY or MOVED_TO or CREATE
        ) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || path.contains("nateq_pronunciation")) {
                    textProcessor.invalidateDictionary()
                }
            }
        }
        runCatching {
            observer.startWatching()
            dictionaryFileObserver = observer
        }
    }

    private fun unregisterDictionaryObserver() {
        runCatching { dictionaryFileObserver?.stopWatching() }
        dictionaryFileObserver = null
    }

    private fun registerSpeakingLockObserverIfNeeded() {
        if (speakingLockObserver != null) return
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                flushDeferredWhileSpeaking(force = false)
            }
        }
        speakingLockObserver = observer
        runCatching {
            appContext.contentResolver.registerContentObserver(
                SettingsChangeProvider.speakingUri(), false, observer
            )
        }
    }

    private fun unregisterSpeakingLockObserver() {
        val observer = speakingLockObserver ?: return
        speakingLockObserver = null
        runCatching {
            appContext.contentResolver.unregisterContentObserver(observer)
        }
    }

    /** تحرير إعلانات الانتظار بالترتيب؛ [force] يظل طوعيَّ المهلة: يُنطق
     *  حتى لو كان القفل ما يزال مرفوعاً (لم يعد الانتظار مجدياً). */
    private fun flushDeferredWhileSpeaking(force: Boolean) {
        if (deferredWhileSpeaking.isEmpty()) {
            unregisterDictionaryObserver()
        unregisterSpeakingLockObserver()
            return
        }
        if (!force && SpeechLock.isSpeaking(appContext)) return
        speakingLockTimeout?.let { mainHandler.removeCallbacks(it) }
        speakingLockTimeout = null
        speakingLockTimeoutDurationMs = 0L
        if (force) {
            runCatching { SpeechLock.setSpeaking(appContext, false) }
        }
        val pending = ArrayList<() -> Unit>(deferredWhileSpeaking)
        deferredWhileSpeaking.clear()
        unregisterSpeakingLockObserver()
        pending.forEach { runCatching { it() } }
    }

    /**
     * البند 13: يقرأ إعدادات فئة «نطق الإيموجي» مرة واحدة لكل لغة مراجعةً،
     * ويعيد null عند التعطيل (يبقى السلوك القديم: استبعاد الإيموجي).
     */
    private fun resolveEmojiConfigCached(
        baseLocale: Locale
    ): EmojiSpeechConfig? {
        if (settings == null) return resolveEmojiConfig(baseLocale)
        return emojiConfigCache.getOrCompute(baseLocale.language) {
            EmojiConfigEntry(resolveEmojiConfig(baseLocale))
        }.config
    }

    /**
     * يقرأ إعدادات فئة «نطق الإيموجي» من الإعدادات؛ يعيد null عند التعطيل
     * (يبقى السلوك القديم: استبعاد الإيموجي من النطق).
     */
    private fun resolveEmojiConfig(baseLocale: Locale): EmojiSpeechConfig? {
        return try {
            val settings =
                (appContext as? AnnouncementAppContext)
                    ?.settingsRepository
                ?: SettingsRepository.create(appContext)
            if (!settings.isEmojiPronunciationEnabled()) return null
            val voiceId = settings.getPreferredVoiceIdForCategory(
                SettingsRepository.VOICE_CATEGORY_EMOJI
            )
            val emojiSetting = runCatching {
                settings.getEmojiPronunciationLanguage()
            }.getOrNull()
            val resolvedLang = EmojiLanguageResolver.resolve(
                emojiSetting = emojiSetting,
                contextLanguage = baseLocale.language,
                emojiVoiceId = voiceId,
                fallbackLanguage = baseLocale.language
            )
            EmojiSpeechConfig(
                voiceId = voiceId,
                arabic = LanguageCode.isArabic(resolvedLang),
                rate = settings.getSpeechRateForCategory(
                    SettingsRepository.VOICE_CATEGORY_EMOJI
                ),
                pitch = settings.getPitchForCategory(
                    SettingsRepository.VOICE_CATEGORY_EMOJI
                ),
                volume = settings.getVolumeForCategory(
                    SettingsRepository.VOICE_CATEGORY_EMOJI
                )
            )
        } catch (t: Throwable) {
            Log.w(TAG, "emoji config resolve failed", t)
            null
        }
    }

    /**
     * سمات نطق الأحداث والإعلانات.
     *
     * **فئة المتصل وحدها** على مسار **الإشعار** (`USAGE_NOTIFICATION_EVENT`
     * / `STREAM_NOTIFICATION`) لا مسار الوسائط. **لماذا؟** لأن إعلان المتصل
     * هو الفئةُ الوحيدة التي تُنطق فوق مكالمةٍ جارية، والنظام يخفض صوت
     * `STREAM_MUSIC` تلقائياً أثناء المكالمة (Voice-call Ducking) فيصوت
     * منخفضاً، بينما يعلو نطقُ البطارية والساعة لأن النظام لا يخفضهما.
     * فالمعاملُ في الحالتين 1.0 عند الافتراضي، فالسببُ المسارُ لا المستوى،
     * ولهذا لا يفيد رفعُ شريط مستوى صوت المتصل أصلاً. وقد ظهر الفرقُ
     * على أجهزة بعينها (Pixel بندرويد 17) لأن شدّة التخفيض تختلف بين
     * الأجهزة وإصدارات النظام.
     *
     * مسارُ الإشعار لا تخفضه مكالمةٌ جارية فيصعد الصوت كما تصعد البطارية،
     * ولا يقع في فخّ «الإتاحة شبه الصامت» على سامسونج (كما يقع لو
     * استُعمل `USAGE_ACCESSIBILITY`)، وسمّته `SONIFICATION` لا تُعدّ
     * الموسيقى فيفضّلها النظام، ويبقى قابلاً للرفع إلى قمّته مع
     * [boostStreamVolume].
     *
     * وبقية الفئات على مسار الوسائط كما كان — نفس قناة البطارية.
     *
     * **والسماتُ لا تُغيَّر فوقَ مكالمةٍ جارية (بند 5) — انحرافٌ
     * مقصود:** قرارُ المدير القناةَ وحدها عبر `KEY_PARAM_STREAM`،
     * فتبقى `USAGE_NOTIFICATION_EVENT`. فقاعدةُ «يجب أن تتطابق» أعلاه
     * مستثناةٌ هنا، **وهذا مقايضةٌ موعودةٌ لا نتيجةَ مثبتة**: لم
     * تُكتب السماتُ على مسار المكالمة فلا نضمن أن يجتاز الصوتُ
     * معالجةَ المسار (إلغاءُ الصدى) فلا يتسرّب للطرف الآخر. وهو ما
     * يبقي **إثباتَ عدم التسريب على جهازٍ حقيقيٍّ بمكالمةٍ فعلية**
     * مطلوباً. فلو ثبت التسرّب فالمحاولةُ التالية هي
     * `USAGE_VOICE_COMMUNICATION` — وهي تعديلٌ للسمات لا للقناة.
     */
    private fun speechAudioAttributes(category: String?): AudioAttributes {
        return resolvedRouteForNow(category).audioAttributes
    }

    private fun speechAudioAttributes(
        category: String?,
        route: SpeechRoute
    ): AudioAttributes {
        val builder = AudioAttributes.Builder()
        return when {
            route == SpeechRoute.CALL -> builder
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            isCallerCategory(category) -> builder
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            else -> builder
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }
    }

    /** توجيه الصوت لسماعة الأذن على API 31+ عند نطق مسار المكالمة. */
    private fun routeToEarpieceIfCallRoute(category: String?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            speechRouteForNow(category) == SpeechRoute.CALL
        ) {
            runCatching {
                val devices = audioManager.availableCommunicationDevices
                val earpiece = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
                if (earpiece != null &&
                    audioManager.setCommunicationDevice(earpiece)
                ) {
                    communicationDeviceSet = true
                }
            }
        }
    }

    /** إلغاء توجيه سماعة الأذن بعد انتهاء النطق واستعادة الجهاز الأصلي. */
    private fun clearCommunicationDeviceIfSet() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            communicationDeviceSet
        ) {
            communicationDeviceSet = false
            runCatching { audioManager.clearCommunicationDevice() }
        }
    }

    /** إعادة تطبيق سمات النطق فقط إذا اختلفت فعلياً عن المطبَّقة (بلا
     *  اعتماد على حالة قارئ الشاشة — انظر [speechAudioAttributes]). */
    private fun applySpeechAudioAttributes(category: String?) {
        val attributes = speechAudioAttributes(category)
        if (attributes == lastAppliedAudioAttributes) return
        lastAppliedAudioAttributes = attributes
        try {
            tts?.setAudioAttributes(attributes)
        } catch (t: Throwable) {
            Log.w(TAG, "setAudioAttributes failed", t)
        }
    }

    /**
     * تشغيل المؤثر الصوتي إن وُجد ثم النطق؛ أو النطق مباشرة.
     * يتحقق من عدم تقادم المسار (speechGeneration) لمنع
     * النطق القديم بعد stop()/speak جديد.
     */
    private fun launchWithCue(
        gen: Long,
        text: String,
        locale: Locale,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        emojiCfg: EmojiSpeechConfig?,
        parts: List<SpeechPart>?,
        engineOverride: String?,
        cue: AudioCue?,
        immediate: Boolean = false
    ) {
        if (gen != speechGeneration.get()) {
            releaseAudioFocus()
            notifySpeechComplete()
            return
        }
        if (cue == null) {
            startSpeech(
                gen,
                text, locale, speechRate, pitch, volume,
                emojiCfg, parts, engineOverride,
                immediate = immediate
            )
            return
        }
        // **تراكب تهيئة المحرك مع النغمة (بند ب.txt 3.7):** ربط TTS يكلف
        // 150–800ms؛ نبدأه أثناء عزف المؤثر فيُحجب معظمُها تحت النغمة ويأتي
        // الكلامُ فور انتهائها على محركٍ دافئ بدل «نغمة ← ربط ← كلام».
        // [ensureInit] بوابةُ طيرانٍ مفرد آمنة التزامن — يعاود استدعاءُ
        // startSpeech اللاحق الانضمام إليها بلا سباقٍ ولا تكرار تهيئة.
        ensureInit({ _ -> }, engineOverride, locale)
        AudioCuePlayer.getInstance(appContext).play(cue) { _ ->
            if (gen == speechGeneration.get()) {
                startSpeech(
                    gen,
                    text, locale, speechRate, pitch, volume,
                    emojiCfg, parts, engineOverride,
                    immediate = true
                )
            } else {
                // تقادم دورة النطق أثناء عزف النغمة (stop()/نطق أحدث)
                // فيُحرَّر التركيز هنا بدل بقائه محجوزاً صامتاً.
                releaseAudioFocus()
                notifySpeechComplete()
            }
        }
    }

    /** تهيئة المحرك ثم نطق المقاطع بتأجيل قصير يسمح لاتصال TTS بالاستقرار. */
    private fun startSpeech(
        gen: Long,
        text: String,
        locale: Locale,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        emojiCfg: EmojiSpeechConfig?,
        parts: List<SpeechPart>?,
        engineOverride: String? = null,
        immediate: Boolean = false
    ) {
        val wasWarm = if (HostProtocol.isEmbeddedEngine(boundEngine)) {
            boundEngine == (
                engineOverride?.takeIf {
                    it in EnginePicker.installedEnginePackages(appContext)
                }
            )
        } else {
            tts != null && boundEngine == (
                engineOverride?.takeIf {
                    it in EnginePicker.installedEnginePackages(appContext)
                }
            )
        }
                val executeSpeech = executeSpeech@ {
            if (gen != speechGeneration.get()) {
                releaseAudioFocus()
                notifySpeechComplete()
                return@executeSpeech
            }
            if (immediate && wasWarm) {
                doSpeakParts(
                    gen,
                    text, locale, speechRate, pitch, volume,
                    emojiCfg, parts, attempt = 1
                )
                return@executeSpeech
            }
            val embedded = HostProtocol.isEmbeddedEngine(boundEngine)
            val needsWarmup = !embedded &&
                !isWarmupReadyForCurrentInstance(locale)
            if (needsWarmup) {
                warmupExecutor.execute {
                    val ready = awaitWarmupReady(locale, gen)
                    if (gen != speechGeneration.get()) {
                        releaseAudioFocus()
                        notifySpeechComplete()
                        return@execute
                    }
                    if (ready) {
                        markWarmupDoneForEngine(boundEngine, true)
                        markWarmupReadyForCurrentInstance(locale)
                    } else {
                        Log.w(
                            TAG,
                            "[Warmup] not ready " +
                                "engine=${boundEngine ?: "unknown"}"
                        )
                    }
                    mainHandler.post {
                        if (gen != speechGeneration.get()) {
                            releaseAudioFocus()
                            notifySpeechComplete()
                            return@post
                        }
                        doSpeakParts(
                            gen,
                            text, locale, speechRate, pitch, volume,
                            emojiCfg, parts, attempt = 1
                        )
                    }
                }
                return@executeSpeech
            }
            // بند 26: المحرك دافئ وجاهز (أو مدمج) — لا تأخير ثابت 60-80ms.
            // أبقيناه سابقاً لاستقرار اتصال TTS؛ مع الجاهزية المؤكدة أو إعادة
            // استخدام مثيل دافئ لا يوجد سبب فني. يُستثنى فقط أي مسار يحتاج
            // تثبيت حالة صوت فعلية في طبقة الصوت نفسها (لا يوجد هنا).
            doSpeakParts(
                gen,
                text, locale, speechRate, pitch, volume,
                emojiCfg, parts, attempt = 1
            )
        }
        ensureInit({ ready ->
            if (gen != speechGeneration.get()) {
                return@ensureInit
            }
            if (ready) {
                val voicesInfo = if (
                    HostProtocol.isEmbeddedEngine(boundEngine)
                ) {
                    "محرك مدمج (بلا TextToSpeech.voices)"
                } else {
                    "tts voices=${tts?.voices?.size ?: 0}"
                }
                Log.d(
                    TAG,
                    "[SpeakerDiag] boundEngine=$boundEngine, " +
                        "$voicesInfo, voiceId=$voiceId, locale=$locale"
                )
                executeSpeech()
            } else {
                // فشل التهيئة — لا تراجع تلقائي؛ شغّل نغمة خطأ وعرض تحذير
                Log.w(
                    TAG,
                    "[Speaker] فشل تهيئة $engineOverride" +
                        " — لا تراجع تلقائي (بند D1)"
                )
                playNoEngineCue()
                releaseAudioFocus()
                notifySpeechComplete()
            }
        }, engineOverride, locale)
    }

    // بند 27: تتبع الجاهزية لكل محرك/لغة لتجنب تكرار انتظار warmup لنفس
    // المثيل بعد نجاح سابق، ولتقليص المهلة لمحرك نجحت تهيئته سابقاً.
    private val warmupDoneEngines =
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun warmupReadyKey(engine: String?, locale: Locale): String =
        "${HostProtocol.normalizeEngineId(engine.orEmpty())}:" +
            locale.toLanguageTag().lowercase(Locale.ROOT)

    private fun isWarmupDoneForEngine(engine: String?): Boolean {
        val key = HostProtocol.normalizeEngineId(engine.orEmpty())
        return warmupDoneEngines[key] == true
    }

    private fun markWarmupDoneForEngine(engine: String?, done: Boolean) {
        val key = HostProtocol.normalizeEngineId(engine.orEmpty())
        if (key.isBlank()) return
        if (done) {
            warmupDoneEngines[key] = true
        } else {
            warmupDoneEngines.remove(key)
        }
    }

    private fun isWarmupReadyForCurrentInstance(locale: Locale): Boolean {
        val engine = boundEngine ?: return false
        return warmupReadyLanguages.contains(warmupReadyKey(engine, locale))
    }

    private fun markWarmupReadyForCurrentInstance(locale: Locale) {
        val engine = boundEngine ?: return
        warmupReadyLanguages.add(warmupReadyKey(engine, locale))
    }

    /** VZ2: استطلاع الجاهزية بعد onInit(SUCCESS) وقبل أول نطق حقيقي.
     *  بند 27: استطلاع متدرج أبطأ تدريجياً، قراءة voices مرة واحدة قدر
     *  الإمكان لكل دورة، مهلة أقصر لمحرك نجحت تهيئته سابقاً، وتخطي التكرار
     *  عندما نجح المثيل نفسه مسبقاً لنفس اللغة. */
    private fun awaitWarmupReady(
        locale: Locale,
        gen: Long,
        timeoutMs: Long = 1500L
    ): Boolean {
        if (HostProtocol.isEmbeddedEngine(boundEngine)) return true
        val engine = boundEngine
        val readyKey = warmupReadyKey(engine, locale)
        if (warmupReadyLanguages.contains(readyKey)) {
            Log.d(
                TAG,
                "[Warmup] reused ready engine=${engine ?: "unknown"} " +
                    "locale=$locale"
            )
            return true
        }
        val engineAlreadyInitialized = isWarmupDoneForEngine(engine)
        val effectiveTimeoutMs = AudioPathWait.cap(
            if (engineAlreadyInitialized) minOf(timeoutMs, 300L) else timeoutMs
        )
        val startTime = SystemClock.elapsedRealtime()
        var pollIntervalMs = 50L
        var voices: Collection<Voice>? = null
        while (SystemClock.elapsedRealtime() - startTime
            < effectiveTimeoutMs) {
            if (gen != speechGeneration.get()) return false
            val ttsInstance = tts ?: return false
            if (voices.isNullOrEmpty()) {
                voices = ttsInstance.voices
            }
            val voicesOk = !voices.isNullOrEmpty()
            val langAvail = if (voicesOk) {
                runCatching {
                    ttsInstance.isLanguageAvailable(locale)
                }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            } else {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            if (voicesOk && langAvail >= TextToSpeech.LANG_AVAILABLE) {
                warmupReadyLanguages.add(readyKey)
                markWarmupDoneForEngine(engine, true)
                Log.d(
                    TAG,
                    "[Warmup] ready engine=${engine ?: "unknown"} " +
                        "dtMs=${SystemClock.elapsedRealtime() - startTime}"
                )
                return true
            }
            // بند 10: نبضة حدثٍ قصيرة بدل النوم — تعود فوراً عند المقاطعة.
            if (!AudioPathWait.awaitTick(pollIntervalMs)) return false
            pollIntervalMs = (pollIntervalMs + 50L).coerceAtMost(300L)
        }
        Log.w(
            TAG,
            AudioPathWait.timeoutMessage(
                engine,
                "لم تكتمل جاهزية الأصوات/اللغة قبل النطق"
            )
        )
        return gen == speechGeneration.get() && tts != null
    }

    private fun resetWarmupFlag(engine: String? = boundEngine) {
        val key = HostProtocol.normalizeEngineId(engine.orEmpty())
        if (key.isBlank()) return
        warmupDoneEngines.remove(key)
        val prefix = "$key:"
        warmupReadyLanguages.removeAll { it.startsWith(prefix) }
    }

    @VisibleForTesting
    internal fun awaitWarmupReadyForTesting(
        locale: Locale,
        gen: Long,
        timeoutMs: Long = 1500L
    ): Boolean = awaitWarmupReady(locale, gen, timeoutMs)

    @VisibleForTesting
    internal fun isWarmupReadyForLanguageForTesting(
        locale: Locale
    ): Boolean = isWarmupReadyForCurrentInstance(locale)

    @VisibleForTesting
    internal fun markWarmupDoneForEngineForTesting(
        engine: String,
        done: Boolean
    ) {
        markWarmupDoneForEngine(engine, done)
    }

    @VisibleForTesting
    internal fun markWarmupReadyForLanguageForTesting(
        engine: String,
        locale: Locale
    ) {
        val old = boundEngine
        boundEngine = engine
        markWarmupReadyForCurrentInstance(locale)
        boundEngine = old
    }

    /** يُشغّل نغمة خطأ قصيرة (CueSynth.NO_ENGINE) عند عدم وجود محرك للإعلانات.
     *  محمية بمهلة 60 ثانية لتجنب تكرار النغمة المزعجة. */
    private fun playNoEngineCue() {
        val now = System.currentTimeMillis()
        if (now - AnnouncementSpeaker.lastNoEngineCueTime < 60_000) return
        AnnouncementSpeaker.lastNoEngineCueTime = now
        try {
            val cue = AudioCue(type = CueType.NO_ENGINE)
            AudioCuePlayer.getInstance(appContext).play(cue) { _ -> }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to play NO_ENGINE cue", t)
        }
    }

    /** ينطق المقاطع بالتتابع: النصوص بصوت الإعلان (النص المختلط الكتابات
     *  يُقسَّم إلى مقاطع لغوية فيُنطق كلٌّ بلغته وصوته — بند 17)، وأسماء
     *  الإيموجي بصوت فئتها. */
    private fun doSpeakParts(
        gen: Long,
        text: String,
        locale: Locale,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        emojiCfg: EmojiSpeechConfig?,
        parts: List<SpeechPart>?,
        attempt: Int
    ) {
        // **بند الأداء (خارج خيط الواجهة):** بناء وحدات النطق (معالجة
        // الدلالات وفصل اللغات والتحويل الرقمي) عبءٌ ثقيل كان يجري على
        // خيط الواجهة عند كل إعلان فيجمّده لحظياً — ننقله إلى منفّذ خلفي
        // تسلسلي ثم نعيد إرسال الأجزاء إلى الخيط الرئيسي فقط إن بقيت
        // دورةُ النطق سليمة (تقدمت دورةٌ أحدث أثناء المعالجة = إسقاط).
        textProcessorExecutor.execute {
            val built = try {
                mergeAdjacentSameVoice(
                    buildSpeakUnits(
                        text, locale, speechRate, pitch, volume,
                        emojiCfg, parts
                    )
                )
            } catch (t: Throwable) {
                // خطأ متزامن أثناء بناء الوحدات (قاموس مفقود...) — تحرير
                // التركيز حتى لا يبقى محجوزاً لمثل هذا الإعلان (بند 2.3).
                mainHandler.post {
                    if (gen == speechGeneration.get()) {
                        cancelSpeechWatchdog()
                        stopInterruptionMonitoring()
                        releaseAudioFocus()
                        notifySpeechComplete()
                        Log.w(TAG, "doSpeakParts failed", t)
                    }
                }
                return@execute
            }
            mainHandler.post {
                if (gen == speechGeneration.get()) {
                    sendSpeakUnits(built, attempt)
                } else {
                    releaseAudioFocus()
                    notifySpeechComplete()
                }
            }
        }
    }

    /** إرسال وحدات النطق الجاهزة إلى المحرك بالتتابع (من الخيط الرئيسي
     *  حصراً): يرفع عداد الدورة، يبدأ رصد الإسكات، يطبق السمات، ثم يُرسل
     *  الأجزاء ويُسلِّح محرسَ انتهاء النطق. */
    private fun sendSpeakUnits(units: List<SpeakUnit>, attempt: Int) {
        val validUnits = units.filter { it.text.isNotBlank() }
        if (validUnits.isEmpty()) {
            cancelSpeechWatchdog()
            stopInterruptionMonitoring()
            releaseAudioFocus()
            notifySpeechComplete()
            nowSpeaking = false
            currentCategory = null
            return
        }
        // **بند 5.1:** أول جزءٍ يُرسل فعلياً يرفع عداد الدورة — سجّلته هنا
        // الأداةُ قبل طلب النطق، فيرفض خطافُها اكتمالَ أي دورةٍ سبقته.
speechCycle.incrementAndGet()
        startInterruptionMonitoring()
        // رفع حجم القناة الصوتية مؤقتاً لكل نطق يُرسل (المتصل والساعة والأحداث
        // بالكامل): يُحفظ المستوى الأصلي ويُستعاد عند الاكتمال/الإيقاف عبر
        // restoreBoostedStreamVolume. تُرفع القناةُ التي يمرّ عليها نطقُ
        // الفئة الحالية — الإشعارُ للمتصل والوسائطُ لغيره (انظر
        // speechAudioAttributes) فلا يُرفع ما لا يُنطق عليه.
        boostStreamVolume(currentCategory)
        // خفضُ الرنين لفئة المتصل وحدها (اختياريّ، بمربّع المستخدم):
        // له نفسُ عمرِ الرفع فيُستعاد في releaseAudioFocus مع مسارات
        // الإنهاء كلّها.
        duckRingVolumeIfCallerCategory(currentCategory)
        // توجيه الصوت لسماعة الأذن على API 31+ إن كان مسار النطق مكالمة.
        routeToEarpieceIfCallRoute(currentCategory)
        // السمات تُطبق عند كل دورة إن اختلفت فعلياً (لا تتبع القارئ).
        applySpeechAudioAttributes(currentCategory)

        val fullAnnouncementText = validUnits.joinToString(" ") { it.text }
        val sourceLabel = when (currentCategory) {
            SettingsRepository.VOICE_CATEGORY_TIME -> "إعلان وقت"
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER -> "إعلان متصل"
            SettingsRepository.VOICE_CATEGORY_BATTERY -> "إعلان بطارية"
            SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS ->
                "إعلان إشعارات"
            else -> "إعلان نظام"
        }
        val firstUnit = validUnits.firstOrNull()
        SpeechFallbackTracker.record(
            text = fullAnnouncementText,
            languageTag = firstUnit?.locale?.toLanguageTag() ?: "ar",
            requestedEngine = boundEngine ?: "default",
            requestedVoice = firstUnit?.voiceId ?: "default",
            actualEngine = boundEngine ?: "default",
            actualVoice = firstUnit?.voiceId ?: "default",
            isFallback = SpeechFallbackTracker.isAcapelaFallbackActive(),
            fallbackReason = SpeechFallbackTracker.acapelaFallbackReason,
            source = sourceLabel
        )

        if (HostProtocol.isEmbeddedEngine(boundEngine)) {
            speakEmbeddedUnits(validUnits)
            return
        }
        val unitUtteranceIds = validUnits.map { nextUtteranceId() }
        lastQueuedUtteranceId = unitUtteranceIds.lastOrNull()
        pendingUnitsForResume.clear()
        if (isResumableCategory(currentCategory)) {
            validUnits.forEachIndexed { index, unit ->
                pendingUnitsForResume.add(unitUtteranceIds[index] to unit)
            }
        }
        try {
            validUnits.forEachIndexed { index, unit ->
                val queueMode = if (index == 0) {
                    // أولُ جزءٍ يصل بـ FLUSH يُبطل كل معرّفات الدورات السابقة
                    // مع إبقاء lastQueuedUtteranceId لهذا الطابور الجديد.
                    invalidateActiveUtterances(clearLastQueued = false)
                    TextToSpeech.QUEUE_FLUSH
                } else {
                    TextToSpeech.QUEUE_ADD
                }
                doSpeak(
                    unit.text,
                    unit.locale,
                    unit.rate,
                    unit.pitch,
                    unit.volume,
                    partVoice = unit.voiceId,
                    queueMode = queueMode,
                    attempt = attempt,
                    assignedUtteranceId = unitUtteranceIds[index]
                )
            }
            // حد ختام للدورة: مهما طال النص يُفتح حارس الانتهاء قبل إرسال
            // الأجزاء ليلتقط أي محرك يعلّق صامتاً (بلا onDone/onError).
            armSpeechWatchdog(validUnits)
        } catch (t: Throwable) {
            // أي استثناء متزامن أثناء إرسال الوحدات (محرك مكسور،
            // خطأ معاملات...) يقع قبل تسليح الحارس — فيُحرَّر التركيز
            // ويرتفع رصد الإسكات فوراً حتى لا يبقى النظام محجوزاً صامتاً
            // (الحماية المؤقتة الصارمة للتركيز — نصيحة المراجعة 3).
            cancelSpeechWatchdog()
            stopInterruptionMonitoring()
            releaseAudioFocus()
            notifySpeechComplete()
            Log.w(TAG, "sendSpeakUnits failed", t)
        }
    }

    private fun stopEmbeddedAudioTrack() {
        embeddedAudioTrack?.let { track ->
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                }
                track.release()
            }
        }
        embeddedAudioTrack = null
    }

    private fun speakEmbeddedUnits(units: List<SpeakUnit>) {
        val gen = speechGeneration.get()
        // مسار المحركات المدمجة لا يمرّ بحلقة doSpeak، فكانت لائحة
        // الوحدات المعلّقة تبقى من نطقٍ سابق (إشعار/رسالة) وتُستأنف لاحقاً
        // فيُسمع نصٌّ قديم. نُصفّرها هنا ونملؤها بوحدات النطق الحالي، ثم
        // نحذف كل وحدة فور إتمامها ليبقى المتبقي فقط عند المقاطعة.
        pendingUnitsForResume.clear()
        if (isResumableCategory(currentCategory)) {
            units.forEach { unit ->
                pendingUnitsForResume.add(nextUtteranceId() to unit)
            }
        }
        nowSpeaking = true
        armSpeechWatchdog(units)

        embeddedSpeechJob?.cancel()
        stopEmbeddedAudioTrack()

        embeddedSpeechJob = prewarmScope.launch {
            val provider = when (
                HostProtocol.normalizeEngineId(boundEngine.orEmpty())
            ) {
                HostProtocol.ENGINE_MICROSOFT ->
                    EmbeddedProviders.microsoft(appContext)
                HostProtocol.ENGINE_ACAPELA ->
                    EmbeddedProviders.acapela(appContext)
                else ->
                    EmbeddedProviders.vocalizer(appContext)
            }
            // نفس معامل الدورة المحسوم في speak() — لا قراءة ثانية للإعداد.
            val boost = currentRateBoost
            val volumeBoost = settings?.let { s ->
                if (runCatching { s.isVolumeBoostEnabled() }
                        .getOrDefault(false)
                ) {
                    runCatching { s.getVolumeBoostValue() }
                        .getOrDefault(1.0f)
                } else {
                    1.0f
                }
            } ?: 1.0f

            val route = resolvedRouteForNow(currentCategory)
            val audioAttrs = route.audioAttributes

            try {
                for (unit in units) {
                    if (gen != speechGeneration.get() || !nowSpeaking) break
                    val explicitNun = runCatching {
                        settings?.isDayPeriodExplicitNunEnabled() ?: true
                    }.getOrDefault(true)
                    val cleanText = prepareArabicForEngine(
                        java.text.Normalizer.normalize(
                            stripEmojis(unit.text),
                            java.text.Normalizer.Form.NFC
                        ),
                        unit.locale.language,
                        boundEngine,
                        explicitNun
                    )
                    val isTashkeelAware = !stripTashkeelFor(boundEngine)
                    logUnitDiagnosticsIfNeeded(
                        cleanText,
                        boundEngine,
                        isTashkeelAware
                    )
                    if (cleanText.isBlank()) {
                        removePendingEmbeddedUnit(unit)
                        continue
                    }

                    val effectiveRate = effectiveRateForUnit(unit.rate)
                    val effectiveVolume = (
                        (if (unit.volume <= 0f) 0.05f else unit.volume) *
                            volumeBoost
                    ).coerceIn(0.05f, 1f)
                    val effectivePitch =
                        unit.pitch.coerceAtLeast(MIN_RATE_OR_PITCH)
                    // يُمرَّر الاسم كما هو: المصدر الوحيد لقرار اسم صوت
                    // Vocalizer هو resolveInstalledVocalizerVoice داخل
                    // المزوّد (لا يُستبدل هنا باسم ثابت ولا بالكتالوج).
                    val rawVoice = unit.voiceId ?: voiceId
                    val defaultEmb = when (
                        HostProtocol.normalizeEngineId(boundEngine.orEmpty())
                    ) {
                        HostProtocol.ENGINE_MICROSOFT ->
                            MicrosoftEmbeddedVoiceProvider.PROVIDER_ID
                        HostProtocol.ENGINE_ACAPELA ->
                            AcapelaEmbeddedVoiceProvider.PROVIDER_ID
                        else ->
                            VocalizerEmbeddedVoiceProvider.PROVIDER_ID
                    }
                    val descriptor = VoiceDescriptor(
                        id = rawVoice.orEmpty(),
                        providerId = boundEngine ?: defaultEmb,
                        displayName = rawVoice.orEmpty(),
                        locale = unit.locale
                    )

                    var track: AudioTrack? = null
                    var totalFramesWritten = 0L
                    var bytesPerFrame = 2
                    // يُلتقط معرّف الطلب من المزوّد وقت أول كتابة فعلية،
                    // قبل أن يُفرغ المزوّد معرّفه في كتلة finally.
                    var speechCorrelationId: String? = null
                    var playbackHeadNoted = false

                    provider.synthesize(
                        text = cleanText,
                        voice = descriptor,
                        speechRate = effectiveRate,
                        pitch = effectivePitch,
                        volume = effectiveVolume,
                        onFormatInfo = { sampleRateInHz, channelCount ->
                            if (gen != speechGeneration.get() ||
                                !nowSpeaking
                            ) {
                                return@synthesize
                            }
                            val channelConfig = if (channelCount == 2) {
                                AudioFormat.CHANNEL_OUT_STEREO
                            } else {
                                AudioFormat.CHANNEL_OUT_MONO
                            }
                            bytesPerFrame = channelCount * 2
                            val minBuf = AudioTrack.getMinBufferSize(
                                sampleRateInHz,
                                channelConfig,
                                AudioFormat.ENCODING_PCM_16BIT
                            )
                            // مخزنٌ مضاعف (بحدٍّ أدنى 16KB): التخليق
                            // قد يتوقّف لحظياً أثناء نداءٍ أصليّ، فمخزنٌ
                            // صغير يُحدث تقطيعاً في الصوت المسموع.
                            val bufSize = maxOf(minBuf * 2, 16_384)
                            val format = AudioFormat.Builder()
                                .setSampleRate(sampleRateInHz)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(channelConfig)
                                .build()
                            val newTrack = AudioTrack.Builder()
                                .setAudioAttributes(audioAttrs)
                                .setAudioFormat(format)
                                .setBufferSizeInBytes(bufSize)
                                .setTransferMode(AudioTrack.MODE_STREAM)
                                .build()
                            newTrack.setVolume(effectiveVolume)
                            newTrack.play()
                            track = newTrack
                            embeddedAudioTrack = newTrack
                        },
                        onAudioChunk = { chunk, validLength ->
                            if (gen != speechGeneration.get() ||
                                !nowSpeaking
                            ) {
                                return@synthesize
                            }
                            val currentTrack = track
                            if (currentTrack != null &&
                                currentTrack.playState ==
                                AudioTrack.PLAYSTATE_PLAYING &&
                                validLength > 0
                            ) {
                                if (totalFramesWritten == 0L) {
                                    speechCorrelationId =
                                        provider.currentSpeechCorrelationId()
                                    SalmaSpeechTracker.noteFirstTrackWrite(
                                        speechCorrelationId
                                    )
                                    UnifiedSpeechTracker
                                        .noteFirstTrackWrite(
                                            correlationId =
                                                speechCorrelationId
                                        )
                                }
                                currentTrack.write(chunk, 0, validLength)
                                totalFramesWritten +=
                                    (validLength / bytesPerFrame)
                            }
                        },
                        enginePackage = boundEngine,
                        voiceLocale = unit.locale,
                        desiredVoiceName = rawVoice,
                        category = currentCategory
                    )
                    EventVoiceTrace.noteSentToEngine(
                        finalRate = effectiveRate,
                        unit = "x",
                        sentValue = "%.3f".format(effectiveRate)
                    )

                    val activeTrack = track
                    if (activeTrack != null &&
                        activeTrack.playState == AudioTrack.PLAYSTATE_PLAYING
                    ) {
                        val sampleRate = activeTrack.sampleRate
                        val playTimeoutMs = if (sampleRate > 0) {
                            ((totalFramesWritten * 1000L) / sampleRate) + 500L
                        } else {
                            1000L
                        }
                        val startTime = System.currentTimeMillis()
                        while (activeTrack.playState ==
                            AudioTrack.PLAYSTATE_PLAYING &&
                            activeTrack.playbackHeadPosition <
                            totalFramesWritten &&
                            (System.currentTimeMillis() - startTime) <
                            playTimeoutMs &&
                            gen == speechGeneration.get() &&
                            nowSpeaking
                        ) {
                            if (!playbackHeadNoted &&
                                activeTrack.playbackHeadPosition > 0L
                            ) {
                                playbackHeadNoted = true
                                SalmaSpeechTracker
                                    .notePlaybackHeadAdvance(
                                        speechCorrelationId
                                    )
                                UnifiedSpeechTracker
                                    .notePlaybackHeadAdvance(
                                        correlationId =
                                            speechCorrelationId
                                    )
                            }
                            delay(20L)
                        }
                        if (android.os.Build.VERSION.SDK_INT >=
                            android.os.Build.VERSION_CODES.N
                        ) {
                            val underruns = activeTrack.underrunCount
                            if (underruns > 0) {
                                SalmaSpeechTracker.noteUnderrun(underruns)
                            }
                        }
                    }
                    stopEmbeddedAudioTrack()
                    removePendingEmbeddedUnit(unit)
                }
            } catch (t: Throwable) {
                if (t !is kotlinx.coroutines.CancellationException) {
                    Log.w(TAG, "Embedded announcement speech failed", t)
                }
            } finally {
                stopEmbeddedAudioTrack()
                mainHandler.post {
                    if (gen == speechGeneration.get()) {
                        cancelSpeechWatchdog()
                        stopInterruptionMonitoring()
                        releaseAudioFocus()
                        notifySpeechComplete()
                        nowSpeaking = false
                        currentCategory = null
                        checkAndResumeInterruptedSpeech()
                    }
                }
            }
        }
    }

    /** يحذف وحدةً أُتمّت من لائحة الاستئناف بهوية المرجع لا بالتساوي
     *  القيمي (فـ [SpeakUnit] متساوية القيم قد تكون وحدةً أخرى)، ويُبطل
     *  الاستئناف حين لا يبقى ما يُستأنف. */
    private fun removePendingEmbeddedUnit(unit: SpeakUnit) {
        pendingUnitsForResume.removeAll { it.second === unit }
        if (pendingUnitsForResume.isEmpty() &&
            isResumableCategory(currentCategory)
        ) {
            resumableAnnouncement = null
        }
    }

    /** بيانات جلسة إشعار/رسالة تم مقاطعتها بحدث آني؛
     *  تُحفظ لاستئنافها فوراً. */
    internal data class ResumableAnnouncement(
        val units: List<SpeakUnit>,
        val engineOverride: String?,
        val category: String?,
        val voiceId: String?
    )

    internal fun shouldPreemptCurrentSpeech(
        incomingCategory: String?
    ): Boolean {
        return nowSpeaking &&
            isResumableCategory(currentCategory) &&
            isEventCategory(incomingCategory) &&
            !isResumableCategory(incomingCategory)
    }

    private fun checkAndResumeInterruptedSpeech() {
        val toResume = resumableAnnouncement ?: return
        resumableAnnouncement = null
        if (toResume.units.isEmpty()) return
        mainHandler.postDelayed({
            resumeInterruptedSpeech(toResume)
        }, 80L)
    }

    private fun resumeInterruptedSpeech(target: ResumableAnnouncement) {
        if (nowSpeaking) return
        currentCategory = target.category
        voiceId = target.voiceId
        val gen = speechGeneration.incrementAndGet()
        val locale = target.units.firstOrNull()?.locale ?: Locale.getDefault()
        ensureInit({ ready ->
            if (ready && gen == speechGeneration.get()) {
                sendSpeakUnits(target.units, attempt = 1)
            }
        }, target.engineOverride, locale)
    }

    /** وحدة نطق مستقلة بمعاملاتها (لغة/صوت/أشرطة)
     *  داخل دورة الإعلان الواحدة. */
    internal data class SpeakUnit(
        val text: String,
        val locale: Locale,
        val rate: Float,
        val pitch: Float,
        val volume: Float,
        val voiceId: String?
    )

    private fun buildSpeakUnits(
        text: String,
        locale: Locale,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        emojiCfg: EmojiSpeechConfig?,
        parts: List<SpeechPart>?
    ): List<SpeakUnit> {
        val units = ArrayList<SpeakUnit>()
        val segments = parts ?: listOf(SpeechPart(text, false))
        segments.forEach { part ->
            if (part.isEmojiName && emojiCfg != null) {
                val emojiLocale = if (emojiCfg.arabic) {
                    Locale.forLanguageTag(LanguageCode.AR.tag)
                } else {
                    Locale.forLanguageTag(LanguageCode.EN.tag)
                }
                units.add(
                    SpeakUnit(
                        part.text, emojiLocale, emojiCfg.rate,
                        emojiCfg.pitch, emojiCfg.volume,
                        emojiCfg.voiceId
                    )
                )
            } else {
                addLanguageUnits(
                    units, part.text, locale,
                    speechRate, pitch, volume
                )
            }
        }
        return units
    }

    /** **دمجُ المقاطعِ المتعاقبةِ ذاتِ الصوتِ الواحدِ** (بندُّ 17 + 18):
     *  عندَ نطقِ نصٍّ مختلطِ الكتاباتِ أو إعلانٍّ يحتوي أجزاءً متعددةً
     *  (محدد/غير محدد مثلاً) يُقسِّمُه المحرِّكُ إلى مقاطعَ كلٌّ منها
     *  SpeakUnit بنداءِ speak منفصلٍ — فيُولِّدُ فجواتَ استحواذٍ (~ثانيةٍّ)
     *  بينَ كلِّ مقاطعٍ → سكتاتٌ ظاهرةٌّ متعددةٌّ. الدمجُ الآنَّ: مقطعانِ
     *  متتاليانِ على **صوتٍّ واحدٍّ** (voiceId متساوٍّ أو كلاهما null)
     *  يُدمَجانِ مهما اختلفا في rate/pitch/volume — بمعاملاتِ المقطعِ
     *  الأخيرِ — فينطقانِ بنداءٍ speak واحدٍّ متصلٍّ بلا فجوةٍّ (بند 17).
     *
     *  **لا دمجَ** في حالتَيْنِ:
     *  1) صوتانِ مختلفانِ (voiceId مختلفانِ): تبقى المقاطعُ منفصلةً
     *     (أصواتُ المستخدمِ المخصصةُ لكلِّ لغةٍ — بندُّ 17).
     *  2) **كلمةٌ إنجليزيةٌ مفردةٌ** (بلا مسافةٍ وبنطاقٍ غير عربيٍّ)
     *     تلي مقطعاً عربياً: تبقى وحدةً مستقلةًّ بصوتِ الإنجليزيةِ
     *     لئلاَّ يقرأها الصوتُ العربيُّ (بندُّ 18). */
    private fun mergeAdjacentSameVoice(
        units: List<SpeakUnit>
    ): List<SpeakUnit> {
        if (isResumableCategory(currentCategory)) {
            return units
        }
        if (units.size < 2) return units
        val merged = ArrayList<SpeakUnit>(units.size)
        for (unit in units) {
            val last = merged.lastOrNull()
            val sameVoice = last != null &&
                last.voiceId == unit.voiceId
            // كلمةٌ إنجليزيةٌ مفردةٌ تلي مقطعاً عربياً = مستقلة (بند 18).
            val loneEnAfterAr = sameVoice &&
                !unit.text.contains(' ') &&
                last.locale.language == LanguageCode.AR.tag &&
                unit.locale.language != LanguageCode.AR.tag
            if (sameVoice && !loneEnAfterAr) {
                merged[merged.size - 1] = last.copy(
                    text = last.text + " " + unit.text
                )
            } else {
                merged.add(unit)
            }
        }
        return merged
    }

    /** يضمّ نصاً (قد يكون مختلط الكتابات) للوحدات كلٍّ
     *  بلغةٍ مناسبة: عربي ← صوت
     *  الإعلان الحالي ولغته، إنجليزية/غيرها ← الصوت
     *  الإنجليزي المفضّل (إن حُفظ)
     *  وإلا صوت الإعلان إن كان إنجليزياً وإلا
     *  لسان محركٍ إنجليزي (بند 17). */
    private fun addLanguageUnits(
        out: MutableList<SpeakUnit>,
        text: String,
        baseLocale: Locale,
        baseRate: Float,
        basePitch: Float,
        baseVolume: Float
    ) {
        val numberLanguage = runCatching {
            settings?.getNumberReadingLanguage()
        }.getOrNull() ?: LanguageCode.AR.tag
        val secondaryLanguage = runCatching {
            settings?.getSecondaryLanguage()
        }.getOrNull() ?: LanguageCode.EN.tag
        // معالجةُ المعاني تُطبَّق قبل تقسيم اللغة حتى لا يفصل المقسمُ رمز
            // العملة/الوحدة عن مبلغه (يُقسَّم «1500 USD» مقطعاً واحداً).
            // اللغة المختارة لغةُ السياق (locale) لا العربية الثابتة — كانت
            // عربيةً دائماً فتُنطق الإعلاناتُ الإنجليزية المختلطة معانٍ
            // عربيةً رغم لغةِ قراءتها الإنجليزية.
            val semanticText = runCatching {
                textProcessor.processSemantics(
                    text, baseLocale.language, markNumbers = true
                )
            }.getOrDefault(text)
        val languageSegments = runCatching {
            languageSegmenter.segment(
                semanticText,
                fallbackLanguage = baseLocale.language,
                secondaryLanguage = secondaryLanguage,
                numberLanguage = numberLanguage
            )
        }.getOrDefault(emptyList())
        val effective = if (languageSegments.isEmpty()) {
            listOf(Segment(semanticText, LanguageCode.AR.tag))
        } else {
            languageSegments
        }
        val enVoice = englishFallbackVoice()
        val multiVoiceEnabled = runCatching {
            settings?.isMultiVoiceReaderEnabled() == true
        }.getOrDefault(false)
        val anchorVoices = HashMap<Boolean, String?>()
        var prevUnitVoice: String? = null
        var prevUnitLang: String? = null
        effective.forEach { segment ->
            val arabic = LanguageCode.isArabic(segment.languageTag)
            val segmentLocale = if (arabic) {
                baseLocale
            } else {
                Locale.forLanguageTag(LanguageCode.EN.tag)
            }
            val role = if (segment.role == SpeechRole.NUMBER ||
                segment.isNumericOnly()
            ) {
                SpeechRole.NUMBER
            } else {
                SpeechRole.TEXT
            }
            val resolved = SpeechPlanner.resolveVoiceForSegment(
                languageTag = segment.languageTag,
                role = role,
                settings = settings,
                defaultEngine = boundEngine,
                defaultVoiceId = if (arabic) voiceId else enVoice,
                defaultRate = baseRate,
                defaultPitch = basePitch,
                defaultVolume = baseVolume
            )
            val candidateVoice = resolved.voiceId
            val knownVoices = runCatching { tts?.voices }
                .getOrNull()?.map { it.name }
            var segmentVoice = if (
                candidateVoice != null &&
                !boundEngine.isNullOrBlank() &&
                !VoiceIdContract.isVoiceBelongingToEngine(
                    boundEngine, candidateVoice, knownVoices
                )
            ) {
                if (arabic) voiceId else enVoice
            } else {
                candidateVoice
            }
            if (!multiVoiceEnabled && role == SpeechRole.TEXT) {
                val anchor = anchorVoices.getOrPut(arabic) { segmentVoice }
                if (anchor != null && segmentVoice != anchor) {
                    segmentVoice = anchor
                }
            }
            if (prevUnitVoice != null && segmentVoice != prevUnitVoice) {
                val reason = when {
                    role == SpeechRole.NUMBER -> "category_override"
                    prevUnitLang != segment.languageTag -> "language_switch"
                    else -> "voice_resolution"
                }
                Log.i(
                    TAG,
                    "[VoiceChangeInsideUtterance] from='$prevUnitVoice' " +
                        "to='$segmentVoice' reason='$reason' " +
                        "source='${resolved.voiceSource}' " +
                        "multiVoice=$multiVoiceEnabled"
                )
            }
            prevUnitVoice = segmentVoice
            prevUnitLang = segment.languageTag
            // بند الأوامر 1: معالجة نص المقطع عبر TextProcessor بلغته (أرقام،
            // أوقات، عملات، روابط...) قبل إرساله للمحرك — موحّداً مع القارئ.
            // أي خطأ في المعالجة (قاموس مفقود...) يُسقط النص الخام لا الصمت.
            val readyText = runCatching {
                textProcessor.process(
                    segment.text, segment.languageTag, boundEngine,
                    applyDictionary = false
                )
            }.getOrDefault(segment.text)
            if (isResumableCategory(currentCategory)) {
                val sentences = splitIntoSentences(readyText)
                sentences.forEach { sentence ->
                    // سقفٌ إضافي للمقطع الواحد: الجملة الواحدة قد
                    // تتجاوز حدّ المحرك فيُبتَر نطقُها — فيُقسَّم
                    // كلُّ نصٍّ أطولُ من [SpeechChunker.MAX_CHARS]
                    // إلى مقاطعَ قصيرةٍ عند كلماتٍ واضحة.
                    SpeechChunker.split(sentence).forEach { piece ->
                        out.add(
                            SpeakUnit(
                                piece, segmentLocale,
                                resolved.rate,
                                resolved.pitch,
                                resolved.volume,
                                segmentVoice
                            )
                        )
                    }
                }
            } else {
                // النطق العادي (غير قابلة للاستئناف): يُقسَّم كل
                // مقطع لغوي طويل إلى مقاطع [SpeechChunker] تصلُ
                // متواصلةً بلا فجوات سكتٍّ إضافية (لأننا ندمج
                // المتعاقب ذي الصوت نفسه لاحقاً إن لم يكن resumable).
                SpeechChunker.split(readyText).forEach { piece ->
                    out.add(
                        SpeakUnit(
                            piece, segmentLocale,
                            resolved.rate,
                            resolved.pitch,
                            resolved.volume,
                            segmentVoice
                        )
                    )
                }
            }
        }
    }

    /** صوتُ الإنجليزية المفضّل لسقوط مقاطع «en» في الإعلانات المختلطة. */
    private fun englishFallbackVoice(): String? {
        // صوتُ EN المخصص (إن حُفظ في إعدادات اللغة)؛ وإلا صوت الإعلان الحالي
        // إن كان إنجليزياً؛ وإلا null ← المحرك يعلّق Locale("en") بنفسه.
        return runCatching {
            (appContext as? AnnouncementAppContext)?.settingsRepository
                ?: SettingsRepository.create(appContext)
        }.getOrNull()?.getPreferredVoiceId(LanguageCode.EN.tag)
            ?: if (isEnglishVoiceName(voiceId)) voiceId else null
    }

    private fun doSpeak(
        text: String,
        locale: Locale,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        partVoice: String?,
        queueMode: Int,
        attempt: Int
    ) {
        doSpeak(
            text, locale, speechRate, pitch, volume,
            partVoice, queueMode, attempt, null
        )
    }

    private fun doSpeak(
        text: String,
        locale: Locale,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        partVoice: String?,
        queueMode: Int,
        attempt: Int,
        assignedUtteranceId: String?
    ) {
        val tts = tts ?: run {
            cancelSpeechWatchdog()
            stopInterruptionMonitoring()
            releaseAudioFocus()
            notifySpeechComplete()
            nowSpeaking = false
            currentCategory = null
            return
        }
        // السرعة النهائية محسومة مرةً واحدة في speak() وتمرّ كما هي؛
        // القصّ يتم في SpeechRatePolicy وحده قبل هذا الإرسال.
        val boost = currentRateBoost
        val finalSpeechRate = effectiveRateForUnit(speechRate)
        val finalPitch = pitch.coerceAtLeast(MIN_RATE_OR_PITCH)
        tts.setSpeechRate(finalSpeechRate)
        EventVoiceTrace.noteSentToEngine(
            finalRate = finalSpeechRate,
            unit = "x",
            sentValue = "%.3f".format(finalSpeechRate)
        )
        // مضاعف الصوت العام (إن فعّله المستخدم): يُضرب بمستوى الصوت
        // النهائي (يأتي من تفضيل الفئة أو الإعداد العام) قبل قصّه على
        // النطاق الكامل (0..1) — أعلى مستوى متاح للنظام بلا تشويه.
        val volumeBoost = if (isEmergencySpeechActive) {
            1.0f
        } else {
            settings?.let { s ->
                if (runCatching { s.isVolumeBoostEnabled() }
                        .getOrDefault(false)
                ) {
                    runCatching { s.getVolumeBoostValue() }
                        .getOrDefault(1.0f)
                } else {
                    1.0f
                }
            } ?: 1.0f
        }
        tts.setPitch(finalPitch)
        // حلّ صوت الوحدة: المعرّف الصريح المخصص (مثل "ar-EG") إن أعرضه
        // المحرك المربوط؛ وإلا أول صوتٍ لسانه لسانُ الوحدة فيضمن تبديل
        // لغة النطق فعلياً للوحدة الإنجليزية المفردة (بند 18) بدل الاعتماد
        // على setLanguage وحده الذي قد يُبقي بعض المحركات لغته السابقة.
        // إن لم يوجد صوتٌ ملائم (محرك خارجي بلا صوتٍ لتلك اللغة) نرجع
        // لتحديد اللغة فقط، فيبقى اختيار الصوت محدوداً بلسان المحرك.
        // تعيينُ صوت الوحدة بنتيجةٍ مُتفحَّصة لا خاصيةً صامتةً: كانت
        // `tts.voice = chosen` تُهمل نتيجة التحكيم، فبعض المحركات (ظاهرة
        // Vocalizer) ترفض الصوتَ بصمتٍ وتُكمل الدورةَ بإخراجِ لا صوتَ فيه.
        // عند الرفض تُجرّب أصواتٌ بديلةٌ من نفس لسانِ المحرك أولاً (رموزُ
        // Vocalizer قد تخالف المعرّف المخصص) قبل الرضى بالـ setLanguage.
        val voices = runCatching { tts.voices }.getOrNull()
        val chosen = voiceFor(voices, partVoice, locale)
        var voiceApplied = false
        if (chosen == null) {
            Log.w(TAG, "[Speaker] no engine voice for $locale")
        } else {
            // ع٢٩-ج: تطبيق EngineQuirks قبل setVoice
            val enginePackage = runCatching { boundEngine }.getOrNull()
            val quirks = enginePackage?.let { EngineQuirks.forPackage(it) }
            val needsLangFirst = quirks?.needsSetLanguageBeforeSetVoice == true
            val needsRegion = quirks?.requiresLocaleWithRegion == true
            val rejectsSilently = quirks?.rejectsVoiceSilently == true

            // ع٢٩-ج: تطبيق EngineQuirks قبل setVoice
            // needsSetLanguageBeforeSetVoice: تعيين اللغة قبل الصوت
            if (needsLangFirst) {
                runCatching { chosen.locale?.let { tts.setLanguage(it) } }
            }
            // requiresLocaleWithRegion: استخدام ar-AE الفعلي من أصوات المحرك
            val effectiveLocale = if (needsRegion) {
                runCatching {
                    tts.voices?.firstOrNull {
                        it.locale.language == locale.language
                    }?.locale
                }.getOrNull() ?: chosen.locale
            } else {
                chosen.locale
            }
            if (needsLangFirst) {
                runCatching { effectiveLocale?.let { tts.setLanguage(it) } }
            }

            Log.d(
                TAG,
                "[Speaker] setting voice: ${chosen.name} (${effectiveLocale})"
            )
            var voiceVerified = false
            var attempts = 0
            val voiceGen = speechGeneration.get()
            val applyDeadline = SystemClock.uptimeMillis() + 250L
            // محاولات متسلسلة محدودة مرتبطة بالجيل وقابلة للإلغاء (غير حاجزة
            // للواجهة: بلا انتظار/نوم؛ محاولات سريعة متتالية ضمن مهلة قصيرة).
            while (attempts < 3 &&
                SystemClock.uptimeMillis() < applyDeadline
            ) {
                if (voiceGen != speechGeneration.get()) {
                    return
                }
                attempts++
                val setOk = runCatching { tts.setVoice(chosen) }
                    .getOrDefault(TextToSpeech.ERROR) ==
                    TextToSpeech.SUCCESS
                val appliedVoiceNow = runCatching { tts.voice }
                    .getOrNull()?.name
                val langOk = runCatching {
                    tts.voice?.locale?.language
                }.getOrNull()?.let { appliedLang ->
                    // المحرك يعيد أحياناً ISO-3 (eng) للغة المطلوبة
                    // ISO-2 (en)؛ المقارنة الخام تجعل التحقق يفشل ظلماً.
                    LocaleUtils.sameLanguageCode(
                        appliedLang,
                        locale.language
                    )
                } != false
                if (setOk && appliedVoiceNow == chosen.name && langOk) {
                    voiceApplied = true
                    voiceVerified = true
                    if (attempts > 1) {
                        Log.i(
                            TAG,
                            "[VoiceApply] verified after $attempts attempts " +
                                "requested=${chosen.name} " +
                                "engine=${boundEngine ?: "unknown"}"
                        )
                    }
                    break
                }
                if (attempts == 1) {
                    Log.w(
                        TAG,
                        "[VoiceApplyMismatch] requested=${chosen.name} " +
                            "actual=${appliedVoiceNow ?: "unknown"} " +
                            "engine=${boundEngine ?: "unknown"}"
                    )
                }
            }
            if (voiceVerified) {
                val enginePkg = boundEngine
                val knownVoices = voices?.map { it.name }
                val partBelongsToEngine =
                    enginePkg.isNullOrBlank() ||
                        VoiceIdContract.isVoiceBelongingToEngine(
                            enginePkg, partVoice, knownVoices
                        )
                if (partVoice != null &&
                    chosen.name != partVoice &&
                    partBelongsToEngine &&
                    VoiceIdContract.isVoiceBelongingToEngine(
                        enginePkg, chosen.name, knownVoices
                    )
                ) {
                    Log.w(
                        TAG,
                        "[doSpeak] voice name drift: " +
                            "saved=$partVoice → actual=${chosen.name}"
                    )
                    runCatching {
                        settings?.updateSavedVoiceNameIfNeeded(
                            partVoice,
                            chosen.name
                        )
                    }
                }
            } else {
                val actual = runCatching { tts.voice?.name }.getOrNull()
                Log.w(
                    TAG,
                    "[VoiceApply] not verified " +
                        "requested=${chosen.name} " +
                        "actual=${actual ?: "unknown"} " +
                        "engine=${boundEngine ?: "unknown"}"
                )
                if (partVoice != null && partVoice == chosen.name) {
                    voiceApplied = false
                } else {
                    voiceApplied = actual != null
                }
            }
        }

        val executingEngine = runCatching { boundEngine }.getOrNull()
            ?: "System TTS"
        val chosenName = chosen?.name
        val traceFallback = if (chosenName != partVoice && partVoice != null) {
            "الصوت المطلوب $partVoice غير متاح، استُخدم $chosenName"
        } else if (!voiceApplied && chosen == null) {
            "لم يُعثر على صوت للمحرك للغة $locale"
        } else null
        EventVoiceTrace.updateExecutingProvider(
            category = currentCategory ?: "default",
            providerName = executingEngine,
            fallbackReason = traceFallback
        )
        if (!voiceApplied) {
            // بند الأوامر 2: عائد setLanguage كان مُهملاً — إن رجع
            // LANG_NOT_SUPPORTED/LANG_MISSING_DATA يبقى المحرك على آخر لغة
            // ضبطها (غالباً عربية من المقطع السابق) فيقرأ الحروف اللاتينية
            // بصوتٍ عربي — يُسجَّل تحذير (لا افتراض نجاح صامت) مثل
            // SystemVoiceProvider (الجولة الخامسة، الأمر 4) لأن هذا مثيل
            // TextToSpeech منفصل تماماً.
            var langResult = tts.setLanguage(locale)
            if (langResult == TextToSpeech.LANG_NOT_SUPPORTED
                || langResult == TextToSpeech.LANG_MISSING_DATA
            ) {
                val fallbackLocale = resolveFallbackLocale(locale, voices)
                if (fallbackLocale != null && fallbackLocale != locale) {
                    langResult = tts.setLanguage(fallbackLocale)
                }
            }
            if (langResult == TextToSpeech.LANG_NOT_SUPPORTED
                || langResult == TextToSpeech.LANG_MISSING_DATA
            ) {
                Log.w(
                    TAG,
                    "[Speaker] engine lacks $locale" +
                    " (result=$langResult)"
                )
            }
        }
        val params = android.os.Bundle().apply {
            val effectiveVolume = if (volume <= 0f) 0.05f else volume
            val boostedVolume = (effectiveVolume * volumeBoost).coerceIn(
                0.05f, 1f
            )
            putFloat(
                TextToSpeech.Engine.KEY_PARAM_VOLUME,
                boostedVolume
            )
            val rateInt = (finalSpeechRate * 100f).roundToInt()
                .coerceIn(10, 600)
            val pitchInt = (finalPitch * 100f).roundToInt()
                .coerceIn(20, 400)
            putInt("rate", rateInt)
            putInt("pitch", pitchInt)
            // القناة من قرارِ المسار نفسه — الإشعارُ للمتصل خارج
            // المكالمة، و**قناةُ المكالمةِ لمكالمةِ الانتظار** (بند 5)،
            // والوسائطُ لغيره. **يجب أن تتطابق مع السمات** وإلا تجاهل
            // المحرّكُ السمةَ ورجّع النطق إلى `STREAM_MUSIC` الذي تخفضه
            // المكالمة الجارية فيعود العَرَض (صوتٌ منخفض على Pixel).
            putInt(
                TextToSpeech.Engine.KEY_PARAM_STREAM,
                resolvedRouteForNow(currentCategory).stream
            )
            // **بند V3 — التأثيرات لكل فئة:** تُمرَّر فئةُ النطق هنا
            // فيقرأها NateqTtsService عند ربط المؤثرات، فيسقطُ
            // التأثيرُ عن فئةٍ معطّلة من الإعدادات ويبقى لغيرها.
            putString(
                AudioEffectManager.PARAM_CATEGORY,
                currentCategory.orEmpty()
            )
        }
        // تنظيف النص من الإيموجي قبل النطق (نصوص خارجية قد
        // تحوي رموزاً يُقرؤها المحرك الخارجي أسماءها الإنجليزية).
        // في مسار نطق الإيموجي لا يصل إيموجي لمقاطع النص (قُسمت
        // أصلاً) فالتنظيف هنا لا مساس به.
        // وتطبيع NFC يرمم النصوص القادمة مشكولةً
        // Bidi/NFD من الجذر (SMS/إشعارات).
        val explicitNun = runCatching {
            settings?.isDayPeriodExplicitNunEnabled() ?: true
        }.getOrDefault(true)
        val cleanText = prepareArabicForEngine(
            java.text.Normalizer.normalize(
                stripEmojis(text),
                java.text.Normalizer.Form.NFC
            ),
            locale.language,
            boundEngine,
            explicitNun
        )
        val isTashkeelAware = !stripTashkeelFor(boundEngine)
        logUnitDiagnosticsIfNeeded(
            cleanText,
            boundEngine,
            isTashkeelAware
        )
        if (cleanText.isBlank()) {
            if (assignedUtteranceId != null) {
                activeUtteranceIds.remove(assignedUtteranceId)
            }
            val isFinal = (assignedUtteranceId != null &&
                assignedUtteranceId == lastQueuedUtteranceId) ||
                activeUtteranceIds.isEmpty()
            if (isFinal) {
                cancelSpeechWatchdog()
                stopInterruptionMonitoring()
                releaseAudioFocus()
                notifySpeechComplete()
                nowSpeaking = false
                currentCategory = null
            }
            return
        }
        val utteranceId = assignedUtteranceId ?: nextUtteranceId()
        trackUtterance(utteranceId)
        pendingUtteranceDataMap[utteranceId] = UtteranceData(
            cleanText = cleanText,
            queueMode = queueMode,
            params = params,
            utteranceId = utteranceId
        )
        if (assignedUtteranceId == null) {
            lastQueuedUtteranceId = utteranceId
        }
        // إعادة تأكيد السرعة والنبرة مباشرة قبل speak لتفادي تصفيرهما
        // عند تغيير الصوت أو اللغة عبر setVoice / setLanguage
        tts.setSpeechRate(finalSpeechRate)
        tts.setPitch(finalPitch)
        val status = tts.speak(cleanText, queueMode, params, utteranceId)
        // المحركُ رفض المعرّفَ فلن يُشعِر بعودته لاحقاً، فأخرجه من السجل
        if (status == TextToSpeech.ERROR) {
            activeUtteranceIds.remove(utteranceId)
            pendingUtteranceDataMap.remove(utteranceId)
        }
        if (status == TextToSpeech.ERROR && attempt < 4) {
            mainHandler.postDelayed({
                doSpeak(
                    text, locale, speechRate, pitch, volume,
                    partVoice, queueMode, attempt + 1,
                    assignedUtteranceId = utteranceId
                )
            }, 120)
        } else if (status == TextToSpeech.ERROR) {
            // استنفاد المحاولات: تصريف الموارد حتى لا يبقى التركيز مكتوم الصوت
            // ومحرك مكسور "جاهزاً" للدورات القادمة.
            nowSpeaking = false
            cancelSpeechWatchdog()
            stopInterruptionMonitoring()
            releaseAudioFocus()
            notifySpeechComplete()
            shutdownSafely()
        }
    }

    private fun logUnitDiagnosticsIfNeeded(
        text: String,
        enginePackage: String?,
        isTashkeelAware: Boolean
    ) {
        val diagEnabled = runCatching {
            settings?.isLanguageDiagnosticsEnabled() == true
        }.getOrDefault(false)
        if (!diagEnabled) return

        val hex = text.map { ch ->
            val code = ch.code
            if (code in 0x064B..0x0652 || code == 0x06DF) {
                "${ch}(U+%04X)".format(code)
            } else {
                ch.toString()
            }
        }.joinToString("")

        Log.d(
            TAG,
            "[LanguageDiag] Text: \"$text\" | HexMarks: $hex | " +
                "Engine: $enginePackage | TashkeelAware: $isTashkeelAware"
        )
    }

    /** إيقاف أي نطق جارٍ وتحرير الموارد — يُسكت الصوت فوراً ويحرر التركيز
     *  لكنه **يُبقي اتصال محرك TTS قائماً** (الإسكات الفوري بالهز/التقارب
     *  يجب ألا يُجبر الإعلانَ التالي على إعادة بناء المحرك بثانية كاملة —
     *  التدمير الكامل يخصّ [shutdown] عند خروج الخدمة نهائياً). */
    fun stop() {
        resumableAnnouncement = null
        pendingUnitsForResume.clear()
        speechGeneration.incrementAndGet()
        embeddedSpeechJob?.cancel()
        embeddedSpeechJob = null
        stopEmbeddedAudioTrack()
        AudioCuePlayer.getInstance(appContext).stop()
        stopInterruptionMonitoring()
        mainHandler.removeCallbacksAndMessages(null)
        speechWatchdog = null
        pendingFocusAction = null
        pendingFocusTimer?.let { mainHandler.removeCallbacks(it) }
        pendingFocusTimer = null
        tts?.stop()
        // بند 1.1: الإيقاف يبطل كل المعرّفات المعلقة — لا «مستمع معلّق».
        invalidateActiveUtterances()
        deferredWhileSpeaking.clear()
        releaseAudioFocus()
        nowSpeaking = false
        currentCategory = null
    }

    /**
     * إغلاق تام عند خروج الخدمة الأمامية (onDestroy): يوقف النطق، يُبطل كل
     * المؤقتات المعلّقة (انتظار التركيز المؤجل + محاولات إعادة النطق)، يحرر
     * التركيز، ويُغلق محرك TTS نهائياً (بند [7] — منع تسريب مؤقتات/محرك).
     */
    fun shutdown() {
        speechGeneration.incrementAndGet()
        AudioCuePlayer.getInstance(appContext).stop()
        stopInterruptionMonitoring()
        mainHandler.removeCallbacksAndMessages(null)
        speechWatchdog = null
        // VZ2: إيقاف منفذ warmup
        warmupExecutor.shutdown()
        tts?.stop()
        // بند 1.1: الإغلاق يُبطل صراحةً كل المعرّفات المعلقة.
        invalidateActiveUtterances()
        pendingFocusAction = null
        pendingFocusTimer?.let { mainHandler.removeCallbacks(it) }
        pendingFocusTimer = null
        // **قفل النطق العابر:** إلغاء مراقبة «نطق جارٍ» ومهلة الانتظار
        // وتفريغ الطابور المؤجَّل — لا بقايا مراقبٍ ولا نطق متأخر بعد
        // إغلاق الخدمة.
        unregisterSpeakingLockObserver()
        speakingLockTimeout?.let { mainHandler.removeCallbacks(it) }
        speakingLockTimeout = null
        deferredWhileSpeaking.clear()
        releaseAudioFocus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest = null
            lastFocusGain = null
            lastAudioAttributes = null
        }
        initGate.reset()
        shutdownAllTts()
        nowSpeaking = false
        currentCategory = null
    }

    // طلب تخفيف صوت الوسائط أثناء النطق (Audio Ducking).
    // عند وصول التركيز المؤجل (DELAYED) يُطلق هذا المستمع النطق المنتظر.
    private val onAudioFocusChange =
        AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                // تسليم التركيز المؤجل وصل — شغّل النطق المُخزّن.
                hasAudioFocus = true
                val action = pendingFocusAction
                pendingFocusAction = null
                pendingFocusTimer?.let { mainHandler.removeCallbacks(it) }
                pendingFocusTimer = null
                if (action != null) {
                    action.invoke()
                } else if (!nowSpeaking) {
                    // إذا وصل AUDIOFOCUS_GAIN متأخراً بعد أن أُلغي الإعلان
                    // أو انتهى ولم نعد ننطق، يجب تحرير التركيز فوراً حتى لا
                    // نحتجز تركيز النظام ونهنج مشغلات الوسائط الخارجية!
                    releaseAudioFocus()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (currentCategory ==
                    SettingsRepository.ANNOUNCE_CATEGORY_CALLER
                ) {
                    Log.d(
                        TAG,
                        "[Focus] فقدان عابر أثناء إعلان المتصل — المتابعة"
                    )
                    return@OnAudioFocusChangeListener
                }
                // فقد التركيز (مكالمة/وسائط) — أوقف النطق فوراً
                hasAudioFocus = false
                AudioCuePlayer.getInstance(appContext).stop()
                tts?.stop()
                nowSpeaking = false
                currentCategory = null
                releaseAudioFocus()
                notifySpeechComplete()
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: إعلاننا قصير، نستمر دون حاجة
            // لخفض الصوت (النظام يخفض الوسائط المخالفة لا إعلاننا).
        }
    }

    /** رفع حجم قناة النطق إلى قمتها مؤقتاً — يُحفظ المستوى الأصلي أولاً
     *  ليُستعاد عند اكتمال النطق ([restoreBoostedStreamVolume]). تُرفع
     *  القناةُ التي يمرّ عليها نطقُ الفئة الحالية: `STREAM_NOTIFICATION`
     *  للمتصل و`STREAM_MUSIC` لغيره (نفس قناة البطارية) — موحدةً لكل
     *  فئات كل مسار، لا قناة الرنين التي يُسكتها مفتاح الصمت — فيعمل
     *  النطق بأقصى صوتٍ حتى في الوضع الصامت. لا شيء لو كان رفعٌ
     *  قائماً (لا نكسر قيمةً سُجِّلت لهذه الدورة).
     *
     *  **الوسائط تُخفَض من النظام أثناء المكالمة الجارية** فالإعلان
     *  عليها لا يرتفع بِرفع قناتها، ولهذا يُنطق المتصل على قناة
     *  الإشعار التي لا تخفضها المكالمة (انظر [speechAudioAttributes]).
     *
     *  **ولا رفعَ على قناة المكالمة أبداً (بند 5):** فوقَ مكالمةٍ
     *  جارية يمرّ النطقُ على `STREAM_VOICE_CALL`، وهي قناةُ
     *  **مكالمةِ المستخدم نفسِه** — رفعُها إلى القمّة يعني الصراخَ في
     *  أذنه وفي وجه الطرف الآخر.')[boostedStream] على
     *  `STREAM_NOTIFICATION` لا يسري أصلاً على هذا المسار. */
    @VisibleForTesting
    internal fun boostStreamVolume(category: String? = null) {
        if (boostedStream != -1) return
        val resolved = resolvedRouteForNow(category)
        if (resolved.stream == AudioManager.STREAM_VOICE_CALL) return
        val stream = resolved.stream
        val config = settings?.getCategoryLoudnessConfig(category)
            ?: CategoryLoudnessConfig.defaultForCategory(category)
        if (!config.forceMax) return

        try {
            val max = audioManager.getStreamMaxVolume(stream)
            val current = audioManager.getStreamVolume(stream)
            if (max <= 0) return
            val isHeadset =
                EventLoudnessPolicy.isHeadsetConnected(audioManager)
            val target = EventLoudnessPolicy.computeTargetVolume(
                current = current,
                max = max,
                config = config,
                isHeadsetConnected = isHeadset
            )
            if (target <= current) return
            savedStreamVolume = current
            boostedStream = stream
            settings?.savePendingBoost(stream, current)
            audioManager.setStreamVolume(stream, target, 0)
        } catch (t: Throwable) {
            EventLoudnessPolicy.classifyFailureReason(t, audioManager)
            Log.w(
                TAG,
                "[EventLoudness] Failed to set stream=$stream to target: " +
                    "(reason=${EventLoudnessPolicy.lastFailureReason}): " +
                    "${t.message}",
                t
            )
            settings?.clearPendingBoost()
            boostedStream = -1
            savedStreamVolume = -1
        }
    }

    /** استعادة مستوى الحجم الأصلي للقناة المرفوعة بعد اكتمال نطق المتصل
     *  أو إيقافه/إغلاقه — لا يبقى الجهاز مرتفع الحجم بعد الإعلان. آمنة
     *  (no-op) عند غياب رفعٍ قائم. */
    @VisibleForTesting
    internal fun restoreBoostedStreamVolume() {
        val stream = boostedStream
        val saved = savedStreamVolume
        if (stream == -1 || saved == -1) return
        boostedStream = -1
        savedStreamVolume = -1
        try {
            audioManager.setStreamVolume(stream, saved, 0)
            settings?.clearPendingBoost()
        } catch (t: Throwable) {
            Log.w(
                TAG,
                "[EventLoudness] Failed to restore stream=$stream " +
                    "to $saved: ${t.message}",
                t
            )
        }
    }

    /**
     * خفضُ نغمة الرنين أثناء إعلان المتصل — لفئة المتصل وحدها (بقرار
     * المستخدم ومربّعه).
     *
     * **لماذا قناةٌ نخفّضها بأنفسنا؟** خفضُ الصوت المؤقت في AOSP
     * (ducking) يشمل الموسيقى والإشعارات ولا يشمل `STREAM_RING`،
     * فرنّةُ الاتصال تعلو على الاسم. فنخفضها بالمقدار الذي اختاره
     * المستخدم في [RingtoneDuckMath]، **من مستوى الرنين الحالي** (لا من
     * قمّته) فيبقى المقدارُ متناسباً مع ما سمعه، ولا خفضَ في الوضع
     * الصامت/المهتز أو على رنّةٍ أصلاً معدومة.
     *
     * **ولا خفضَ فوقَ مكالمةٍ جارية (بند 5):** رنّةُ متصلٍ آخر لا
     * معنى لها والمستخدمُ على مكالمته، فلا نلمس مستوى الرنين.
     */
    @VisibleForTesting
    internal fun duckRingVolumeIfCallerCategory(category: String?) {
        if (!isCallerCategory(category)) {
            return
        }
        if (speechRouteForNow(category) == SpeechRoute.CALL) return
        if (duckedRingStream != -1) return
        val repo = settings ?: return
        if (!repo.isCallerRingDuckingEnabled()) return
        val stream = AudioManager.STREAM_RING
        runCatching {
            if (audioManager.ringerMode == AudioManager.RINGER_MODE_SILENT ||
                audioManager.ringerMode == AudioManager.RINGER_MODE_VIBRATE
            ) {
                return@runCatching
            }
            val current = audioManager.getStreamVolume(stream)
            val max = audioManager.getStreamMaxVolume(stream)
            if (max <= 0 || current <= 0) return@runCatching
            val target = RingtoneDuckMath.duckedLevel(
                current, max, repo.getCallerRingDuckPercent()
            )
            if (target >= current) return@runCatching
            savedRingVolume = current
            duckedRingStream = stream
            audioManager.setStreamVolume(stream, target, 0)
        }
    }

    /**
     * إعادةُ الرنين لمستواه الأصلي بعد النطق أو إيقافه — **مشروطةٌ
     * بالقيمة التي تركناها**: إن غيّر المستخدمُ الرنينَ بنفسه أثناء
     * النطق فلا نطمس اختياره. آمنة (no-op) عند غياب خفضٍ قائم.
     *
     * **مقصودةٌ خارجَ [restoreBoostedStreamVolume]**: استدعاؤها من داخله
     * كانت ستبتلعها خروجهُ المبكر حين لا رفعَ قائم (قناةُ الموسيقى على
     * قمّتها أصلاً) فيبقى الرنينُ مخفوضاً بعد كل إعلان. فالمَجمَعُ الوحيد
     * هو [releaseAudioFocus] — كل مسارات الاكتمال والإيقاف تمرّ به.
     */
    @VisibleForTesting
    internal fun restoreDuckedRingVolume() {
        val stream = duckedRingStream
        val saved = savedRingVolume
        duckedRingStream = -1
        savedRingVolume = -1
        if (stream == -1 || saved == -1) return
        val percent = settings?.getCallerRingDuckPercent()
            ?: return
        runCatching {
            val max = audioManager.getStreamMaxVolume(stream)
            val expected = RingtoneDuckMath.duckedLevel(saved, max, percent)
            if (audioManager.getStreamVolume(stream) != expected) {
                return@runCatching
            }
            audioManager.setStreamVolume(stream, saved, 0)
        }
    }

    /**
     * تركيز الصوت لإعلانات ناطق:
     * لمنع خفض صوت الوسائط تماماً (Zero Audio Ducking) وضمان استمرار
     * تشغيل الموسيقى ومقاطع الفيديو بنفس مستوى الصوت بالتوازي مع النطق
     * دون أي تأخير، لا نطلب Audio Focus من نظام أندرويد (إذ إن طلب التركيز
     * هو ما يدفع النظام لإرسال إشارة خفض الصوت لمشغلات الوسائط).
     * يتم التحقق المباشر من نمط الصوت (Mode) لحماية المكالمات الهاتفية فقط.
     */
    private fun requestAudioFocus(): Int {
        simulatedAudioFocusResult?.let { return it }
        val inCall = runCatching {
            val mode = audioManager.mode
            mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION
        }.getOrDefault(false)

        // أثناء المكالمات الهاتفية: يُرفض التركيز لمنع التشويش على المكالمة —
        // إلا للفئات المسموح بها صراحةً عبر مفاتيح «أثناء المكالمة»:
        // إعلانُ المتصل (مكالمة انتظار) والوقت؛ تُمنح فوراً وبلا طلب تركيز
        // من النظام (Zero-Ducking) فينبثق الإعلان فوق المكالمة النشطة.
        if (inCall) {
            return if (isAllowedDuringCall()) {
                hasAudioFocus = true
                skippedFocusForMedia = true
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                AudioManager.AUDIOFOCUS_REQUEST_FAILED
            }
        }

        // خارج المكالمات: نمنح الإذن بالنطق فوراً وبلا طلب تركيز من النظام
        // (Zero-Ducking)، فيقوم AudioFlinger بمزج الصوت مع الوسائط بالتوازي.
        hasAudioFocus = true
        skippedFocusForMedia = true
        return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    /** هل تُسمح فئة النطق الحالية بالمرور فوق مكالمةٍ هاتفية نشطة؟
     *  المتصلُ (بجميع أنواعه) عند تفعيل «نطق اسم المتصل أثناء المكالمة»،
     *  والوقت عند تفعيل «نطق الوقت أثناء المكالمة»؛ ما عداها
     *  (البطارية/الرسائل/الإشعارات/نصوص عامة) يُرفضُ فوق المكالمة
     *  لحمايتها من التشويش. */
    private fun isAllowedDuringCall(): Boolean {
        val repo = settings ?: return false
        return when (currentCategory) {
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER,
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR,
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN ->
                repo.isCallerAnnouncementDuringCallEnabled()
            SettingsRepository.VOICE_CATEGORY_TIME ->
                repo.isAnnounceTimeDuringCalls()
            else -> false
        }
    }

    /**
     * إعادة ضبط تركيز الصوت يدوياً — يستدعي abandon **بلا شرط** بصرف
     * النظر عن قيمة [hasAudioFocus] الداخلية؛ مخصّص للاستدعاء الصريح من
     * زر إعادة الضبط أو عند اكتشاف حالة تركيز غير متزامنة.
     * يُلغي أيضاً أي نطق معلّق.
     */
    fun resetAudioFocusUnconditionally() {
        Log.i(TAG, "[Focus] إعادة ضبط يدوية — abandon بلا شرط")
        // لا تبقى قناةٌ مرفوعة بعد إعادة الضبط — استعادة فورية لها.
        restoreBoostedStreamVolume()
        clearCommunicationDeviceIfSet()
        hasAudioFocus = false
        skippedFocusForMedia = false
        pendingFocusAction = null
        pendingFocusTimer?.let { mainHandler.removeCallbacks(it) }
        pendingFocusTimer = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let {
                    audioManager.abandonAudioFocusRequest(it)
                }
                audioFocusRequest = null
                lastFocusGain = null
                lastAudioAttributes = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(onAudioFocusChange)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "resetAudioFocusUnconditionally failed", t)
        }
    }

    /**
     * التخلي عن Audio Focus بعد انتهاء النطق مع إبقاء مثيل الطلب
     * لإعادة استخدامه.
     */
    private fun releaseAudioFocus() {
        hasAudioFocus = false
        // استعادة مستوى الحجم الأصلي للقناة المرفوعة لنطق المتصل/الساعة
        // (إن كانت دورةُ نطقٍ مرفوعةً لا تزال قائمة) — كل مسارات الاكتمال/
        // الإيقاف تُطلق التركيز فتمرّ عبر هذه النقطة فتُستعاد مرةً واحدة
        // صحيحة.
        restoreBoostedStreamVolume()
        // استعادة جهاز الصوت الأصلي بعد توجيهه لسماعة الأذن على API 31+.
        clearCommunicationDeviceIfSet()
        // إعادةُ الرنين إن كان مخفوضاً أثناء إعلان المتصل (نفسُ المسار
        // المجمَع لكل مسارات الإنهاء).
        restoreDuckedRingVolume()
        // إلغاء أي نطق معلّق بانتظار التركيز حتى لا يُنطق نص قديم لاحقاً.
        pendingFocusAction = null
        pendingFocusTimer?.let { mainHandler.removeCallbacks(it) }
        pendingFocusTimer = null
        if (skippedFocusForMedia) {
            skippedFocusForMedia = false
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let {
                    audioManager.abandonAudioFocusRequest(it)
                }
            } else {
                // تمرير نفس المستمع المسجَّل عند الطلب (لا null): null يُطلق
                // التركيز لكنه يترك تسجيل المستمع في
                // AudioService قائماً فتتسرب
                // مراجع المستمعين مع تتابع دورات النطق على أندرويد ما قبل O.
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(onAudioFocusChange)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "releaseAudioFocus failed", t)
        }
    }

    private fun shutdownSafely() {
        shutdownCurrentTts(removeFromPool = true)
    }

    /**
     * بند 25: إيقاف مثيل TTS النشط الحالي فقط
     * (مع إزالة اختياري من المسبح).
     */
    private fun shutdownCurrentTts(removeFromPool: Boolean) {
        embeddedSpeechJob?.cancel()
        embeddedSpeechJob = null
        stopEmbeddedAudioTrack()
        val currentEngine = boundEngine
        val currentTts = tts
        if (removeFromPool && !currentEngine.isNullOrBlank()) {
            removeFromWarmPool(currentEngine)
        }
        try {
            SharedTtsClient.release(currentTts)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(
                TAG,
                "استثناء إغلاق محرك النطق: " +
                    "${t.javaClass.simpleName}: ${t.message}"
            )
        }
        if (tts === currentTts) {
            tts = null
        }
        if (boundEngine == currentEngine) {
            boundEngine = null
        }
        resetWarmupFlag(currentEngine)
    }

    /** بند 25: إيقاف كامل المسبح والمثيل النشط (عند إغلاق المتحدث). */
    private fun shutdownAllTts() {
        shutdownCurrentTts(removeFromPool = true)
        val pooled = synchronized(warmTtsPoolLock) {
            val entries = warmTtsPool.values.toList()
            warmTtsPool.clear()
            entries
        }
        pooled.forEach { entry ->
            SharedTtsClient.release(entry.tts)
            resetWarmupFlag(entry.engine)
        }
        warmupReadyLanguages.clear()
    }

    private fun removeFromWarmPool(engine: String) {
        val normalized = HostProtocol.normalizeEngineId(engine)
        synchronized(warmTtsPoolLock) {
            val it = warmTtsPool.entries.iterator()
            while (it.hasNext()) {
                val key = HostProtocol.normalizeEngineId(it.next().key)
                if (key == normalized) {
                    it.remove()
                }
            }
        }
    }

    /** بند 25: حفظ المثيل النشط الحالي في المسبح بدل إغلاقه عند تبديل محرك. */
    private fun parkCurrentTtsForReuse() {
        embeddedSpeechJob?.cancel()
        embeddedSpeechJob = null
        stopEmbeddedAudioTrack()
        val engine = boundEngine
        val currentTts = tts
        if (engine.isNullOrBlank() ||
            HostProtocol.isEmbeddedEngine(engine) ||
            currentTts == null
        ) {
            shutdownCurrentTts(removeFromPool = true)
            return
        }
        val entry = WarmTtsEntry(
            engine = engine,
            tts = currentTts,
            warmupDone = isWarmupDoneForEngine(engine),
            lastUsedMs = SystemClock.elapsedRealtime()
        )
        synchronized(warmTtsPoolLock) {
            warmTtsPool.remove(engine)
            warmTtsPool[engine] = entry
            trimWarmTtsPoolLocked()
        }
        if (tts === currentTts) {
            tts = null
        }
        boundEngine = null
    }

    private fun trimWarmTtsPoolLocked() {
        while (warmTtsPool.size > WARM_TTS_POOL_MAX) {
            val lruKey = warmTtsPool.entries
                .minByOrNull { it.value.lastUsedMs }
                ?.key ?: return
            val evicted = warmTtsPool.remove(lruKey) ?: return
            SharedTtsClient.release(evicted.tts)
            resetWarmupFlag(evicted.engine)
        }
    }

    /** بند 25: استعادة مثيل دافئ من المسبح للمحرك المطلوب إن وجد. */
    private fun restoreTtsFromPool(engine: String): Boolean {
        if (HostProtocol.isEmbeddedEngine(engine)) return false
        val normalized = HostProtocol.normalizeEngineId(engine)
        val entry = synchronized(warmTtsPoolLock) {
            val key = warmTtsPool.keys.firstOrNull {
                HostProtocol.normalizeEngineId(it) == normalized
            } ?: return false
            warmTtsPool.remove(key)
        } ?: return false
        tts = entry.tts
        boundEngine = entry.engine
        entry.lastUsedMs = SystemClock.elapsedRealtime()
        markWarmupDoneForEngine(entry.engine, entry.warmupDone)
        return true
    }

    @VisibleForTesting
    internal fun warmTtsPoolSizeForTesting(): Int =
        synchronized(warmTtsPoolLock) { warmTtsPool.size }

    @VisibleForTesting
    internal fun warmTtsPoolEnginesForTesting(): List<String> =
        synchronized(warmTtsPoolLock) { warmTtsPool.keys.toList() }

    /** بوابة التهيئة (بند [5] المحكم): تحسم بذرّيةٍ تامة بدء التهيئة أو
     *  الانضمام، وتصفّي النداءات ضدّ محرك التهيئة الجارية — فلا ينضمّ
     *  طلبُ محركٍ مختلف إلى تهيئةٍ قائمةٍ لمحركٍ آخر (كان يحدث سابقاً
     *  فيُنطق النص بالمحرك الخطأ) — وتُسلسل إعادة تهيئةٍ للمحركان
     *  المتبقيان. الاختبار الآلي: [InitGateTest]. */
    private val initGate = InitGate()
}

/**
 * محرك دورة الإعلان: صريحُ الفئة إن وُجد (محرك متصلٍ عربي/إنجليزي…)؛
 * وإلا المحرك المفضّل للغة النص من الإعدادات — كان غيابُ الصريح يربط
 * المتحدثَ بمحرك النظام الافتراضي فيبقى نطقُ الوقت/البطارية/الإشعارات
 * على أصواتٍ افتراضية ثابتة لا تتغير بعد اختيار محركٍ غيره في الإعدادات.
 * null في النهاية ← محرك تلقائي.
 * دالة نقية مستقلة (بلا حالة) لسهولة الاختبار الآلي.
 */
internal fun resolveAnnouncementEngine(
    requested: String?,
    configuredEngine: String?
): String? = if (!requested.isNullOrBlank() &&
    VisibleEngines.isVisible(requested)
) {
    requested
} else if (!configuredEngine.isNullOrBlank() &&
    VisibleEngines.isVisible(configuredEngine)
) {
    configuredEngine
} else {
    null
}

/**
 * حسم محرك آمن لنطق الإعلانات والأحداث (نسخة صريحة وفق L1).
 *
 * **ترتيب الحسم (لا افتراضات، ولا اختيار Google تلقائي):**
 * 1. محرك الفئة الصريح (أو "default" داخل الفئة) إن وُجد وصالح
 * 2. محرك "الافتراضي" العام إن وُجد وصالح
 * 3. محرك اللغة إن وُجد وصالح
 * 4. لا محرك ← يعاد `null` ويُصدر نغمة خطأ في المستدعي (لا يستدعي
 *    أي محرك تلقائياً)
 *
 * "default" تُخزِّنه الفئة مع صوتها الخاص (لا يُدمج مع فئة أخرى).
 */
internal fun safeEngineForAnnouncement(
    context: Context,
    requestedCategoryEngine: String?,
    defaultEngine: String?,
    languageEngine: String?,
    announcementFallbackEngine: String?
): String? {
    // 1. محرك الفئة الصريح
    if (!requestedCategoryEngine.isNullOrBlank() &&
        requestedCategoryEngine != context.packageName &&
        VisibleEngines.isVisible(requestedCategoryEngine)
    ) {
        return requestedCategoryEngine
    }
    // 2. محرك "الافتراضي" العام
    if (!defaultEngine.isNullOrBlank() &&
        defaultEngine != context.packageName &&
        VisibleEngines.isVisible(defaultEngine)
    ) {
        return defaultEngine
    }
    // 3. محرك اللغة
    if (!languageEngine.isNullOrBlank() &&
        languageEngine != context.packageName &&
        VisibleEngines.isVisible(languageEngine)
    ) {
        return languageEngine
    }
    // 4. محرك الاحتياط العام (fallback) إن وُجد — يُستخدم عند غياب
    // أي محرك صريح آخر، بحسب ترتيب الحسم الجديد.
    if (!announcementFallbackEngine.isNullOrBlank() &&
        announcementFallbackEngine != context.packageName &&
        VisibleEngines.isVisible(announcementFallbackEngine)
    ) {
        return announcementFallbackEngine
    }
    return null
}