package com.aymankhattab.nateq.core.audio.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.SystemClock
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import androidx.core.content.ContextCompat
import com.aymankhattab.nateq.core.audio.accessibility.A11yVoiceResolver
import com.aymankhattab.nateq.core.audio.accessibility.AccessibilityBridge
import com.aymankhattab.nateq.core.audio.accessibility.FeatureFlags
import com.aymankhattab.nateq.core.audio.accessibility.RepeatSpellController
import com.aymankhattab.nateq.core.audio.accessibility.SelectorPacks
import com.aymankhattab.nateq.core.audio.announcement.AnnouncementSpeaker
import com.aymankhattab.nateq.core.audio.announcement.ArabicSpeechNormalizer
import com.aymankhattab.nateq.core.audio.announcement.prepareArabicForEngine
import com.aymankhattab.nateq.core.audio.CategoryFailureTracker
import com.aymankhattab.nateq.core.audio.CrashGuard
import com.aymankhattab.nateq.core.audio.EmergencyVoice
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.common.VisibleEngines
import com.aymankhattab.nateq.core.common.VisibleLanguages
import com.aymankhattab.nateq.core.engine.EngineMarkers
import com.aymankhattab.nateq.core.engine.SingleLetterGuard
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import com.aymankhattab.nateq.core.data.SettingsChangeProvider
import com.aymankhattab.nateq.engine.NumberWordDetector
import java.util.Collections
import kotlin.math.abs
import kotlinx.coroutines.delay
import com.aymankhattab.nateq.core.audio.announcement.InterruptionSensors
import com.aymankhattab.nateq.core.audio.providers.AcapelaEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceManifest
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceRepository
import com.aymankhattab.nateq.core.audio.providers.EmbeddedProviders
import com.aymankhattab.nateq.core.audio.providers.EmbeddedStorage
import com.aymankhattab.nateq.core.audio.providers.EnginePicker
import com.aymankhattab.nateq.core.audio.providers.EngineStatusRegistry
import com.aymankhattab.nateq.core.audio.providers.SystemVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VoiceDescriptor
import com.aymankhattab.nateq.core.audio.providers.VoiceProvider
import com.aymankhattab.nateq.core.audio.providers.MicrosoftDownloader
import com.aymankhattab.nateq.core.audio.providers.MicrosoftEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.MicrosoftModelCatalog
import com.aymankhattab.nateq.core.audio.providers.AcapelaModuleProvider
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerInstallationCache
import com.aymankhattab.nateq.core.audio.providers.hasInstalledVoiceForLanguage
import com.aymankhattab.nateq.core.audio.providers.InstalledVocalizerVoice
import com.aymankhattab.nateq.core.audio.providers.resolveInstalledVocalizerVoice
import com.aymankhattab.nateq.core.common.AppDispatchers
import com.aymankhattab.nateq.core.data.EffectiveVoice
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.engine.AudioExpansionLevels
import com.aymankhattab.nateq.engine.PronunciationDictionary
import com.aymankhattab.nateq.engine.TextProcessor
import com.aymankhattab.nateq.util.LanguageCode
import com.aymankhattab.nateq.util.LocaleUtils
import com.aymankhattab.nateq.util.TextLogFingerprint
import com.aymankhattab.nateq.util.VoiceIdContract
import dagger.hilt.android.AndroidEntryPoint

import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject



/**
 * حقل `text` هو صيغة الطلب القديمة؛
 * لا يُقرأ إلا حين يخلو `charSequenceText`،
 * فيبقى مسار التوافق مع العملاء القدامى
 * من دون تغيير في السلوك.
 */
@Suppress("DEPRECATION")
private fun legacyRequestText(request: SynthesisRequest): String? =
    request.text

/**
 * ==========================================================
 *  المكوّن الأهم في كل المشروع.
 * ==========================================================
 * هذه الخدمة هي التي يتعامل معها نظام أندرويد وقارئ الشاشة (TalkBack
 * أو غيره) مباشرة عند الحاجة لنطق أي نص. أي منطق هنا لازم يكون:
 *  1) سريع الاستجابة (latency منخفض) قدر الإمكان.
 *  2) لا يُجمّد الخيط الرئيسي (نستخدم Coroutines).
 *  3) يدعم onStop بشكل صحيح لإيقاف النطق فورًا عند طلب المستخدم.
 */
@AndroidEntryPoint
class NateqTtsService : TextToSpeechService() {

    companion object {
        private const val TAG = "NATEQ_TTS"

        @Volatile
        internal var testSettingsFactory:
            ((Context) -> SettingsRepository)? = null

        /** مدة صلاحية الكتالوج المخزّن (24 ساعة، بند 8) — يُبطَل فقط عند بث
         *  تثبيت/إزالة/استبدال محرك نطق، ولا يُعاد ربط المحركات الشامل. */
        internal const val DISCOVERY_TTL_MS = 24 * 60 * 60 * 1000L

        /** بند 31: مهلة التهدئة لمنع إطلاق الاكتشاف
         *  المتكرر من نداءات النظام. */
        private const val MIN_DISCOVERY_TRIGGER_INTERVAL_MS = 60_000L

        private const val PCM_16BIT = AudioFormat.ENCODING_PCM_16BIT
        private const val EMPTY_TEXT_SAMPLE_RATE = 16_000

        // بند 14: تركيزُ القراءة — أولويةٌ على الإعلان، ولا نبضةَ دورية.
        /** مهلة رجوع القراءة بعد فقدانٍ عابر (ثانيةٌ واحدة كافية). */
        private const val READER_FOCUS_RETRY_DELAY_MS = 300L
        /** سقف محاولات إعادة الطلب بعد فقدانٍ عابر. */
        private const val MAX_READER_FOCUS_RETRIES = 3
        /** سقف انتظار طلب التركيز نفسه (لا حجب أبدي للطابور). */
        private const val READER_FOCUS_ACQUIRE_TIMEOUT_MS = 400L

        /** هوية UID غير معروفة (خارج سياق Binder أو تعذّر قراءة المتصل). */
        internal const val INVALID_CALLING_UID = -1

        /**
         * مهلة الطلب الواحد كاملةً — ميزانيةُ تخليق نصّه
         * مضافاً إليها تكلفةُ الوحدة، لا تقديرٌ مستقلّ عنها.
         *
         * **جذرُ انقطاع النص الطويل:** كانت هنا `20s + 4ms/حرف` بينما
         * ميزانيةُ التخليق داخل المزوّد `3s + 30ms/حرف`، فالمهلةُ
         * الخارجية كانت أقصرَ دائماً من ميزانية-piece واحدة. ثم جُرِّب
         * حلٌّ ثانٍ (تقسيم 200 حرف) فاشتدّ الخلل: صارت ميزانيةُ
         * قطعةٍ واحدة 8s بينما الطلبُ كلُّه 32s، فيُقطع بعد أوّل
         * مقاطع. الصنفُ واحد: مهلةٌ خارجية أقصرُ من ميزانيتها
         * الداخلية. الآن المصدرُ واحد — [SynthesisBudget.requestTimeoutMs]
         * يضمن أن المهلة الخارجية ≥ ميزانية المزوّد دائماً، والنصُّ
         * يُسلَّم طلباً واحداً متّصلاً بلا تقسيم.
         */
        internal fun synthesisTimeoutMs(charCount: Int): Long =
            SynthesisBudget.requestTimeoutMs(charCount)

        /**
         * مهلة الطلب من **أطوال المقاطع الفعلية** لا من مجموع حروف
         * النص — وهو مصدرُ الانقطاع الحقيقي.
         *
         * **لماذا مجموعُ الحروف مخطئ؟** النصُّ يُقسَّم إلى عدة مقاطع
         * (`LanguageSegmenter` يفصل الأرقام واللاتينية عن العربية،
         * و`splitOnFailureBoundary` يقطع الطويل عند حدود الجُمل)، وكل
         * مقطعٍ يُخلَّق بميزانيةٍ مستقلّة في `SystemVoiceProvider`. غير
         * أن المهلة كانت تُحسب كأن النصَّ **قطعةٌ واحدة**:
         * `requestTimeoutMs(total)` = ميزانيةُ الحروف + تكلفةُ وحدة،
         * أي `piece(800)+2s` ≈ 25 ثانية، بينما العملُ الفعلي ثماني
         * وحدات = `8 × (piece(100)+2s)` ≈ 80 ثانية. فالعجزُ 55s
         * يقتل الطلبَ في منتصفه بـ`callback.error()` — وهو عرضُ
         * «يقرأ أطولَ لكنه لا يكتمل» تماماً. وكلما كثُرَت المقاطع
         * (نصٌّ غنيٌّ بالأرقام) ازداد العجز، فكان القصُّ يتناسب مع
         * كثافة الأرقام — وهذه بالضبط بصمةُ العطل.
         *
         * الصوابُ هو [SynthesisBudget.unitsTimeoutMs] القائم أصلاً
         * للمقاطع: مجموعُ ميزانيةِ كل مقطعٍ + تكلفةُ كل وحدة + هامش.
         * فالمهلةُ الآن **تشتقّ من الشجرة الفعلية للتنفيذ** ولا تسبق
         * عملها أبداً — وهو العقدُ الحاكم نفسه.
         *
         * ملاحظة: تحقّقُ الإلغاء المتبادل (`instance.stop()` على كامل
         * المجمّعة عند إلغاء طلب) يجعلالتنفيذ رتيباً تسلسلياً في
         * الحالة الحرجة، فمجموعُ الوحدات هو الاحتمالُ الأسوأ الآمن
         * — ولا يُستخدم أقلُّ منه.
         */
        internal fun synthesisTimeoutMsForSegments(
            segmentCharCounts: List<Int>
        ): Long = SynthesisBudget.unitsTimeoutMs(segmentCharCounts)

        /**
         * هل يُسلَّم النصُّ إلى **المسار الأحادي** ([synthesizeSingle])
         * أم إلى **المسار المتسلسل المقسَّم** ([synthesizeMixed])؟
         *
         * المعيار: مقطعٌ واحدٌ **ضمن** عتبة تعثّر المحرّكات
         * ([SEGMENT_SPLIT_FALLBACK_CHARS]) → أحادي؛ وإلا (متعددُ
         * المقاطع، أو مقطعٌ واحدٌ تجاوز العتبة) → مختلط.
         *
         * **لماذا؟** النصُّ العربي/الإنجليزي الخالص الطويل يبقى مقطعاً
         * واحداً فيُسلَّم كاملاً إلى المحرّك عبر `synthesizeToFile`
         * الواحد، والمحرّكاتُ تعجز عن ما فوق العتبة فتبتره أو تعلّقه
         * بلا خطأ فيُسمع جزءٌ ثم ينقطع. أما المسارُ المتسلسل فيقسّم
         * المقطع عند حدوده اللغوية ([splitOnFailureBoundary]) ويبثّ
         * جزءاً جزءاً ويشتقّ الميزانية من الأجزاء الفعلية — وهو
         * الحارسُ نفسُه الذي يحمي المقاطع المتعددة.
         */
        internal fun shouldSynthesizeSingle(
            segmentCharCounts: List<Int>
        ): Boolean =
            segmentCharCounts.size == 1 &&
                segmentCharCounts[0] <= SEGMENT_SPLIT_FALLBACK_CHARS

        /** معيار البث الموحّد للنص المختلط (44100 مونو 16-bit) — ثابتٌ ليُتاح
         *  التدفق مقطعاً بمقطعٍ دون تجميع كامل الصوت في الذاكرة (الذروة = أكبر
         *  مقطعٍ لا مجمل المدة)، ويحفظ جودةً لا تقل عن
         *  المعيار التاريخي 22050. */
        private const val MIXED_UNIFIED_RATE = 44_100

        /** معدل احتياط لمعدلِ مصدرٍ غير معلوم في المقاطع
         *  المختلطة (22050 = معيار LORD) — يظهر فقط إن
         *  تخلف المزوّد عن إبلاغ معدله قبل الشريحة. */
        private const val MIN_UNIFIED_RATE = 22_050

        /** سقف إجمالي أحرف النص المختلط للمسار المتوازي (بند ب.txt 3.3):
         *  فوقه يبقى التخليق متسلسلاً متدفقاً فلا تجتمع مقاطعُ نصٍّ طويل
         *  صفوفاً في الذاكرة؛ وتحت السقف تُخلَّق المقاطعُ معاً على خيوط
         *  مستقلة ثم تُعرض مرتبةً فيختصر الزمنُ إلى أبطأِ مقطع. */
        private const val PARALLEL_MAX_CHARS = 500

        /** نافذة الدمج السلس بين شريحتَي بثّ (مرحلة 7 — crossfade):
         *  512 عيّنة ≈ 11.6ms عند [MIXED_UNIFIED_RATE] — قصيرةٌ لا تُسمع
         *  كمزجٍ بين صوتين طويلاً، وطويلةٌ بما يكفي لقتل «الكليك» عند
         *  الحَدّ بدل القفزة الحادّة. */
        private const val CROSSFADE_FRAMES = 512

        /** بند ٨: تأخير debounce قبل إعادة تدفئة صوت الأرقام بعد تغيير
         *  الإعدادات — يجمع سيل التعديلات المتتابعة في مهمة واحدة. */
        private const val NUMBER_WARM_DEBOUNCE_MS = 600L

        /** بند ١٣: أقصى عدد مقاطع يُطلَق قبل استهلاك سابقتها (نافذة
         *  look-ahead) — بدل إطلاق مهمة لكل مقطع دفعةً واحدة. */
        private const val PARALLEL_LOOKAHEAD = 3

        /** بند ١٣: سقف بايتات الصوت المحتفظ بها في النافذة قبل الدفع —
         *  يحول دون تكدّس دفعات مقاطع كاملة في الذاكرة. */
        private const val PARALLEL_MAX_RETAINED_BYTES = 8L * 1024 * 1024

        /** طلب تخليقٍ في الطابور الأحادي المخصّص — يحمل نسخةً غير قابلة
         *  للتغيير من مدخلات الطلب ليُعالج على خيط العامل بالتسلسل. */
        private data class QueuedSynthesisRequest(
            val generation: Long,
            val rawText: String,
            val language: String?,
            val country: String?,
            val speechRate: Int,
            val voiceName: String?,
            val audioSessionId: Int,
            val effectCategory: String,
            val enqueuedUptimeMs: Long,
            val callback: SynthesisCallback?,
            val callingUid: Int = INVALID_CALLING_UID,
            val isPoisonPill: Boolean = false
        ) {
            companion object {
                val POISON_PILL = QueuedSynthesisRequest(
                    generation = Long.MAX_VALUE,
                    rawText = "",
                    language = null,
                    country = null,
                    speechRate = 100,
                    voiceName = null,
                    audioSessionId = 0,
                    effectCategory = "",
                    enqueuedUptimeMs = 0L,
                    callback = null,
                    isPoisonPill = true
                )
            }
        }
    }

    /** قاموس النطق الشخصي — سنجلتون Hilt موحَّد مع نسخة الواجهة، ويُرصد طابعه
     *  على القرص عند كل تطبيق (في [PronunciationDictionary.apply]) ليلتقط
     *  التعديلات القادمة من عملية الواجهة المنفصلة عن عملية :tts. */
    @Inject
    lateinit var pronunciationDictionary: PronunciationDictionary

    /** يلتقط حفظ القاموس من عملية الواجهة ويحدّث لقطة عملية المحرك فوراً.
     *  يُعاد تحميل القاموس وبناء مصفوفة المطابقة في خيط خلفي حتى لا تدفع
     *  الكلفةَ أولُ جملة بعد التعديل ولا يُحجب الخيط الرئيسي. */
    private val dictionaryChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action !=
                PronunciationDictionary.ACTION_DICTIONARY_CHANGED
            ) {
                return
            }
            val dictionary = resolvePronunciationDictionary()
            serviceScope.launch {
                runCatching { dictionary.reload() }
                runCatching { dictionary.prebuildMatcher() }
            }
        }
    }

    private val serviceScope = CoroutineScope(
        SupervisorJob() + AppDispatchers.io
    )

    /** منفّذ تخليق أحادي الخيط + طابور طلبات واحد (البند 9):
     *  [onSynthesizeText] يضع الطلب في [synthesisRequestQueue] ويرجع
     *  فوراً دون حجب خيط Binder، بينما يعالج [queueExecutor] الطلبات
     *  بالتسلسل واحدًا تلو الآخر على [synthesisScope]. */
    private val queueStarted = AtomicBoolean(false)
    private val queueShuttingDown = AtomicBoolean(false)
    private val synthesisRequestQueue =
        LinkedBlockingQueue<QueuedSynthesisRequest>()
    private val queueExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nateq-tts-queue").apply { isDaemon = true }
    }
    private val synthesisExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nateq-tts-synthesis").apply { isDaemon = true }
    }
    private val synthesisScope = CoroutineScope(
        SupervisorJob() + synthesisExecutor.asCoroutineDispatcher()
    )

    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var sentenceTimeoutMsForTesting: Long? = null

    /** نافذة التجميع في الاختبارات (بند 11) — null يعني القيمة الافتراضية. */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var sentenceCompletionDebounceMsForTesting: Long? = null

    private fun sentenceCompletionDebounceMs(): Long =
        sentenceCompletionDebounceMsForTesting
            ?: SentenceCompletionPolicy.DEBOUNCE_MS

    @androidx.annotation.VisibleForTesting
    internal fun getQueuedRequestCountForTesting(): Int =
        synthesisRequestQueue.size

    private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

    private fun ensureQueueConsumerStarted() {
        if (queueShuttingDown.get()) return
        if (queueStarted.compareAndSet(false, true)) {
            queueExecutor.execute { runSynthesisQueueLoop() }
        }
    }

    /** خيط نداءات موحد مملوك للخدمة طوال دورة حياتها (بند ١٣). */
    private val sharedCallbackDispatcher by lazy {
        SynthesisCallbackDispatcher()
    }


    private lateinit var settings: SettingsRepository
    @Volatile
    private var settingsSnapshot: SettingsSnapshot = SettingsSnapshot()
    @Volatile
    private var snapshotInitialized = false

    private val preferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            onSettingsPreferenceChanged(key)
        }

    private fun onSettingsPreferenceChanged(key: String?) {
        if (!::settings.isInitialized) return
        val next = SettingsSnapshot.from(settings)
        settingsSnapshot = next
        if (key == null || key in SettingsSnapshot.LANGUAGE_FILTER_KEYS) {
            VisibleLanguages.update(
                next.languageFilterEnabled,
                next.languageFilterSet
            )
        }
        if (key == null || key in SettingsSnapshot.ENGINE_FILTER_KEYS) {
            VisibleEngines.update(
                next.engineFilterEnabled,
                next.engineFilterSet
            )
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun currentSettingsSnapshotForTest(): SettingsSnapshot =
        settingsSnapshot

    private lateinit var catalog: VoiceCatalog
    private lateinit var requestHandler: SynthesisRequestHandler
    private var systemVoiceProvider: SystemVoiceProvider? = null
    private val sessionFallbackAlertEmitted = AtomicBoolean(false)
    private val sessionEnglishMissingAlertEmitted = AtomicBoolean(false)

    /**
     * بند 3: عند تعذر أي صوت إنجليزي مثبت، يُسجّل الفشل بـ actualVoice=null
     * ويُعلن بصوت مسموع بنص عربي واضح دون تمرير المقطع للصوت العربي.
     */
    private suspend fun hasEnglishVoiceInEngine(
        isVoc: Boolean,
        isMs: Boolean,
        isAcapela: Boolean
    ): Boolean = when {
        isVoc -> VocalizerModuleProvider.isAvailable(applicationContext) &&
            hasInstalledVoiceForLanguage(
                LanguageCode.EN.tag, installedVocalizerVoicesForSpeech()
            )
        isMs -> {
            if (!NeuralEngineProvider.isAvailable(applicationContext)) {
                false
            } else {
                val msBase = MicrosoftDownloader.getMicrosoftBaseDir(
                    applicationContext
                )
                MicrosoftModelCatalog.getItems(applicationContext).any {
                    LanguageCode.isEnglish(it.languageCategory) &&
                        MicrosoftModelCatalog.isVoiceInstalled(msBase, it)
                }
            }
        }
        isAcapela -> AcapelaModuleProvider.isAvailable(applicationContext) &&
            collectAcapelaVoices(
                EmbeddedStorage.allSearchDirs(
                    applicationContext,
                    EmbeddedStorage.Engine.ACAPELA
                )
            ).any {
                it.languageKnown && LanguageCode.isEnglish(it.locale.language)
            }
        else -> true
    }

    private fun reportAndAnnounceMissingEnglishVoice(
        speechText: String,
        requestedEngine: String?,
        requestedVoice: String?
    ) {
        val reason = "صوت الإنجليزية غير مثبت على الجهاز"
        SpeechFallbackTracker.record(
            text = speechText,
            languageTag = LanguageCode.EN.tag,
            requestedEngine = requestedEngine ?: "default",
            requestedVoice = requestedVoice ?: "default",
            actualEngine = requestedEngine ?: "none",
            actualVoice = null,
            isFallback = true,
            fallbackReason = reason
        )
        if (sessionEnglishMissingAlertEmitted.compareAndSet(false, true)) {
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    android.widget.Toast.makeText(
                        applicationContext,
                        reason,
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
            runCatching {
                AnnouncementSpeaker.getInstance(applicationContext).speak(
                    text = reason,
                    locale = Locale.forLanguageTag("ar"),
                    speechRate = 1.0f,
                    pitch = 1.0f,
                    volume = 1.0f,
                    category = SettingsRepository.VOICE_CATEGORY_LORD_SYSTEM
                )
            }
        }
    }
    // معالج النصوص والقاموس (Keystore I/O + JSON + مصفوفة المطابقة):
    // تُبنى في خيط خلفي عند onCreate عبر warmupJob دون حجب الرئيسي، وأي
    // طلب نطق مبكر ينتظر اكتمال البناء نفسه على خيط التخليق لا على الرئيسي.
    private val textProcessor: TextProcessor by lazy {
        val dict = resolvePronunciationDictionary()
        TextProcessor(applicationContext, settings, dict).also {
            dict.prebuildMatcher()
        }
    }

    private fun resolvePronunciationDictionary(): PronunciationDictionary =
        if (::pronunciationDictionary.isInitialized) {
            pronunciationDictionary
        } else {
            PronunciationDictionary.shared(applicationContext)
        }

    private fun prebuildDictionaryMatcher() {
        resolvePronunciationDictionary().prebuildMatcher()
    }

    /** مقسم النصوص المختلطة الكتابات (منطق نقي مشترك بلا حالة). */
    private val segmenter = LanguageSegmenter()

    /** مسبح مخازن PCM الخاصة بمسار البث الموحّد (بند تسريع النطق): شريحة
     *  المزوّد تُعاد معاينتها في مخزنٍ من المسبح ويُبث فوراً ثم يُعاد ليسكن
     *  بثَ المقطع التالي — بلا إنشاء مصفوفة لكل شريحة من كل مقطع. آمن لأن
     *  [SynthesisCallback.audioAvailable] يستهلك المخزن قبل عودته (عقد
     *  [SystemVoiceProvider] نفسه مع متلقيه). */
    private val pcmBufferPool = BytePool()

    /** مدير مؤثرات اتساع الصوت المدمجة لنطق القارئ (بنود 2-3). */
    private val audioEffectManager = AudioEffectManager()

    // ── بند 14: تركيزُ القراءة (AudioFocus) بدل قفل ContentProvider ──
    // لا نبضةَ دورية ولا قراءة/كتابة بين العمليتين في مسار الكلام؛
    // التنسيق كلُّه عبر ردود النظام: القراءةُ تطلب AUDIOFOCUS_GAIN،
    // والإعلانُ يطلب GAIN_TRANSIENT_MAY_DUCK ويحترم الفقدان.
    private val audioManager: AudioManager? by lazy {
        runCatching {
            applicationContext.getSystemService(
                Context.AUDIO_SERVICE
            ) as? AudioManager
        }.getOrNull()
    }

    /** خيط نداءات تغيّر التركيز (الرئيسي) — لا نوم ولا حجب. */
    private val focusHandler = Handler(Looper.getMainLooper())

    /** قفلُ طلب/إعادة طلب التركيز داخل العملية الواحدة (لا عبر العمليات). */
    private val readerFocusMutex = Mutex()

    @Volatile private var readerFocusRequest: AudioFocusRequest? = null
    @Volatile private var hasReaderFocus = false
    private var readerFocusRetryJob: Job? = null
    private val readerFocusRetryCount = AtomicInteger(0)

    /** سماتُ نطق القارئ: مساعدةُ وصولٍ + كلام. */
    private val readerAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    /**
     * بند 14: ردُّ النظام على تغيّر تركيز القراءة.
     * - `LOSS`: مشغّلٌ آخر أخذ التركيز نهائياً → إيقاف فوري للقراءة.
     * - `LOSS_TRANSIENT`/`CAN_DUCK`: إعلانُنا (أو غيره) خفض الصوت →
     *   إعادةُ طلب `GAIN` بعد مهلةٍ وجيزة (القراءةُ أولى) بسقف محاولات.
     * - `GAIN`: استعدنا التركيز → تصفير المحاولات.
     */
    private val readerFocusListener =
        AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    Log.d(TAG, "[Focus] القارئ فقد التركيز — إيقاف")
                    hasReaderFocus = false
                    readerFocusRetryJob?.cancel()
                    readerFocusRetryJob = null
                    readerFocusRetryCount.set(0)
                    performImmediateStop(deliverDoneForSensor = false)
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    hasReaderFocus = false
                    scheduleReaderFocusReacquire()
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasReaderFocus = true
                    readerFocusRetryCount.set(0)
                    readerFocusRetryJob?.cancel()
                    readerFocusRetryJob = null
                }
            }
        }

    /** هل النظام داخل مكالمةٍ (هاتف/تواصل)؟ التركيز لا يُطلب فيها. */
    private fun isInCallMode(): Boolean = runCatching {
        val mode = audioManager?.mode ?: return@runCatching false
        mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION
    }.getOrDefault(false)

    /** هل بقي عملُ قراءةٍ يستحقّ إبقاء التركيز؟ (نشط/معلّق/طابور). */
    private fun hasPendingReaderWork(): Boolean {
        if (activeJob != null) return true
        if (synthesisRequestQueue.isNotEmpty()) return true
        return synchronized(pendingLock) { pendingReplacement != null }
    }

    /**
     * طلبُ تركيز القراءة (`AUDIOFOCUS_GAIN`) داخل قفل العملية الواحدة،
     * بسقف زمني ([READER_FOCUS_ACQUIRE_TIMEOUT_MS]) كي لا يُعطّل الطابور.
     * يُتجاهل أثناء المكالمة حمايةً لصوتها.
     */
    private suspend fun ensureReaderAudioFocus() {
        if (hasReaderFocus || isInCallMode()) return
        val manager = audioManager ?: return
        readerFocusMutex.withLock {
            if (hasReaderFocus || isInCallMode()) return@withLock
            val granted = withTimeoutOrNull(
                READER_FOCUS_ACQUIRE_TIMEOUT_MS
            ) {
                requestReaderFocusNow(manager)
            } ?: false
            hasReaderFocus = granted
            if (granted) readerFocusRetryCount.set(0)
        }
    }

    private fun requestReaderFocusNow(manager: AudioManager): Boolean =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = readerFocusRequest
                    ?: AudioFocusRequest.Builder(
                        AudioManager.AUDIOFOCUS_GAIN
                    )
                        .setAudioAttributes(readerAudioAttributes)
                        .setOnAudioFocusChangeListener(
                            readerFocusListener,
                            focusHandler
                        )
                        .build()
                        .also { readerFocusRequest = it }
                manager.requestAudioFocus(request) ==
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(
                    readerFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        }.getOrDefault(false)

    /**
     * إعادةُ طلب التركيز بعد فقدانٍ عابر — القراءةُ أولى من الإعلان،
     * لكن بسقفٍ ([MAX_READER_FOCUS_RETRIES]) فلا حلقةَ لا نهائية.
     */
    private fun scheduleReaderFocusReacquire() {
        if (isInCallMode() || !hasPendingReaderWork()) return
        if (readerFocusRetryCount.get() >= MAX_READER_FOCUS_RETRIES) return
        if (readerFocusRetryJob?.isActive == true) return
        readerFocusRetryJob = serviceScope.launch {
            delay(READER_FOCUS_RETRY_DELAY_MS)
            if (isInCallMode() || !hasPendingReaderWork()) return@launch
            readerFocusRetryCount.incrementAndGet()
            ensureReaderAudioFocus()
        }
    }

    /** التخلي عن تركيز القراءة — يُستدعى عند انتهاء كل عمل القراءة فقط. */
    private fun abandonReaderAudioFocus() {
        readerFocusRetryJob?.cancel()
        readerFocusRetryJob = null
        readerFocusRetryCount.set(0)
        hasReaderFocus = false
        val manager = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                readerFocusRequest?.let {
                    manager.abandonAudioFocusRequest(it)
                }
            } else {
                @Suppress("DEPRECATION")
                manager.abandonAudioFocus(readerFocusListener)
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun hasReaderAudioFocusForTesting(): Boolean = hasReaderFocus

    @androidx.annotation.VisibleForTesting
    internal fun getReaderFocusRequestForTesting(): AudioFocusRequest? =
        readerFocusRequest

    @androidx.annotation.VisibleForTesting
    internal fun requestReaderAudioFocusForTesting(): Boolean =
        audioManager?.let { requestReaderFocusNow(it) } ?: false

    @androidx.annotation.VisibleForTesting
    internal fun onReaderFocusChangeForTesting(change: Int) {
        readerFocusListener.onAudioFocusChange(change)
    }


    /** كلماتُ التنقل الشائعة التي يكرّر قارئ الشاشة نطقها عبر الواجهة
     *  (بند ب.txt 3.5-1) — تُخلَّق وتُخزَّن في كاش PCM عند الإقلاع فعلى
     *  بثّها الأول تُخرج من الذاكرة مباشرةً بلا قرص. مجموعتان صغيرتان
     *  (عربية/إنجليزية) فلا يستهلكان الكاش المحدود. */
    private val navigationWordsAr = listOf(
        "نعم", "لا", "فتح", "إلغاء", "التالي", "سابق"
    )
    private val navigationWordsEn = listOf(
        "yes", "no", "open", "cancel", "next", "back"
    )

    /** رقم الجيل التزايدي للطلبات — يمنع سباق onStop المتأخر
     *  (الجولة 50 - الأمر 3 البند 7). */
    private val requestGeneration = AtomicLong(0L)

    /** الرحلة اللاتزامنية للتخليق النشط مع رقم جيلها. */
    @Volatile private var activeJob: kotlinx.coroutines.Job? = null
    @Volatile private var activeJobGeneration: Long = 0L

    @androidx.annotation.VisibleForTesting
    internal fun getRequestGenerationForTesting(): AtomicLong =
        requestGeneration

    @androidx.annotation.VisibleForTesting
    internal fun setActiveJobForTesting(
        gen: Long, job: kotlinx.coroutines.Job?
    ) {
        activeJobGeneration = gen
        activeJob = job
    }

    @androidx.annotation.VisibleForTesting
    internal fun getActiveJobForTesting(): kotlinx.coroutines.Job? =
        activeJob

    @androidx.annotation.VisibleForTesting
    internal fun getActiveJobGenerationForTesting(): Long =
        activeJobGeneration

    /** بند 11: نص الجملة الجارية وUID صاحبها — أساس كشف الامتداد/التكرار. */
    @Volatile private var activeRawText: String = ""
    @Volatile private var activeCallingUid: Int = INVALID_CALLING_UID

    /** قفل حالة التأجيل: الطلب المعلّق ومؤقت الإيقاف المؤجَّل. */
    private val pendingLock = Any()
    private var pendingReplacement: QueuedSynthesisRequest? = null
    private var pendingStopJob: Job? = null
    private val stopRequestToken = AtomicLong(0L)

    @androidx.annotation.VisibleForTesting
    internal fun getPendingReplacementCountForTesting(): Int =
        synchronized(pendingLock) { if (pendingReplacement == null) 0 else 1 }

    @androidx.annotation.VisibleForTesting
    internal fun hasDeferredStopForTesting(): Boolean =
        synchronized(pendingLock) { pendingStopJob != null }

    /** عملية الإقلاع الخلفية (اكتشاف اللغات + تدفئة الكاش، بند ب.txt 3.5-1)
     *  — تُلغى فور ورود أول onSynthesizeText حتى لا تزاحم التخليقَ الحقيقي
     *  على منفّذ الكوروتين وموارد المحركات. */
    @Volatile private var warmupJob: kotlinx.coroutines.Job? = null

    /** عملية الاكتشاف الخلفية الجارية (بند 31). */
    @Volatile private var discoveryJob: kotlinx.coroutines.Job? = null

    /** وقت آخر محاولة إطلاق اكتشاف (بند 31). */
    @Volatile private var lastDiscoveryTriggerAttemptMs = 0L

    /** حارس تشغيل–واحد لاكتشاف اللغات الخلفي: يمنع تداخل
     *  [maybeRefreshDiscovery] من الإقلاع واستدعاءات القراءة المتزامنة
     *  أن تُنفّذ الاكتشافَ مرتين وتكتبا ذاكرة الكتالوج في وقتٍ واحد. */
    private val discoveryMutex = Mutex()

    /**
     * **بند 6.5:** مستقبل تثبيت/إزالة/تحديث الحزم — عندما يتغير
     * محرك TTS طرفٌ ثالث (تثبيت/إزالة/ترقية محرك نطق) يُبطَل
     * اكتشافُ اللغات الحالي فيُعاد بناؤه عند المطالبة التالية فوراً
     * بدل انتظار انقضاء فترة صلاحية الذاكرة الممتدة (ساعة) — كان
     * المحركُ المثبَّت حديثاً لا يظهر لمدة ساعة كاملة.
     * يُسجَّل ديناميكياً ليشمل الحزم قاطبةً (بث حزم النظام) ولا حاجةَ
     * لإعلانه في المانيفست (بثّ حزم غير مسموح إعلانُه منه على API 26+).
     */
    private val packageEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            if (action != Intent.ACTION_PACKAGE_ADDED &&
                action != Intent.ACTION_PACKAGE_REMOVED &&
                action != Intent.ACTION_PACKAGE_REPLACED
            ) {
                return
            }
            val pkg = intent.data?.schemeSpecificPart
                ?.takeIf { it.isNotBlank() }
                ?: return
            if (pkg == context.packageName) return
            if (action == Intent.ACTION_PACKAGE_REMOVED &&
                intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            ) {
                return
            }
            val catalogRef = if (::catalog.isInitialized) catalog else null
            val isTtsEngine = if (action == Intent.ACTION_PACKAGE_REMOVED) {
                VoiceCatalog.isKnownOrCachedEnginePackage(
                    context,
                    pkg,
                    catalogRef
                ) || EnginePicker.containsKnownSystemEngine(pkg)
            } else {
                EnginePicker.isTtsEnginePackage(context, pkg) ||
                    VoiceCatalog.isKnownOrCachedEnginePackage(
                        context,
                        pkg,
                        catalogRef
                    )
            }
            if (!isTtsEngine) return

            EnginePicker.invalidateCache()
            VoiceCatalog.invalidateEnginePackageCache(context, pkg, catalogRef)
            val targetCatalog = catalogRef ?: return
            targetCatalog.invalidateDiscovery()
            if (action == Intent.ACTION_PACKAGE_ADDED ||
                action == Intent.ACTION_PACKAGE_REPLACED
            ) {
                discoveryJob?.cancel()
                discoveryJob = serviceScope.launch(AppDispatchers.io) {
                    runCatching {
                        VoiceCatalog.discoverSingleEngineAndUpdateCatalog(
                            context = applicationContext,
                            enginePackage = pkg,
                            catalog = targetCatalog,
                            forceRefresh = true
                        )
                    }
                }
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun handlePackageBroadcastForTesting(
        context: Context,
        intent: Intent
    ) {
        packageEventsReceiver.onReceive(context, intent)
    }

    @Volatile
    internal var lastOnGetVoicesDurationNs: Long = 0L
        private set

    @Volatile
    internal var onGetVoicesCallCount: Int = 0
        private set

    internal var onGetVoicesLogPrinter: ((String) -> Unit)? = null

    @Volatile private var interruptedBySensor = false

    /** بند ٨: بصمة الإعدادات المؤثرة على تدفئة صوت الأرقام. يُقارَن عند كل
     *  إشعار تغيير فلا تُعاد التدفئة إلا إن تغيّر أحدها فعلاً. بما أن
     *  إشعار [SettingsChangeProvider] لا يحمل اسم المفتاح، نعتمد على
     *  مقارنة البصمة بدل قراءة اسم المفتاح. */
    @Volatile
    private var numberWarmSettingsSnapshot: String? = null

    /** بند ١٨: بصمة محركات التدفئة الأولية (مختارة لكل لغة/فئة + آخر
     *  المستخدمة) لإعادة التدفئة عند تغيير الإعدادات فقط. */
    @Volatile
    private var engineWarmSettingsSnapshot: String? = null

    /** حارس تشغيل–واحد: مهمة تدفئة واحدة معلّقة مهما تكرّر إشعار التغيير. */
    private val numberWarmInFlight = AtomicBoolean(false)
    private val engineWarmInFlight = AtomicBoolean(false)

    private fun currentNumberWarmSettingsSnapshot(): String = listOf(
        settings.getEngineForCategory(
            SettingsRepository.VOICE_CATEGORY_NUMBERS
        ),
        settings.getEngineForLanguage(LanguageCode.AR.tag),
        settings.getEngineForLanguage(LanguageCode.EN.tag),
        settings.getPreferredVoiceIdForCategory(
            SettingsRepository.VOICE_CATEGORY_NUMBERS
        ),
        settings.getVoiceForLanguage(LanguageCode.AR.tag),
        settings.getVoiceForLanguage(LanguageCode.EN.tag),
        settings.getSpeechRateForCategory(
            SettingsRepository.VOICE_CATEGORY_NUMBERS
        ).toString(),
        settings.getPitchForCategory(
            SettingsRepository.VOICE_CATEGORY_NUMBERS
        ).toString(),
        settings.getDefaultSpeechRate().toString(),
        settings.getDefaultPitch().toString(),
        settings.getDefaultVolume().toString()
    ).joinToString("\u001f")

    private fun currentEngineWarmSettingsSnapshot(): String =
        (settings.getAllConfiguredEnginePackagesForPrewarm() +
            settings.getLastUsedTtsEngines()).joinToString("\u001f")

    /** مراقب تغييرات الإعدادات: يعيد تدفئة صوت الأرقام ومحركات TTS المختارة
     *  عند تغيّر الإعدادات المؤثرة فقط (بند ٨+١٨). */
    private val settingsChangeObserver = object : ContentObserver(
        Handler(Looper.getMainLooper())
    ) {
        override fun onChange(selfChange: Boolean) {
            val freshNumber = currentNumberWarmSettingsSnapshot()
            val numberChanged = freshNumber != numberWarmSettingsSnapshot
            val freshEngine = currentEngineWarmSettingsSnapshot()
            val engineChanged = freshEngine != engineWarmSettingsSnapshot
            if (!numberChanged && !engineChanged) return
            if (numberChanged) numberWarmSettingsSnapshot = freshNumber
            if (engineChanged) engineWarmSettingsSnapshot = freshEngine

            val shouldWarmNumbers = numberChanged &&
                numberWarmInFlight.compareAndSet(false, true)
            val shouldWarmEngines = engineChanged &&
                engineWarmInFlight.compareAndSet(false, true)
            if (!shouldWarmNumbers && !shouldWarmEngines) return

            warmupJob?.cancel()
            discoveryJob?.cancel()
            VoiceCatalog.cancelActiveDiscovery()
            warmupJob = serviceScope.launch(AppDispatchers.io) {
                try {
                    delay(NUMBER_WARM_DEBOUNCE_MS)
                    if (shouldWarmEngines) {
                        try {
                            prewarmConfiguredEngines()
                        } finally {
                            engineWarmInFlight.set(false)
                        }
                    }
                    if (shouldWarmNumbers) {
                        try {
                            warmNumberVoiceCache()
                        } finally {
                            numberWarmInFlight.set(false)
                        }
                    }
                } catch (e: CancellationException) {
                    engineWarmInFlight.set(false)
                    numberWarmInFlight.set(false)
                    throw e
                } catch (t: Throwable) {
                    Log.w(
                        TAG,
                        "تدفئة الخلفية بعد تغيير الإعدادات فشلت",
                        t
                    )
                } finally {
                    if (shouldWarmEngines) engineWarmInFlight.set(false)
                    if (shouldWarmNumbers) numberWarmInFlight.set(false)
                }
            }
        }
    }

    /** **بند 8:** رصد الإسكات الفوري (هز/تقارب) أثناء دورة التخليق في مسار
     *  قارئ الشاشة (TalkBack عبر هذه الخدمة). كان الربط محصوراً في دورة
     *  إعلانات التطبيق (AnnouncementSpeaker) فلا يتوقف نطقُ TalkBack على
     *  الهزّ/التقارب — الآن نفسُ الصف [InterruptionSensors] المفعل بالإعدادات
     *  يرصد الرحلةَ الجارية ويلغيها بأمان. معطّل افتراضياً حتى يُفعِّل
     *  المستخدم أحد المفتاحين في الإعدادات (لا يسجّل شيئاً عند التعطيل). */
    @Volatile private var interruptionSensors: InterruptionSensors? = null

    @Volatile
    private var currentLanguage = arrayOf(LanguageCode.AR.tag, "", "")

    override fun onCreate() {
        settings = testSettingsFactory?.invoke(applicationContext)
            ?: SettingsRepository.create(applicationContext)
        settingsSnapshot = SettingsSnapshot.from(settings)
        snapshotInitialized = true
        VisibleLanguages.update(
            settingsSnapshot.languageFilterEnabled,
            settingsSnapshot.languageFilterSet
        )
        VisibleEngines.update(
            settingsSnapshot.engineFilterEnabled,
            settingsSnapshot.engineFilterSet
        )
        settings.registerOnSharedPreferenceChangeListener(
            preferenceChangeListener
        )
        EngineHostClient.setContext(applicationContext)
        EngineHostClient.prewarmAllEmbeddedBindingsAsync(applicationContext)
        VoiceResolutionPolicy.init(applicationContext)

        val providers = listOf(
            SystemVoiceProvider(applicationContext, settings),
            EmbeddedProviders.vocalizer(applicationContext),
            EmbeddedProviders.microsoft(applicationContext),
            EmbeddedProviders.acapela(applicationContext),
        )
        catalog = VoiceCatalog(providers)
        requestHandler = SynthesisRequestHandler(catalog, settings)
        numberWarmSettingsSnapshot = currentNumberWarmSettingsSnapshot()
        engineWarmSettingsSnapshot = currentEngineWarmSettingsSnapshot()

        // تدفئة محركات TTS المختارة فعلاً على الخلفية (بند ٨): أول ربط
        // TextToSpeech يكلف 150–800ms لدى بعض المحركات — نربط المحركات
        // التي تُشير إليها الإعدادات لا كلَّ مثبَّت، فيأتي النطقُ على
        // مثيلٍ دافئ من المسبح مباشرةً بلا إهدار ذاكرة على محركاتٍ
        // لم يخترها المستخدم.
        systemVoiceProvider = providers
            .filterIsInstance<SystemVoiceProvider>()
            .firstOrNull()
        systemVoiceProvider?.let { system ->
            runCatching {
                system.prewarmEngines(configuredEnginePackages())
            }
        }

        // اكتشاف اللغات وتدفئة كاش كلمات التنقل على الخلفية (بند ب.txt
        // 3.5-1): استدعاءٌ واحدٌ مؤمَّن يحفظ حد ar/en المضمون عند أي تعذّر،
        // ثم تُخلَّق كلماتُ التنقل عبر المسار الكامل فيُخزَّن نطقُها مسبقاً
        // ويُبثّ من الذاكرة عند أول مطالبة. يُسند الرابط إلى [warmupJob]
        // ليُلغى فور ورود طلب تخليق حقيقي فلا يُزاحم النطق على المحركات.
        warmupJob = serviceScope.launch {
            try {
                // بناء القاموس/المعالج الكسول هنا على IO: فإن وصل طلب
                // حقيقي أثناء البناء أُلغيت التدفئة وبناه الطلب بنفسه.
                runCatching { textProcessor }
                prebuildDictionaryMatcher()
                maybeRefreshDiscovery()
                prewarmEmbeddedHostIfNeeded()
                warmNavigationCache()
                warmNumberVoiceCache()
            } catch (t: Throwable) {
                Log.w(TAG, "اكتشاف اللغات وتدفئة الكاش الخلفي فشلا", t)
            }
        }

        // ملفوف بحمايات حتى لا تنهار الخدمة عند أي خطأ تهيئة — لو انهارت هنا
        // يرفض نظام سامسونج المحرك برسالة "يستمر التطبيق في التوقف".
        try {
            super.onCreate()
        } catch (t: Throwable) {
            Log.e(TAG, "super.onCreate() threw", t)
        }
        ensureQueueConsumerStarted()
        if (CrashGuard.checkOnStartup(applicationContext)) {
            val announcement = getString(
                com.aymankhattab.nateq.core.audio.R.string
                    .emergency_voice_mode_announcement
            )
            com.aymankhattab.nateq.core.audio.announcement.AnnouncementSpeaker
                .getInstance(applicationContext).speak(
                    announcement,
                    Locale.forLanguageTag("ar"),
                    1.0f,
                    1.0f,
                    1.0f
                )
        }
        // رصد الإسكات الفوري (هز/تقارب): يُسجَّل أثناء دورة النطق النشط
        // فقط في onSynthesizeText حفظاً للبطارية ويُلغى فور انتهائها.

        // **بند 6.5:** تسجيل مستقبل الحزم بعد اكتمال شبكة الخدمة —
        // يستقبل بثّ تثبيت/إزالة/تحديث أي حزمة (محركات TTS أساساً)
        // فيُبطل اكتشافَ اللغات ويعيد بناؤه فور المطالبة التالية.
        // عَلَم RECEIVER_EXPORTED مطلوب (بثّ حزم النظام) على API 33+.
        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(
            this, packageEventsReceiver, packageFilter,
            ContextCompat.RECEIVER_EXPORTED
        )
        ContextCompat.registerReceiver(
            this,
            dictionaryChangedReceiver,
            IntentFilter(PronunciationDictionary.ACTION_DICTIONARY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        runCatching {
            contentResolver.registerContentObserver(
                SettingsChangeProvider.uri(), false, settingsChangeObserver
            )
        }
    }

    override fun onDestroy() {
        // إلغاء كل العمليات اللاتزامنية المعلّقة للخدمة حتى لا تتسرب مع عمر
        // عملية المحرك، ثم إغلاق الطابور والنطق الجاري إن وُجد.
        queueShuttingDown.set(true)
        requestGeneration.incrementAndGet()
        synthesisRequestQueue.clear()
        synthesisRequestQueue.offer(QueuedSynthesisRequest.POISON_PILL)
        activeJob?.cancel()
        cancelDeferredStop()
        completeDroppedRequests(clearPendingReplacement())
        if (::settings.isInitialized) {
            runCatching {
                settings.unregisterOnSharedPreferenceChangeListener(
                    preferenceChangeListener
                )
            }
        }
        runCatching {
            contentResolver.unregisterContentObserver(settingsChangeObserver)
        }
        warmupJob?.cancel()
        discoveryJob?.cancel()
        VoiceCatalog.cancelActiveDiscovery()
        VoiceReadinessCoordinator.onSpeechCompleted()
        serviceScope.cancel()
        synthesisScope.cancel()
        queueExecutor.shutdownNow()
        synthesisExecutor.shutdownNow()
        abandonReaderAudioFocus()
        audioEffectManager.releaseAll()
        // إلغاء تسجيل مستشعرات الهز/التقارب كي لا تبقى مرصودةً بعد تدمير
        // الخدمة (تسجيلها في onCreate يليه إلغاؤه هنا — بند 8).
        stopInterruptionMonitoring()
        // إلغاء مستقبل الحزم (بند 6.5) — لا يبقى مستمعاً بعد تدمير
        // الخدمة فيتجمع بثّاتُ تثبيت/إزالة الحزم على كائن مردود.
        runCatching { unregisterReceiver(packageEventsReceiver) }
        runCatching { unregisterReceiver(dictionaryChangedReceiver) }
        // إغلاق موارد المزوّدين (TextToSpeech المربوط بالمحرك الخارجي + مراقب
        // الإنترنت + منفّذ الخلفية) كي لا تبقى روابط Binder IPC معلقة بعد
        // تدمير الخدمة — حارس isInitialized لمسارات التدمير
        // المبكر قبل onCreate.
        if (::catalog.isInitialized) catalog.shutdown()
        // ع٢٩-2 (5): إغلاق نسخ المزوّدات المدمجة المشتركة وإلغاء
        // مراجعها في السجل — فلا تبقى نسخة أصلية حيّة بعد تدمير
        // الخدمة، وتعاد الإنشاء لاحقاً من إنشاءٍ حيٍّ عند الحاجة.
        EmbeddedProviders.shutdownAll()
        VoiceResolutionPolicy.shutdownSystemProvider()
        runCatching { sharedCallbackDispatcher.close() }
        try {
            super.onDestroy()
        } catch (t: Throwable) {
            Log.w(TAG, "super.onDestroy() threw", t)
        }
    }

    override fun onIsLanguageAvailable(
        lang: String?,
        country: String?,
        variant: String?
    ): Int {
        Log.d(TAG,
            "onIsLanguageAvailable() lang=$lang" +
            " country=$country variant=$variant")
        if (!catalog.hasDiscoveredData()) {
            VoiceCatalog.loadCachedDiscoverySync(
                applicationContext,
                catalog,
                DISCOVERY_TTL_MS
            )
        }
        if (lang.isNullOrBlank()) return TextToSpeech.LANG_NOT_SUPPORTED

        val normLang = normalizeLanguageCode(lang)
        if (!VisibleLanguages.isVisible(normLang) ||
            !catalog.isLanguageVisible(normLang)
        ) {
            return TextToSpeech.LANG_NOT_SUPPORTED
        }
        val normCountry = normalizeCountryCode(country)
        val locales = catalog.supportedLocales()

        // تطابق تام لأي لغة تدعمها الأصوات الفعلية (بعد تطبيع الكود)
        if (locales.any { it.language == normLang }) {
            return if (normCountry != null
                && locales.any {
                    it.language == normLang && it.country == normCountry
                }
            ) {
                TextToSpeech.LANG_COUNTRY_AVAILABLE
            } else {
                TextToSpeech.LANG_AVAILABLE
            }
        }
        return TextToSpeech.LANG_NOT_SUPPORTED
    }

    @androidx.annotation.VisibleForTesting
    internal fun queryLanguageAvailabilityForTesting(
        lang: String?,
        country: String?,
        variant: String?
    ): Int = onIsLanguageAvailable(lang, country, variant)

    override fun onGetLanguage(): Array<String> {
        val curr = currentLanguage
        if (curr.isNotEmpty() && !VisibleLanguages.isVisible(curr[0])) {
            val visible = VisibleLanguages.visibleSet()
            val arVisible = VisibleLanguages.isVisible(LanguageCode.AR.tag)
            val fallback = if (arVisible) {
                LanguageCode.AR.tag
            } else if (visible.isNotEmpty()) {
                visible.first()
            } else {
                LanguageCode.AR.tag
            }
            return arrayOf(fallback, "", "")
        }
        return curr
    }

    override fun onLoadLanguage(
        lang: String?,
        country: String?,
        variant: String?
    ): Int {
        Log.d(TAG,
            "onLoadLanguage() lang=$lang" +
            " country=$country variant=$variant")
        if (lang.isNullOrBlank()) return TextToSpeech.LANG_NOT_SUPPORTED
        val normLang = normalizeLanguageCode(lang)
        if (!VisibleLanguages.isVisible(normLang) ||
            !catalog.isLanguageVisible(normLang)
        ) {
            return TextToSpeech.LANG_NOT_SUPPORTED
        }
        val normCountry = normalizeCountryCode(country)
        val result = onIsLanguageAvailable(normLang, normCountry, variant)
        if (result != TextToSpeech.LANG_NOT_SUPPORTED) {
            currentLanguage = arrayOf(
                normLang,
                normCountry ?: "",
                variant ?: ""
            )
        }
        return result
    }

    /**
     * يطبّع كود اللغة من ISO-3 (ara, eng) إلى ISO-2 (ar, en).
     * موحّد في [LocaleUtils.normalizeLanguageCode].
     */
    private fun normalizeLanguageCode(code: String?): String =
        LocaleUtils.normalizeLanguageCode(code)

    /**
     * يطبّع كود البلد من ISO-3 (EGY, USA) إلى ISO-2 (EG, US).
     * موحّد في [LocaleUtils.normalizeCountryCode].
     */
    private fun normalizeCountryCode(code: String?): String? =
        LocaleUtils.normalizeCountryCode(code)

    // =====================================================
    //  الأصوات (Voices) — المصدر الوحيد لقائمة
    //  "تعيين الصوت الخاص بلغة النص المنطوق" في إعدادات TTS.
    //  بدون هذه الدوال يُعيد TextToSpeechService الأب قائمة فارغة.
    // =====================================================

    override fun onGetVoices(): MutableList<Voice> {
        val startNs = System.nanoTime()
        Log.d(TAG, "onGetVoices() CALLED")
        if (!catalog.hasDiscoveredData()) {
            VoiceCatalog.loadCachedDiscoverySync(
                applicationContext,
                catalog,
                DISCOVERY_TTL_MS
            )
        }
        val voices = catalog.supportedVoices().filter { voice ->
            val lang = voice.locale?.language.orEmpty()
            VisibleLanguages.isVisible(lang) &&
                catalog.isLanguageVisible(lang)
        }
        val result = voices.toMutableList()
        val elapsedNs = System.nanoTime() - startNs
        lastOnGetVoicesDurationNs = elapsedNs
        val callNum = ++onGetVoicesCallCount
        val elapsedMs = elapsedNs / 1_000_000.0
        val timingLine = String.format(
            java.util.Locale.US,
            "[onGetVoicesTiming] call=#%d durationMs=%.3f (%d ns) voices=%d",
            callNum,
            elapsedMs,
            elapsedNs,
            result.size
        )
        Log.i(TAG, timingLine)
        if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
            println(timingLine)
        }
        onGetVoicesLogPrinter?.invoke(timingLine)
        Log.d(TAG,
            "onGetVoices() returning ${result.size} voices:" +
            " ${result.map { it.name }}")
        return result
    }

    override fun onIsValidVoiceName(voiceName: String?): Int {
        Log.d(TAG, "onIsValidVoiceName() voiceName=$voiceName")
        if (voiceName == null) return TextToSpeech.ERROR
        val voiceLang = VoiceResolutionPolicy.languageOfVoiceId(voiceName)
        if (voiceLang != null) {
            if (!VisibleLanguages.isVisible(voiceLang) ||
                !catalog.isLanguageVisible(voiceLang)
            ) {
                return TextToSpeech.ERROR
            }
        }
        val inCatalog = catalog.supportedVoices().any { it.name == voiceName }
        val inContract = VoiceIdContract.declaredVoiceNames().any {
            it.equals(voiceName, ignoreCase = true)
        }
        return if (inCatalog || inContract) {
            TextToSpeech.SUCCESS
        } else {
            TextToSpeech.ERROR
        }
    }

    override fun onLoadVoice(voiceName: String?): Int {
        Log.d(TAG, "onLoadVoice() voiceName=$voiceName")
        if (voiceName == null) return TextToSpeech.ERROR
        @Suppress("UNUSED_VARIABLE")
        val voice = catalog.supportedVoices().find {
            it.name == voiceName
        } ?: VoiceIdContract.declaredVoiceNames().find {
            it.equals(voiceName, ignoreCase = true)
        }
            ?: return TextToSpeech.ERROR
        // مستقبلاً: أبلّغ SystemVoiceProvider بالصوت المحمّل حالياً
        return TextToSpeech.SUCCESS
    }

    override fun onGetDefaultVoiceNameFor(
        @Suppress("UNUSED_PARAMETER") lang: String?,
        @Suppress("UNUSED_PARAMETER") country: String?,
        @Suppress("UNUSED_PARAMETER") variant: String?
    ): String? {
        val normLang = normalizeLanguageCode(lang).ifBlank {
            LanguageCode.AR.tag
        }
        if (!VisibleLanguages.isVisible(normLang) ||
            !catalog.isLanguageVisible(normLang)
        ) {
            return null
        }
        val preferred = runCatching {
            settings.getPreferredVoiceId(normLang)
        }.getOrNull()?.takeIf { it.isNotBlank() }
        val validCatalogVoice = catalog.supportedVoices().find {
            it.name == preferred
        }?.name
        val name = validCatalogVoice
            ?: catalog.defaultVoiceNameForLanguage(normLang)
            ?: VoiceIdContract.createId(normLang)
        Log.d(TAG,
            "onGetDefaultVoiceNameFor() lang=$lang" +
            " -> norm=$normLang -> $name")
        return name
    }

    private fun drainQueuedRequests(deliverDoneForSensor: Boolean) {
        val drained = ArrayList<QueuedSynthesisRequest>()
        synthesisRequestQueue.drainTo(drained)
        for (item in drained) {
            if (item.isPoisonPill) continue
            if (deliverDoneForSensor) {
                runCatching {
                    item.callback?.start(EMPTY_TEXT_SAMPLE_RATE, PCM_16BIT, 1)
                    item.callback?.done()
                }
            }
        }
    }

    override fun onStop() {
        // بند 11: عند تفعيل «إكمال الجملة قبل الجملة الجديدة» لا يُقطع
        // النطق الجاري فوراً؛ يُؤجَّل الإيقاف نافذة تجميع قصيرة فإن جاء
        // طلب جديد خلالها أُلغي الإيقاف وأُكملت الجملة. انقضاء النافذة
        // بلا طلب جديد = إيقاف صريح فعلي. الإعداد المعطّل يُبقي السلوك
        // القديم حرفياً (إيقاف فوري).
        interruptedBySensor = false
        if (isCompleteSentenceEnabled() && hasActiveSpeech()) {
            scheduleDeferredStop()
            return
        }
        cancelDeferredStop()
        performImmediateStop(deliverDoneForSensor = false)
        completeDroppedRequests(clearPendingReplacement())
    }

    /** هل «إكمال الجملة قبل الجملة الجديدة» مفعّل؟ (افتراضياً نعم). */
    private fun isCompleteSentenceEnabled(): Boolean {
        if (!::settings.isInitialized) return false
        return runCatching {
            settings.isCompleteSentenceBeforeNewEnabled()
        }.getOrDefault(false)
    }

    private fun hasActiveSpeech(): Boolean = activeJob != null

    /** الإيقاف الفعلي: يبطل الدورة الجارية ويفرّغ ما ينتظر في الطابور. */
    private fun performImmediateStop(deliverDoneForSensor: Boolean) {
        val newGen = requestGeneration.incrementAndGet()
        drainQueuedRequests(deliverDoneForSensor)
        if (activeJobGeneration < newGen) {
            activeJob?.cancel()
        }
    }

    /** جدولة إيقاف مؤجَّل بعد [SentenceCompletionPolicy.DEBOUNCE_MS]. */
    private fun scheduleDeferredStop() {
        val token = stopRequestToken.incrementAndGet()
        synchronized(pendingLock) {
            pendingStopJob?.cancel()
            pendingStopJob = serviceScope.launch {
                delay(sentenceCompletionDebounceMs())
                val dropped = synchronized(pendingLock) {
                    if (stopRequestToken.get() != token) {
                        return@launch
                    }
                    pendingStopJob = null
                    performImmediateStop(deliverDoneForSensor = false)
                    val pending = pendingReplacement
                    pendingReplacement = null
                    pending
                }
                completeDroppedRequests(listOfNotNull(dropped))
            }
        }
    }

    /** إلغاء أي إيقاف مؤجَّل (طلب جديد وصل أو إيقاف فوري صريح). */
    private fun cancelDeferredStop() {
        stopRequestToken.incrementAndGet()
        synchronized(pendingLock) {
            pendingStopJob?.cancel()
            pendingStopJob = null
        }
    }

    /**
     * يستهلك إيقافاً مؤجَّلاً إن وُجد ويردّ: هل كان هناك إيقاف مُؤجَّل؟
     * يُستدعى عند وصول طلب جديد فيُبطل الإيقاف ويُبقي الجملة الجارية.
     */
    private fun consumeDeferredStop(): Boolean {
        val hadPending = synchronized(pendingLock) {
            val had = pendingStopJob != null
            pendingStopJob?.cancel()
            pendingStopJob = null
            had
        }
        if (hadPending) stopRequestToken.incrementAndGet()
        return hadPending
    }

    /**
     * بند 11: طلب وصل أثناء جملة جارية بعد إيقاف مُؤجَّل — يُحفظ ليُنطق
     * بعد اكتمال الجارية (استبدال الأقدم لا تكديسه)، ويُدمج الامتداد
     * الحرفي فيُنطق الجزء الجديد فقط.
     */
    private fun attachPendingReplacement(item: QueuedSynthesisRequest) {
        val prepared = prepareForContinuation(item)
        if (prepared == null) {
            completeDroppedRequests(listOf(item))
            return
        }
        val dropped = ArrayList<QueuedSynthesisRequest>()
        synchronized(pendingLock) {
            pendingReplacement?.let { dropped.add(it) }
            pendingReplacement = prepared
        }
        completeDroppedRequests(dropped)
        promotePendingIfIdle()
    }

    /**
     * يكشف التكرار الحرفي (يُسقط الطلب) والامتداد (يُبقي الجزء الجديد
     * فقط). إن اختلف المتصل أو لم يكن امتداداً يُعاد الطلب كما هو.
     */
    private fun prepareForContinuation(
        item: QueuedSynthesisRequest
    ): QueuedSynthesisRequest? {
        val active = activeRawText
        if (active.isBlank() || !sameCaller(item.callingUid)) return item
        if (SentenceCompletionPolicy.isDuplicate(active, item.rawText)) {
            return null
        }
        if (!SentenceCompletionPolicy.isExtension(active, item.rawText)) {
            return item
        }
        val remainder = SentenceCompletionPolicy.extensionRemainder(
            active,
            item.rawText
        )
        if (remainder.isBlank()) return null
        return item.copy(rawText = remainder)
    }

    /** هل الطلب من نفس تطبيق الجملة الجارية؟ (UID غير معروف = تقبّل). */
    private fun sameCaller(uid: Int): Boolean =
        activeCallingUid == INVALID_CALLING_UID ||
            uid == INVALID_CALLING_UID ||
            uid == activeCallingUid

    private fun clearPendingReplacement(): List<QueuedSynthesisRequest> {
        val pending = synchronized(pendingLock) {
            val current = pendingReplacement
            pendingReplacement = null
            current
        }
        return listOfNotNull(pending)
    }

    /** إنهاء callbacks الطلبات المُسقَطة كي لا تتعطل عملاء QUEUE_ADD. */
    private fun completeDroppedRequests(
        items: List<QueuedSynthesisRequest>
    ) {
        for (item in items) {
            if (item.isPoisonPill) continue
            runCatching {
                item.callback?.start(EMPTY_TEXT_SAMPLE_RATE, PCM_16BIT, 1)
                item.callback?.done()
            }
        }
    }

    private fun promotePendingIfIdle() {
        if (hasActiveSpeech()) return
        promotePendingReplacement()
    }

    /** نقل الطلب المعلّق إلى الطابور بعد اكتمال الجملة الجارية. */
    private fun promotePendingReplacement() {
        val pending = synchronized(pendingLock) {
            val current = pendingReplacement
            pendingReplacement = null
            current
        } ?: return
        if (pending.generation < requestGeneration.get()) {
            completeDroppedRequests(listOf(pending))
            return
        }
        if (!synthesisRequestQueue.offer(pending)) {
            completeDroppedRequests(listOf(pending))
        }
    }

    /** رصد الهز/التقارب أثناء رحلة التخليق: يُسجَّل أثناء النطق النشط فقط
     *  لتوفير البطارية، ويُلغى فور انتهاء الرحلة. */
    private fun startInterruptionMonitoring() {
        if (interruptionSensors == null) {
            interruptionSensors = InterruptionSensors(
                shakeEnabled = {
                    if (snapshotInitialized) {
                        settingsSnapshot.shakeToStopEnabled
                    } else if (::settings.isInitialized) {
                        runCatching { settings.isShakeToStopEnabled() }
                            .getOrDefault(false)
                    } else {
                        false
                    }
                },
                proximityEnabled = {
                    if (snapshotInitialized) {
                        settingsSnapshot.proximitySilenceEnabled
                    } else if (::settings.isInitialized) {
                        runCatching { settings.isProximitySilenceEnabled() }
                            .getOrDefault(false)
                    } else {
                        false
                    }
                },
                onInterrupt = { interruptSynthesis() }
            )
        }
        interruptionSensors?.start(applicationContext)
    }


    /** إيقاف رصد الهز/التقارب فور انتهاء رحلة التخليق أو عند onDestroy. */
    private fun stopInterruptionMonitoring() {
        interruptionSensors?.stop()
        interruptionSensors = null
    }

    /** **بند 8 — المعالجة الفورية لتنبيه المستشعر (هزة/تقارب) أثناء نطق
     *  قارئ الشاشة:** نفس عقد الإيقاف الصريح ([onStop]) — نرفع [stopping]
     *  ثم نلغي الرحلة الجارية؛ الكوروتين يلتقط الإلغاء فيُغلق callback بأمان
     *  (بند 2.3) دون خطأٍ زائف لأن النظام يعرف أنه أُوقف عمداً، ويبقى طابور
     *  TalkBack سليماً ليكمل الطلب التالي. */
    private fun interruptSynthesis() {
        interruptedBySensor = true
        cancelDeferredStop()
        completeDroppedRequests(clearPendingReplacement())
        val newGen = requestGeneration.incrementAndGet()
        drainQueuedRequests(deliverDoneForSensor = true)
        if (activeJobGeneration < newGen) {
            activeJob?.cancel()
        }
    }

    override fun onSynthesizeText(
        request: SynthesisRequest?,
        callback: SynthesisCallback?
    ) {
        if (request == null || callback == null) return
        val incomingText = request.charSequenceText?.toString()
            ?: legacyRequestText(request)
        if (incomingText.isNullOrBlank()) {
            runCatching {
                callback.start(
                    EMPTY_TEXT_SAMPLE_RATE,
                    PCM_16BIT,
                    1
                )
                callback.done()
            }
            return
        }
        val callingUid = runCatching { Binder.getCallingUid() }
            .getOrDefault(INVALID_CALLING_UID)
        // بند 11: إن سبق هذا الطلب onStop مؤجَّل (تبدّل تركيز/طلب جديد)
        // يُلغى الإيقاف ويُحفظ الطلب لينطق بعد اكتمال الجملة الجارية بدل
        // قطعها. بدون إيقاف مؤجَّل (QUEUE_ADD) يبقى التسلسل الطبيعي كما هو.
        val deferredStopConsumed = isCompleteSentenceEnabled() &&
            consumeDeferredStop()
        ensureQueueConsumerStarted()
        val queued = QueuedSynthesisRequest(
            generation = requestGeneration.get(),
            rawText = incomingText,
            language = request.language,
            country = request.country,
            speechRate = request.speechRate,
            voiceName = request.voiceName?.takeIf { it.isNotBlank() },
            audioSessionId = request.params?.getInt(
                TextToSpeech.Engine.KEY_PARAM_SESSION_ID,
                0
            ) ?: 0,
            effectCategory = request.params?.getString(
                AudioEffectManager.PARAM_CATEGORY
            ).orEmpty(),
            enqueuedUptimeMs = monotonicNowMs(),
            callback = callback,
            callingUid = callingUid
        )
        if (deferredStopConsumed) {
            if (hasActiveSpeech()) {
                attachPendingReplacement(queued)
                return
            }
            completeDroppedRequests(clearPendingReplacement())
        }
        if (!synthesisRequestQueue.offer(queued)) {
            Log.w(TAG, "onSynthesizeText() queue rejected request")
            runCatching { callback.error(TextToSpeech.ERROR_SERVICE) }
        }
    }

    /** حلقة مستهلك الطابور الوحيد: تسحب الطلبات بالتسلسل وتعالج كل
     *  جملة على حدة دون حجب خيط Binder أو تداخل جملتين. */
    private fun runSynthesisQueueLoop() {
        while (
            !queueShuttingDown.get() &&
            !Thread.currentThread().isInterrupted
        ) {
            val item = try {
                synthesisRequestQueue.take()
            } catch (_: InterruptedException) {
                break
            }
            if (item.isPoisonPill || queueShuttingDown.get()) {
                break
            }
            if (item.generation < requestGeneration.get()) {
                Log.d(
                    TAG,
                    "queue skipped stopped item gen=${item.generation}"
                )
                promotePendingReplacement()
                continue
            }
            try {
                processQueuedSynthesisRequest(item)
            } catch (t: Throwable) {
                Log.e(TAG, "Unhandled error in synthesis queue item", t)
            } finally {
                promotePendingReplacement()
            }
        }
    }

    private fun processQueuedSynthesisRequest(item: QueuedSynthesisRequest) {
        val callback = item.callback ?: return
        val myGen = item.generation
        if (myGen < requestGeneration.get()) return
        // طلبُ تخليقٍ حقيقيّ بدأ — ألغِ التدفئة الخلفية الجارية حتى
        // تتفرغ منافذُها لهذا النطق ولا تزاحمه على المحركات/المسبح.
        warmupJob?.cancel()
        discoveryJob?.cancel()
        VoiceCatalog.cancelActiveDiscovery()
        val speechToken = VoiceReadinessCoordinator.onSpeechRequested()
        val rawText = item.rawText
        activeRawText = rawText
        activeCallingUid = item.callingUid
        Log.d(
            TAG,
            "onSynthesizeText() worker len=${rawText.length}" +
                " lang=${item.language}"
        )

        val normLanguage = normalizeLanguageCode(item.language)
        val normCountry = normalizeCountryCode(item.country)
        val languageTag = Locale.forLanguageTag(
            if (normCountry.isNullOrEmpty()) {
                normLanguage
            } else {
                "$normLanguage-$normCountry"
            }
        ).toLanguageTag()

        interruptedBySensor = false
        // بند 14: نطلب تركيز القراءة (GAIN) قبل بدء التخليق — يقطع
        // الإعلانَ الجاري ويضمن ألا يتراكب معه صوتُنا.
        runBlocking { ensureReaderAudioFocus() }

        val snapAtEntry = settingsSnapshot
        if (snapAtEntry.shakeToStopEnabled ||
            snapAtEntry.proximitySilenceEnabled
        ) {
            startInterruptionMonitoring()
        }

        val audioSessionId = item.audioSessionId
        val reqVoiceName = item.voiceName
        val effectCategory = item.effectCategory
        val queueEnqueuedUptime = item.enqueuedUptimeMs
        val queueWaitDurationMs = AtomicLong(0L)
        val startUptime = monotonicNowMs()
        val lastProgressAt = AtomicLong(startUptime)
        val lastPieceDurationMs = AtomicLong(0L)
        val ttfbMs = AtomicLong(0L)
        val preprocessDurationMs = AtomicLong(0L)
        val planningDurationMs = AtomicLong(0L)
        val computedUnitCount = AtomicInteger(1)
        val cycleInvalidated = AtomicBoolean(false)
        val segmentMetrics =
            Collections.synchronizedList(
                ArrayList<SpeechLatencyTracker.SegmentMetric>()
            )
        // خيط نداءات موحد مملوك للخدمة (لا خيط جديد لكل طلب).
        val callbackDispatcher = sharedCallbackDispatcher
        val monitoredCallback = MonitoredSynthesisCallback(
            callback,
            { bytes ->
                if (
                    cycleInvalidated.get() ||
                    myGen < requestGeneration.get()
                ) {
                    return@MonitoredSynthesisCallback
                }
                val progressNow = monotonicNowMs()
                lastProgressAt.set(progressNow)
                if (bytes > 0) {
                    val dur = (bytes * 1000L) / 44100L
                    lastPieceDurationMs.set(dur)
                    ttfbMs.compareAndSet(0L, progressNow - startUptime)
                }
            },
            {
                cycleInvalidated.get() ||
                    myGen < requestGeneration.get()
            }
        )
        monitoredCallback.attachDispatcher(callbackDispatcher)
        val timeoutHolder = AtomicLong(synthesisTimeoutMs(rawText.length))
        val job = synthesisScope.launch(start = CoroutineStart.LAZY) {
            val executionStart = monotonicNowMs()
            queueWaitDurationMs.set(
                (executionStart - queueEnqueuedUptime).coerceAtLeast(0L)
            )
            try {
                val snap = settingsSnapshot
                val expansionLevel = snap.audioExpansionLevel
                audioEffectManager.setReverbEnabled(snap.audioReverbEnabled)
                audioEffectManager.setDisabledCategories(
                    snap.audioEffectsDisabledCategories
                )
                val appProfilesOn = snap.appProfilesEnabled
                val contactVoicesOn = snap.contactVoicesEnabled

                val targetPkg = if (appProfilesOn) {
                    AccessibilityBridge.resolveForegroundPackage()
                } else null

                val senderHint = if (contactVoicesOn) {
                    AccessibilityBridge.currentSenderHint()
                } else null

                val activeAppVoice = if (appProfilesOn || contactVoicesOn) {
                    resolveActiveAppVoice(
                        effectCategory = effectCategory,
                        targetPackage = targetPkg,
                        senderName = senderHint
                    )
                } else null
                val diagReason = when {
                    effectCategory.isNotEmpty() ->
                        "الفئة غير فارغة ($effectCategory)"
                    !appProfilesOn && !contactVoicesOn ->
                        "الفئة غير فارغة ($effectCategory)"
                    !appProfilesOn && !contactVoicesOn ->
                        "الميزة مغلقة"
                    targetPkg.isNullOrBlank() && senderHint.isNullOrBlank() ->
                        "لا توجد حزمة أو مرسل"
                    activeAppVoice == null ->
                        "لا يوجد ملف للحزمة $targetPkg أو المرسل $senderHint"
                    else ->
                        "مطبّق: محرك=${activeAppVoice.engine}, " +
                            "صوت=${activeAppVoice.voiceId}"
                }
                Log.i(
                    "NateqTtsService",
                    "TTS utterance voice: pkg=$targetPkg, " +
                        "sender=$senderHint, $diagReason"
                )
                // الاستدعاءُ بلا شرطِ مستوى: الصدى قد يكون مفعّلاً
                // والاتساع مُطفأً (فصلٌ تامّ بين المفتاحين).
                if (audioSessionId > 0) {
                    audioEffectManager.attach(
                        audioSessionId,
                        expansionLevel,
                        effectCategory
                    )
                }
                // **بند 17 — النصوص المختلطة واللغات:**
                // 1) تقسيم النص المختلط الكتابات (عربي/إنجليزي/غيرها)
        //    إلى مقاطع
                //    لغوية يُنطق كلٌّ منها بمحركه وصوته المخصصين وصفوفِ لغته؛
                // 2) حوار اللغات يعرض كل اللغات المكتشفة لا ar/en فقط (البنية
                //    السفلية جاهزة فعلاً للغات غير محدودة)؛
                // 3) غياب صوتٍ للغة يتراجع تلقائياً للصوت الافتراضي للجهاز بدل
                //    قطع النطق كلياً عبر callback.error().
                // **بند 2.2:** charSequenceText قد يكون null (طلبات قديمة/
                // فارغة) فكان toString() المباشر يرمي NPE ويسقط التخليق —
                // الاستدعاء الآمن يرد النص الفارغ بدل الانهيار.
                if (rawText.isBlank()) {
                    monitoredCallback.start(
                        EMPTY_TEXT_SAMPLE_RATE, PCM_16BIT, 1
                    )
                    monitoredCallback.done()
                    return@launch
                }
                // ع٢٩-12: توسيع «قراءة المزيد» تلقائياً قبل المعالجة الدلالية
                var processedText = rawText
                val startPreprocess = SystemClock.uptimeMillis()
                val fgPkg = AccessibilityBridge.foregroundPackage()
                val isPkgAllowed = fgPkg != null &&
                    snap.readMoreAllowedPackages.contains(fgPkg)
                val readMoreEnabled = snap.readMoreFeatureEnabled &&
                    isPkgAllowed &&
                    runCatching {
                        FeatureFlags.isActive(
                            FeatureFlags.FEATURE_READ_MORE_EXPAND,
                            context = applicationContext,
                            settings = settings
                        )
                    }.getOrDefault(false)
                if (readMoreEnabled) {
                    // فحص محدود داخل الرسالة المفوكسة حتى لو بلا لاحقة
                    // اقتطاع مرئية، مع احترام ميزانية الوقت ومنع الحجب.
                    val expanded = AccessibilityBridge.expandReadMore(
                        rawText,
                        timeoutMs =
                            AccessibilityBridge.READ_MORE_EXTERNAL_TIMEOUT_MS
                    )
                    if (!expanded.isNullOrBlank()) {
                        val cleanExp =
                            SelectorPacks.cleanBidi(expanded).trim()
                        val cleanRaw =
                            SelectorPacks.cleanBidi(rawText).trim()
                        val useExpanded = cleanExp.isNotEmpty() && (
                            cleanExp.length > cleanRaw.length ||
                            !SelectorPacks.looksTruncated(cleanExp) ||
                            SelectorPacks.isTextMatchingMessage(
                                rawText, cleanExp
                            ) ||
                            SelectorPacks.hasPrefixContinuity(
                                rawText, cleanExp
                            )
                        )
                        if (useExpanded) {
                            processedText = expanded
                            Log.i(
                                TAG,
                                "[READMORE] استخدام نص موسع/مكتمل " +
                                    "(len=${cleanRaw.length}->" +
                                    "${cleanExp.length})"
                            )
                        }
                    }
                }
                // سطر واحد بدل سطرين، وبصمتين بلا نص: قبل/بعد التجهيز.
                val beforeRaw = processedText
                val semanticText = SpeechEntryPoints.prepare(
                    processedText,
                    SpeechEntryPoints.Source.SCREEN_READER,
                    applicationContext
                )
                processedText = semanticText
                val endPreprocess = SystemClock.uptimeMillis()
                preprocessDurationMs.set(endPreprocess - startPreprocess)
                val diagnostics = snap.languageDiagnosticsEnabled
                Log.d(
                    TAG,
                    "[DICT] Service before=${TextLogFingerprint.describe(
                        beforeRaw, includeFull = diagnostics
                    )} after=${TextLogFingerprint.describe(
                        semanticText, includeFull = diagnostics
                    )}"
                )
                // ع٤١-ب4: سجلّ «ما قيل» لمسار قارئ الشاشة (TalkBack) بعد
                // تجهيز النص النهائي وقبل أي معالجة خاصة بالمحرك.
                val cleanForHistory = semanticText
                    .replace(EngineMarkers.NUMBER_MARK_START, "")
                    .replace(EngineMarkers.NUMBER_MARK_END, "")
                RepeatSpellController.updateLastSpokenText(
                    cleanForHistory,
                    source = RepeatSpellController.Source.READER
                )
                // **سرعة القارئ (معامل مُوحّد للمسارين):** نسبةُ
                // request.getSpeechRate() المئوية (100 = طبيعي) تتحول هنا مرة
                // واحدة إلى معامل (readerRate) يُمرَّر للمسار الأحادي
                // (synthesizeSingle) والمسارات المختلطة (synthesizeMixed) —
                // فلا يختلف صوتُ النص المختلط عن الأحادي، ولا يرى المسار
                // المختلط request إطلاقاً.
                val reqRate = item.speechRate.toFloat()
                val readerRate = readerRateFromPercent(reqRate)

                val secondaryLanguage = snap.secondaryLanguage
                val numberLanguage = snap.numberReadingLanguage
                val emojiEnabled = snap.emojiPronunciationEnabled

                val followReader = snap.followReaderRateEnabled
                val defaultLordRate = if (followReader) {
                    1.0f
                } else {
                    requestHandler.getSpeechRateFor(
                        languageTag,
                        effectCategory.takeIf { it.isNotEmpty() }
                    )
                }
                val effectiveDefaultRate = SpeechRatePolicy.clamp(
                    computeFinalSpeechRate(
                        readerRate, defaultLordRate, 1.0f
                    )
                )
                val startPlanning = SystemClock.uptimeMillis()
                val planItems = SpeechPlanner.plan(
                    rawText = semanticText,
                    fallbackLanguage = languageTag,
                    secondaryLanguage = secondaryLanguage,
                    numberLanguage = numberLanguage,
                    emojiPronunciationEnabled = emojiEnabled,
                    settings = settings,
                    defaultRate = effectiveDefaultRate,
                    segmenter = segmenter,
                    diagnosticsEnabled = diagnostics
                )
                val segments = if (planItems.isEmpty()) {
                    listOf(Segment(semanticText, languageTag))
                } else {
                    planItems.map { item ->
                        Segment(item.text, item.languageTag, item.role)
                    }
                }
                val endPlanning = SystemClock.uptimeMillis()
                planningDurationMs.set(endPlanning - startPlanning)

                // **حارسُ المقطع الأحادي الطويل:** المقطعُ الواحد إن
                // تجاوز عتبة تعثّر المحرّكات لا يُسلَّم كاملاً إلى
                // [synthesizeSingle] فيبتره المحرّك بلا خطأ، بل يُوجَّه
                // للمسار المتسلسل المقسَّم كسائر النصوص الطويلة.
                if (shouldSynthesizeSingle(segments.map { it.text.length })) {
                    // **بند 2.5:** حتى النص المفرد تُستعمل لغةُ المقطع
                    // المكتشفة للتوجيه لا لغةُ الطلب الأصلية — كلمةٌ إنجليزية
                    // وحيدة («Settings»، «Cancel») داخل واجهة عربية لم تعد
                    // تُنطق بصوت/محرك العربية أو تتعثّر: تُوجَّه لمحركها
                    // المناسب فوراً.
                    synthesizeSingle(
                        segments[0].text, segments[0].languageTag,
                        monitoredCallback, readerRate, effectCategory,
                        segments[0].role, activeAppVoice, reqVoiceName,
                        onFirstByteEmitted = {
                            ttfbMs.compareAndSet(
                                0L, SystemClock.uptimeMillis() - startUptime
                            )
                        }
                    )
                } else {
                    // نص مختلط الكتابات: نطق كل مقطع بلغته/محركه ثم مزج الصوت
                    // بمعدلٍ موحّد عبر بثٍّ واحد (مونو).
                    //
                    // **تصحيحُ الميزانية:** كل مقطعٍ يُخلَّق بميزانيته
                    // المستقلّة، فالمهلةُ يجب أن تجمعها لا أن تحسب
                    // النصَّ قطعةً واحدة. بدون هذا يسبق السقفُ العملَ
                    // الحقيقي فيقطعه (وهي بصمةُ «يقرأ أطولَ ولا
                    // يكتمل»). وتُحسب على أطوال المقاطع **بعد** تقطيع
                    // الفشل المحتمل (`splitOnFailureBoundary`)، لأن ذلك
                    // يزيد عدد الوحدات.
                    val unitCounts = segments.flatMap { segment ->
                        splitOnFailureBoundary(segment.text)
                            .map { it.length }
                    }
                    computedUnitCount.set(unitCounts.size)
                    val correctMs =
                        synthesisTimeoutMsForSegments(unitCounts)
                    // لا نخفض المهلة أبداً: لو سبق السقفُ previous
                    // لَبقي محسوباً على الحروف كلها وهو أوسعُ احتياطاً،
                    // وإن كان أعلى فهو الصوابُ (احترامُ العقد).
                    timeoutHolder.set(
                        maxOf(timeoutHolder.get(), correctMs)
                    )
                    Log.d(TAG,
                        "budget: ${segments.size} segments -> " +
                            "${unitCounts.size} units, " +
                            "$correctMs ms (was ${timeoutHolder.get()})"
                    )
                    synthesizeMixed(
                        segments, readerRate, monitoredCallback,
                        effectCategory, activeAppVoice, reqVoiceName,
                        onFirstByteEmitted = {
                            ttfbMs.compareAndSet(
                                0L, SystemClock.uptimeMillis() - startUptime
                            )
                        },
                        onSegmentMetric = { metric ->
                            segmentMetrics.add(metric)
                        }
                    )
                }
            } catch (e: CancellationException) {
                if (interruptedBySensor) {
                    Log.d(TAG, "onSynthesizeText interrupted by sensor")
                    runCatching { monitoredCallback.done() }
                } else if (cycleInvalidated.get()) {
                    Log.d(TAG, "cancelled after timeout ($myGen)")
                } else if (myGen < requestGeneration.get()) {
                    // خروج صامت عند الإيقاف الحقيقي — النظام ألغى الطلب
                    // بنفسه عبر onStop فلا نرسل error() زائفاً.
                    Log.d(TAG, "onSynthesizeText cancelled (stop gen $myGen)")
                } else {
                    Log.d(
                        TAG,
                        "onSynthesizeText cancelled (preempt gen $myGen)"
                    )
                    runCatching {
                        monitoredCallback.error(TextToSpeech.ERROR_SYNTHESIS)
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                runCatching {
                    monitoredCallback.error(TextToSpeech.ERROR_SYNTHESIS)
                }
            }
        }
        try {
            if (myGen < requestGeneration.get()) {
                Log.d(TAG, "onSynthesizeText stopped before start ($myGen)")
                return
            }
            activeJob = job
            activeJobGeneration = myGen
            if (myGen < requestGeneration.get()) {
                job.cancel()
                return
            }
            job.start()
            val baseSentenceTimeout = sentenceTimeoutMsForTesting
                ?: SynthesisBudget.DEFAULT_SENTENCE_TIMEOUT_MS
            // انتظار متسلسل على خيط الطابور (بعيداً عن Binder) مع فرض
            // المهلة القصوى لكل جملة (10 ثوانٍ افتراضياً).
            runBlocking {
                while (!job.isCompleted) {
                    val joined = withTimeoutOrNull(100L) {
                        job.join()
                    } != null
                    if (joined || job.isCompleted) {
                        break
                    }
                    if (myGen < requestGeneration.get() ||
                        cycleInvalidated.get()
                    ) {
                        job.cancel()
                        withTimeoutOrNull(200L) { job.join() }
                        break
                    }
                    val now = monotonicNowMs()
                    val totalElapsed = now - startUptime
                    val totalCeiling =
                        if (sentenceTimeoutMsForTesting != null) {
                            baseSentenceTimeout
                        } else {
                            SynthesisBudget.queuedSentenceTimeoutMs(
                                segmentBudgetMs = timeoutHolder.get(),
                                segmentCount = computedUnitCount.get()
                            )
                        }
                    if (totalElapsed >= totalCeiling) {
                        Log.e(
                            TAG,
                            "onSynthesizeText sentence timeout: " +
                                "${totalElapsed}ms >= ${totalCeiling}ms " +
                                "(${rawText.length} chars)"
                        )
                        runCatching {
                            monitoredCallback.error(
                                TextToSpeech.ERROR_SYNTHESIS
                            )
                        }
                        cycleInvalidated.set(true)
                        job.cancel()
                        withTimeoutOrNull(150L) { job.join() }
                        break
                    }
                    val idleElapsed = now - lastProgressAt.get()
                    val isWarm = lastPieceDurationMs.get() > 0L ||
                        ttfbMs.get() > 0L
                    val budgetIdle = SynthesisBudget.idleTimeoutMs(
                        lastPieceDurationMs.get(),
                        isWarm = isWarm
                    )
                    val idleLimit = if (sentenceTimeoutMsForTesting != null) {
                        baseSentenceTimeout
                    } else {
                        minOf(
                            budgetIdle,
                            maxOf(
                                baseSentenceTimeout,
                                3L * lastPieceDurationMs.get()
                            )
                        )
                    }
                    if (idleElapsed >= idleLimit) {
                        Log.e(
                            TAG,
                            "onSynthesizeText idle timeout " +
                                "(idle=${idleElapsed}ms >= " +
                                "${idleLimit}ms, ${rawText.length} chars)"
                        )
                        runCatching {
                            monitoredCallback.error(
                                TextToSpeech.ERROR_SYNTHESIS
                            )
                        }
                        cycleInvalidated.set(true)
                        job.cancel()
                        withTimeoutOrNull(150L) { job.join() }
                        break
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "onSynthesizeText queue wait interrupted", t)
        } finally {
            val totalDurationMs = monotonicNowMs() - startUptime
            val ttfb = if (ttfbMs.get() > 0L) {
                ttfbMs.get()
            } else {
                SpeechLatencyTracker.TTFB_NOT_MEASURED
            }
            SpeechLatencyTracker.recordUtterance(
                SpeechLatencyTracker.UtteranceMetric(
                    text = rawText,
                    preprocessDurationMs = preprocessDurationMs.get(),
                    planningDurationMs = planningDurationMs.get(),
                    queueWaitMs = queueWaitDurationMs.get(),
                    segments = segmentMetrics.toList(),
                    timeToFirstByteMs = ttfb,
                    totalDurationMs = totalDurationMs
                )
            )
            stopInterruptionMonitoring()
            if (activeJobGeneration == myGen) {
                activeJob = null
            }
            activeRawText = ""
            activeCallingUid = INVALID_CALLING_UID
            if (audioSessionId > 0) {
                audioEffectManager.detach(audioSessionId)
            }
            // بند 14: التخلي عن التركيز فقط إن لم يبقَ طلبٌ نشط/معلّق/في
            // الطابور — فلا تنقطع الأولوية بين جملتين متتاليتين.
            if (!hasPendingReaderWork()) {
                abandonReaderAudioFocus()
            }
            VoiceReadinessCoordinator.onSpeechCompleted(speechToken)
        }
    }

    /** حل الصوت للغةٍ معيّنة مع التراجع التلقائي (بند 17.3): صوت الكتالوج
     *  المفضّل للغة إن وُجد، وإلا صوتٌ افتراضي للمزود النظامي (محرك الجهاز
     *  الافتراضي + لغة الطلب) حتى لا يُقطع النطق عند غياب صوتٍ مخصص. الصوت
     *  المُرجَع دائماً موجود (fallback يضمنه)؛ المزود وحده قد يكون غائباً
     *  عند فساد الكتالوج فيُعالَج في مواقع الاستدعاء. */
    private suspend fun resolveVoiceWithFallback(
        languageTag: String
    ): Pair<VoiceDescriptor, VoiceProvider?> {
        val voice = requestHandler.resolveVoiceForLocale(languageTag)
        if (voice != null) {
            return voice to catalog.findProvider(voice.providerId)
        }
        Log.w(TAG,
            "resolveVoiceWithFallback: لا صوت بالكتالوج" +
            " للغة $languageTag — تراجع لصوت الجهاز" +
            " الافتراضي")
        val fallbackVoice = VoiceDescriptor(
            id = "",
            providerId = SystemVoiceProvider.SYSTEM_PROVIDER_ID,
            displayName = "Device Default",
            locale = Locale.forLanguageTag(languageTag)
        )
        return fallbackVoice to catalog.findProvider(
            SystemVoiceProvider.SYSTEM_PROVIDER_ID
        )
    }

    /**
     * البند ٥: مصدر أسماء أصوات Vocalizer في مسار النطق هو `voiceList`
     * الحقيقي الذي يعرضه المضيف في شاشة المعاينة — لا تحليل أسماء ملفات
     * `.hdr` بالتعبير النمطي (كان ينتج أسماء مختلفة عن المعروضة في
     * الواجهة، فيُختار صوتٌ غير موجود فعلاً). إن تعذّر قراءة المضيف نرجع
     * إلى لقطة الفحص التوافقية كاحتياطي، مع إعلان صريح في السجل.
     */
    private suspend fun installedVocalizerVoicesForSpeech():
        List<InstalledVocalizerVoice> {
        val fromHost = runCatching {
            EngineHostClient.listVoices(
                applicationContext, HostProtocol.ENGINE_VOCALIZER
            )
        }.getOrNull()
        val hostVoices = fromHost?.voices.orEmpty().mapNotNull { voice ->
            val name = voice.name.trim().takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            InstalledVocalizerVoice(name, voice.langTag)
        }
        if (hostVoices.isNotEmpty()) return hostVoices
        if (fromHost?.failure != null) {
            Log.w(
                TAG,
                "voiceList المضيف فشل " +
                    "[${fromHost.failure?.code}]: " +
                    "${fromHost.failure?.message} — " +
                    "الرجوع إلى لقطة فحص التثبيت"
            )
        }
        return VocalizerInstallationCache
            .installedVoices(applicationContext)
    }

    /** قيمة مضاعف السرعة الحالية (1.0 عند التعطيل) — مضاعف عام يضرب
     *  السرعة النهائية في مساري القارئ (الأحادي والمختلط) فوق معامل LORD. */
    private fun currentSpeechBoost(): Float {
        val snap = settingsSnapshot
        return if (snap.speechBoostEnabled) snap.speechBoostValue else 1.0f
    }

    /** قيمة مضاعف الصوت الحالية (1.0 عند التعطيل) — مضاعف عام يضرب
     *  مستوى الصوت النهائي في مساري القارئ ثم يُقصّ على الكامل. */
    private fun currentVolumeBoost(): Float {
        val snap = settingsSnapshot
        return if (snap.volumeBoostEnabled) snap.volumeBoostValue else 1.0f
    }

    /** المسار الأحادي (نص بلغةٍ واحدة) — نفس التدفق التفصيلي السابق حرفياً:
     *  حل الصوت (مع تراجع الجهاز الافتراضي)، التحويل التلقائي، أشرطة اللغة، ثم
     *  تخليق وبث مباشر عبر المزوّد بتقسيم المخزن المؤقت المُثبَت. */
    private suspend fun synthesizeSingle(
        rawText: String,
        languageTag: String,
        callback: SynthesisCallback,
        readerRate: Float,
        effectCategory: String = "",
        role: SpeechRole = SpeechRole.TEXT,
        appVoice: EffectiveVoice? = null,
        reqVoiceName: String? = null,
        onFirstByteEmitted: (() -> Unit)? = null
    ) {
        val (voice, foundProvider) = resolveVoiceWithFallback(languageTag)
        val provider = foundProvider ?: run {
            Log.e(TAG,
            "synthesizeSingle لا مزود متاح إطلاقاً:" +
            " lang=$languageTag")
            callback.error()
            return
        }
        val autoConvert = requestHandler.isAutoConvertEnabled()
        // الرقم البحت أو الإيموجي مع صوتٍ محفوظ لفئته
        val convertTarget =
            emojiCategoryTarget(Segment(rawText, languageTag, role))
                ?: numbersCategoryTarget(Segment(rawText, languageTag, role))
                ?: resolveConvertTarget(languageTag)
        // **سرعة النطق — نموذج الضرب (readerRate أساس، وLORD معامل):**
        // كان النموذج القديم استبدالاً (إما سرعة LORD أو نسبة القارئ)، وكان
        // float القارئ يُمرَّر حرفياً إلى TextToSpeech.setSpeechRate الذي
        // يتوقع 1.0 = طبيعي فتُنطق القيمة المئوية (150 → 150×) سخيفة.
        // الآن: سرعة القارئ النسبةُ المئوية (100 = طبيعي) تتحول إلى معامل
        // (readerRate)، وتُضرب في معامل LORD —
        //   finalRate = (readerRate * nateqMultiplier).coerceIn(0.1f, 6.0f)
        // - عند تفعيل «اتبع سرعة القارئ» (افتراضياً) مضاعف LORD = 1.0
        //   مهما كانت التفضيلات المحفوظة، فيُنطق كما ضبطه النظام حرفياً.
        // - عند تعطيله يُضرب تفضيل التحويل الصريح لهذه اللغة أولاً، ثم
        //   التفضيل الصريح، ثم السرعة العامة فعلاً فوق سرعة القارئ.
        val singleCategory = effectCategory.takeIf { it.isNotEmpty() }
            ?: when (role) {
                SpeechRole.NUMBER ->
                    SettingsRepository.VOICE_CATEGORY_NUMBERS
                SpeechRole.EMOJI ->
                    SettingsRepository.VOICE_CATEGORY_EMOJI
                SpeechRole.DIALOGUE ->
                    SettingsRepository.VOICE_CATEGORY_DIALOGUE
                SpeechRole.NARRATION ->
                    SettingsRepository.VOICE_CATEGORY_NARRATION
                SpeechRole.TEXT -> null
            }
        val lordRate = requestHandler.getSpeechRateFor(
            languageTag, singleCategory
        )
        val convertRate = convertTarget?.convertRate?.takeIf { it != 1.0f }
        // بند ١١: عند اتباع سرعة القارئ المضاعف = 1.0 صراحةً، حتى لو
        // كانت سرعة LORD المحفوظة ≠ 1.0 — كان الفرع القديم يعيد ضربها
        // فتتضاعف سرعة القارئ بصمت. خارج التفعيل يُستخدم التفضيل المحفوظ.
        val followReader = settingsSnapshot.followReaderRateEnabled
        val nateqMultiplier: Float = if (followReader) {
            1.0f
        } else {
            convertRate ?: lordRate
        }
        val userRate = computeFinalSpeechRate(
            readerRate, nateqMultiplier, 1.0f
        )
        val dynEnabled = settingsSnapshot.dynamicSpeedEnabled
        val dynFactor = if (dynEnabled) {
            SpeechPlanner.dynamicSpeedFactor(
                SpeechPlanItem(
                    text = rawText,
                    languageTag = languageTag,
                    role = role,
                    engine = null,
                    voiceId = null
                )
            )
        } else {
            1.0f
        }
        val appRate = if (role == SpeechRole.TEXT) {
            appVoice?.speechRate
        } else {
            null
        }
        val ratePlan = SpeechRatePolicy.planRate(
            userRate = userRate,
            dynamicSpeedEnabled = dynEnabled,
            dynamicFactor = dynFactor,
            boost = currentSpeechBoost(),
            appFactor = appRate ?: 1.0f,
            role = role
        )
        val pitch = requestHandler.getPitchFor(languageTag, singleCategory)
        val volume = requestHandler.getVolumeFor(languageTag, singleCategory)

        // عند التفعيل نغلب إعدادات التحويل (السرعة/النبرة/الصوت) ونتجاهل
        // صوت كتالوج LORD ضمنياً — نقدّم للمزوّد محركاً ولغةً محددين.
        if (convertTarget != null) {
            Log.d(TAG,
                "synthesizeSingle AUTO-CONVERT lang=$languageTag" +
                " engine=${convertTarget.convertEngine}" +
                " loc=${convertTarget.convertLocale}" +
                " rate=${convertTarget.convertRate}")
        }
        Log.i(
            TAG,
            "[SpeechRatePlan] path=single role=$role " +
                "rateUser=${ratePlan.rateUser} " +
                "ratePlanned=${ratePlan.ratePlanned} " +
                "rateSent=${ratePlan.rateSent} " +
                "factor=${ratePlan.appliedFactor} " +
                "source=${ratePlan.factorSource}"
        )

        // **توجيه locale حسب لغة النص:** engine/locale من التحويل لا يُمرَّران
        // إلا إذا كانت لغة الهدف تطابق لغة النص الفعلية (المقطع) لا لغة
        // الطلب العامة (غالباً لغة النظام). هذا يمنع إعادة توجيه الكلمة
        // الإنجليزية المفردة في واجهة عربية إلى محرك/لغة عربية (locale=ar)
        // وبالعكس، مع بقاء أشرطة السرعة/النبرة/الصوت تُطبّق دائماً على
        // النص نفسه.
        val convertLang = convertTarget?.convertLocale?.language
        val normLanguage = normalizeLanguageCode(languageTag)
        val normConvertLang = convertLang?.let { normalizeLanguageCode(it) }
        val matchesRequest = normConvertLang == null
            || normLanguage == normConvertLang

        val basePitch = convertTarget?.convertPitch?.takeIf { it != 1.0f }
            ?: pitch
        val baseVolume = convertTarget?.convertVolume?.takeIf { it != 1.0f }
            ?: volume
        val finalRate = ratePlan.rateSent
        val appPitch = appVoice?.pitch
        val finalPitch = if (appPitch != null) {
            (basePitch * appPitch).coerceIn(0.2f, 2.0f)
        } else {
            basePitch
        }
        val appVol = appVoice?.volume
        val finalVolume = if (appVol != null) {
            computeFinalVolume(appVol, currentVolumeBoost())
        } else {
            computeFinalVolume(baseVolume, currentVolumeBoost())
        }
        // توجيه المحرك/الصوت: يفضّل هدف التحويل المطابق، وإلا تفضيل لغة النص
        // نفسه (سارٍ دائماً بلا ربط بحالة «التحويل التلقائي»). **يُجرى قبل
        // المعالجة** ليُمرَّر المحركُ المحسوم إلى [TextProcessor.process] —
        // فالمحركات التي تفهم التشكيل العربي تحتفظ به في الناتج (بند التشكيل).
        val routed = LanguageSpeechRouter.route(
            matchesRequest = matchesRequest,
            convertEngine = convertTarget?.convertEngine,
            convertVoiceName = convertTarget?.convertVoiceName,
            perLanguageEngine = settings.getEngineForLanguage(languageTag),
            perLanguageVoiceName = settings.getVoiceForLanguage(languageTag),
            defaultEngine = null
        )
        val applyVoice = if (
            role == SpeechRole.TEXT &&
            isAppVoiceMatchingLanguage(appVoice, languageTag)
        ) {
            appVoice
        } else {
            if (appVoice != null && role == SpeechRole.TEXT) {
                Log.i(
                    "NateqTtsService",
                    "App voice language mismatch for single segment: " +
                        "voiceLang=${appVoice.voiceLanguage}, tag=$languageTag"
                )
            }
            null
        }
        val finalEngine = applyVoice?.engine ?: routed.engine
        val finalLocale = if (matchesRequest) {
            convertTarget?.convertLocale
                ?: Locale.forLanguageTag(languageTag)
        } else {
            Locale.forLanguageTag(languageTag)
        }
        val preferredForEngine = finalEngine?.let {
            settings.getPreferredVoiceForEngine(it, languageTag)
        }
        val finalVoiceName = if (
            !convertTarget?.convertVoiceName.isNullOrBlank()
        ) {
            convertTarget!!.convertVoiceName
        } else if (applyVoice?.engine != null &&
            applyVoice.engine != routed.engine
        ) {
            applyVoice.voiceId
        } else if (finalEngine != null) {
            if (routed.engine == finalEngine &&
                !routed.voiceName.isNullOrBlank()
            ) {
                routed.voiceName
            } else {
                preferredForEngine
            }
        } else {
            applyVoice?.voiceId
                ?: routed.voiceName
                ?: settings.getPreferredVoiceId(languageTag)
                ?: VoiceIdContract.createId(languageTag)
        }

        // Process text through TextProcessor
        // (numbers, dates, currencies, etc.)
        val processedText = if (role == SpeechRole.EMOJI) {
            rawText
        } else {
            textProcessor.process(
                rawText, languageTag, finalEngine,
                applyDictionary = false
            )
        }
        val speechText = prepareArabicForEngine(
            processedText, languageTag, finalEngine
        )
        Log.i(
            TAG,
            "[SpeechRouting] نطق مفرد: النص=" +
                "${TextLogFingerprint.describe(speechText)}, " +
                "اللغة='$languageTag', " +
                "المحرك='${finalEngine ?: "default"}', " +
                "الصوت='${finalVoiceName ?: voice.id}'"
        )
        if (settingsSnapshot.languageDiagnosticsEnabled) {
            Log.d(
                "NateqLang",
                "[TTS-SINGLE] " +
                    "text=${TextLogFingerprint.describe(
                        speechText, includeFull = true
                    )}, role=$role, tag='$languageTag', " +
                    "engine='$finalEngine', voice='$finalVoiceName'"
            )
        }

        // تخليق الصوت الفعلي عبر المزوّد. يُبلّغنا التنسيق
        // (معدل عينات/قنوات) قبل أول شريحة، فنبدأ
        // callback.start بالقيم الفعلية بدل 22050 الثابتة
        // التي كانت تجعل Android يشغّل ملفات 24k/44.1k
        // بسرعة ونبرة خاطئتين.
        //
        // **بند النص الطويل (إصلاح التوقّف في المنتصف):** الطلب
        // الواحد الطويل كان يُبتره المحرك أو يعلّقه فيتوقف النطق
        // عند حدٍّ ثابت. كان الحلُّ تقسيمَ النص إلى مقاطع 200
        // حرف، لكن ذلك كان يعالج العَرَض لا السبب: مقطعٌ يفشل
        // يُسقط كلماتٍ كاملةً بصمت، ويُقطع الكلام عند حدود القطع.
        // السببُ الجذريُّ مُصلَح في [SynthesisBudget] (ميزانيةُ
        // الطلب الواحدة تغطي ميزانية كلِّ قطعةٍ داخلها) و
        // [SystemVoiceProvider] (إتمامٌ بالطول المُعلَن في رأس WAV)،
        // فيُسلَّم النصُّ كلُّه طلباً واحداً متّصلاً كما كان قبل
        // v106. و`start` يُمرَّر مرّةً واحدة و`done()` بعد آخر شريحة.
        var started = false
        var effEngine: String? = null
        var effVoice: String? = null
        var effRate = finalRate
        var effPitch = finalPitch
        var effVolume = finalVolume
        var isEmergency = false
        // البند ١٧: المزوّد الذي جُرِّب فعلاً، يُقرأ في فرع التحويل
        // أدناه لتسجيل حالات Acapela بمحركها الصحيح.
        var attemptedProvider: VoiceProvider? = null
        try {
            val targetProvider = if (finalEngine != null) {
                catalog.findProvider(finalEngine) ?: provider
            } else {
                provider
            }
            val isVoc = finalEngine ==
                VocalizerEmbeddedVoiceProvider.PROVIDER_ID ||
                finalEngine == HostProtocol.ENGINE_VOCALIZER ||
                finalEngine == "vocalizer" ||
                targetProvider.providerId ==
                VocalizerEmbeddedVoiceProvider.PROVIDER_ID
            val isMs = finalEngine ==
                MicrosoftEmbeddedVoiceProvider.PROVIDER_ID ||
                finalEngine == HostProtocol.ENGINE_MICROSOFT ||
                finalEngine == "microsoft" ||
                targetProvider.providerId ==
                MicrosoftEmbeddedVoiceProvider.PROVIDER_ID
            val isAcapela = finalEngine ==
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID ||
                finalEngine == HostProtocol.ENGINE_ACAPELA ||
                finalEngine == "acapela" ||
                targetProvider.providerId ==
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            val isGeneric = finalVoiceName.isNullOrBlank() ||
                finalVoiceName.equals("Device Default", true) ||
                finalVoiceName.equals("ar-EG", true) ||
                finalVoiceName.equals("en-US", true) ||
                finalVoiceName.equals("ar", true) ||
                finalVoiceName.equals("en", true)
            var activeEngine = finalEngine
            var activeTargetProvider = targetProvider
            var repairedEnVoiceOverride: String? = null

            // قرار اسم صوت Vocalizer موحّد: الأسماء تُقرأ من `voiceList`
            // الحقيقي في المضيف (وهو ما تعرضه المعاينة)، ولا يُستشار
            // كتالوج التنزيل ولا رأس الصوت في مسار القرار.
            val hasSys = catalog.findProvider(
                SystemVoiceProvider.SYSTEM_PROVIDER_ID
            ) != null
            if (LanguageCode.isEnglish(languageTag) &&
                !hasEnglishVoiceInEngine(isVoc, isMs, isAcapela) &&
                !(isAcapela && hasSys)
            ) {
                val (repEng, repVoice) = VoiceResolutionPolicy
                    .repairLanguageVoice(
                        context = applicationContext,
                        languageTag = languageTag,
                        engine = finalEngine,
                        voiceId = finalVoiceName
                    )
                if (repVoice.isNullOrBlank()) {
                    reportAndAnnounceMissingEnglishVoice(
                        speechText = speechText,
                        requestedEngine = finalEngine,
                        requestedVoice = finalVoiceName ?: voice.id
                    )
                    callback.error()
                    return
                } else {
                    activeEngine = repEng
                    activeTargetProvider = repEng?.let {
                        catalog.findProvider(it)
                    } ?: provider
                    repairedEnVoiceOverride = repVoice
                }
            }

            var acapelaSubReason: String? = null
            val resolvedVoiceName = if (repairedEnVoiceOverride != null) {
                repairedEnVoiceOverride
            } else if (isVoc) {
                val installedVoc = installedVocalizerVoicesForSpeech()
                if (!hasInstalledVoiceForLanguage(
                        languageTag, installedVoc
                    )) {
                    Log.w(
                        TAG,
                        "لا أصوات Vocalizer مثبتة للغة $languageTag — " +
                            "سقوط صريح إلى المحرك النظامي"
                    )
                    activeEngine = null
                    activeTargetProvider = provider
                    finalVoiceName
                } else {
                    val requested = if (isGeneric) "" else
                        finalVoiceName.orEmpty()
                    val decision = resolveInstalledVocalizerVoice(
                        applicationContext,
                        requested,
                        languageTag,
                        installedVoc
                    )
                    // البند ٥: التحويل يُعلَن صراحةً في سجل النطق، ولا
                    // يبدو كأن الصوت المحفوظ هو الذي نُطق فعلاً.
                    if (requested.isNotEmpty() &&
                        !decision.name.equals(requested, true)
                    ) {
                        Log.w(
                            TAG,
                            "تحويل صوت Vocalizer: المطلوب [$requested] " +
                                "-> المستخدم [${decision.name}] " +
                                "(${decision.reason})"
                        )
                    }
                    decision.name
                }
            } else if (isMs) {
                val msBase = MicrosoftDownloader.getMicrosoftBaseDir(
                    applicationContext
                )
                val msItems = MicrosoftModelCatalog.getItems(
                    applicationContext
                )
                val installedAr = msItems.firstOrNull {
                    LanguageCode.isArabic(it.languageCategory) &&
                        MicrosoftModelCatalog.isVoiceInstalled(msBase, it)
                }?.voiceName
                val installedEn = msItems.firstOrNull {
                    LanguageCode.isEnglish(it.languageCategory) &&
                        MicrosoftModelCatalog.isVoiceInstalled(msBase, it)
                }?.voiceName
                val hasMsVoice = if (LanguageCode.isArabic(languageTag)) {
                    installedAr != null
                } else if (LanguageCode.isEnglish(languageTag)) {
                    installedEn != null
                } else false
                if (!hasMsVoice) {
                    activeEngine = null
                    activeTargetProvider = provider
                    finalVoiceName
                } else {
                    val fallbackVoice = if (LanguageCode.isArabic(
                            languageTag
                        )
                    ) {
                        installedAr ?: "Salma"
                    } else {
                        installedEn ?: "Jenny"
                    }
                    if (isGeneric) {
                        fallbackVoice
                    } else {
                        val matchedItem = MicrosoftModelCatalog
                            .findItemByNameOrModel(
                                applicationContext, finalVoiceName.orEmpty()
                            )
                        val isInstalled = matchedItem != null &&
                            MicrosoftModelCatalog.isVoiceInstalled(
                                msBase, matchedItem
                            )
                        if (isInstalled) {
                            matchedItem?.voiceName ?: fallbackVoice
                        } else {
                            fallbackVoice
                        }
                    }
                }
            } else if (isAcapela) {
                val route = resolveInstalledAcapelaRoute(
                    languageTag = languageTag,
                    requestedName = finalVoiceName,
                    isGeneric = isGeneric
                )
                acapelaSubReason = route.substitutionReason
                if (route.routeToSystem) {
                    activeEngine = null
                    activeTargetProvider = catalog.findProvider(
                        SystemVoiceProvider.SYSTEM_PROVIDER_ID
                    ) ?: provider
                    finalVoiceName
                } else {
                    route.voiceName
                }
            } else {
                finalVoiceName
            }

            val isSafe = CrashGuard.isSafeModeActive(applicationContext)
            // فئةٌ محددة قد تغيب (طلب عام بلا فئة) — عندها لا طوارئ فئوية.
            val isCatEm = singleCategory != null &&
                CategoryFailureTracker.isEmergencyActive(singleCategory)
            isEmergency = isSafe || isCatEm

            if (isEmergency) {
                val em = EmergencyVoice.load(applicationContext)
                effEngine = if (em.isSaved) em.engine else null
                effVoice = if (em.isSaved) em.voice else null
                // معدل الطلب الفعلي يبقى كما هو في حالة الطوارئ فلا يهبط
                // إلى سرعة صوت الطوارئ المحفوظة (وهو عَرَض «البطء»)،
                // مطابقةً لمسار المقاطع المتعددة في هذا الملف نفسه.
                effRate = finalRate
                if (em.isSaved && abs(em.rate - finalRate) > 0.001f) {
                    Log.w(
                        TAG,
                        "[EmergencyRate] path=single emergency=${em.rate} " +
                            "final=$finalRate sent=$effRate"
                    )
                }
                effPitch = if (em.isSaved) em.pitch else finalPitch
                effVolume = if (em.isSaved) em.volume else finalVolume
            } else {
                effEngine = activeEngine
                effVoice = resolvedVoiceName
                effRate = finalRate
                effPitch = finalPitch
                effVolume = finalVolume
            }
            val effProvider = if (effEngine != null) {
                catalog.findProvider(effEngine) ?: activeTargetProvider
            } else {
                activeTargetProvider
            }
            attemptedProvider = effProvider
            SpeechRoutingLog.record(
                context = applicationContext,
                text = speechText,
                language = languageTag,
                role = role.name,
                requestedVoice = reqVoiceName ?: finalVoiceName,
                usedVoice = effVoice ?: voice.id,
                engine = effEngine ?: effProvider.providerId,
                substitutionReason = acapelaSubReason
            )
            SpeechPlanner.recordResolvedSegmentRates(
                role = role,
                textLength = rawText.length,
                rateUser = ratePlan.rateUser,
                ratePlanned = ratePlan.ratePlanned,
                rateSent = effRate,
                appliedFactor = ratePlan.appliedFactor,
                factorSource = ratePlan.factorSource,
                voiceId = effVoice ?: finalVoiceName ?: voice.id,
                engine = effEngine ?: effProvider.providerId
            )
            SpeechRatePolicy.noteSentToEngine(
                engine = effEngine ?: effProvider.providerId,
                finalRate = effRate,
                unit = "x",
                sentValue = String.format(Locale.US, "%.2f", effRate)
            )

            effProvider.synthesize(
                speechText, voice, effRate, effPitch, effVolume,
                { sampleRateInHz, channelCount ->
                    if (!started) {
                        callback.start(
                            /* sampleRateInHz = */ sampleRateInHz,
                            /* audioFormat = */ PCM_16BIT,
                            /* channelCount = */ channelCount
                        )
                        started = true
                    }
                }, { chunk, validLength ->
                    // ضمانة: إن لم يبلّغ المزوّد بالتنسيق مطلقاً
                    // نبدأ بالقيم الافتراضية قبل أول بايت حتى
                    // يبقى التخليق صالحاً دائماً.
                    if (!started) {
                        callback.start(
                            /* sampleRateInHz = */ 22050,
                            /* audioFormat = */ PCM_16BIT,
                            /* channelCount = */ 1
                        )
                        started = true
                    }
                    onFirstByteEmitted?.invoke()
                    val maxBytes = callback.maxBufferSize
                    var offset = 0
                    while (offset < validLength) {
                        val bytesToWrite =
                            minOf(maxBytes, validLength - offset)
                        callback.audioAvailable(
                            chunk, offset, bytesToWrite
                        )
                        offset += bytesToWrite
                    }
                }, effEngine, finalLocale, effVoice,
                singleCategory
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            singleCategory?.let { CategoryFailureTracker.recordFailure(it) }
            // تعذُّر التخليق: يُسقط النصُّ كلُّه بخطأٍ صريح أسفله
            // (فلا يُنسى`)started` صامتاً ولا يُبثّ ناقصاً.
            Log.w(
                TAG,
                "synthesizeSingle: فشل تخليق النص — يُعلن الخطأ",
                t
            )
        }

        // إذا فشل المحرك المختار تماماً ولم يبدأ، نحاول التحويل للمزود
        // الافتراضي كصوت بديل (Fallback) وتوثيق ذلك في سجل التشخيص (البند 7)
        var acapelaAttemptFailed = false
        var fallbackRecorded = false
        var englishMissingHandled = false
        if (!started && effEngine != null &&
            LanguageCode.isEnglish(languageTag)
        ) {
            val (repEng, repVoice) = VoiceResolutionPolicy
                .repairLanguageVoice(
                    context = applicationContext,
                    languageTag = languageTag,
                    engine = effEngine,
                    voiceId = effVoice ?: finalVoiceName
                )
            val altProvider = repEng?.let { catalog.findProvider(it) }
                ?: provider
            if (!repVoice.isNullOrBlank() &&
                (!repVoice.equals(effVoice, true) ||
                    repEng != effEngine)
            ) {
                val repVoiceDesc = VoiceDescriptor(
                    id = repVoice,
                    providerId = altProvider.providerId,
                    displayName = repVoice,
                    locale = finalLocale
                )
                runCatching {
                    altProvider.synthesize(
                        speechText, repVoiceDesc, effRate, effPitch, effVolume,
                        { sampleRateInHz, channelCount ->
                            if (!started) {
                                callback.start(
                                    sampleRateInHz, PCM_16BIT, channelCount
                                )
                                started = true
                            }
                        }, { chunk, validLength ->
                            if (!started) {
                                callback.start(22050, PCM_16BIT, 1)
                                started = true
                            }
                            val maxBytes = callback.maxBufferSize
                            var offset = 0
                            while (offset < validLength) {
                                val bytesToWrite = minOf(
                                    maxBytes, validLength - offset
                                )
                                callback.audioAvailable(
                                    chunk, offset, bytesToWrite
                                )
                                offset += bytesToWrite
                            }
                        }, repEng, finalLocale, repVoice, singleCategory
                    )
                }
                if (started) {
                    SpeechFallbackTracker.record(
                        text = speechText,
                        languageTag = LanguageCode.EN.tag,
                        requestedEngine = effEngine,
                        requestedVoice = effVoice ?: finalVoiceName
                            ?: "default",
                        actualEngine = repEng ?: altProvider.providerId,
                        actualVoice = repVoice,
                        isFallback = true,
                        fallbackReason = "إعادة محاولة بصوت إنجليزي مثبت"
                    )
                    fallbackRecorded = true
                }
            }
            if (!started) {
                reportAndAnnounceMissingEnglishVoice(
                    speechText = speechText,
                    requestedEngine = finalEngine ?: effEngine,
                    requestedVoice = finalVoiceName ?: effVoice ?: voice.id
                )
                englishMissingHandled = true
            }
        } else if (!started && effEngine != null) {
            // البند ١٧: الصوت المنطوق فعلاً هو صوت المزوّد البديل، لا
            // الاسم الثابت المُفترَض، وحالة Acapela وحدها تُسجَّل
            // كبديل Acapela (كان أي محرك يُسجَّل كانهيار Acapela).
            val fallbackVoiceName = voice.id.ifBlank {
                if (LanguageCode.isArabic(languageTag)) {
                    "Laila"
                } else {
                    "Samantha"
                }
            }
            acapelaAttemptFailed = effEngine.contains("acapela", true) ||
                attemptedProvider?.providerId?.contains(
                    "acapela", true
                ) == true
            if (acapelaAttemptFailed) {
                if (!SpeechFallbackTracker.isAcapelaFallbackActive()) {
                    SpeechFallbackTracker.noteAcapelaFailure(
                        reason = "فشل تخليق Acapela في $effEngine",
                        substituteVoice = fallbackVoiceName,
                        substituteEngine = provider.providerId
                    )
                } else {
                    SpeechFallbackTracker.noteAcapelaFailure(
                        reason = SpeechFallbackTracker.acapelaFallbackReason
                            ?: "فشل تخليق Acapela في $effEngine",
                        substituteVoice = fallbackVoiceName,
                        substituteEngine = provider.providerId
                    )
                }
            } else {
                Log.w(
                    TAG,
                    "فشل تخليق $effEngine — تحويل إلى " +
                        "${provider.providerId}/$fallbackVoiceName"
                )
            }
            runCatching {
                provider.synthesize(
                    speechText, voice, effRate, effPitch, effVolume,
                    { sampleRateInHz, channelCount ->
                        if (!started) {
                            callback.start(
                                sampleRateInHz, PCM_16BIT, channelCount
                            )
                            started = true
                        }
                    }, { chunk, validLength ->
                        if (!started) {
                            callback.start(22050, PCM_16BIT, 1)
                            started = true
                        }
                        val maxBytes = callback.maxBufferSize
                        var offset = 0
                        while (offset < validLength) {
                            val bytesToWrite = minOf(
                                maxBytes, validLength - offset
                            )
                            callback.audioAvailable(
                                chunk, offset, bytesToWrite
                            )
                            offset += bytesToWrite
                        }
                    }, null, finalLocale, null, singleCategory
                )
            }
            if (started) {
                val fbReason = if (acapelaAttemptFailed) {
                    SpeechFallbackTracker.acapelaFallbackReason
                        ?: "تعثر نطق $effEngine والانتقال للبديل"
                } else {
                    "تعثر نطق $effEngine والانتقال للبديل"
                }
                SpeechFallbackTracker.record(
                    text = speechText,
                    languageTag = languageTag,
                    requestedEngine = effEngine,
                    requestedVoice = effVoice ?: finalVoiceName ?: "default",
                    actualEngine = provider.providerId,
                    actualVoice = voice.id,
                    isFallback = true,
                    fallbackReason = fbReason
                )
                fallbackRecorded = true
                val reqDesc = effVoice ?: finalVoiceName ?: "المطلوب"
                val actualDesc = fallbackVoiceName
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        android.widget.Toast.makeText(
                            applicationContext,
                            "تعذر الصوت $reqDesc وتم استخدام البديل: " +
                                actualDesc,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
                if (settingsSnapshot.fallbackVoiceSpokenAlertEnabled &&
                    sessionFallbackAlertEmitted.compareAndSet(false, true)
                ) {
                    runCatching {
                        AnnouncementSpeaker.getInstance(
                            applicationContext
                        ).speak(
                            text = "تعذر الصوت المطلوب وتم استعمال صوت بديل",
                            locale = Locale.forLanguageTag("ar"),
                            speechRate = 1.0f,
                            pitch = 1.0f,
                            volume = 1.0f,
                            category = SettingsRepository
                                .VOICE_CATEGORY_LORD_SYSTEM
                        )
                    }
                }
                // البند ١٧: يُسجَّل الصوت الفعلي المنطوق بعد التحويل.
                Log.i(
                    TAG,
                    "الصوت المنطوق فعلياً بعد التحويل: " +
                        "${provider.providerId}/$fallbackVoiceName"
                )
            }
        }

        val providerAttemptedAcapela =
            attemptedProvider?.providerId?.contains("acapela", true) == true
        val attemptedAcapela =
            (effEngine ?: finalEngine ?: "").contains("acapela", true) ||
                providerAttemptedAcapela
        if (started) {
            if (!fallbackRecorded) {
                if (attemptedAcapela) {
                    SpeechFallbackTracker.clearAcapelaFallbackState()
                }
                SpeechFallbackTracker.record(
                    text = speechText,
                    languageTag = languageTag,
                    requestedEngine = finalEngine ?: "default",
                    requestedVoice = finalVoiceName ?: voice.id,
                    actualEngine = effEngine ?: provider.providerId,
                    actualVoice = effVoice ?: voice.id,
                    isFallback = (effEngine != finalEngine) || isEmergency,
                    fallbackReason = if (isEmergency) "طوارئ (EmergencyVoice)"
                        else if (effEngine != finalEngine) {
                            "المحرك المطلوب غير متاح"
                        } else null
                )
            }
            singleCategory?.let { CategoryFailureTracker.recordSuccess(it) }
            callback.done()
        } else {
            if (!englishMissingHandled) {
                val failReason = if (attemptedAcapela) {
                    SpeechFallbackTracker.acapelaFallbackReason
                        ?: "فشل التخليق بالكامل (callback.error)"
                } else {
                    "فشل التخليق بالكامل (callback.error)"
                }
                SpeechFallbackTracker.record(
                    text = speechText,
                    languageTag = languageTag,
                    requestedEngine = finalEngine ?: effEngine ?: "default",
                    requestedVoice = finalVoiceName ?: effVoice ?: voice.id,
                    actualEngine = "none",
                    actualVoice = "none",
                    isFallback = attemptedAcapela,
                    fallbackReason = failReason
                )
            }
            singleCategory?.let { CategoryFailureTracker.recordFailure(it) }
            callback.error()
        }
    }

    /**
     * حسم ملف التطبيق النشط لقراءة الشاشة (ع٤٢-11، ع٤٥).
     * يُستثنى إعلانات النظام الحاملة لفئة صريحة في effectCategory.
     */
    internal fun resolveActiveAppVoice(
        effectCategory: String,
        targetPackage: String? =
            AccessibilityBridge.resolveForegroundPackage(),
        senderName: String? =
            AccessibilityBridge.currentSenderHint()
    ): EffectiveVoice? = if (effectCategory.isEmpty()) {
        val ctx = runCatching { applicationContext }.getOrNull() ?: this
        A11yVoiceResolver.resolve(
            context = ctx,
            settings = settings,
            packageName = targetPackage,
            senderName = senderName
        )
    } else {
        null
    }

    internal fun isAppVoiceMatchingLanguage(
        appVoice: EffectiveVoice?,
        languageTag: String
    ): Boolean {
        if (appVoice == null) return false
        val segRaw = languageTag.takeWhile { it.isLetter() }
            .lowercase(Locale.ROOT)
        val segLang = when (segRaw) {
            "ara" -> "ar"
            "eng" -> "en"
            else -> segRaw
        }
        val voiceRaw = appVoice.voiceLanguage?.takeWhile { it.isLetter() }
            ?.lowercase(Locale.ROOT)
            ?: appVoice.voiceId?.let { id ->
                val sub = id.substringBefore('-')
                    .substringBefore('_')
                    .takeWhile { it.isLetter() }
                    .lowercase(Locale.ROOT)
                if (sub.length in 2..3) sub else null
            }
        val voiceLang = when (voiceRaw) {
            "ara" -> "ar"
            "eng" -> "en"
            else -> voiceRaw
        }
        return voiceLang == null || voiceLang == segLang
    }

    /** وصفُ مقطعٍ محلول جاهز للتخليق (بعد تجهيز النص وحل الصوت والتحويل
     *  والتوجيه) — مشترك بين المسارين المتسلسل والمتوازي لتُبنى أشرطةُ
     *  الصوت ومفاتيحُ الكاش نفسها. */
    internal class SegmentParams(
        val text: String,
        val voice: VoiceDescriptor,
        val provider: VoiceProvider,
        val speechRate: Float,
        val pitch: Float,
        val volume: Float,
        val engine: String?,
        val locale: Locale?,
        val voiceName: String?,
        val category: String? = null,
        val voiceSource: String = VoiceResolutionPolicy.SOURCE_LANGUAGE_DEFAULT,
        val voiceChangeReason: String? = null
    )

    /** صوتُ مقطعٍ واحد مخلَّق (شريحاته PCM الخام بلا معاينة) — حصيلة
     *  [synthesizeSegmentRaw] للمسار المتوازي. */
    internal class SegmentAudio(
        val nativeRate: Int,
        val nativeChannels: Int,
        val chunks: List<ByteArray>
    )

    /**
     * تعداد أصوات Acapela من كل مجلدات البحث على الخيط الخلفي مع التخزين
     * المؤقت — لا يُلمس القرص على الخيط الرئيسي، والتكرار بلا إعادة قراءة.
     */
    private data class AcapelaVoiceRoute(
        val voiceName: String?,
        val routeToSystem: Boolean,
        val substitutionReason: String? = null
    )

    /**
     * حل صوت Acapela للغة المقطع: يطابق داخل أصوات نفس اللغة فقط، ويوجه
     * لمحرك النظام عند غياب صوت للغة بدلاً من استعارة صوت من لغة أخرى.
     */
    private suspend fun resolveInstalledAcapelaRoute(
        languageTag: String,
        requestedName: String?,
        isGeneric: Boolean
    ): AcapelaVoiceRoute {
        val acDirs = EmbeddedStorage.allSearchDirs(
            applicationContext,
            EmbeddedStorage.Engine.ACAPELA
        )
        val normTag = normalizeLanguageCode(languageTag)
        val langVoices = collectAcapelaVoices(acDirs).filter {
            it.languageKnown &&
                it.locale.language.isNotBlank() &&
                normalizeLanguageCode(it.locale.language)
                    .equals(normTag, ignoreCase = true)
        }
        val cleanTarget = requestedName
            ?.removePrefix("acapela_embedded:")
            ?.removePrefix("acapela:")
            ?.removePrefix("acapela_")
            ?.substringBefore('(')
            ?.trim()
            .orEmpty()
        if (langVoices.isEmpty()) {
            Log.w(TAG, "LANG_NO_VOICE lang=$normTag")
            return AcapelaVoiceRoute(
                voiceName = requestedName,
                routeToSystem = true,
                substitutionReason = "LANG_NO_VOICE:$normTag"
            )
        }
        if (!isGeneric && cleanTarget.isNotEmpty()) {
            val matched = langVoices.firstOrNull {
                it.voiceName.equals(cleanTarget, true) ||
                    it.id.equals(cleanTarget, true) ||
                    it.rawSpeaker.equals(cleanTarget, true) ||
                    it.displayName.contains(cleanTarget, true)
            }
            if (matched != null) {
                return AcapelaVoiceRoute(
                    voiceName = matched.voiceName,
                    routeToSystem = false,
                    substitutionReason = null
                )
            }
        }
        val savedForLang = runCatching {
            settings.getVoiceForLanguage(languageTag)
                ?: settings.getVoiceForLanguage(normTag)
        }.getOrNull()
            ?.removePrefix("acapela_embedded:")
            ?.removePrefix("acapela:")
            ?.removePrefix("acapela_")
            ?.substringBefore('(')
            ?.trim()
            .orEmpty()
        val savedMatch = if (savedForLang.isNotEmpty()) {
            langVoices.firstOrNull {
                it.voiceName.equals(savedForLang, true) ||
                    it.id.equals(savedForLang, true) ||
                    it.rawSpeaker.equals(savedForLang, true)
            }
        } else null
        val chosen = savedMatch?.voiceName ?: langVoices.first().voiceName
        val reqLabel = cleanTarget.ifEmpty { "default" }
        val reason = if (!isGeneric && cleanTarget.isNotEmpty()) {
            "requested_unavailable_for_lang"
        } else if (savedMatch != null) {
            "saved_voice_for_lang"
        } else {
            "first_installed_for_lang"
        }
        if (!isGeneric && cleanTarget.isNotEmpty() ||
            savedMatch == null && langVoices.size > 1
        ) {
            Log.w(
                TAG,
                "VOICE_SUBSTITUTED lang=$normTag requested=$reqLabel " +
                    "used=$chosen reason=$reason"
            )
        }
        return AcapelaVoiceRoute(
            voiceName = chosen,
            routeToSystem = false,
            substitutionReason = if (
                !isGeneric && cleanTarget.isNotEmpty()
            ) {
                "VOICE_SUBSTITUTED:$reason"
            } else {
                null
            }
        )
    }

    private suspend fun collectAcapelaVoices(
        dirs: List<File>
    ): List<AcapelaVoiceManifest.VoiceInfo> {
        val snapshot = AcapelaVoiceRepository.getSnapshot()
        if (snapshot.isLoaded && snapshot.voices.isNotEmpty()) {
            return snapshot.voices
        }
        return AcapelaVoiceRepository
            .getOrRefreshSnapshot(applicationContext).voices
    }

    /** يحلّ مقطعاً لغوياً كاملاً: تجهيز النص بدليل لغته، حل الصوت مع سقوط
     *  الجهاز الافتراضي، خلاصة أشرطة التحويل (السرعة/النبرة/الصوت)، ثم توجيه
     *  المحرك/اللغة عبر [LanguageSpeechRouter] — خريطةٌ واحدة يعتمدها المساران
     *  المتسلسل والمتوازي فتتطابق أصواتُ النطق ومفاتيحُ الكاش بينهما.
     *  يرجع null عند غياب مزودٍ للمقطع (يُسقَط وحده كدأب المسار المختلط). */
    internal suspend fun resolveSegmentParams(
        segment: Segment,
        readerRate: Float,
        appVoice: EffectiveVoice? = null,
        reqVoiceName: String? = null,
        effectCategory: String = ""
    ): SegmentParams? {
        val segTag = segment.languageTag
        val multiVoiceEnabled = settingsSnapshot.multiVoiceReaderEnabled
        val effectiveRole = if (!multiVoiceEnabled &&
            (segment.role == SpeechRole.DIALOGUE ||
                segment.role == SpeechRole.NARRATION)
        ) {
            SpeechRole.TEXT
        } else {
            segment.role
        }
        val segmentCategory = when (effectiveRole) {
            SpeechRole.EMOJI -> SettingsRepository.VOICE_CATEGORY_EMOJI
            SpeechRole.NUMBER -> SettingsRepository.VOICE_CATEGORY_NUMBERS
            SpeechRole.DIALOGUE ->
                SettingsRepository.VOICE_CATEGORY_DIALOGUE
            SpeechRole.NARRATION ->
                SettingsRepository.VOICE_CATEGORY_NARRATION
            SpeechRole.TEXT -> effectCategory.takeIf { it.isNotEmpty() }
        }
        val isDialogueOrNarration = effectiveRole == SpeechRole.DIALOGUE ||
            effectiveRole == SpeechRole.NARRATION
        val effCategory = if (isDialogueOrNarration) {
            effectCategory.takeIf { it.isNotEmpty() }
        } else {
            segmentCategory
        }
        val segRate = requestHandler.getSpeechRateFor(segTag, effCategory)
        val segPitch = requestHandler.getPitchFor(segTag, effCategory)
        val segVolume = requestHandler.getVolumeFor(segTag, effCategory)
        // الرقم البحت أو الإيموجي مع صوتٍ محفوظ لفئته
        val convert = emojiCategoryTarget(segment)
            ?: numbersCategoryTarget(segment)
            ?: resolveConvertTarget(segTag)
        val segLang = normalizeLanguageCode(segTag)
        val convertLang = convert?.convertLocale?.language
        val normConvertLang = convertLang?.let { normalizeLanguageCode(it) }
        val matches = normConvertLang == null || segLang == normConvertLang
        // **سرعة النطق في المسار المختلط — نموذج الضرب مطابق للمسار الأحادي:**
        // readerRate (معامل القارئ المنقول كوسيط من onSynthesizeText) أساسٌ
        // يُضرب في معامل LORD؛ وعند تفعيل «اتبع سرعة القارئ» المعامل = 1.0.
        // (لم يكن المسار المختلط يرى request إطلاقاً فتُنطق مقاطعه دائماً
        //  بسرعة LORD المطلقة ويُخالف المسار الأحادي — كان عيباً متوارثاً.)
        val convertRate = convert?.convertRate?.takeIf { it != 1.0f }
        // بند ١١: نفس قاعدة المسار الأحادي — مضاعف LORD = 1.0 عند اتباع
        // سرعة القارئ بلا استثناء (كان segRate يُضرب فيُخالف الأحادي).
        val followReader = settingsSnapshot.followReaderRateEnabled
        val nateqMultiplier: Float = if (followReader) {
            1.0f
        } else {
            convertRate ?: segRate
        }
        val userRate = computeFinalSpeechRate(
            readerRate, nateqMultiplier, 1.0f
        )
        val dynEnabled = settingsSnapshot.dynamicSpeedEnabled
        val dynFactor = if (dynEnabled) {
            SpeechPlanner.dynamicSpeedFactor(
                SpeechPlanItem(
                    text = segment.text,
                    languageTag = segTag,
                    role = segment.role,
                    engine = null,
                    voiceId = null
                )
            )
        } else {
            1.0f
        }
        val appRate = if (segment.role == SpeechRole.TEXT) {
            appVoice?.speechRate
        } else {
            null
        }
        val ratePlan = SpeechRatePolicy.planRate(
            userRate = userRate,
            dynamicSpeedEnabled = dynEnabled,
            dynamicFactor = dynFactor,
            boost = currentSpeechBoost(),
            appFactor = appRate ?: 1.0f,
            role = segment.role
        )
        val finalRate = ratePlan.rateSent
        Log.i(
            TAG,
            "[SpeechRatePlan] path=segment role=${segment.role} " +
                "rateUser=${ratePlan.rateUser} " +
                "ratePlanned=${ratePlan.ratePlanned} " +
                "rateSent=${ratePlan.rateSent} " +
                "factor=${ratePlan.appliedFactor} " +
                "source=${ratePlan.factorSource}"
        )
        val convertedPitch = convert?.convertPitch?.takeIf { it != 1.0f }
        val basePitch = convertedPitch ?: segPitch
        val appPitch = if (segment.role == SpeechRole.TEXT) {
            appVoice?.pitch
        } else {
            null
        }
        val finalPitch = if (appPitch != null) {
            (basePitch * appPitch).coerceIn(0.2f, 2.0f)
        } else {
            basePitch
        }
        val baseVolume = convert?.convertVolume?.takeIf { it != 1.0f }
            ?: segVolume
        val appVol = if (segment.role == SpeechRole.TEXT) {
            appVoice?.volume
        } else {
            null
        }
        val finalVolume = if (appVol != null) {
            computeFinalVolume(appVol, currentVolumeBoost())
        } else {
            computeFinalVolume(baseVolume, currentVolumeBoost())
        }
        val routed = LanguageSpeechRouter.route(
            matchesRequest = matches,
            convertEngine = convert?.convertEngine,
            convertVoiceName = convert?.convertVoiceName,
            perLanguageEngine = settings.getEngineForLanguage(segTag),
            perLanguageVoiceName = settings.getVoiceForLanguage(segTag),
            defaultEngine = null
        )
        val applyVoice = if (
            segment.role == SpeechRole.TEXT &&
            isAppVoiceMatchingLanguage(appVoice, segTag)
        ) {
            appVoice
        } else {
            if (appVoice != null && segment.role == SpeechRole.TEXT) {
                Log.i(
                    "NateqTtsService",
                    "App voice language mismatch for segment: " +
                        "voiceLang=${appVoice.voiceLanguage}, tag=$segTag"
                )
            }
            null
        }
        val resolvedSegment = VoiceResolutionPolicy.resolveSegmentVoice(
            role = effectiveRole,
            languageTag = segTag,
            settings = settings,
            appVoice = applyVoice,
            contactVoice = null
        )
        val targetEngine = resolvedSegment.engine
        val targetVoiceName = resolvedSegment.voiceName
        // **بند التشكيل الشرطي:** تُمرَّر حزمةُ المحرك المحسومة إلى
        // [TextProcessor.process] — المحركات التي تفهم التشكيل العربي
        // تحتفظ به في الناتج (مسار الاستعادة) بدل تجريده دائماً.
        val processed = if (segment.role == SpeechRole.EMOJI) {
            segment.text
        } else {
            textProcessor.process(
                segment.text, segTag, targetEngine,
                applyDictionary = false
            )
        }
        val speechText = prepareArabicForEngine(
            processed, segTag, targetEngine
        )
        val (voice, foundProvider) = resolveVoiceWithFallback(segTag)
        val provider = if (targetEngine != null) {
            catalog.findProvider(targetEngine) ?: foundProvider
        } else {
            foundProvider
        }
        if (provider == null) {
            Log.w(TAG,
            "synthesizeMixed: لا مزود لمقطع $segTag —" +
            " يُسقط وحده: ${segment.text}")
            return null
        }
        val isVoc = targetEngine ==
            VocalizerEmbeddedVoiceProvider.PROVIDER_ID ||
            targetEngine == HostProtocol.ENGINE_VOCALIZER ||
            targetEngine == "vocalizer" ||
            provider.providerId ==
            VocalizerEmbeddedVoiceProvider.PROVIDER_ID
        val isMs = targetEngine ==
            MicrosoftEmbeddedVoiceProvider.PROVIDER_ID ||
            targetEngine == HostProtocol.ENGINE_MICROSOFT ||
            targetEngine == "microsoft" ||
            provider.providerId ==
            MicrosoftEmbeddedVoiceProvider.PROVIDER_ID
        val isAcapela = targetEngine ==
            AcapelaEmbeddedVoiceProvider.PROVIDER_ID ||
            targetEngine == HostProtocol.ENGINE_ACAPELA ||
            targetEngine == "acapela" ||
            provider.providerId ==
            AcapelaEmbeddedVoiceProvider.PROVIDER_ID
        val isGeneric = targetVoiceName.isNullOrBlank() ||
            targetVoiceName.equals("Device Default", true) ||
            targetVoiceName.equals("ar-EG", true) ||
            targetVoiceName.equals("en-US", true) ||
            targetVoiceName.equals("ar", true) ||
            targetVoiceName.equals("en", true)
        var finalUsedEngine = targetEngine
        var finalProvider: VoiceProvider = provider
        var vocVoiceMatched = false
        var repairedEnSegOverride: String? = null
        val hasSysProvider = catalog.findProvider(
            SystemVoiceProvider.SYSTEM_PROVIDER_ID
        ) != null
        val providerMissingForEnglish = LanguageCode.isEnglish(segTag) &&
            !hasEnglishVoiceInEngine(isVoc, isMs, isAcapela) &&
            !(isAcapela && hasSysProvider)
        if (providerMissingForEnglish) {
            val (repEng, repVoice) = VoiceResolutionPolicy
                .repairLanguageVoice(
                    context = applicationContext,
                    languageTag = segTag,
                    engine = targetEngine,
                    voiceId = targetVoiceName
                )
            if (repVoice.isNullOrBlank()) {
                reportAndAnnounceMissingEnglishVoice(
                    speechText = speechText,
                    requestedEngine = targetEngine,
                    requestedVoice = targetVoiceName ?: voice.id
                )
                return null
            } else {
                finalUsedEngine = repEng
                finalProvider = repEng?.let {
                    catalog.findProvider(it)
                } ?: foundProvider ?: provider
                repairedEnSegOverride = repVoice
            }
        }

        var acapelaSegReason: String? = null
        val resolvedVoiceName = if (repairedEnSegOverride != null) {
            repairedEnSegOverride
        } else if (isVoc) {
            val installedVoc = installedVocalizerVoicesForSpeech()
            val hasVocVoice = hasInstalledVoiceForLanguage(
                segTag, installedVoc
            )
            if (!hasVocVoice) {
                Log.w(
                    TAG,
                    "لا أصوات Vocalizer مثبتة للغة $segTag — " +
                        "سقوط صريح إلى المحرك النظامي"
                )
                finalUsedEngine = null
                finalProvider = foundProvider ?: provider
                targetVoiceName
            } else {
                val requested = if (isGeneric) "" else
                    targetVoiceName.orEmpty()
                val decision = resolveInstalledVocalizerVoice(
                    applicationContext, requested, segTag, installedVoc
                )
                vocVoiceMatched = decision.matched
                if (requested.isNotEmpty() &&
                    !decision.name.equals(requested, true)
                ) {
                    Log.w(
                        TAG,
                        "تحويل صوت Vocalizer: المطلوب [$requested] " +
                            "-> المستخدم [${decision.name}] " +
                            "(${decision.reason})"
                    )
                }
                decision.name
            }
        } else if (isMs) {
            val msBase = MicrosoftDownloader.getMicrosoftBaseDir(
                applicationContext
            )
            val msItems = MicrosoftModelCatalog.getItems(
                applicationContext
            )
            val installedAr = msItems.firstOrNull {
                LanguageCode.isArabic(it.languageCategory) &&
                    MicrosoftModelCatalog.isVoiceInstalled(msBase, it)
            }?.voiceName
            val installedEn = msItems.firstOrNull {
                LanguageCode.isEnglish(it.languageCategory) &&
                    MicrosoftModelCatalog.isVoiceInstalled(msBase, it)
            }?.voiceName
            val hasMsVoice = if (LanguageCode.isArabic(segTag)) {
                installedAr != null
            } else if (LanguageCode.isEnglish(segTag)) {
                installedEn != null
            } else false
            if (!hasMsVoice) {
                finalUsedEngine = null
                finalProvider = foundProvider ?: provider
                targetVoiceName
            } else {
                val fallbackVoice = if (LanguageCode.isArabic(segTag)) {
                    installedAr ?: "Salma"
                } else {
                    installedEn ?: "Jenny"
                }
                if (isGeneric) {
                    fallbackVoice
                } else {
                    val matchedItem = MicrosoftModelCatalog
                        .findItemByNameOrModel(
                            applicationContext, targetVoiceName.orEmpty()
                        )
                    val isInstalled = matchedItem != null &&
                        MicrosoftModelCatalog.isVoiceInstalled(
                            msBase, matchedItem
                        )
                    if (isInstalled) {
                        matchedItem?.voiceName ?: fallbackVoice
                    } else {
                        fallbackVoice
                    }
                }
            }
        } else if (isAcapela) {
            val route = resolveInstalledAcapelaRoute(
                languageTag = segTag,
                requestedName = targetVoiceName,
                isGeneric = isGeneric
            )
            acapelaSegReason = route.substitutionReason
            if (route.routeToSystem) {
                finalUsedEngine = null
                finalProvider = catalog.findProvider(
                    SystemVoiceProvider.SYSTEM_PROVIDER_ID
                ) ?: foundProvider ?: provider
                targetVoiceName
            } else {
                route.voiceName
            }
        } else {
            targetVoiceName
        }

        var fallbackReason: String? = acapelaSegReason
        var waitDurationMs = 0L
        var hostReady = true

        val isNumericRole = segment.role == SpeechRole.NUMBER ||
            segment.role == SpeechRole.EMOJI

        var finalUsedVoiceName = resolvedVoiceName

        if (isNumericRole) {
            if (isVoc && !vocVoiceMatched && !isGeneric) {
                fallbackReason = "voice_missing"
            } else if (
                targetEngine != null &&
                !VisibleEngines.isVisible(targetEngine)
            ) {
                fallbackReason = "engine_hidden"
            }
            if (fallbackReason != null) {
                finalUsedEngine = routed.engine
                finalUsedVoiceName = routed.voiceName ?:
                    settings.getPreferredVoiceId(segTag) ?:
                    VoiceIdContract.createId(segTag)
            }
        }

        if (settingsSnapshot.languageDiagnosticsEnabled) {
            Log.d(
                "NateqLang",
                "[TTS-SEG] " +
                    "text=${TextLogFingerprint.describe(
                        speechText, includeFull = true
                    )}, role=${segment.role}, tag='$segTag', " +
                    "engine='$finalUsedEngine', voice='$finalUsedVoiceName', " +
                    "source='${resolvedSegment.source}'"
            )
        }
        val isSafe = CrashGuard.isSafeModeActive(applicationContext)
        val isCatEm = effCategory != null &&
            CategoryFailureTracker.isEmergencyActive(effCategory)
        val isEmergency = isSafe || isCatEm

        val effTargetEngine: String?
        val effVoiceName: String?
        val effRate: Float
        val effPitch: Float
        val effVol: Float

        if (isEmergency &&
            (LanguageCode.isArabic(segTag) || convert?.convertEngine == null)
        ) {
            val em = EmergencyVoice.load(applicationContext)
            effTargetEngine = if (em.isSaved) em.engine else null
            effVoiceName = if (em.isSaved) em.voice else null
            // معدل الطلب الفعلي يبقى كما هو في حالة الطوارئ فلا يهبط
            // إلى 1.0 عند تعثّر المحرك (وهو عَرَض «البطء»).
            effRate = finalRate
            effPitch = if (em.isSaved) em.pitch else finalPitch
            effVol = if (em.isSaved) em.volume else finalVolume
        } else {
            effTargetEngine = finalUsedEngine
            effVoiceName = finalUsedVoiceName
            effRate = finalRate
            effPitch = finalPitch
            effVol = finalVolume
        }
        val effProvider = if (effTargetEngine != null) {
            catalog.findProvider(effTargetEngine) ?: finalProvider
        } else {
            finalProvider
        }
        val sentRate = SpeechRatePolicy.clamp(effRate)
        SpeechPlanner.recordResolvedSegmentRates(
            role = segment.role,
            textLength = segment.text.length,
            rateUser = ratePlan.rateUser,
            ratePlanned = ratePlan.ratePlanned,
            rateSent = sentRate,
            appliedFactor = ratePlan.appliedFactor,
            factorSource = ratePlan.factorSource,
            voiceId = effVoiceName ?: voice.id,
            engine = effTargetEngine ?: effProvider.providerId,
            voiceSource = resolvedSegment.source,
            voiceChangeReason = fallbackReason
        )
        return SegmentParams(
            speechText, voice, effProvider, sentRate, effPitch,
            effVol, effTargetEngine,
            if (matches) {
                convert?.convertLocale
                    ?: Locale.forLanguageTag(segTag)
            } else {
                Locale.forLanguageTag(segTag)
            },
            effVoiceName,
            segmentCategory,
            voiceSource = resolvedSegment.source,
            voiceChangeReason = fallbackReason
        )
    }

    /** يخلّق مقطعاً واحداً ويجمع شريحاته الخام (نسخٌ مستقلة لأن المزوّد يعيد
     *  كل شريحةٍ لمسبحه بعد ندائها) — خطوةُ العمل الموازي في
     *  [synthesizeParallel].
     *
     *  **حارس عدم الإسقاط الصامت (الإصلاح الجذري):** كان الفشل يُعيد
     *  `null` فيُسقط المقطعُ بصمت — كلماتٌ كاملة تختفي بلا صوت ولا
     *  خطأ، فيبدو للنصّ «تحسّنٌ» لكنه لا يكتمل (شكواه المُبلَّغة بعد
     *  1.6.1). الآن يُقسَّم المقطعُ المتعثّر إلى أنصاف عند الفشل
     *  ([splitOnFailureBoundary]) فيُنطق كلُّ ما يُنطق منه، ولا يُنسى
     *  نصٌّ إلا بخطأٍ صريح لغيره. */
    /**
     * تنفيذ تخليق المقطع الفعلي مع تقسيم الأجزاء عند الفشل.
     */
    private suspend fun doSynthesizeSegment(
        segment: Segment,
        readerRate: Float,
        effectCategory: String = "",
        appVoice: EffectiveVoice? = null,
        reqVoiceName: String? = null,
        onResolved: ((engine: String?, voice: String?) -> Unit)? = null
    ): SegmentAudio? {
        val params = resolveSegmentParams(
            segment, readerRate, appVoice, reqVoiceName, effectCategory
        ) ?: return null
        if (params.text.isBlank()) {
            return SegmentAudio(
                nativeRate = 22050,
                nativeChannels = 1,
                chunks = emptyList()
            )
        }
        onResolved?.invoke(params.engine, params.voiceName ?: params.voice.id)
        recordLastUsedEngine(params.engine)
        VoiceReadinessCoordinator.recordActuallyUsedVoice(
            params.engine,
            params.voiceName ?: params.voice.id
        )
        val chunks = ArrayList<ByteArray>()
        var nativeRate = 0
        var nativeChannels = 1
        val pieceBudgets = splitOnFailureBoundary(params.text)
        if (pieceBudgets.size > 1) {
            Log.w(
                TAG,
                "synthesizeSegment: المقطع ${segment.languageTag}" +
                    " (${params.text.length} حرفاً) سيُقسَّم إلى" +
                    " ${pieceBudgets.size} عند الفشل فقط"
            )
        }
        for (piece in pieceBudgets) {
            val produced = try {
                var pieceRate = 0
                var pieceChannels = 1
                params.provider.synthesize(
                    piece,
                    params.voice,
                    params.speechRate,
                    params.pitch,
                    params.volume,
                    { sampleRateInHz, channelCount ->
                        pieceRate = sampleRateInHz
                        pieceChannels = channelCount
                    },
                    { chunk, validLength ->
                        if (validLength > 0) {
                            chunks.add(chunk.copyOf(validLength))
                        }
                    },
                    params.engine,
                    params.locale,
                    params.voiceName,
                    params.category ?: effectCategory
                )
                if (pieceRate > 0) {
                    nativeRate = pieceRate
                    nativeChannels = pieceChannels
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(
                    TAG,
                    "synthesizeSegment: جزء ${piece.length} حرفاً" +
                        " من مقطع ${segment.languageTag} فشل" +
                        " — يُتخطّى صراحةً لا بصمت",
                    t
                )
                false
            }
            if (!produced && pieceBudgets.size == 1) {
                return null
            }
        }
        return if (chunks.isEmpty()) null
        else SegmentAudio(nativeRate, nativeChannels, chunks)
    }

    /**
     * تخليق مقطع مع إعادة المحاولة مرة واحدة بعد 120ms عند الفشل، ثم
     * التراجع لصوت اللغة العادي، وتسجيل المقاطع المحذوفة
     * (الجولة 50 - الأمر 3 البند 1).
     */
    internal suspend fun synthesizeSegmentRaw(
        segment: Segment,
        readerRate: Float,
        effectCategory: String = "",
        appVoice: EffectiveVoice? = null,
        reqVoiceName: String? = null,
        onMetric: ((SpeechLatencyTracker.SegmentMetric) -> Unit)? = null
    ): SegmentAudio? {
        if (segment.text.isBlank()) {
            return SegmentAudio(
                nativeRate = 22050,
                nativeChannels = 1,
                chunks = emptyList()
            )
        }
        val startUptime = SystemClock.uptimeMillis()
        var attempts = 1
        var resolvedEngine: String? = null
        var resolvedVoiceId: String? = null

        var audio = doSynthesizeSegment(
            segment, readerRate, effectCategory, appVoice, reqVoiceName
        ) { eng, v ->
            resolvedEngine = eng
            resolvedVoiceId = v
        }

        // أقصى محاولة واحدة لنفس المحرك والصوت: منع إعادة المحاولة التلقائية
        if (audio == null) {
            attempts = 2
            val fallbackSegment = segment.copy(role = SpeechRole.TEXT)
            audio = doSynthesizeSegment(
                fallbackSegment, readerRate, "", null, null
            ) { eng, v ->
                resolvedEngine = eng
                resolvedVoiceId = v
            }
        }

        val endUptime = SystemClock.uptimeMillis()
        val success = (audio != null)
        if (attempts == 2 && success) {
            SpeechFallbackTracker.record(
                text = segment.text,
                languageTag = segment.languageTag,
                requestedEngine = "segment_role",
                requestedVoice = "role_voice",
                actualEngine = resolvedEngine ?: "default",
                actualVoice = resolvedVoiceId ?: "default",
                isFallback = true,
                fallbackReason = "تعثر نطق فئة المقطع والتراجع للصوت النصي"
            )
        }
        if (!success && !segment.text.isBlank()) {
            Log.w(TAG, "مقطع محذوف: len=${segment.text.length}")
            SpeechLatencyTracker.recordDroppedSegment(segment.text)
        }

        onMetric?.invoke(
            SpeechLatencyTracker.SegmentMetric(
                text = segment.text,
                engine = resolvedEngine,
                voiceId = resolvedVoiceId,
                startUptimeMs = startUptime,
                endUptimeMs = endUptime,
                durationMs = endUptime - startUptime,
                attempts = attempts,
                success = success
            )
        )

        return audio
    }

    private fun isCriticalNumericSegment(segment: Segment): Boolean {
        if (segment.role == SpeechRole.NUMBER) return true
        if (segment.isNumericOnly()) return true
        if (segment.text.any { it.isDigit() || it in '\u0660'..'\u0669' }) {
            return true
        }
        return NumberWordDetector.hasNumberWord(segment.text)
    }

    private fun emitMixedChunk(
        chunk: ByteArray,
        validLength: Int,
        nativeRate: Int,
        nativeChannels: Int,
        phase: LongArray,
        crossfader: ChunkCrossfader,
        maxBytes: Int,
        started: () -> Boolean,
        markStarted: () -> Unit,
        callback: SynthesisCallback
    ): Int {
        val rate = if (nativeRate > 0) nativeRate else MIN_UNIFIED_RATE
        val required = PcmResampler.convertedByteCount(
            chunk, 0, validLength, rate,
            nativeChannels, MIXED_UNIFIED_RATE
        )
        if (required <= 0) return 0
        // +2 بايت: النافذةُ المستمرة قد تُخرج فريماً زائداً عن التقدير
        // الطازج (نصفَ فريمٍ متبقياً عبر حدود الدفعة) فلا يُقصّ صوتٌ
        // عند كل فتحة بين دفعتين.
        val mono = pcmBufferPool.acquire(required + 2)
        try {
            val written = PcmResampler.convertInto(
                chunk, 0, validLength, rate,
                nativeChannels, MIXED_UNIFIED_RATE, mono, 0, phase
            )
            if (written <= 0) return 0
            val emitLen = crossfader.process(mono, written)
            if (emitLen <= 0) return 0
            if (!started()) {
                callback.start(
                    /* sampleRateInHz = */ MIXED_UNIFIED_RATE,
                    /* audioFormat = */ PCM_16BIT,
                    /* channelCount = */ 1
                )
                markStarted()
            }
            var offset = 0
            while (offset < emitLen) {
                val bytesToWrite = minOf(maxBytes, emitLen - offset)
                callback.audioAvailable(mono, offset, bytesToWrite)
                offset += bytesToWrite
            }
            return emitLen
        } finally {
            pcmBufferPool.release(mono)
        }
    }

    /** يبثّ الذيلَ المحجوز من [crossfader] (عيّنات الشريحة الأخيرة التي
     *  احتجزها الدمج) عند نهاية النطق فيصل الصوتُ تماماً بلا اقتطاع. */
    private fun emitCrossfadeTail(
        crossfader: ChunkCrossfader,
        maxBytes: Int,
        started: () -> Boolean,
        markStarted: () -> Unit,
        callback: SynthesisCallback
    ) {
        val frames = crossfader.pendingFrames
        if (frames <= 0) return
        val out = pcmBufferPool.acquire(frames * 2)
        try {
            crossfader.copyPending(out, 0)
            if (!started()) {
                callback.start(
                    /* sampleRateInHz = */ MIXED_UNIFIED_RATE,
                    /* audioFormat = */ PCM_16BIT,
                    /* channelCount = */ 1
                )
                markStarted()
            }
            var offset = 0
            while (offset < frames * 2) {
                val bytesToWrite = minOf(maxBytes, frames * 2 - offset)
                callback.audioAvailable(out, offset, bytesToWrite)
                offset += bytesToWrite
            }
        } finally {
            pcmBufferPool.release(out)
        }
    }

    /**
     * المسار المتسلسل المتدفق (النص الطويل أو المقطع المفرد): يُخلَّق كل
     * مقطعٍ وتُبثّ شريحتُه بالترتيب فور إنتاجها — الذروة = أكبر مقطعٍ وحده
     * لا مجموع النص — مع إبقاء التعامل مع المخازن كما كان حرفياً (بند 2.4:
     * إرجاع المخزن حتمياً). مقطعٌ يعجز محركُه يُسقط وحده ويُكمل البقية.
     */
    private suspend fun synthesizeMixedSequential(
        segments: List<Segment>,
        readerRate: Float,
        callback: SynthesisCallback,
        effectCategory: String = "",
        appVoice: EffectiveVoice? = null,
        reqVoiceName: String? = null,
        onFirstByteEmitted: (() -> Unit)? = null,
        onSegmentMetric: ((SpeechLatencyTracker.SegmentMetric) -> Unit)? = null
    ) {
        var started = false
        var skippedSegments = 0
        var hadCriticalDrop = false
        val maxBytes = callback.maxBufferSize
        val crossfader = ChunkCrossfader(CROSSFADE_FRAMES)
        var lastSegmentEndUptime = -1L
        var prevSegVoice: String? = null
        var prevSegLang: String? = null
        val multiVoiceOn = settingsSnapshot.multiVoiceReaderEnabled
        for (segment in segments) {
            val segStart = SystemClock.uptimeMillis()
            val gap = if (lastSegmentEndUptime > 0L) {
                (segStart - lastSegmentEndUptime).coerceAtLeast(0L)
            } else {
                0L
            }
            val params = resolveSegmentParams(
                segment, readerRate, appVoice, reqVoiceName, effectCategory
            )
            if (params == null) {
                skippedSegments++
                crossfader.onSegmentSkipped()
                if (isCriticalNumericSegment(segment)) {
                    hadCriticalDrop = true
                }
                Log.w(
                    TAG,
                    "synthesizeMixed: لا مزود لمقطع " +
                        "${segment.languageTag} — يُعدّ متجاوَزاً"
                )
                continue
            }
            val resolvedVoice = params.voiceName ?: params.voice.id
            if (prevSegVoice != null && resolvedVoice != prevSegVoice) {
                val changeReason = params.voiceChangeReason ?: when {
                    segment.role == SpeechRole.DIALOGUE ||
                        segment.role == SpeechRole.NARRATION ->
                        "multi_voice_role"
                    segment.role == SpeechRole.EMOJI ||
                        segment.role == SpeechRole.NUMBER ->
                        "category_override"
                    prevSegLang != segment.languageTag -> "language_switch"
                    else -> "voice_resolution"
                }
                Log.i(
                    TAG,
                    "[VoiceChangeInsideUtterance] from='$prevSegVoice' " +
                        "to='$resolvedVoice' reason='$changeReason' " +
                        "source='${params.voiceSource}' " +
                        "multiVoice=$multiVoiceOn"
                )
            }
            prevSegVoice = resolvedVoice
            prevSegLang = segment.languageTag
            SpeechRoutingLog.record(
                context = applicationContext,
                text = segment.text,
                language = segment.languageTag,
                role = segment.role.name,
                requestedVoice = reqVoiceName ?: params.voice.id,
                usedVoice = resolvedVoice,
                engine = params.engine ?: params.provider.providerId,
                substitutionReason = params.voiceChangeReason
            )
            recordLastUsedEngine(params.engine)
            VoiceReadinessCoordinator.recordActuallyUsedVoice(
                params.engine,
                params.voiceName ?: params.voice.id
            )
            var nativeRate = 0
            var nativeChannels = 1
            val phase = LongArray(4)
            for (piece in splitOnFailureBoundary(params.text)) {
                var producedHere = false
                try {
                    params.provider.synthesize(
                        piece,
                        params.voice,
                        params.speechRate,
                        params.pitch,
                        params.volume,
                        { sampleRateInHz, channelCount ->
                            nativeRate = sampleRateInHz
                            nativeChannels = channelCount
                        },
                        { chunk, validLength ->
                            producedHere = true
                            emitMixedChunk(
                                chunk, validLength, nativeRate,
                                nativeChannels, phase, crossfader,
                                maxBytes, { started },
                                {
                                    started = true
                                    onFirstByteEmitted?.invoke()
                                },
                                callback
                            )
                        },
                        params.engine,
                        params.locale,
                        params.voiceName,
                        params.category ?: effectCategory
                    )
                } catch (e: CancellationException) {
                    crossfader.reset()
                    throw e
                } catch (t: Throwable) {
                    Log.w(
                        TAG,
                        "synthesizeMixed: جزء ${piece.length} حرفاً من" +
                            " مقطع ${segment.languageTag} فشل تخليقه",
                        t
                    )
                }
                if (!producedHere &&
                    LanguageCode.isEnglish(segment.languageTag)
                ) {
                    val (repEng, repVoice) = VoiceResolutionPolicy
                        .repairLanguageVoice(
                            context = applicationContext,
                            languageTag = segment.languageTag,
                            engine = params.engine,
                            voiceId = params.voiceName ?: params.voice.id
                        )
                    val repProvider = repEng?.let { catalog.findProvider(it) }
                    if (!repVoice.isNullOrBlank() && repProvider != null &&
                        (!repVoice.equals(params.voiceName, true) ||
                            repEng != params.engine)
                    ) {
                        val repDesc = VoiceDescriptor(
                            id = repVoice,
                            providerId = repProvider.providerId,
                            displayName = repVoice,
                            locale = params.locale
                                ?: Locale.forLanguageTag(segment.languageTag)
                        )
                        try {
                            repProvider.synthesize(
                                piece,
                                repDesc,
                                params.speechRate,
                                params.pitch,
                                params.volume,
                                { sampleRateInHz, channelCount ->
                                    nativeRate = sampleRateInHz
                                    nativeChannels = channelCount
                                },
                                { chunk, validLength ->
                                    producedHere = true
                                    emitMixedChunk(
                                        chunk, validLength, nativeRate,
                                        nativeChannels, phase, crossfader,
                                        maxBytes, { started },
                                        {
                                            started = true
                                            onFirstByteEmitted?.invoke()
                                        },
                                        callback
                                    )
                                },
                                repEng,
                                params.locale,
                                repVoice,
                                params.category ?: effectCategory
                            )
                            if (producedHere) {
                                SpeechFallbackTracker.record(
                                    text = piece,
                                    languageTag = LanguageCode.EN.tag,
                                    requestedEngine = params.engine,
                                    requestedVoice = params.voiceName
                                        ?: params.voice.id,
                                    actualEngine = repEng,
                                    actualVoice = repVoice,
                                    isFallback = true,
                                    fallbackReason = "إعادة محاولة صوت إنجليزي"
                                )
                            }
                        } catch (e: CancellationException) {
                            crossfader.reset()
                            throw e
                        } catch (_: Throwable) {
                        }
                    }
                    if (!producedHere) {
                        reportAndAnnounceMissingEnglishVoice(
                            speechText = piece,
                            requestedEngine = params.engine,
                            requestedVoice = params.voiceName ?: params.voice.id
                        )
                    }
                }
                if (!producedHere) {
                    val cat = params.category ?: effectCategory.ifBlank {
                        "default"
                    }
                    CategoryFailureTracker.recordFailure(cat)
                    skippedSegments++
                    crossfader.onSegmentSkipped()
                    if (isCriticalNumericSegment(segment)) {
                        hadCriticalDrop = true
                    }
                } else {
                    val cat = params.category ?: effectCategory.ifBlank {
                        "default"
                    }
                    CategoryFailureTracker.recordSuccess(cat)
                    crossfader.onSegmentComplete()
                }
            }
            val segEnd = SystemClock.uptimeMillis()
            lastSegmentEndUptime = segEnd
            onSegmentMetric?.invoke(
                SpeechLatencyTracker.SegmentMetric(
                    text = segment.text,
                    engine = params.engine,
                    voiceId = params.voice.id,
                    startUptimeMs = segStart,
                    endUptimeMs = segEnd,
                    durationMs = segEnd - segStart,
                    attempts = 1,
                    success = !hadCriticalDrop,
                    gapBeforeMs = gap
                )
            )
        }
        if (skippedSegments > 0) {
            Log.e(
                TAG,
                "synthesizeMixed: ${skippedSegments} جزءاً لم يُنطق" +
                    " — النصُّ الناطق ناقص (${segments.size} مقطعاً)"
            )
        }
        if (hadCriticalDrop) {
            crossfader.reset()
            callback.error()
            return
        }
        emitCrossfadeTail(
            crossfader, maxBytes, { started },
            {
                started = true
                onFirstByteEmitted?.invoke()
            },
            callback
        )
        if (!started) {
            crossfader.reset()
            callback.error()
            return
        }
        callback.done()
    }

    internal suspend fun synthesizeParallel(
        segments: List<Segment>,
        readerRate: Float,
        callback: SynthesisCallback,
        effectCategory: String = "",
        appVoice: EffectiveVoice? = null,
        reqVoiceName: String? = null,
        onFirstByteEmitted: (() -> Unit)? = null,
        onSegmentMetric: ((SpeechLatencyTracker.SegmentMetric) -> Unit)? = null
    ): Unit = coroutineScope {
        // نافذة look-ahead محدودة: يُخلَّق المقطع N+1 أثناء بث N
        // بحدود [PARALLEL_LOOKAHEAD] و[PARALLEL_MAX_RETAINED_BYTES]،
        // مع الحفاظ على ترتيب الإخراج وعدم إسقاط الجملة عند فشل مقطع
        // غير حرج (الأرقام حرجة). إعادة واحدة قبل الإسقاط تتم داخل
        // synthesizeSegmentRaw.
        val deferreds = ArrayList<kotlinx.coroutines.Deferred<SegmentAudio?>>()
        val producedBytes = java.util.concurrent.ConcurrentHashMap<Int, Long>()
        var nextToLaunch = 0
        var consumedCount = 0

        fun retainedBytes(): Long {
            var total = 0L
            for (i in consumedCount until deferreds.size) {
                total += producedBytes[i] ?: 0L
            }
            return total
        }

        fun fillWindow() {
            while (nextToLaunch < segments.size &&
                nextToLaunch - consumedCount < PARALLEL_LOOKAHEAD &&
                retainedBytes() < PARALLEL_MAX_RETAINED_BYTES
            ) {
                val index = nextToLaunch
                val segment = segments[index]
                nextToLaunch++
                deferreds.add(async(AppDispatchers.io) {
                    val audio = synthesizeSegmentRaw(
                        segment, readerRate, effectCategory,
                        appVoice, reqVoiceName, onSegmentMetric
                    )
                    producedBytes[index] = audio?.chunks?.sumOf {
                        it.size.toLong()
                    } ?: 0L
                    audio
                })
            }
        }

        fun cancelPending(fromIndex: Int) {
            for (i in fromIndex until deferreds.size) {
                deferreds[i].cancel()
            }
        }

        fillWindow()
        var started = false
        val maxBytes = callback.maxBufferSize
        val crossfader = ChunkCrossfader(CROSSFADE_FRAMES)
        var hadCriticalDrop = false
        var criticalDropIndex = -1

        try {
            for (index in segments.indices) {
                val deferred = deferreds[index]
                val segment = segments[index]
                val cat = when (segment.role) {
                    SpeechRole.NUMBER ->
                        SettingsRepository.VOICE_CATEGORY_NUMBERS
                    SpeechRole.EMOJI ->
                        SettingsRepository.VOICE_CATEGORY_EMOJI
                    SpeechRole.DIALOGUE ->
                        SettingsRepository.VOICE_CATEGORY_DIALOGUE
                    SpeechRole.NARRATION ->
                        SettingsRepository.VOICE_CATEGORY_NARRATION
                    SpeechRole.TEXT -> effectCategory.ifBlank {
                        "default"
                    }
                }
                val audio = try {
                    deferred.await()
                } catch (e: CancellationException) {
                    crossfader.reset()
                    cancelPending(index + 1)
                    throw e
                }
                if (audio == null) {
                    CategoryFailureTracker.recordFailure(cat)
                    crossfader.onSegmentSkipped()
                    if (isCriticalNumericSegment(segment)) {
                        hadCriticalDrop = true
                        criticalDropIndex = index
                        Log.w(
                            TAG,
                            "synthesizeParallel: dropped critical segment " +
                                segment.text
                        )
                        break
                    }
                    producedBytes.remove(index)
                    consumedCount++
                    fillWindow()
                    continue
                }
                CategoryFailureTracker.recordSuccess(cat)
                val phase = LongArray(4)
                for (chunk in audio.chunks) {
                    emitMixedChunk(
                        chunk, chunk.size,
                        audio.nativeRate, audio.nativeChannels,
                        phase, crossfader, maxBytes,
                        { started },
                        {
                            started = true
                            onFirstByteEmitted?.invoke()
                        },
                        callback
                    )
                }
                crossfader.onSegmentComplete()
                // استُهلك المقطع فأُطلق سراح بايتاته ومنافذه للنافذة التالية.
                producedBytes.remove(index)
                consumedCount++
                fillWindow()
            }
        } finally {
            // عند الخروج المبكر (إلغاء/إسقاط حرج) ألغِ المقاطع المسبقة
            // غير المستهلكة حتى لا تُهدر CPU/ذاكرة.
            val from = if (hadCriticalDrop) {
                criticalDropIndex + 1
            } else {
                consumedCount
            }
            cancelPending(from)
        }

        if (hadCriticalDrop) {
            crossfader.reset()
            callback.error()
            return@coroutineScope
        }
        emitCrossfadeTail(
            crossfader, maxBytes, { started },
            {
                started = true
                onFirstByteEmitted?.invoke()
            },
            callback
        )
        if (!started) {
            crossfader.reset()
            callback.error()
            return@coroutineScope
        }
        callback.done()
    }

    private suspend fun synthesizeMixed(
        segments: List<Segment>,
        readerRate: Float,
        callback: SynthesisCallback,
        effectCategory: String = "",
        appVoice: EffectiveVoice? = null,
        reqVoiceName: String? = null,
        onFirstByteEmitted: (() -> Unit)? = null,
        onSegmentMetric: ((SpeechLatencyTracker.SegmentMetric) -> Unit)? = null
    ) {
        // النص القصير ضمن سقف الذاكرة: تخليق مسبق (look-ahead) للمقطع
        // التالي أثناء بث الحالي عبر synthesizeParallel، فيُختصر زمن
        // التراكم بين المقاطع مع حدود PARALLEL_LOOKAHEAD و
        // PARALLEL_MAX_RETAINED_BYTES. النص الطويل يبقى متسلسلاً متدفقاً
        // لتجنب ذروة الذاكرة.
        val totalChars = segments.sumOf { it.text.length }
        if (totalChars <= PARALLEL_MAX_CHARS) {
            synthesizeParallel(
                segments, readerRate, callback, effectCategory,
                appVoice, reqVoiceName, onFirstByteEmitted,
                onSegmentMetric
            )
        } else {
            synthesizeMixedSequential(
                segments, readerRate, callback, effectCategory,
                appVoice, reqVoiceName, onFirstByteEmitted,
                onSegmentMetric
            )
        }
    }

    private val commonNumberWords = listOf(
        "صفر", "واحد", "اثنان", "ثلاثة", "أربعة", "خمسة",
        "ستة", "سبعة", "ثمانية", "تسعة", "عشرة",
        "0", "1", "2", "3", "010", "011", "012", "015"
    )

    private suspend fun prewarmEmbeddedHostIfNeeded() {
        VoiceReadinessCoordinator.prepareActiveVoices(applicationContext)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        VoiceReadinessCoordinator.onTrimMemory(level)
    }

    /** بند ٨+١٨: محركات التدفئة = المختارة لكل لغة وفئة، بعد تقاطعها
     *  مع المثبَّتة. سقف الذاكرة يُطبَّقه
     *  [SystemVoiceProvider.prewarmEngines]. */
    private fun configuredEnginePackages(): List<String> {
        val installed = EnginePicker.installedEnginePackages(
            applicationContext
        ).toSet()
        val selected = LinkedHashSet<String>()
        settings.getAllConfiguredEnginePackagesForPrewarm().forEach { engine ->
            if (engine in installed) {
                selected.add(engine)
            }
        }
        settings.getLastUsedTtsEngines().forEach { engine ->
            if (engine in installed) {
                selected.add(engine)
            }
        }
        return selected.toList()
    }

    private fun recordLastUsedEngine(engine: String?) {
        val normalized = engine?.trim()?.takeIf { it.isNotBlank() } ?: return
        runCatching { settings.recordLastUsedTtsEngine(normalized) }
    }

    private fun prewarmConfiguredEngines() {
        val system = systemVoiceProvider ?: return
        runCatching { system.prewarmEngines(configuredEnginePackages()) }
    }

    private suspend fun warmNumberVoiceCache() {
        val probe = Segment("واحد", LanguageCode.AR.tag, SpeechRole.NUMBER)
        val params = resolveSegmentParams(probe, 1.0f) ?: return
        for (word in commonNumberWords) {
            try {
                params.provider.synthesize(
                    word,
                    params.voice,
                    params.speechRate,
                    params.pitch,
                    params.volume,
                    { _, _ -> },
                    { _, _ -> },
                    params.engine,
                    params.locale,
                    params.voiceName,
                    SettingsRepository.VOICE_CATEGORY_NUMBERS
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.d(TAG, "warmNumberVoiceCache: word $word failed", t)
            }
        }
    }

    private suspend fun warmNavigationCache() {
        val languages = listOf(LanguageCode.AR.tag, LanguageCode.EN.tag)
        for (lang in languages) {
            val words = if (lang == LanguageCode.AR.tag) {
                navigationWordsAr
            } else {
                navigationWordsEn
            }
            val probe = Segment(words.firstOrNull() ?: "نعم", lang)
            // تدفئة الكاش بسرعة القارئ الاعتيادية (1.0 = طبيعي): مفاتيح
            // الكاش تتبع السرعة، والكلمات الدفاعية تُنطق غالباً بالسرعة
            // الافتراضية للنظام — والباقي يتولد عن الطلب نفسه.
            val params = resolveSegmentParams(probe, 1.0f) ?: continue
            for (word in words) {
                try {
                    params.provider.synthesize(
                        word,
                        params.voice,
                        params.speechRate,
                        params.pitch,
                        params.volume,
                        { _, _ -> },
                        { _, _ -> },
                        params.engine,
                        params.locale,
                        params.voiceName
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.d(TAG,
                        "warmNavigationCache: كلمة $word فشلت" +
                        " — تُترك بلا كاش", t)
                }
            }
        }
    }

    /**
     * يكتشف اللغات عبر كل المحركات إن انقضت مدة صلاحية الذاكرة أو لم تُبنَ
     * بعد. يعمل في الخلفية دائماً ([AppDispatchers.io])
     * ولا يرمي؛ تعثّر الاكتشاف يُبقي الحد الأدنى
     * ar/en مضموناً في القوائم.
     */
    private suspend fun maybeRefreshDiscovery() {
        discoveryMutex.withLock {
            if (!catalog.needsRefresh(DISCOVERY_TTL_MS)) return
            VoiceCatalog.loadCachedDiscoverySync(
                applicationContext,
                catalog,
                DISCOVERY_TTL_MS
            )
            val configuredExternal = configuredEnginePackages()
                .filterNot { eng ->
                    eng in setOf(
                        VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
                        MicrosoftEmbeddedVoiceProvider.PROVIDER_ID,
                        AcapelaEmbeddedVoiceProvider.PROVIDER_ID
                    ) || EnginePicker.isScreenReader(eng) ||
                        VoiceCatalog.getCachedEngineVoices(eng) != null
                }
                .toSet()
            val discovered = if (configuredExternal.isNotEmpty()) {
                runCatching {
                    VoiceCatalog.discoverAllLanguagesAcrossEngines(
                        applicationContext,
                        configuredExternal
                    )
                }.getOrDefault(DiscoveryResult(emptyMap()))
            } else {
                val hydrated = catalog.currentDiscoverySnapshot()
                if (hydrated.isNotEmpty()) {
                    DiscoveryResult(hydrated)
                } else {
                    runCatching {
                        VoiceCatalog.discoverAllLanguagesAcrossEngines(
                            applicationContext,
                            emptySet()
                        )
                    }.getOrDefault(DiscoveryResult(emptyMap()))
                }
            }
            catalog.applyDiscovery(discovered.languages)
            Log.d(
                TAG,
                "maybeRefreshDiscovery: ${discovered.size} لغة " +
                    "(probed=${configuredExternal.size})"
            )
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun shouldTriggerDiscovery(
        now: Long = System.currentTimeMillis()
    ): Boolean {
        if (!catalog.needsRefresh(DISCOVERY_TTL_MS)) return false
        if (now - lastDiscoveryTriggerAttemptMs <
            MIN_DISCOVERY_TRIGGER_INTERVAL_MS
        ) {
            return false
        }
        if (discoveryJob?.isActive == true) return false
        return true
    }

    /** إطلاق تحديث الاكتشاف دون انتظار
     * (يُستدعى من دوال الاستعلام المتزامنة، مع تهدئة التكرار بند 31). */
    private fun refreshDiscoveryIfNeeded() {
        val now = System.currentTimeMillis()
        if (!shouldTriggerDiscovery(now)) return
        lastDiscoveryTriggerAttemptMs = now
        VoiceCatalog.resetDiscoveryCancellation()
        discoveryJob = serviceScope.launch(AppDispatchers.io) {
            try {
                maybeRefreshDiscovery()
            } catch (_: kotlinx.coroutines.CancellationException) {
                // إلغاء طبيعي عند وصول طلب نطق حقيقي
            } catch (t: Throwable) {
                Log.w(TAG, "تحديث اللغات الخلفي فشل", t)
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun getDiscoveryJobForTesting(): kotlinx.coroutines.Job? =
        discoveryJob

    @androidx.annotation.VisibleForTesting
    internal fun setDiscoveryJobForTesting(job: kotlinx.coroutines.Job?) {
        discoveryJob = job
    }

    @androidx.annotation.VisibleForTesting
    internal fun getLastDiscoveryTriggerAttemptMsForTesting(): Long =
        lastDiscoveryTriggerAttemptMs

    @androidx.annotation.VisibleForTesting
    internal fun setLastDiscoveryTriggerAttemptMsForTesting(ms: Long) {
        lastDiscoveryTriggerAttemptMs = ms
    }

    @androidx.annotation.VisibleForTesting
    internal fun invalidateCatalogDiscoveryForTesting() {
        catalog.invalidateDiscovery()
    }

    @androidx.annotation.VisibleForTesting
    internal fun triggerRefreshDiscoveryForTesting() {
        refreshDiscoveryIfNeeded()
    }

    /** إعداد هدف فئة نطق الإيموجي للمقطع ذي الدور EMOJI. */
    internal fun emojiCategoryTarget(segment: Segment): ConvertTarget? {
        if (segment.role != SpeechRole.EMOJI) return null
        val voiceId = runCatching {
            settings.getPreferredVoiceIdForCategory(
                SettingsRepository.VOICE_CATEGORY_EMOJI
            )
        }.getOrNull() ?: return null
        val engine = runCatching {
            settings.getEngineForCategory(
                SettingsRepository.VOICE_CATEGORY_EMOJI
            )
        }.getOrNull()
        val rate = runCatching {
            settings.getSpeechRateForCategory(
                SettingsRepository.VOICE_CATEGORY_EMOJI
            )
        }.getOrDefault(1.0f)
        val pitch = runCatching {
            settings.getPitchForCategory(
                SettingsRepository.VOICE_CATEGORY_EMOJI
            )
        }.getOrDefault(1.0f)
        val volume = runCatching {
            settings.getVolumeForCategory(
                SettingsRepository.VOICE_CATEGORY_EMOJI
            )
        }.getOrDefault(1.0f)
        val locale = if (segment.languageTag.isNullOrEmpty()) {
            null
        } else {
            Locale.forLanguageTag(segment.languageTag)
        }
        return ConvertTarget(
            convertEngine = engine,
            convertLocale = locale,
            convertRate = rate,
            convertPitch = pitch,
            convertVolume = volume,
            convertVoiceName = voiceId
        )
    }

    /** هدف التحويل لفئة الأرقام للمقطع الرقمي البحت — المسار الموازي
     *  المطلوب أن يُستدعى بدل [resolveConvertTarget] حصراً للمقاطع الرقمية
     *  البحتة: إن حفظ المستخدم صوتاً مخصصاً لفئة الأرقام
     *  ([SettingsRepository.VOICE_CATEGORY_NUMBERS]) يُلزَم الرقمُ البحت
     *  بصوتِ الفئة ومحركِها وأشرطتها — متجاوزاً الصوت العام للغة — بنفس
     *  منطق الاستعلامات في [TimeAnnouncementManager] (سرعة/نبرة/مستوى ثم
     *  الصوت ثم المحرك). بلا صوتٍ محفوظ للفئة → null فتبقى
     *  حلول [resolveConvertTarget] للغة كما كانت (لا كسر للتجربة
     *  الافتراضية). لا يتقيد بـ checkbox التحويل التلقائي لأن فئة الأرقام
     *  صوتٌ صريحٌ يُنطق به في الإعلانات على أي حال. */
    internal fun numbersCategoryTarget(segment: Segment): ConvertTarget? {
        if (segment.role != SpeechRole.NUMBER && !segment.isNumericOnly()) {
            return null
        }
        val voiceId = runCatching {
            settings.getPreferredVoiceIdForCategory(
                SettingsRepository.VOICE_CATEGORY_NUMBERS
            )
        }.getOrNull()
        val engine = runCatching {
            settings.getEngineForCategory(
                SettingsRepository.VOICE_CATEGORY_NUMBERS
            )
        }.getOrNull()
        if (voiceId.isNullOrBlank() && engine.isNullOrBlank()) {
            return null
        }
        val rate = runCatching {
            settings.getSpeechRateForCategory(
                SettingsRepository.VOICE_CATEGORY_NUMBERS
            )
        }.getOrDefault(1.0f)
        val pitch = runCatching {
            settings.getPitchForCategory(
                SettingsRepository.VOICE_CATEGORY_NUMBERS
            )
        }.getOrDefault(1.0f)
        val volume = runCatching {
            settings.getVolumeForCategory(
                SettingsRepository.VOICE_CATEGORY_NUMBERS
            )
        }.getOrDefault(1.0f)
        val locale = if (segment.languageTag.isNullOrEmpty()) {
            null
        } else {
            Locale.forLanguageTag(segment.languageTag)
        }
        val matches = if (
            segment.role == SpeechRole.NUMBER || segment.isNumericOnly()
        ) {
            true
        } else {
            voiceId?.let {
                VoiceResolutionPolicy.isVoiceLanguageMatch(
                    it, segment.languageTag
                )
            } ?: true
        }
        val isAcapelaFailed = engine?.contains("acapela", true) == true &&
            SpeechFallbackTracker.isAcapelaFallbackActive()
        val isVoiceMarkedFailed = voiceId != null && engine != null &&
            EngineStatusRegistry.getVoiceStatus(
                engine, voiceId
            )?.isReady == false
        val isFailedVoice = isAcapelaFailed || isVoiceMarkedFailed
        val targetEngine = if (isFailedVoice) null else engine
        val targetVoice = if (isFailedVoice) null else voiceId
        return ConvertTarget(
            convertEngine = if (matches) targetEngine else null,
            convertLocale = locale,
            convertRate = rate,
            convertPitch = pitch,
            convertVolume = volume,
            convertVoiceName = if (matches) targetVoice else null
        )
    }

    /**
     * يُحدّد هدف التحويل للطلب الحالي.
     *
     * الأشرطة (سرعة/نبرة/صوت) داخل حوار اللغة تُطبَّق دائماً بغضّ النظر عن
     * حالة checkbox «التحويل التلقائي»؛ لأن المستخدم قد يعدّل شريطاً يتوقع
     * أن يسمع الفرق فوراً.
     *
     * التبديل التلقائي للمحرك/الصوت (engine) فقط هو ما يتطلب تفعيل checkbox.
     * القراءة مباشرة من الخريطة الديناميكية (getEnginePreferenceForLanguage)
     * بلا أي افتراض ضمني: كل لغة تُقرأ بمفتاحها الموحّد، واللغة بلا إعداد
     * (أو بلا تحويل فعلي) تُرجع null ولا يُتلاعب بنصها.
     */
    internal fun resolveConvertTarget(requestLang: String?): ConvertTarget? {
        val normLang = normalizeLanguageCode(requestLang)
        val prefs = settings.getEnginePreferenceForLanguage(
            normLang ?: "und"
        )

        val rate = prefs.rate
        val pitch = prefs.pitch
        val volume = prefs.volume

        // المحرك/الصوت فقط يتطلبان تفعيل التحويل التلقائي.
        val autoConvert = settings.isAutoConvertEnabled()
        val engine = if (autoConvert) prefs.engine else null
        val voiceName = if (autoConvert) prefs.voiceName else null

        // إن لم يُعدّل المستخدم أي شريط ولا يوجد محرك
        // مختار → نعتمد الإعدادات العامة.
if (rate == 1.0f && pitch == 1.0f && volume == 1.0f
            && engine == null && voiceName == null
        ) return null

        // **بند 2.7:** كانت الوجهة (locale) مضبوطة على null دائماً فتُترك
        // لغةُ صوت التحويل لمحركِه الافتراضية لا للغة النص الطالبة، وتفشل
        // حراسة matchesRequest في التعرف على التطابق (ترجع true دائماً).
        // يبني الآن Localeً فعلياً من لغة الطلب المطبَّعة (ISO-2) عبر المسار
        // الطبيعي: يُركَّز صوتُ التحويل على لغة النص نفسها وتعمل الحراسة.
        val locale = if (normLang.isNullOrEmpty()) {
            null
        } else {
            Locale.forLanguageTag(normLang)
        }

        return ConvertTarget(
            convertEngine = engine,
            convertLocale = locale,
            convertRate = rate,
            convertPitch = pitch,
            convertVolume = volume,
            convertVoiceName = voiceName
        )
    }

    /** بيانات هدف التحويل التلقائي المرفوعة إلى [SystemVoiceProvider]. */
    data class ConvertTarget(
        // المحرك/الصوت null عند عدم تفعيل التبديل (يتزامن مع المحدد يدوياً).
        // الوجهة (locale) هي لغة النص الطالبة نفسها (بند 2.7) — تُمرَّر
        // للمزوّد ليُركّز صوت التحويل عليها، وتُستعمل في حراسة matchesRequest
        // بشرط أن تطابق لغة النص الفعلية (منع إعادة توجيه النص الإنجليزي
        // إلى محرك/لغة عربية وبالعكس).
        val convertEngine: String?,
        val convertLocale: Locale?,
        val convertRate: Float,
        val convertPitch: Float,
        val convertVolume: Float,
        // اسم الصوت المختار داخل المحرك (اختياري — يُطبَّق إن وُجد بالمحرك).
        val convertVoiceName: String?
    )
}

/**
 * مغلّف آمن لمراقب تقدّم دفق الصوت في
 * [SynthesisCallback]:
 * 1) يضمن استدعاء start مرة واحدة وقبل
 *    أول دفعة صوت.
 * 2) يقسّم دفعات audioAvailable بحيث لا
 *    تتجاوز maxBufferSize أبداً.
 * 3) يضمن استدعاء done أو error مرة
 *    واحدة حتمية.
 * 4) يرصد التقدّم لتصفير عدّاد خمول
 *    حارس التخليق المتكيّف.
 */
internal class MonitoredSynthesisCallback(
    private val delegate: SynthesisCallback,
    private val onProgress: (bytesWritten: Int) -> Unit,
    private val isStale: () -> Boolean = { false }
) : SynthesisCallback by delegate {

    private val started = java.util.concurrent.atomic.AtomicBoolean(false)
    private val finished = java.util.concurrent.atomic.AtomicBoolean(false)

    // بند ١٠: عند إسناده تُرسَل كل نداءات delegate إلى خيط التخليق
    // المخصّص. يبقى null في اختبارات الوحدة فيُحافَظ على التزامن المباشر
    // دون كسر الاختبارات (يُمرَّر onProgress بوسيطة مُسمّاة).
    @Volatile
    private var dispatcher: SynthesisCallbackDispatcher? = null

    /** يُسند مُوجِّه الخيط المخصّص بعد الإنشاء (بند ١٠). */
    fun attachDispatcher(d: SynthesisCallbackDispatcher) {
        dispatcher = d
    }

    /** يرسل النداء إلى الخيط المخصّص ويحظر حتى تنفيذه (بند ١٠). */
    private fun deliver(block: () -> Unit) {
        val d = dispatcher
        if (d == null) block() else d.postAndWait(block)
    }

    val hasStarted: Boolean
        get() = started.get()

    override fun start(
        sampleRateInHz: Int,
        audioFormat: Int,
        channelCount: Int
    ): Int {
        if (isStale() || finished.get()) return TextToSpeech.ERROR
        if (!started.compareAndSet(false, true)) {
            return TextToSpeech.SUCCESS
        }
        onProgress(0)
        var result = TextToSpeech.ERROR
        deliver {
            if (isStale()) {
                result = TextToSpeech.ERROR
                return@deliver
            }
            result = delegate.start(sampleRateInHz, audioFormat, channelCount)
        }
        return result
    }

    override fun audioAvailable(
        buffer: ByteArray?,
        offset: Int,
        length: Int
    ): Int {
        if (isStale()) return TextToSpeech.ERROR
        if (finished.get() || buffer == null || length <= 0) {
            return TextToSpeech.SUCCESS
        }
        if (!started.get()) {
            val startedResult = start(
                22050, AudioFormat.ENCODING_PCM_16BIT, 1
            )
            if (startedResult != TextToSpeech.SUCCESS) {
                return startedResult
            }
        }
        onProgress(length)
        val result = IntArray(1) { TextToSpeech.SUCCESS }
        deliver {
            if (isStale()) {
                result[0] = TextToSpeech.ERROR
                return@deliver
            }
            val maxChunk = delegate.maxBufferSize
            var currentOffset = offset
            var remaining = length
            while (remaining > 0) {
                val toWrite = minOf(maxChunk, remaining)
                result[0] = delegate.audioAvailable(
                    buffer, currentOffset, toWrite
                )
                if (result[0] != TextToSpeech.SUCCESS) break
                currentOffset += toWrite
                remaining -= toWrite
            }
        }
        return result[0]
    }

    override fun done(): Int {
        if (isStale()) {
            finished.set(true)
            return TextToSpeech.SUCCESS
        }
        if (!started.get()) {
            error()
            return TextToSpeech.ERROR
        }
        if (!finished.compareAndSet(false, true)) {
            return TextToSpeech.SUCCESS
        }
        onProgress(0)
        val result = IntArray(1) { TextToSpeech.ERROR }
        deliver {
            if (isStale()) {
                result[0] = TextToSpeech.SUCCESS
                return@deliver
            }
            result[0] = delegate.done()
        }
        return result[0]
    }

    override fun error() {
        if (isStale()) {
            finished.set(true)
            return
        }
        if (!finished.compareAndSet(false, true)) {
            return
        }
        onProgress(0)
        deliver {
            if (isStale()) return@deliver
            delegate.error()
        }
    }

    override fun error(errorCode: Int) {
        if (isStale()) {
            finished.set(true)
            return
        }
        if (!finished.compareAndSet(false, true)) {
            return
        }
        onProgress(0)
        deliver {
            if (isStale()) return@deliver
            delegate.error(errorCode)
        }
    }
}

