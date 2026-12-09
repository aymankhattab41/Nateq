package com.aymankhattab.nateq.core.audio.providers

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.LruCache
import android.util.Log
import android.widget.Toast
import com.aymankhattab.nateq.core.audio.R
import com.aymankhattab.nateq.core.audio.engine.AudioPathWait
import com.aymankhattab.nateq.core.audio.engine.BytePool
import com.aymankhattab.nateq.core.audio.engine.PcmEqualizer
import com.aymankhattab.nateq.core.audio.engine.SharedTtsClient
import com.aymankhattab.nateq.core.audio.engine.SpeechFlowDiagnostics
import com.aymankhattab.nateq.core.audio.engine.SynthesisBudget
import com.aymankhattab.nateq.core.audio.engine.quirks.EngineQuirks
import com.aymankhattab.nateq.core.data.VoicePrefsProvider
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.data.ConnectivityMonitor
import com.aymankhattab.nateq.util.LanguageCode
import com.aymankhattab.nateq.util.LocaleUtils
import com.aymankhattab.nateq.util.VoiceIdContract
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * مزود احتياطي يعمل بدون إنترنت، عن طريق تفويض النطق إلى محرك TTS
 * طرفي يثبّته المستخدم بنفسه (مثل eSpeak، MultiTTS، ...) بدل المحركات
 * المدمجة في الجهاز (جوجل/سامسونج).
 *
 * ## ماذا يختار هذا المزوّد؟
 * يكشف ديناميكياً كل محركات TTS المثبتة في النظام، ثم يختار:
 *   1) المحركات الطرفية التي نصبّها المستخدم (كل ما عدا ناطق نفسه،
 *      وجوجل، وسامسونج المدمجين) — هذه هي الأَولى بالتفضيل.
 *   2) إن لم يجد أي محرك طرفي، عاد إلى أي محرك متاح (جوجل) كملاذ أخير
 *      حتى لا يبقى التطبيق صامتاً.
 *
 * ## الاكتفاء الذاتي (مهم)
 * يربط مباشرةً بمحركٍ يعيّنه عند البناء عبر منشئ
 * `TextToSpeech(context, listener, engine)` — لا يتعلق إطلاقاً باختيار
 * "المحرك الافتراضي" في شاشة إعدادات TTS النظامية التي قد تُسقطها
 * المَشغّلون كسامسونج. ومستبعدٌ دائماً كونُه نفسه، فلا يحدث تكرار ذاتي.
 */


class SystemVoiceProvider(
    private val context: Context,
    /** المرجع المحقون عبر Hilt إن وُجد
     *  (يمرره NateqTtsService/TimeAnnouncementManager)،
     *  وإلا يُبنى محلياً — قراءة لحظية لا تُحفظ
     *  فلا يعَ وزير إن كان null. */
    private val injectedSettings: VoicePrefsProvider? = null
) : VoiceProvider {


/**
     * مُنفّذ خلفية لنقل التنفيذ الحاصر
     * ([synthesizeInternal] الذي ينتظر اكتمال كتابة المحرك
     * عبر `await`) خارج Main Looper. سبب الحاجة:
     * استدعاء التهيئة `onInit` يصدر من `TextToSpeech` عبر
     * منشئ المعالِجات على Main thread، وإن بُعِث `onDone`
     * من المحرك الخارجي على Main أيضاً، فالحظر داخل
     * `onInit` يسبب Deadlock ويجمّد الواجهة حتى المهلة
     * (قصيرة للنصوص القصيرة). نقل الاصطناع إلى خيط خلفي
     * يحرّر Main فوراً.
     *
     * **بند ب.txt 3.3 — خطوط ذاكرة موازية (مرحلة 7):** يُقاس حجم المنفّذ
     * أصلعاً من عدد محركات TTS المثبّتة فعلياً في النظام ([resolvedPoolSize])
     * لا عتبةٍ جامدة — نصٌّ مختلط عبر N محركات يتوازى حتى N جلسة (مثيلُ
     * كل محركٍ بقفله الخاص يبقي جلساتِه متتالية)، مع سقف [MAX_SYNTH_POOL]
     * يمنع استنزاف الموارد على الأجهزة المنخفضة والمحركات المزدحمة. */
    private val synthExecutor: ExecutorService =
        Executors.newFixedThreadPool(
            resolvedPoolSize(
                installedEngineCount(context),
                totalDeviceMemory(context)
            )
        ) { runnable ->
            Thread {
                runCatching {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_AUDIO
                    )
                }
                runnable.run()
            }.apply {
                name = "LordTTS-SynthWorker"
                isDaemon = true
            }
        }

    /** مترادف استعلامي لعدد المحركات المثبّتة (يغذّي [resolvedPoolSize]). */
    private fun installedEngineCount(context: Context): Int =
        EnginePicker.installedEnginePackages(context).size

    /** الذاكرة الكلية للجهاز — عند التعذّر تُرجع اللانهاية فيُبقي السلوك
     *  القائم (السقف بالمحركات فقط) بدل التضييق الأعمى. */
    private fun totalDeviceMemory(context: Context): Long = runCatching {
        val am = context.getSystemService(
            Context.ACTIVITY_SERVICE
        ) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        info.totalMem
    }.getOrDefault(Long.MAX_VALUE)

    /** معالج نبض Main للجدولة الزمنية
     *  لمهلة التهيئة [INIT_TIMEOUT_MS] (غير حاصر). */
    private val mainHandler = Handler(Looper.getMainLooper())

    private val unconfiguredLanguageNotified = mutableSetOf<String>()
    private val engineFailureNotified = mutableSetOf<String>()

    /**
     * يكتفي بتسجيل غياب محرك محدَّد للغة في اللوج للتصحيح دون
     * أي إعلان صوتي أو Toast — رسالة "لم يُحدَّد محرك نطق لهذه
     * اللغة" كانت مزعجة للمستخدم كلما تعذر نطق لغة بلا تخصيص.
     */
    private fun notifyNoEngineForLanguageOnce(languageTag: String) {
        val shouldNotify = synchronized(unconfiguredLanguageNotified) {
            unconfiguredLanguageNotified.add(languageTag)
        }
        if (shouldNotify) {
            Log.w(TAG, "[Provider] no engine selected for language " +
                "(lang=$languageTag)")
        }
    }

    /**
     * يكتفي بتسجيل فشل المحرك في اللوج للتصحيح دون أي إعلان
     * صوتي أو Toast — رسالة "فشل النطق بالمحرك المحدَّد" كانت
     * مزعجة للمستخدم كلما تعثر النطق بالمحرك المختار.
     */
    private fun notifyEngineFailedOnce(engine: String?) {
        val key = engine ?: "unknown"
        val shouldNotify = synchronized(engineFailureNotified) {
            engineFailureNotified.add(key)
        }
        if (shouldNotify) {
            Log.e(
                TAG,
                "[Provider] engine failed for selected "
                    + "(engine=$engine)"
            )
        }
    }

    /**
     * مراقب حالة الإنترنت الاستباقي ([ConnectivityMonitor]) — يسجّل
     * ConnectivityManager.NetworkCallback ويخبرنا لحظياً عند انقطاع الاتصال،
     * فيتخلى المزوّد فوراً عن الأصوات التي تتطلب شبكة (جوجل السحابي) ويلجأ
     * محلياً دون انتظار مهلة التوليد كاملة (Guid: التراجع الفوري بلا تأخير).
     */
    private val connectivity = ConnectivityMonitor(context)

    companion object {
        private const val TAG = "NATEQ_TTS"

        /** معرف مزود نظام TTS — يُستخدم للتراجع
         *  الافتراضي للصوت والمسارات العامة. */
        const val SYSTEM_PROVIDER_ID = "system"

        /** قيمة احتياطية إذا تعذّر قراءة ترويسة WAV
         *  (تطابق القيمة السابقة ثابتة). */
        const val FALLBACK_SAMPLE_RATE = 22050

        /**
         * مهلة أقصى لتهيئة محرك TTS خارجي: إن علق المحرك داخل
         * `TextToSpeech(context, listener)` ولم يرُدّ البتة، نعتبر
         * التهيئة فاشلة ونتراجع للمحرك التالي بدل التجمّد اللانهائي.
         * للمحرك البارد (أول تهيئة في العملية) 12 ثانية،
         * وللمحرك الدافئ المجرَّب 5 ثوانٍ.
         */
        private const val INIT_TIMEOUT_COLD_MS = 12_000L
        private const val INIT_TIMEOUT_WARM_MS = 5_000L
        internal const val INIT_TIMEOUT_MS = INIT_TIMEOUT_WARM_MS

        /**
         * الحد الأقصى لإخفاقات التخليق المتتالية قبل إسقاط المحرك من المسبح.
         */
        internal const val MAX_CONSECUTIVE_SYNTH_FAILURES = 3

        /** دورية فحص الإلغاء أثناء انتظار اكتمال الكتابة
         *  (25ms لتقليل التأخير). */
        internal const val CANCELLATION_POLL_MS = 25L

        /**
         * مهلة انتظار اكتمال كتابة المحرك لملف الصوت حسب طول
         * النص — ميزانيةُ مقطعٍ واحد، ومصدرُها الوحيد
         * [SynthesisBudget.pieceTimeoutMs] فمصدرُ حقيقةٍ واحد
         * مشتركٌ مع مهلة الطلب في الخدمة؛ فالتعارضُ بين
         * الصيغتين (الأقصرُ خارجياً) هو ما كان يقطع النص
         * الطويل في منتصفه. وللنصّ القصير ميزانيةٌ قصيرة
         * (1.5–8 ثوانٍ) كي لا تحتبس قارئاتُ الشاشة،
         * وللطويل ميزانيةٌ أوسع تكفي لكتابة الخانة كاملةً.
         * عند أول تخليق للمثيل ([isColdStart] = true) تُمنح علاوة بدء بارد.
         */
        fun synthesisTimeoutMs(
            textLength: Int,
            isColdStart: Boolean = false
        ): Long =
            SynthesisBudget.pieceTimeoutMs(textLength, isColdStart)

        /** حجم الدفعة الدنيا لقراءة صوت التخليق أثناء كتابته (بند ب.txt
         *  3.2): لا يُقرأ الملف النامي إلا حين يتراكم ما يعادل هذا الحجم
         *  الجديد على القرص — بلا قراءات رقاقة خلف رقاقة على ملفٍ ينمو.
         *  16KB (≈0.2–0.4 ثانية صوت) بدل 64KB السابقة: أول صوتٍ لقارئ
         *  الشاشة كان ينتظر عتبةً بعيدة (~1.4 ث عند 24k) فبدا النطقُ
         *  متأخراً ("بطء الاستجابة") خصوصاً مع النصوص الإنجليزية الطويلة. */
        internal const val STREAM_CHUNK_BYTES = 16 * 1024

        /**
         * عتبة الشريحة الأولى لتسريع زمن أول صوت (TTFB): 4KB فوراً
         * ثم ترتفع العتبة للشرائح التالية إلى 16KB لتفادي إجهاد المعالج.
         */
        internal const val STREAM_FIRST_CHUNK_BYTES = 4 * 1024

        /** مطابقة اسم الصوت بتسامح (تامة، تجاهل الحالة، تجريد اللواحق). */
        internal fun matchVoice(
            voices: Collection<Voice>?,
            desiredVoiceName: String?
        ): Voice? {
            if (voices.isNullOrEmpty() || desiredVoiceName.isNullOrBlank()) {
                return null
            }
            // 1. تطابق تام
            voices.firstOrNull { it.name == desiredVoiceName }?.let {
                return it
            }
            // 2. تطابق بدون حساسية الحالة
            voices.firstOrNull {
                it.name.equals(desiredVoiceName, ignoreCase = true)
            }?.let { return it }
            // 3. تطابق بعد حذف اللاحقة (compact/standard/enhanced/premium)
            val suffixRegex = Regex(
                "-(compact|standard|enhanced|premium)$",
                RegexOption.IGNORE_CASE
            )
            val vidBase = desiredVoiceName.replace(suffixRegex, "")
            return voices.firstOrNull { v ->
                v.name.replace(suffixRegex, "")
                    .equals(vidBase, ignoreCase = true)
            }
        }


        /** طول رأس WAV المقروء لفحص خاناته أثناء البثّ — يكفي لرؤوس
         *  المحركات المعهودة (44 بايتاً + قوائم خانات نحيفة) دون قراءة
         *  الملف كاملاً. */
        private const val WAV_HEAD_READ_BYTES = 4 * 1024

        /** سقف أقصى حجم تراكمي (بالبايت) لكاش LRU لنطقات الواجهة المتكررة —
         *  4 MiB على الأجهزة ذات حد ربطات ≥256MiB (أندرويد 12+ عملياً) فيتسع
         *  الكاش لمئات العبارات الشائعة (بند ب.txt 3.5-2)، و1 MiB على المنخفضة
         *  حتى لا يفقر ذاكرة عملية النطق المحدودة أصلاً. */
        private val PCM_CACHE_MAX_BYTES: Int =
            if (Runtime.getRuntime().maxMemory() >= 256L * 1024 * 1024) {
                1 shl 22
            } else {
                1 shl 20
            }

        /** قصاصة بطول نصوص تُخزَّن في كاش PCM — النصوص الأطول تُمنح من المسبح
         *  مباشرة بلا كاش (PCM كبير ونادراً ما يتكرر حرفياً). */
        private const val PCM_CACHE_MAX_TEXT_LENGTH = 120
    }

    /** نتيجة استخراج الصوت من ملف WAV: بيانات PCM ومعدل العينات الحقيقي
     *  والطول الصالح الصريح (قد يكون أصغر من `pcm.size` لأن المصفوفة قد تكون
     *  مخزناً من المسبح أكبر من بياناته الفعلية). */
    internal data class PcmExtract(
        val pcm: ByteArray,
        val sampleRateInHz: Int,
        val validLength: Int
    )

    override val providerId = SYSTEM_PROVIDER_ID
    override val displayName: String
        get() = context.getString(R.string.voice_provider_system)

    /** مسبح محركات TTS مربوطة (بند 4): معرّف حزمة المحرك -> مثيلٌ حي يبقى
     *  دافئاً بين النطقات. يمحو كلفة إعادة تهيئة [TextToSpeech] (150–800ms
     *  لدى بعض المحركات) عند التبديل المتكرر بين لغات/محركات مختلفة —
     *  يحوّل التبديل إلى O(1) عبر [ConcurrentHashMap] آمن التزامن. تُغلَق
     *  كل المثيلات في [shutdown]، ويُسقَط المثيل المعطوب (فشل تهيئة أو
     *  نطق) عبر [dropBrokenEngine] فلا يُعاد استخدامه.
     *
     *  المصدر الأوحد للحقيقة في مسار النطق: كل مقطع يحلّ مثيله منه
     *  (`enginePool[currentEngine]`) ويمرّره وسيطاً كاملاً للاصطناع
     *  (كالذي يقوم به [synthesizeInternal]) — لا حقلٌ عامّ «نشط» تتسابق
     *  عليه المقاطع المتوازية فيفسد التوجيه (بند السباقات). */
    private val enginePool = ConcurrentHashMap<String, TextToSpeech>()

    /** محركات نجحت تهيئتها مرة واحدة في هذه العملية (محركات دافئة). */
    private val initializedEngines = ConcurrentHashMap.newKeySet<String>()

    /** محركات أتمت أول تخليق بنجاح (للتمييز بين التخليق البارد والدافئ). */
    private val synthesizedEngines = ConcurrentHashMap.newKeySet<String>()

    /** عداد الإخفاقات المتتالية للتخليق لكل محرك لمنع الإسقاط من أول فشل. */
    private val consecutiveFailures = ConcurrentHashMap<String, Int>()

    /** كاش آخر لغة وصوت تم ضبطهما بنجاح لكل مثيل محرك لتخطي إعادة الضبط. */
    private data class EngineVoiceConfig(
        val languageTag: String,
        val voiceName: String?
    )
    private val engineVoiceConfigs =
        ConcurrentHashMap<TextToSpeech, EngineVoiceConfig>()

    /** أقفال قابلة للمقاطعة لكل مثيل محرك لتفادي حجز المحرك بطلب ملغى. */
    private val engineLocks = ConcurrentHashMap<TextToSpeech, ReentrantLock>()

    private fun getEngineLock(instance: TextToSpeech): ReentrantLock =
        engineLocks.computeIfAbsent(instance) { ReentrantLock() }

    /** محركاتٌ قيد التدفئة (بند ب.txt 3.4-2) تحت [ttsLock]: تبقى خارج
     *  [enginePool] حتى يكتمل ربط onInit الناجح فلا تُرَى في اختيارات
     *  النطق قبل نضجها؛ أي فشل تسقطه التدفئة وسكت (لا يكسر طلباً). */
    private val prewarmingEngines = LinkedHashSet<String>()

    /**
     * إشارةُ اكتمال تهيئةٍ لكل محرك (بند 10): تُفتح لحظةَ وصول `onInit`
     * أو انقضاء المهلة، فيستيقظ من ينتظر نضوج المحرك فوراً بدل إعادة
     * تسجيل استطلاعٍ كل 100ms. مفتاحُها معرّف حزمة المحرك بعد تطبيعه.
     */
    private class PrewarmSignal {
        val done = CompletableDeferred<Unit>()

        /** نتيجة التهيئة، تُضبط قبل فتح [done] لتقرأها المنتظرات. */
        @Volatile
        var ready: Boolean = false
    }

    private val prewarmSignals =
        ConcurrentHashMap<String, PrewarmSignal>()

    /** إشارةُ نضوج [engine] لمن ينتظره؛ تُنشأ ذرّياً عند أول طلب. */
    private fun prewarmSignalFor(engine: String): PrewarmSignal =
        prewarmSignals.computeIfAbsent(engine) { PrewarmSignal() }

    /** يُحرّر كل من ينتظر نضوج [engine] بالنتيجة [ready] ويُزيل الإشارة. */
    private fun completePrewarmSignal(engine: String, ready: Boolean) {
        val signal = prewarmSignals.remove(engine) ?: return
        signal.ready = ready
        signal.done.complete(Unit)
    }

    /** قفل مزامنة دورة حياة المسبح والمثيلات:
     *  حسم الربط/الإعادة في [synthesizeWithEngine]
     *  والإغلاق في [shutdown] يتسابقان فعلياً
     *  عند تدمير الخدمة أثناء نطقٍ جارٍ —
     *  القفل يمنع إنشاء محركٍ جديد في منتصف
     *  الإغلاق النهائي. */
    private val ttsLock = Any()

    /** حارس idempotence: [shutdown] يُستدعى مرة واحدة من onDestroy؛ استدعاءات
     *  لاحقة لا تفعل شيئاً (لا تكرر unregister ولا تلمس المتغيّرات). */
    @Volatile
    private var shutdownCalled = false

    /** مسبح صفائف PCM المُعاد استخدامها عبر طلبات النطق. */
    private val pcmPool = BytePool()

    /**
     * مجمّعات معايرة RMS لكل محرك (بند الأوامر د.3.3): تُبذَر بالمحفوظ
     * أولَ استخدامٍ ثم تتجمد بعد [RMS_CALIBRATION_SAMPLES] شرائح صالحة
     * فيُحفَظ الكسبُ المستقر — خريطةٌ متزامنة لجلسات التخليق المتوازية.
     */
    private val rmsCalibrators = ConcurrentHashMap<String, RmsCalibrator>()

    /**
     * كاش LRU في الذاكرة لإعلانات النطق القصيرة الشائعة (بند 19.1): عندما
     * يكرّر TalkBack قراءة نفس عنصر الواجهة (عناوين/أزرار/تسميات ثابتة) نعيد
     * بثّ PCM الجاهز من الذاكرة بلا أي كتابة/قراءة على القرص — يحذف عنق زجاجة
     * I/O الفلاش للمتكرر منها. المفتاح يجمع النص مع كل وسائط الصوت (المعدل/
     * النبرة/الصوت/المحرك) فيتخلى الكاش تلقائياً عند أي تغيير إعداد. السعة
     * محدودة بالبايت وبطول النص الأقصى فلا يجفّ ذاكرة العملية بالنصوص الطويلة.
     */
    private val pcmCache = object : LruCache<String,
        VoiceCacheEntry>(PCM_CACHE_MAX_BYTES) {
        override fun sizeOf(
            key: String, value: VoiceCacheEntry
        ): Int = value.pcm.size + 24
    }

    /** بيانات PCM معبّأة للبث من الكاش، مترافقة مع تنسيقها الأصلي. */
    private data class VoiceCacheEntry(
        val pcm: ByteArray,
        val sampleRateInHz: Int,
        val validLength: Int
    )

    /** حزمة المحرك الذي أصبح «نشطاً» مؤخراً — علاّمة انتقال فقط لتنظيف ملف
     *  WAV المؤقت ذي الاسم الثابت عند التبديل بين محركين
     *  ([onActiveEngineSwitch]).
     *  ليست جزءاً من مسار النطق: اختيار المثيل للطلب يكون حصراً من
     *  [enginePool] ([ConcurrentHashMap]) لكل حزمة — بلا حقلٍ عام مشترك
     *  بين المقاطع المتوازية (بند السباقات). */
    @Volatile
    private var lastEnginePackage: String? = null

    override fun isConfigured(): Boolean = true // متاح دائمًا

    /**
     * إغلاق نهائي لكل موارد المزوّد عند تدمير الخدمة: يحرر مراجع العملاء
     * المشتركة (فلا يُغلق مثيلٌ تستخدمه شاشة أخرى)، يوقف منفّذ الخلفية، يلغي
     * مهلات التهيئة المعلقة، ويفرّغ كاش PCM. يُستدعى مرة واحدة من
     * [NateqTtsService.onDestroy] — استدعاءات لاحقة لا تفعل شيئاً.
     */
    override fun shutdown() {
        if (shutdownCalled) return
        shutdownCalled = true
        connectivity.unregister()
        // حسم المحركات (إيقاف/إغلاق/تفريغ) تحت قفل دورة الحياة كي لا يتقاطع
        // مع حسم الربط في synthesizeWithEngine؛ بقية التنظيف خارج القفل.
        synchronized(ttsLock) {
            for (engine in enginePool.values) {
                runCatching { engine.stop() }
                SharedTtsClient.release(engine)
            }
            enginePool.clear()
            prewarmingEngines.clear()
            prewarmSignals.values.forEach { it.done.complete(Unit) }
            prewarmSignals.clear()
            initializedEngines.clear()
            synthesizedEngines.clear()
            consecutiveFailures.clear()
            engineVoiceConfigs.clear()
            engineLocks.clear()
            lastEnginePackage = null
        }
        pcmCache.evictAll()
        pcmPool.clear()
        tempWavFile().delete()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { synthExecutor.shutdownNow() }
    }

    /**
     * يستعلم عن المحرك المحدد صراحةً للغة [languageTag]،
     * بشرط أن يكون مثبّتاً فعلاً في النظام. لا اختيار تلقائياً ولا احتياطياً
     * ذكياً على الإطلاق — إن لم يحدد المستخدم محركاً يُعاد null.
     */
    private fun pickEnginePackage(languageTag: String? = null): String? {
        val installed = EnginePicker.installedEnginePackages(context)
        val settings = injectedSettings
            ?: SettingsRepository.create(context)
        return try {
            val perLang = if (languageTag != null) {
                settings.getEngineForLanguage(languageTag)
            } else {
                null
            }
            val defaultEngine = settings.getEngineForLanguage("ar")
                ?: settings.getEngineForLanguage("en")
            val candidate = perLang ?: defaultEngine
            if (candidate != null && installed.contains(candidate)) {
                candidate
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun listVoices(locale: Locale): List<VoiceDescriptor> {
        // إرجاع واصف يحمل المعرّف والـ locale الصحيحين (لغة ISO-2) حتى يتطابق
        // مع الـ Voice المُعلن في onGetVoices ولينطق المحرك باللغة الصحيحة.
        // نطبّع كود اللغة من ISO-3 (eng, ara) إلى ISO-2 (en, ar).
        val normLanguage = normalizeLanguage(locale.language)
        // معرفات الأصوات يجب أن تطابق أسماء onGetVoices/tts_engine.xml
        // ("ar-EG"/"en-US"/"fr"/"de"/…) — عبر عقد موحّد يشارك الكتالوج
        // في استخدامه، حتى تعمل مطابقة id في الفئات والإعلانات لكل اللغات
        // (كانت اللغات غير ar/en تخرج "nateq-<lang>-local" وتساقط اختيارها).
        val voiceId = VoiceIdContract.createId(normLanguage)
        val normLocale = if (normLanguage != locale.language) {
            if (locale.country.isNullOrEmpty()) {
                Locale.forLanguageTag(normLanguage)
            } else {
                Locale.forLanguageTag("$normLanguage-${locale.country}")
            }
        } else {
            locale
        }
        return listOf(
            VoiceDescriptor(
                id = voiceId,
                providerId = providerId,
                displayName = when (normLanguage) {
                    // العربية/الإنجليزية بأسماء الترجمة
                    // الحالية (كاملة بكل الواجهات).
                    LanguageCode.AR.tag ->
                        context.getString(R.string.voice_name_arabic)
                    LanguageCode.EN.tag ->
                        context.getString(R.string.voice_name_english)
                    // أي لغة أجنبية باسمها الحقيقي بلغة واجهة التطبيق
                    // (كانت كل اللغات تُعرض "الإنجليزية" خطأً).
                    else -> displayNameFor(normLocale)
                },
                locale = normLocale
            )
        )
    }

    /** اسم لغة أجنبية بلغة واجهة التطبيق
     *  (لا لغة النظام) بحرف أول كبير حيث ينطبق. */
    private fun displayNameFor(locale: Locale): String {
        val appLocale = context.resources
            .configuration.locales.get(0)
            ?: Locale.getDefault()
        return locale.getDisplayName(appLocale).replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(appLocale) else ch.toString()
        }
    }

    /** تطبيع كود اللغة من ISO-3 إلى ISO-2 (مثل eng→en، ara→ar) */
    private fun normalizeLanguage(code: String): String =
        LocaleUtils.normalizeLanguageCode(code)

    override suspend fun synthesize(
        text: String,
        voice: VoiceDescriptor,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        onFormatInfo: (sampleRateInHz: Int, channelCount: Int) -> Unit,
        onAudioChunk: (ByteArray, Int) -> Unit,
        enginePackage: String?,
        voiceLocale: Locale?,
        desiredVoiceName: String?,
        category: String?
    ) {
        // **تفويض النطق لمحركٍ مثبّت** (منهج MultiTTS):
        // نصّل دائماً عبر محرك TTS خارجي نربط به مباشرةً
        // (جوجل/سامسونج/طرفي). تُفضَّل المحركات الطرفية
        // إن وُجدت وإلا جوجل، وتُستبعد دائماً حزمة التطبيق
        // نفسه (`EnginePicker.installedEnginePackages`)
        // فلا يحدث تكرار ذاتي.
        // إلغاء قابل للتعاون: على عكس suspendCoroutine،
        // يُبلَّغ suspendCancellableCoroutine بالخارج
        // عند إلغاء المهمة (onStop من المحرك)، فنضبط علماً
        // ونتوقف فوراً بدل انتظار القفل حتى المهلة
        // المتكيّفة بطول النص. الاستئناف بعد الإلغاء
        // يُسقط تلقائياً وهذا متوقع.
        suspendCancellableCoroutine<Unit> { cont ->
            val cancelled = AtomicBoolean(false)
            // بند ٩: الإلغاء خاصٌّ بهذه الجلسة. نحتفظ بالإصدار الذي تربطه
            // الجلسة فعلاً (يُضبط في speakNow) ونوقفه وحده عند الإلغاء،
            // لا كلّ المحركات المجمّعة — فإلغاء مقطعٍ كان يُصمِت جلساتٍ
            // أخرى ما زالت تكتب صوتها فتُسمع مقاطعُها مبتورةً.
            val sessionEngine = AtomicReference<TextToSpeech?>(null)
            cont.invokeOnCancellation {
                cancelled.set(true)
                sessionEngine.get()?.let { instance ->
                    runCatching { instance.stop() }
                }
            }
            val targetLocale = voiceLocale ?: voice.locale
            val resolvedEngine = resolveEngine(enginePackage, targetLocale)
            if (resolvedEngine == null) {
                val installed = EnginePicker.installedEnginePackages(context)
                if (enginePackage != null
                    && !installed.contains(enginePackage)
                ) {
                    notifyEngineFailedOnce(enginePackage)
                } else {
                    val langTag = voiceLocale?.language?.takeIf {
                        it.isNotEmpty()
                    } ?: voice.locale.language.takeIf { it.isNotEmpty() }
                    val configured = langTag?.let { tag ->
                        runCatching {
                            (injectedSettings
                                ?: SettingsRepository.create(context))
                                .getEngineForLanguage(tag)
                        }.getOrNull()
                    } ?: runCatching {
                        val s = injectedSettings
                            ?: SettingsRepository.create(context)
                        s.getEngineForLanguage("ar")
                            ?: s.getEngineForLanguage("en")
                    }.getOrNull()
                    if (configured == null) {
                        notifyNoEngineForLanguageOnce(langTag ?: "")
                    } else if (!installed.contains(configured)) {
                        notifyEngineFailedOnce(configured)
                    }
                }
                cont.resume(Unit)
                return@suspendCancellableCoroutine
            }

            // إذا تُحدَّد لغة عبر التحويل التلقائي،
            // نستخدم صوتاً بلغتها النهائية.
            val effectiveVoice = if (voiceLocale != null
                && voiceLocale.language.isNotEmpty()
            ) {
                voice.copy(locale = voiceLocale)
            } else {
                voice
            }

            // كاش الذاكرة (بند 19.1): إن وُجدت نسخة جاهزة لنفس النص بذات
            // وسائط الصوت، نُبثّها فوراً من الذاكرة بلا أي تلامس مع القرص أو
            // ربط محرك — يلغي تماماً دورة WAV للعبارات المتكررة لدى TalkBack.
            // لا تُسترجَع نتيجةُ دورةٍ ملغاة/قديمة من الكاش.
            if (cancelled.get()) {
                cont.resume(Unit)
                return@suspendCancellableCoroutine
            }
            val cacheKey = buildCacheKey(
                text, effectiveVoice, speechRate,
                pitch, volume, resolvedEngine, desiredVoiceName
            )
            val cached = if (cacheKey != null && !cancelled.get()) {
                pcmCache.get(cacheKey)
            } else {
                null
            }
            if (cached != null) {
                if (cancelled.get()) {
                    cont.resume(Unit)
                    return@suspendCancellableCoroutine
                }
                Log.d(
                    TAG,
                    "[ProviderCache] hit " +
                        "engine=${resolvedEngine ?: "unknown"} " +
                        "requested=${desiredVoiceName ?: "<auto>"}"
                )
                onFormatInfo(cached.sampleRateInHz, 1)
                onAudioChunk(cached.pcm, cached.validLength)
                cont.resume(Unit)
                return@suspendCancellableCoroutine
            }
            if (cacheKey != null) {
                Log.d(
                    TAG,
                    "[ProviderCache] miss " +
                        "engine=${resolvedEngine ?: "unknown"} " +
                        "requested=${desiredVoiceName ?: "<auto>"}"
                )
            }

            synthesizeWithEngine(
                resolvedEngine,
                text,
                effectiveVoice,
                speechRate,
                pitch,
                volume,
                onFormatInfo,
                onAudioChunk,
                cont,
                cancelled,
                sessionEngine,
                desiredVoiceName,
                cacheKey
            )
        }
    }

    /**
     * مفتاح الكاش للعبارة: النص مع كل ما يؤثر في PCM (الصوت المحسوب من المحرك،
     * المعدل، النبرة، مستوى الصوت، وحزمة المحرك المرتبطة، واسم الصوت المختار
     * [desiredVoiceName]). أي تغير فيها يُولّد
     * مفتاحاً مختلفاً فيتخلى الكاش تلقائياً عن القيمة القديمة. النصوص الأطول
     * من [PCM_CACHE_MAX_TEXT_LENGTH] لا تُخزَّن
     * (PCM كبير ونادراً يتكرر حرفياً) — تُرجع null
     * فلا يُمسّ الكاش من أصله.
     */
    private fun buildCacheKey(
        text: String,
        voice: VoiceDescriptor,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        engine: String?,
        desiredVoiceName: String?
    ): String? {
        if (text.length > PCM_CACHE_MAX_TEXT_LENGTH) return null
        // تمثيل عائم مضبوط بالبايت حتى لا ينتج
        // عن التنقية العشرية مفاتيح متقلبة.
        val r = speechRate.toRawBits()
        val p = pitch.toRawBits()
        val v = volume.toRawBits()
        // desiredVoiceName جزءٌ من صوت النطق: اختيار صوتٍ محدد يفترق PCM عن
        // صوتِ المحرك الافتراضي وإن اتحد النص واللغة والوسائط — إغفالُه كان
        // يخلط قيمَ صوتين مختلفين في كاشٍ واحد (بند جدول الحصر).
        val voiceName = desiredVoiceName ?: ""
        return "$text|${voice.id}|$r|$p|$v|$engine|$voiceName|${voice.locale}"
    }

    /** يخزّن نسخة مستقلة من بيانات PCM في الكاش
     *  (النسخة آمنة لأن المتلقي والمسبح قد يعيدان
     *  استخدام المخزن؛ نعطي الكاش نسخته الخاصة
     *  التي لا تتغير). */
    private fun storeInCache(
        key: String, pcm: ByteArray,
        sampleRate: Int, validLength: Int
    ) {
        try {
            val copy = ByteArray(validLength)
            System.arraycopy(pcm, 0, copy, 0, validLength)
            val evicted = pcmCache.put(
                key, VoiceCacheEntry(
                    copy, sampleRate, validLength
                )
            )
            evicted?.pcm?.let { /* تركه للمُجمّع — الكاش لم يعد يحتاجه */ }
        } catch (_: Exception) {
            // فشل التخزين (نفاد ذاكرة لحظي) — نسقط الصف فقط بلا أثر على النطق.
        }
    }

    /**
     * يحدّد محرك TTS الذي سيُستخدَم، مع التحقق من أنه مثبَّت فعلاً.
     * المحرك الصريح [enginePackage] يفوز إن كان مثبّتاً،
     * وإلا يُستعلم عن محرك لغة [voiceLocale] المحفوظ إن كان مثبّتاً.
     * إن لم يحدّد المستخدم محركاً أو كان المحرك غير مثبّت، يُعاد null.
     */
    private fun resolveEngine(
        enginePackage: String?,
        voiceLocale: Locale?
    ): String? {
        val installed = EnginePicker.installedEnginePackages(context)
        if (enginePackage != null) {
            return if (installed.contains(enginePackage)) {
                enginePackage
            } else {
                null
            }
        }
        val lang = voiceLocale?.language?.takeIf { it.isNotEmpty() }
        return pickEnginePackage(lang)
    }

    /** (المحور 6) عند انتقال المتحدث النشط إلى محركٍ مختلف يُحذف ملف
     *  الـ WAV المؤقت ذو الاسم الثابت على [synthExecutor] — بعد أي
     *  تركيبٍ جارٍ (المنفّذ أحادي الخيط) فلا يُحذف ملفٌ يُكتب الآن.
     *  كاشُ PCM لا يُمسح عند التبديل: مفاتيحُ الكاش تجمع النص مع
     *  حزمة المحرك (انظر [buildCacheKey]) فتبقى إدخالاتُ كل محرك
     *  معزولةً تحت مفتاحها وتُعاد فائدتها عند العودة لنفس المحرك —
     *  مسحُها كان يهدر كاش 4MiB مع كل تبديل للغات ثنائية. */
    private fun onActiveEngineSwitch(engine: String) {
        val previous = lastEnginePackage
        lastEnginePackage = engine
        if (previous == null || previous == engine) return
        synthExecutor.execute {
            runCatching { tempWavFile().delete() }
        }
        Log.d(TAG, "[Provider] active engine switch:" +
            " $previous -> $engine")
    }

    private fun resolveFallbackEngine(
        currentEngine: String,
        attempted: Set<String> = emptySet()
    ): String? {
        val installed = EnginePicker.installedEnginePackages(context)
        val settings = injectedSettings ?: SettingsRepository.create(context)
        val defaultEngine = runCatching {
            settings.getEngineForLanguage("ar")
                ?: settings.getEngineForLanguage("en")
        }.getOrNull()
        if (!defaultEngine.isNullOrBlank() &&
            defaultEngine !in attempted &&
            installed.contains(defaultEngine)
        ) {
            return defaultEngine
        }
        val sysDefault = runCatching {
            EnginePicker.defaultSystemEngine(context)
        }.getOrNull()
        if (!sysDefault.isNullOrBlank() &&
            sysDefault !in attempted &&
            installed.contains(sysDefault)
        ) {
            return sysDefault
        }
        return installed.firstOrNull {
            it !in attempted &&
                it != currentEngine &&
                !EnginePicker.isScreenReader(it)
        }
    }

    private fun applyEngineSpeechRate(
        engine: TextToSpeech,
        rate: Float,
        maxSafe: Float
    ) {
        val target = minOf(rate, maxSafe)
        val res = engine.setSpeechRate(target)
        if (res == TextToSpeech.ERROR) {
            val fallback = minOf(target, maxSafe)
            val retryRes = engine.setSpeechRate(fallback)
            if (retryRes == TextToSpeech.ERROR && fallback != 1.0f) {
                engine.setSpeechRate(1.0f)
            }
            Log.w(
                TAG,
                "[Provider] setSpeechRate($target) failed, " +
                    "clamped to $fallback"
            )
        }
    }

    /**
     * يُنفّذ النطق عبر المحرك المعطى، وعند تعثره أو عودته بنتيجة فاضية
     * ينتقل فوراً للمحرك البديل.
     */
    private fun synthesizeWithEngine(
        engine: String,
        text: String,
        voice: VoiceDescriptor,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        onFormatInfo: (sampleRateInHz: Int, channelCount: Int) -> Unit,
        onAudioChunk: (ByteArray, Int) -> Unit,
        cont: kotlin.coroutines.Continuation<Unit>,
        cancelled: AtomicBoolean,
        sessionEngine: AtomicReference<TextToSpeech?>,
        desiredVoiceName: String?,
        cacheKey: String?
    ) {
        val attemptedEngines = mutableSetOf(engine)
        val done = AtomicBoolean(false)
        val bindStartTime = SystemClock.uptimeMillis()
        lateinit var attemptWith: (String, Int) -> Unit
        val speakNow = { engineInstance: TextToSpeech, enginePackage: String ->
            // بند ٩: المثيل خاص بهذه الجلسة — يُسجَّل ليُوقف عند الإلغاء.
            sessionEngine.set(engineInstance)
            val bindTimeMs = SystemClock.uptimeMillis() - bindStartTime
            if (!done.getAndSet(true)) {
                runSynthesisOnBackground(
                    beforeSpeak = {
                        val lock = getEngineLock(engineInstance)
                        val waitBudget = synthesisTimeoutMs(
                            text.length,
                            isColdStart = enginePackage !in synthesizedEngines
                        )
                        val locked = try {
                            lock.tryLock(waitBudget, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            false
                        }
                        if (!locked) {
                            Log.w(
                                TAG,
                                "[Provider] failed to acquire lock for " +
                                    "engine=$enginePackage cancelled=" +
                                    "${cancelled.get()}"
                            )
                            return@runSynthesisOnBackground false
                        }
                        try {
                            if (cancelled.get()) {
                                return@runSynthesisOnBackground false
                            }
                            synthesizeInternal(
                                engineInstance, text, voice, speechRate,
                                pitch, volume, onFormatInfo, onAudioChunk,
                                cancelled, desiredVoiceName, cacheKey,
                                enginePackage, bindTimeMs
                            )
                        } finally {
                            lock.unlock()
                        }
                    },
                    onSuccess = {
                        consecutiveFailures.remove(enginePackage)
                        cont.resume(Unit)
                    },
                    onFailure = {
                        try {
                            if (!cancelled.get()) {
                                val current =
                                    consecutiveFailures[enginePackage] ?: 0
                                val count = current + 1
                                consecutiveFailures[enginePackage] = count
                                if (count >= MAX_CONSECUTIVE_SYNTH_FAILURES) {
                                    Log.w(
                                        TAG,
                                        "[Provider] engine dropped after " +
                                            "$count consecutive failures: " +
                                            "$enginePackage"
                                    )
                                    dropBrokenEngine(engineInstance)
                                    consecutiveFailures.remove(enginePackage)
                                } else {
                                    val maxFail =
                                        MAX_CONSECUTIVE_SYNTH_FAILURES
                                    Log.w(
                                        TAG,
                                        "[Provider] synth failed (" +
                                            "failure $count/$maxFail), " +
                                            "retaining in pool: $enginePackage"
                                    )
                                }
                                notifyEngineFailedOnce(enginePackage)
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG, "onFailure handling failed", t)
                        } finally {
                            cont.resume(Unit)
                        }
                    }
                )
            }
        }
        attemptWith = { currentEngine: String, rebindAttempts: Int ->
            // بند ٩: لا نُصفِّر علم الإلغاء هنا — كان كلّ استدعاءٍ يعيد
            // ضبطه false فيُعيد محركاً ألغاه المستخدم بلا قصد.
            if (!cancelled.get()) {
                synchronized(ttsLock) {
                    when {
                        shutdownCalled -> {
                            Log.w(TAG,
                                "[Provider] engine bind skipped:" +
                                " provider shutting down")
                            if (!done.getAndSet(true)) cont.resume(Unit)
                        }
                        else -> {
                            val instance = enginePool[currentEngine]
                            if (instance != null) {
                                Log.d(
                                    TAG,
                                    "[Provider] pool hit" +
                                    " engine=$currentEngine"
                                )
                                onActiveEngineSwitch(currentEngine)
                                speakNow(instance, currentEngine)
                            } else if (currentEngine in prewarmingEngines) {
                                // بند 10: انتظارُ حدث اكتمال التهيئة، لا حلقة
                                // استطلاعٍ بالنوم. تُفتح الإشارة لحظة onInit
                                // (أو الفشل) فيستيقظ الطلب فوراً، وسقف الانتظار
                                // الواحد هو AudioPathWait.MAX_WAIT_MS.
                                val signal = prewarmSignalFor(currentEngine)
                                val timedOut = AtomicBoolean(false)
                                Log.d(TAG,
                                    "[Provider] await maturity:" +
                                    " $currentEngine (event, cap=" +
                                    "${AudioPathWait.MAX_WAIT_MS}ms)")
                                val timeoutAction = Runnable {
                                    if (!timedOut.compareAndSet(false, true)) {
                                        return@Runnable
                                    }
                                    if (shutdownCalled || cancelled.get() ||
                                        done.get()
                                    ) {
                                        return@Runnable
                                    }
                                    Log.w(TAG,
                                        AudioPathWait.timeoutMessage(
                                            currentEngine,
                                            "لم يكتمل onInit للمحرك قيد " +
                                                "التدفئة"
                                        ))
                                    synchronized(ttsLock) {
                                        prewarmingEngines.remove(
                                            currentEngine
                                        )
                                    }
                                    completePrewarmSignal(
                                        currentEngine, false
                                    )
                                    notifyEngineFailedOnce(currentEngine)
                                    val fallback = resolveFallbackEngine(
                                        currentEngine, attemptedEngines
                                    )
                                    if (fallback != null && !cancelled.get()) {
                                        attemptedEngines.add(fallback)
                                        done.set(false)
                                        attemptWith(fallback, 0)
                                    } else if (!done.getAndSet(true)) {
                                        cont.resume(Unit)
                                    }
                                }
                                mainHandler.postDelayed(
                                    timeoutAction,
                                    AudioPathWait.MAX_WAIT_MS
                                )
                                signal.done.invokeOnCompletion {
                                    mainHandler.post {
                                        if (timedOut.get() ||
                                            shutdownCalled ||
                                            cancelled.get() ||
                                            done.get()
                                        ) {
                                            return@post
                                        }
                                        mainHandler.removeCallbacks(
                                            timeoutAction
                                        )
                                        if (signal.ready) {
                                            attemptWith(
                                                currentEngine,
                                                rebindAttempts
                                            )
                                            return@post
                                        }
                                        notifyEngineFailedOnce(currentEngine)
                                        val fallback = resolveFallbackEngine(
                                            currentEngine, attemptedEngines
                                        )
                                        if (fallback != null &&
                                            !cancelled.get()
                                        ) {
                                            attemptedEngines.add(fallback)
                                            done.set(false)
                                            attemptWith(fallback, 0)
                                        } else if (!done.getAndSet(true)) {
                                            cont.resume(Unit)
                                        }
                                    }
                                }
                            } else {
                                Log.w(TAG,
                                    "[Provider] init engine=" +
                                    "$currentEngine")
                                val initSettled =
                                    AtomicBoolean(false)
                                val hold =
                                    arrayOfNulls<TextToSpeech>(1)
                                prewarmingEngines.add(
                                    currentEngine
                                )
                                // إشارةٌ ينتظرها أي طلبٍ متزامنٍ لهذا المحرك
                                // بدل حلقة استطلاعٍ دورية.
                                prewarmSignalFor(currentEngine)
                                val initTimeout = if (currentEngine in
                                    initializedEngines
                                ) {
                                    INIT_TIMEOUT_WARM_MS
                                } else {
                                    INIT_TIMEOUT_COLD_MS
                                }
                                hold[0] = SharedTtsClient.acquire(
                                    context, currentEngine
                                ) { status ->
                                    val built = hold[0]
                                    if (built == null) {
                                        return@acquire
                                    }
                                    val eng = currentEngine
                                    val timedOut = initSettled.getAndSet(true)
                                    if (timedOut) {
                                        // وصل onInit متأخراً بعد انقضاء المهلة:
                                        // إذا نجحت التهيئة فلا نغلق المثيل بل
                                        // نضيفه للمسبح لخدمة الطلب التالي.
                                        if (status == TextToSpeech.SUCCESS) {
                                            synthExecutor.execute {
                                                val voiceNames = runCatching {
                                                    built.voices.orEmpty()
                                                        .map { it.name }
                                                }.getOrDefault(emptyList())
                                                logBindEvidence(eng, voiceNames)
                                                if (!EngineBindVerifier
                                                    .isWronglyBoundToGoogle(
                                                        eng, voiceNames
                                                    )
                                                ) {
                                                    synchronized(ttsLock) {
                                                        if (!shutdownCalled) {
                                                            enginePool[eng] =
                                                                built
                                                            initializedEngines
                                                                .add(eng)
                                                            prewarmingEngines
                                                                .remove(eng)
                                                            completePrewarmSignal(
                                                                eng,
                                                                true
                                                            )
                                                            Log.i(
                                                                TAG,
                                                                "[Provider] " +
                                                                "late init " +
                                                                "salvaged to " +
                                                                "pool: $eng"
                                                            )
                                                        } else {
                                                            SharedTtsClient
                                                                .release(built)
                                                        }
                                                    }
                                                } else {
                                                    SharedTtsClient
                                                        .release(built)
                                                }
                                            }
                                        } else {
                                            SharedTtsClient.release(built)
                                        }
                                        return@acquire
                                    }
                                    if (status == TextToSpeech.SUCCESS
                                        && !cancelled.get()
                                    ) {
                                        synthExecutor.execute {
                                            val voiceNames = runCatching {
                                                built.voices.orEmpty()
                                                    .map { it.name }
                                            }.getOrDefault(emptyList())
                                            logBindEvidence(eng, voiceNames)
                                            if (!EngineBindVerifier
                                                .isWronglyBoundToGoogle(
                                                    eng, voiceNames
                                                )
                                            ) {
                                                synchronized(ttsLock) {
                                                    if (shutdownCalled) {
                                                        SharedTtsClient
                                                            .release(built)
                                                    } else {
                                                        enginePool[eng] = built
                                                        initializedEngines.add(
                                                            eng
                                                        )
                                                        prewarmingEngines
                                                            .remove(eng)
                                                        // كل من ينتظر نضوج هذا
                                                        // المحرك يستيقظ الآن.
                                                        completePrewarmSignal(
                                                            eng, true
                                                        )
                                                        onActiveEngineSwitch(
                                                            eng
                                                        )
                                                    }
                                                }
                                                if (shutdownCalled) {
                                                    if (!done.getAndSet(true)) {
                                                        cont.resume(Unit)
                                                    }
                                                } else {
                                                    speakNow(built, eng)
                                                }
                                            } else {
                                                // سامسونج أو مشخّص آخر ربط
                                                // محركاً غير الحزمة المطلوبة
                                                // (جوجل بدل المختار): لا نقبل
                                                // المثيل ولا نُخرج صوته — إعادة
                                                // ربط واحدة ثم إعلان فشل صريح.
                                                Log.w(
                                                    TAG,
                                                    "[Provider] bind " +
                                                    "mismatch: req=$eng" +
                                                    " voices=$voiceNames" +
                                                    " attempt=$rebindAttempts"
                                                )
                                                synchronized(ttsLock) {
                                                    prewarmingEngines.remove(
                                                        eng
                                                    )
                                                }
                                                dropBrokenEngine(built)
                                                if (!cancelled.get()
                                                    && EngineBindVerifier
                                                    .shouldRetryRebind(
                                                        rebindAttempts
                                                    )
                                                ) {
                                                    // إعادة الربط بمثيل جديد:
                                                    // إعادة استخدام المثيل
                                                    // المُرصَد خطأً لا تُصلحه.
                                                    SharedTtsClient.invalidate(
                                                        eng
                                                    )
                                                    attemptWith(
                                                        eng, rebindAttempts + 1
                                                    )
                                                } else {
                                                    notifyEngineFailedOnce(eng)
                                                    completePrewarmSignal(
                                                        eng, false
                                                    )
                                                    val fallback =
                                                        resolveFallbackEngine(
                                                            eng,
                                                            attemptedEngines
                                                        )
                                                    if (fallback != null
                                                        && !cancelled.get()
                                                    ) {
                                                        attemptedEngines.add(
                                                            fallback
                                                        )
                                                        done.set(false)
                                                        attemptWith(fallback, 0)
                                                    } else if (!done
                                                        .getAndSet(true)
                                                    ) {
                                                        cont.resume(Unit)
                                                    }
                                                }
                                            }
                                        }
                                    } else {
                                        Log.e(TAG,
                                            "[Provider] init" +
                                            " failed: $eng" +
                                            " status=$status")
                                        synchronized(ttsLock) {
                                            prewarmingEngines.remove(eng)
                                        }
                                        dropBrokenEngine(built)
                                        if (rebindAttempts == 0 &&
                                            !cancelled.get()
                                        ) {
                                            Log.i(
                                                TAG,
                                                "[Provider] retrying init" +
                                                " once for same engine: $eng"
                                            )
                                            SharedTtsClient.invalidate(eng)
                                            attemptWith(eng, 1)
                                        } else {
                                            notifyEngineFailedOnce(eng)
                                            completePrewarmSignal(eng, false)
                                            val fallback =
                                                resolveFallbackEngine(
                                                    eng, attemptedEngines
                                                )
                                            if (fallback != null
                                                && !cancelled.get()
                                            ) {
                                                attemptedEngines.add(fallback)
                                                done.set(false)
                                                attemptWith(fallback, 0)
                                            } else if (!done.getAndSet(true)) {
                                                cont.resume(Unit)
                                            }
                                        }
                                    }
                                }
                                val created = hold[0]!!
                                mainHandler.postDelayed({
                                    if (!initSettled.getAndSet(true)
                                        && done.compareAndSet(false, true)
                                        && !cancelled.get()
                                    ) {
                                        Log.w(TAG,
                                            "[Provider] init" +
                                            " timeout:" +
                                            " ${initTimeout}" +
                                            "ms: $currentEngine")
                                        synchronized(ttsLock) {
                                            prewarmingEngines.remove(
                                                currentEngine
                                            )
                                        }
                                        completePrewarmSignal(
                                            currentEngine, false
                                        )
                                        // لا نغلق created هنا حتى يتمكن
                                        // onInit المتأخر من إضافته للمسبح
                                        if (rebindAttempts == 0 &&
                                            !cancelled.get()
                                        ) {
                                            Log.i(
                                                TAG,
                                                "[Provider] retry after" +
                                                " timeout on same engine:" +
                                                " $currentEngine"
                                            )
                                            done.set(false)
                                            SharedTtsClient.invalidate(
                                                currentEngine
                                            )
                                            attemptWith(currentEngine, 1)
                                        } else {
                                            notifyEngineFailedOnce(
                                                currentEngine
                                            )
                                            val fallback =
                                                resolveFallbackEngine(
                                                    currentEngine,
                                                    attemptedEngines
                                                )
                                            if (fallback != null
                                                && !cancelled.get()
                                            ) {
                                                attemptedEngines.add(fallback)
                                                done.set(false)
                                                attemptWith(fallback, 0)
                                            } else {
                                                cont.resume(Unit)
                                            }
                                        }
                                    }
                                }, initTimeout)
                            }
                        }
                    }
                }
            }
        }

        attemptWith(engine, 0)
    }

    /**
     * يُسقط مثيل محركٍ معطوباً (فشلت تهيئته أو نطقه) من المسبح ويحرّره —
     * حتى لا يُعاد استخدامه في طلباتٍ لاحقة. يُستدعى على كل مسارات الفشل
     * الخاصّة بالمثيل بعينه (لا بمعرّف الحزمة): يُزال من المسبح بمطابقة
     * الهوية مهما كان مفتاحه الحالي. آمن التزامن تحت [ttsLock]. لا
     * حقلٌ عامٌّ يُصفَّر هنا: لا «نشط» مشترك بين المقاطع.
     */
    private fun dropBrokenEngine(instance: TextToSpeech) {
        synchronized(ttsLock) {
            runCatching { instance.stop() }
            SharedTtsClient.release(instance)
            enginePool.entries.removeAll { e -> e.value === instance }
            engineVoiceConfigs.remove(instance)
            engineLocks.remove(instance)
        }
    }

    /** سجل أدلة الربط الفعلي: الحزمة المطلوبة وأسماء أصوات المحرك المرتبط.
     *  أسماء الأصوات تكشف هوية المحرك الفعلي (جوجل: "ar-x-…" / eSpeak:
     *  "en-us" / سامسونج: "SMT …") — فتُحسم شكوى «محرك جوجل بدل المختار»
     *  اعتماداً على الأدلة لا التخمين. */
    private fun logBindEvidence(
        requested: String,
        voiceNames: List<String>
    ) {
        val sample = voiceNames.take(3).joinToString("|")
        Log.d(TAG,
            "[Provider] engine bound:" +
            " requested=$requested voices=[$sample]" +
            " count=${voiceNames.size}")
    }

    /**
     * ينفّذ الاصطناع الحاصر على خيط خلفية غير-`Main`
     * ثم يستأنف/يتراجع وفق النتيجة.
     * السبب: عند استدعاء النطق من داخل `onInit`
     * يصدر ذلك على Main Looper، وإن بعث المحرك
     * `onDone` على Main أيضاً فالحظر يسبب Deadlock
     * وتجميد الواجهة حتى المهلة.
     * نقل عمليّة الانتظار إلى خيط خلفي يحرّر Main
     * فوراً فيكتمل النطق بسرعة.
     */
    private fun runSynthesisOnBackground(
        beforeSpeak: () -> Boolean,
        onSuccess: () -> Unit,
        onFailure: () -> Unit
    ) {
        synthExecutor.execute {
            val ok = try {
                beforeSpeak()
            } catch (t: Throwable) {
                Log.e(TAG, "[Provider] synthesis on background threw", t)
                false
            }
            try {
                if (ok) onSuccess() else onFailure()
            } catch (t: Throwable) {
                Log.e(TAG, "[Provider] synthesis completion handler threw", t)
            }
        }
    }

    /**
     * يُنفّذ النطق عبر المحرك المربوط ويُعيد true
     * عند النجاح (صَرْف بيانات صوتية)، أو false
     * عند الفشل (حتى يتراجع المتصل إلى محرك بديل).
     */
    private fun synthesizeInternal(
        engine: TextToSpeech,
        text: String,
        voice: VoiceDescriptor,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        onFormatInfo: (sampleRateInHz: Int, channelCount: Int) -> Unit,
        onAudioChunk: (ByteArray, Int) -> Unit,
        cancelled: AtomicBoolean,
        desiredVoiceName: String?,
        cacheKey: String?,
        enginePackage: String? = null,
        bindTimeMs: Long = 0L
    ): Boolean {
        val synthStartTime = SystemClock.uptimeMillis()
        var ttfbMs = 0L
        val quirks = enginePackage?.let { EngineQuirks.forPackage(it) }
        val maxSafe = quirks?.maxSafeSpeechRate ?: 2.5f
        val effectiveRate = minOf(speechRate, maxSafe)
        applyEngineSpeechRate(engine, effectiveRate, maxSafe)
        if (engine.setPitch(pitch) == TextToSpeech.ERROR) {
            Log.e(TAG,
                "[Provider] engine.setPitch failed" +
                " (pitch=$pitch)")
        }
        // إن لم يدعم المحرك لغةَ النطق يبقى على لغته السابقة (العربية) فيقرأ
        // الحروف اللاتينية بصوتٍ عربي — نعود فوراً (false) ليتولى المتصل
        // التراجع على [speechLanguage] الفعلية (en) لمحركٍ يدعم اللغة.
        val langResult = engine.setLanguage(voice.locale)
        if (langResult == TextToSpeech.LANG_NOT_SUPPORTED
            || langResult == TextToSpeech.LANG_MISSING_DATA
        ) {
            Log.w(TAG,
                "[Provider] engine lacks ${voice.locale}" +
                " (result=$langResult) — fallback")
            return false
        }
        // ع٢٩-ج: تطبيق EngineQuirks قبل setVoice

        val targetLang = normalizeLanguage(voice.locale.language)
        val isGenericVoice = desiredVoiceName.isNullOrBlank() ||
            desiredVoiceName.equals("Device Default", ignoreCase = true) ||
            desiredVoiceName.equals("ar-EG", ignoreCase = true) ||
            desiredVoiceName.equals("en-US", ignoreCase = true) ||
            desiredVoiceName.equals("ar", ignoreCase = true) ||
            desiredVoiceName.equals("en", ignoreCase = true)

        val requestedVoiceName = desiredVoiceName?.trim().orEmpty()
        val specificVoiceRequested = requestedVoiceName.isNotBlank() &&
            !isGenericVoice
        var voiceApplied = false
        var actualVoiceName: String? = null
        // لمنع تخزين بديل تحت مفتاح صوت مطلوب/محفوظ محدد.
        var voiceVerifiedForRequest = false

        if (!voiceApplied) {
            val cachedConfig = engineVoiceConfigs[engine]
            val currentVoice = runCatching { engine.voice }.getOrNull()
            val curLang = currentVoice?.locale?.language?.let {
                normalizeLanguage(it)
            }
            if (cachedConfig != null &&
                cachedConfig.languageTag == targetLang &&
                (!specificVoiceRequested ||
                    cachedConfig.voiceName == requestedVoiceName) &&
                currentVoice != null &&
                (cachedConfig.voiceName == null ||
                    currentVoice.name == cachedConfig.voiceName) &&
                curLang == targetLang
            ) {
                // المثيل مضبوط سلفاً على نفس اللغة والصوت المطلوبين:
                // تخطي كل الاستدعاءات والانتظار O(1)
                voiceApplied = true
                actualVoiceName = currentVoice.name
                if (specificVoiceRequested) {
                    voiceVerifiedForRequest = true
                }
            }
        }

        fun awaitVoiceReadyForLocale(timeoutMs: Long): Boolean {
            val deadline =
                SystemClock.uptimeMillis() + AudioPathWait.cap(timeoutMs)
            // استطلاع تصاعدي 5 ثم 10 ثم 20 مللي كحد أقصى: لا 60 نداء
            // Binder في 300 مللي على المحركات البطيئة، مع بقاء المهلة كما هي.
            var pollDelayMs = 5L
            while (SystemClock.uptimeMillis() < deadline) {
                if (cancelled.get()) return false
                val voicesReady = runCatching {
                    engine.voice != null || engine.voices?.isNotEmpty() == true
                }.getOrDefault(false)
                val langReady = runCatching {
                    engine.isLanguageAvailable(voice.locale)
                }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED) >=
                    TextToSpeech.LANG_AVAILABLE
                if (voicesReady && langReady) return true
                // نبضة حدثٍ قصيرة (بند 10) بدل Thread.sleep؛ تعود فوراً
                // عند المقاطعة فيُلغى الانتظار بدل إكماله.
                if (!AudioPathWait.awaitTick(pollDelayMs)) return false
                pollDelayMs = (pollDelayMs * 2).coerceAtMost(20L)
            }
            Log.w(TAG, AudioPathWait.timeoutMessage(
                enginePackage, "قائمة أصوات المحرك/اللغة غير جاهزة"))
            return false
        }

        fun applyAndVerifyVoice(
            target: android.speech.tts.Voice,
            targetLocale: java.util.Locale
        ): Boolean {
            val needsLangFirstQ = quirks?.needsSetLanguageBeforeSetVoice == true
            val needsRegionQ = quirks?.requiresLocaleWithRegion == true
            val effectiveLocale = if (needsRegionQ) {
                // ISO-3 (eng) وISO-2 (en) لغتان متطابقتان للمحرك؛
                // المقارنة الخام كانت تُسقط اشتقاق locale ذي المنطقة.
                engine.voices?.firstOrNull {
                    LocaleUtils.sameLanguageCode(
                        it.locale.language,
                        targetLocale.language
                    )
                }?.locale ?: target.locale ?: targetLocale
            } else {
                target.locale ?: targetLocale
            }
            val targetLang = normalizeLanguage(effectiveLocale.language)
            awaitVoiceReadyForLocale(AudioPathWait.cap(300L))
            val deadline =
                SystemClock.uptimeMillis() + AudioPathWait.cap(500L)
            var applyPollDelayMs = 5L
            while (SystemClock.uptimeMillis() < deadline) {
                if (cancelled.get()) return false
                if (needsLangFirstQ) {
                    runCatching { engine.setLanguage(effectiveLocale) }
                }
                runCatching { engine.language = effectiveLocale }
                runCatching { engine.setLanguage(effectiveLocale) }
                val setResult = runCatching {
                    engine.setVoice(target)
                }.getOrDefault(TextToSpeech.ERROR)
                val currentVoice = runCatching { engine.voice }.getOrNull()
                val currentName = currentVoice?.name
                val currentLang = currentVoice?.locale?.language
                val langOk = currentLang == null ||
                    normalizeLanguage(currentLang) == targetLang
                if (setResult == TextToSpeech.SUCCESS &&
                    currentName == target.name &&
                    langOk
                ) {
                    actualVoiceName = currentName
                    return true
                }
                if (!AudioPathWait.awaitTick(applyPollDelayMs)) return false
                applyPollDelayMs =
                    (applyPollDelayMs * 2).coerceAtMost(20L)
            }
            val current = runCatching { engine.voice?.name }.getOrNull()
            actualVoiceName = current
            Log.w(
                TAG,
                "[VoiceApplyMismatch] requested=${target.name} " +
                    "actual=$current engine=${enginePackage ?: "unknown"} " +
                    "reqLang=$targetLang"
            )
            return false
        }

        val isAutoTts = enginePackage == "com.vnspeak.autotts" ||
            enginePackage?.contains("autotts", ignoreCase = true) == true
        if (isAutoTts) {
            val allVoices = runCatching {
                engine.voices
            }.getOrNull().orEmpty()
            val matched = if (requestedVoiceName.isNotBlank()) {
                matchVoice(allVoices, requestedVoiceName)
            } else {
                null
            }
            if (matched != null) {
                val matchLocale = matched.locale ?: voice.locale
                val ok = applyAndVerifyVoice(matched, matchLocale)
                if (ok) {
                    voiceApplied = true
                    voiceVerifiedForRequest = specificVoiceRequested
                } else if (specificVoiceRequested) {
                    Log.w(
                        TAG,
                        "[Provider] specific voice not ready " +
                            "req=$requestedVoiceName " +
                            "actual=$actualVoiceName " +
                            "engine=${enginePackage ?: "unknown"}"
                    )
                    return false
                } else {
                    actualVoiceName = runCatching { engine.voice?.name }
                        .getOrNull()
                    voiceApplied = actualVoiceName != null
                }
            } else {
                val arabic = allVoices.firstOrNull { v ->
                    v.locale.language.equals("ar", ignoreCase = true) ||
                        v.name.startsWith("ar", ignoreCase = true)
                }
                if (arabic != null) {
                    if (specificVoiceRequested) {
                        Log.w(
                            TAG,
                            "[Provider] requested voice missing " +
                                "req=$requestedVoiceName " +
                                "engine=${enginePackage ?: "unknown"}"
                        )
                        return false
                    }
                    Log.i(
                        TAG,
                        "[AutoTTS] fallback(auto) req=$requestedVoiceName " +
                            "actual=${arabic.name}"
                    )
                    val arLocale = arabic.locale ?: voice.locale
                    val ok = applyAndVerifyVoice(arabic, arLocale)
                    voiceApplied = ok || runCatching { engine.voice != null }
                        .getOrDefault(false)
                    actualVoiceName = runCatching { engine.voice?.name }
                        .getOrNull()
                } else {
                    Log.w(
                        TAG,
                        "[AutoTTS] no Arabic voice in AutoTTS — " +
                            "skipping to default engine"
                    )
                    return false
                }
            }
        }

        if (!voiceApplied && specificVoiceRequested) {
            val matching = runCatching {
                matchVoice(engine.voices, requestedVoiceName)
            }.getOrNull()
            if (matching == null) {
                Log.w(
                    TAG,
                    "[Provider] desired voice not found " +
                        "req=$requestedVoiceName " +
                        "engine=${enginePackage ?: "unknown"}"
                )
                return false
            }
            if (matching.isNetworkConnectionRequired &&
                !connectivity.isOnlineNow()
            ) {
                Log.w(
                    TAG,
                    "[Provider] offline & voice requires network " +
                        "req=$requestedVoiceName"
                )
                return false
            }
            val matchLocale = matching.locale ?: voice.locale
            val ok = applyAndVerifyVoice(matching, matchLocale)
            if (!ok) {
                Log.w(
                    TAG,
                    "[Provider] desired voice not ready/applied " +
                        "req=$requestedVoiceName actual=$actualVoiceName " +
                        "engine=${enginePackage ?: "unknown"}"
                )
                return false
            }
            voiceApplied = true
            voiceVerifiedForRequest = true
        }

        if (!voiceApplied && !specificVoiceRequested) {
            val currentVoice = runCatching { engine.voice }.getOrNull()
            val curLang = currentVoice?.locale?.language?.let {
                normalizeLanguage(it)
            }
            val needsPick = currentVoice == null || curLang != targetLang
            if (needsPick) {
                val matching = runCatching {
                    engine.voices
                        ?.filter {
                            normalizeLanguage(it.locale.language) == targetLang
                        }
                        ?.sortedWith(
                            compareBy(
                                { it.isNetworkConnectionRequired },
                                {
                                    normalizeLanguage(it.locale.country) !=
                                        normalizeLanguage(voice.locale.country)
                                }
                            )
                        )?.firstOrNull()
                }.getOrNull()
                if (matching != null) {
                    val matchLocale = matching.locale ?: voice.locale
                    val ok = applyAndVerifyVoice(matching, matchLocale)
                    if (ok) {
                        voiceApplied = true
                        actualVoiceName = matching.name
                    } else {
                        runCatching { engine.setLanguage(voice.locale) }
                        actualVoiceName = runCatching { engine.voice?.name }
                            .getOrNull()
                        voiceApplied = actualVoiceName != null || !needsPick
                    }
                } else {
                    runCatching { engine.setLanguage(voice.locale) }
                    actualVoiceName = runCatching { engine.voice?.name }
                        .getOrNull()
                }
            } else {
                voiceApplied = true
                actualVoiceName = currentVoice?.name
            }
        }
        // إن لم يُحدَّد اسم صوت (المحرك الافتراضي)
        // لكن المحرك نفسه صوته الافتراضي سحابي
        // (جوجل يعتمد الشبكة افتراضياً للعربية/الهندية
        // مثلاً)، فالفحص نفسه: الإنترنت غائب → تركُ
        // التوليد فوراً وإرجاع فوري (يتولى المتصل التراجع).
        if (!connectivity.isOnlineNow()) {
            val currentRequiresNetwork = runCatching {
                engine.voice?.isNetworkConnectionRequired == true
            }.getOrDefault(false)
            if (currentRequiresNetwork) {
                Log.w(TAG,
                    "[Provider] offline & default engine voice" +
                    " requires network — فوري محلي")
                return false
            }
        }

        if (voiceApplied) {
            engineVoiceConfigs[engine] = EngineVoiceConfig(
                languageTag = targetLang,
                voiceName = actualVoiceName
            )
        }

        // إعادة تأكيد السرعة والنبرة مباشرة قبل الكتابة لتفادي تصفيرهما
        // عند تغيير الصوت أو اللغة في محرك النظام
        applyEngineSpeechRate(engine, effectiveRate, maxSafe)
        engine.setPitch(pitch)

        val utteranceId = "nateq_${System.currentTimeMillis()}"
        val rateInt = (effectiveRate * 100f).roundToInt().coerceIn(10, 600)
        val pitchInt = (pitch * 100f).roundToInt().coerceIn(20, 400)
        val params = android.os.Bundle().apply {
            putString(
                TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID,
                utteranceId
            )
            putInt("rate", rateInt)
            putInt("pitch", pitchInt)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume)
        }

        val tempFile = sessionWavFile()

        // توصية المراجعة 4: حذف الملف المؤقت قبل كل كتابة جديدة — لا تُقرأ
        // بقايا كتابة سابقة مقطوعة/تالفة (محرك أُجهض في منتصف الكتابة ثم
        // أعلن onDone خاصة) إن لم يبدأ المحرك الجديد كتابتَه من الصفر.
        // التوليف متسلسل على [synthExecutor] أحادي الخيط فلا تنازع على
        // هذا الحذف، وتكلفته عمليات نظام خفيفة على مسار لا يمرّ به إلا ما
        // لا يغطيه كاش PCM.

        // synthesizeToFile يُرجع SUCCESS فوراً قبل اكتمال الكتابة، لذلك ننتظر
        // اكتمال الكتابة عبر UtteranceProgressListener قبل قراءة الملف — وإلا
        // نقرأ ملفاً فارغاً/غير مكتمل ولا يُسمع أي صوت نهائياً.
        val done = CountDownLatch(1)
        // عمل غير ذرّي (var boolean) يتسابق بين خيط الاصطناع (على
        // [synthExecutor]) وخيط الفحص هنا — سنجعله ذرياً عبر
        // AtomicBoolean ليقرأ الخيطُ الحاصر قيمةً سليمة دائماً عند
        // فحص الشرطي التالي.
        val failed = AtomicBoolean(false)
        try {
            engine.setOnUtteranceProgressListener(
                object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}

                @Deprecated("Java Deprecated")
                override fun onDone(utteranceId: String?) {
                    done.countDown()
                }

                @Deprecated("Java Deprecated")
                override fun onError(utteranceId: String?) {
                    failed.set(true)
                    done.countDown()
                }
            })
        } catch (e: RuntimeException) {
            Log.w(TAG, "[Provider] setOnUtteranceProgressListener threw", e)
        }

        // توصية المراجعة 4: حذف الملف المؤقت قبل كل كتابة جديدة — لا تُقرأ
        // بقايا كتابة سابقة مقطوعة/تالفة (محرك أُجهض في منتصف الكتابة ثم
        // أعلن onDone خاصة) إن لم يبدأ المحرك الجديد كتابتَه من الصفر.
        // التوليف متسلسل على [synthExecutor] أحادي الخيط فلا تنازع على
        // هذا الحذف، وتكلفته عمليات نظام خفيفة على مسار لا يمرّ به إلا ما
        // لا يغطيه كاش PCM.
        runCatching { if (tempFile.exists()) tempFile.delete() }

        // إعادة تأكيد السرعة والنبرة مباشرة قبل التوليد لتفادي تصفيرهما
        applyEngineSpeechRate(engine, effectiveRate, maxSafe)
        engine.setPitch(pitch)

        val isSpeechFlow = enginePackage != null && (
            enginePackage.contains("eloquencePlus", ignoreCase = true) ||
                enginePackage.contains("speechflow", ignoreCase = true)
        )
        if (isSpeechFlow) {
            com.aymankhattab.nateq.core.audio.engine.SpeechFlowDiagnostics
                .recordCall(text)
        }

        val status = engine.synthesizeToFile(
            text, params, tempFile, utteranceId
        )
        if (isSpeechFlow) {
            com.aymankhattab.nateq.core.audio.engine.SpeechFlowDiagnostics
                .recordResponse(status)
        }

        var success = false
        var finished = false
        // بند ٥: يُرفع إلى هنا ليُقرأ أيضاً في سجل التشخيص بعد كتلة STATUS.
        var tailCompleted = false
        if (status == TextToSpeech.SUCCESS) {
            // ننتظر فعلاً حتى يكتب المحرك الملف كاملاً
            // (أو يُلغى الإعلان/النطق) مع فحص الإلغاء كل
            // 100ms بدل القفل الأعمى — فإذا أوقف المستخدم
            // النطق (onStop) نتحرر فوراً. المهلة متكيّفة
            // مع طول النص ([synthesisTimeoutMs]): للنصوص
            // القصيرة 1.5–3 ثوانٍ فقط (لا يحتمل قارئ
            // الشاشة 30 ثانية انتظار) وللطويلة أوسع
            // ليكتمل كتابة الملف.
            val isCold = enginePackage == null ||
                enginePackage !in synthesizedEngines
            val waitMs = synthesisTimeoutMs(text.length, isColdStart = isCold)
            var deadline = SystemClock.elapsedRealtime() + waitMs
            // **بثّ مجزّأ أثناء الكتابة (بند ب.txt 3.2):** بدل انتظار اكتمال
            // ملف WAV كاملاً ثم قراءته في دفعةٍ واحدة، تُقرأ الدفعاتُ
            // المتراكمة حديثاً كل [CANCELLATION_POLL_MS] وتُدفع للمتلقي
            // فوراً — يتسلم أول بايتات الصوت قبل نهاية كتابة المحرك فيختصر
            // زمنَ أول صوتٍ لقارئ الشاشة. لا يجوز التفاعل مع ملفٍ لم تتضح
            // خاناته بعد: [readWavStreamMeta] يرجع null حتى تظهر خانة data
            // فيُحسم البث. أي تعثرٍ قبل بثّ شريحةٍ واحدة يُسقط البث هادئاً
            // إلى المسار الكامل التقليدي (قراءة نهائية موحّدة) بالأسفل.
            var streamMeta: WavStreamMeta? = null
            var dataStart = -1L
            var readSoFar = 0L
            var emittedAny = false
            var streamReadFailed = false
            // **تصريف الذيل عند جمود الكتابة (بند الجديد):** سامسونج يُعلِم
            // onDone متأخراً عن نهاية كتابة المحرك للملف، فبعد بثّ آخر
            // شريحةٍ يبقى الصوتُ معلقاً بانتظار onDone حتى المهلة ويبدو
            // النطق "توقف لحظياً ثم عاد" بين رسائل التمرير. نتتبع استقرار
            // حجم الملف (بلا نمو) جولاتٍ متوالية فيُصرف المتبقي الصغير
            // فوراً ونسير في النجاح — يُرى [shouldFlushTailAfterStall].
            var lastLen = -1L
            var stallPolls = 0
            val cachedParts = ArrayList<ByteArray>()
            val totalCacheBytes = IntArray(1)
            try {
                while (true) {
                    if (done.await(
                            CANCELLATION_POLL_MS,
                            TimeUnit.MILLISECONDS
                        )
                    ) {
                        finished = true
                        break
                    }
                    if (cancelled.get() ||
                        Thread.currentThread().isInterrupted ||
                        SystemClock.elapsedRealtime() >= deadline
                    ) {
                        break
                    }
                    if (!streamReadFailed && streamMeta == null &&
                        tempFile.exists() && tempFile.length() >= 44L
                    ) {
                        val head = ByteArray(WAV_HEAD_READ_BYTES)
                        val got = java.io.RandomAccessFile(
                            tempFile, "r"
                        ).use { raf ->
                            var i = 0
                            while (i < head.size) {
                                val n = raf.read(head, i, head.size - i)
                                if (n < 0) break
                                i += n
                            }
                            i
                        }
                        if (got > 0) {
                            streamMeta = readWavStreamMeta(head, got)
                        }
                    }
                    if (!streamReadFailed && streamMeta != null) {
                        val start = if (dataStart < 0) {
                            streamMeta.dataStart.also { dataStart = it }
                        } else {
                            dataStart
                        }
                        val available = tempFile.length() - start
                        // نموٌّ بطيء: الملف يكبر دون أن يبلغ حجم
                        // شريحةٍ صالحةٍ واحدة (محرّكٌ متريّد)، فكان
                        // تمديدُ المهلة مقصوراً على إصدار الشريحة
                        // فتنتهي وسطَ الكتابةِ فيُبتَر النص. تُرحَّل
                        // المهلةُ على النموّ نفسه وتصفَّر عدّادُ
                        // الجمود فيُعرف أنّ الكتابةَ حيّة.
                        if (available + start > lastLen) {
                            lastLen = available + start
                            stallPolls = 0
                            deadline = extendStreamDeadline(
                                deadline, true,
                                SystemClock.elapsedRealtime()
                            )
                        }
                        val toRead = available - readSoFar
                        val threshold = if (emittedAny) {
                            STREAM_CHUNK_BYTES
                        } else {
                            STREAM_FIRST_CHUNK_BYTES
                        }
                        if (toRead >= threshold) {
                            try {
                                emitStreamChunk(
                                    tempFile, start + readSoFar,
                                    toRead.toInt(), volume, streamMeta,
                                    onFormatInfo, onAudioChunk,
                                    cacheKey, cachedParts,
                                    totalCacheBytes, enginePackage
                                )
                                if (isSpeechFlow && toRead > 0) {
                                    com.aymankhattab.nateq.core.audio.engine
                                        .SpeechFlowDiagnostics
                                        .recordAudioChunk(toRead.toInt())
                                }
                                if (ttfbMs == 0L) {
                                    ttfbMs = SystemClock.uptimeMillis() -
                                        synthStartTime
                                }
                                // بند 1.1: readSoFar تراكمي؛ كان يُسند
                                // إليه toRead (دلتا) فتتكرر الشريحةُ
                                // ويتقطّع الصوت في البث.
                                readSoFar = available
                                emittedAny = true
                                // مرحلة 7: كتابةٌ متقدمة تُرجئ الـ deadline
                                // فلا تُقطع التخليقُ الطويل البطيءُ الذي ما
                                // زال يُنتج صوتاً (كان يُقتَطع عند المهلة
                                // الثابتة رغم التقدم).
                                deadline = extendStreamDeadline(
                                    deadline, emittedAny,
                                    SystemClock.elapsedRealtime()
                                )
                            } catch (e: Exception) {
                                if (emittedAny) {
                                    // قُرئ صوتٌ فعلاً: لا نُعيد بثّه كاملاً —
                                    // يكفي أن يُكمل المتبقي في النهاية.
                                    streamReadFailed = true
                                } else {
                                    // لم يتبدّأ البث أصلاً: التراجع للمسار
                                    // الكامل التقليدي بالأسفل بلا ازدواج.
                                    streamReadFailed = true
                                }
                                Log.w(TAG,
                                    "[Provider] streaming read failed —" +
                                    " " +
                                    if (emittedAny) {
                                        "إتمام المتبقي"
                                    } else {
                                        "المسار الكامل"
                                    }, e)
                            }
                        }
                        // حسمُ اكتمال الكتابة (خارج شرط الشريحة — بند ٦):
                        // استطلاعُ الجمود يجب أن يعمل في كل دورةٍ بما فيها
                        // دورات «لا نموّ يبلغ شريحةً واحدة»، وإلا ظلّ
                        // العدّاد صفراً فلم يُكتشف التوقف بعد عشر محاولات
                        // كما هو موثّق في [STALL_GRACE_POLLS]. كان هذا
                        // الجزء داخل `if (toRead >= STREAM_CHUNK_BYTES)`
                        // فلا يُعدّ استطلاعٌ حين يتوقف النموّ أصلاً.
                        if (!finished && tempFile.exists() &&
                            tempFile.length() > 44L
                        ) {
                            val nowLen = tempFile.length()
                            if (nowLen == lastLen) {
                                stallPolls++
                            } else {
                                lastLen = nowLen
                                stallPolls = 0
                            }
                            val remaining = nowLen - start - readSoFar
                            val effectiveGrace = if (emittedAny &&
                                remaining < STALL_TAIL_MAX_BYTES
                            ) {
                                FAST_STALL_GRACE_POLLS
                            } else {
                                STALL_GRACE_POLLS
                            }
                            if (shouldFlushTailAfterStall(
                                    emittedAny, finished, stallPolls,
                                    remaining, effectiveGrace,
                                    STALL_TAIL_MAX_BYTES
                                )
                                || isWavWriteComplete(streamMeta, nowLen)
                            ) {
                                tailCompleted = true
                                Log.d(TAG,
                                    "[Provider] stream tail flushed on" +
                                    " stall (finished delayed)")
                                break
                            }
                        }
                    }
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }

            val fileLen = if (tempFile.exists()) tempFile.length() else 0L
            val isEmptyWav = (fileLen <= 44L)
            // بند ٥: ذيلُ البثّ المُصَرَّف (استقرار/طول مُعلَن) إتمامٌ صالحٌ
            // حتى لو تأخّر onDone. قبل هذا كان `!finished` يجعله
            // «غير مكتمل» فيُرفض الصوت المبثوث ويُسقط المحرك في onFailure
            // رغم أنّ بياناته وصلت كاملةً — سبب التقطيع بين الرسائل.
            val isUnfinished = (!failed.get() && !finished && !tailCompleted)
            val isError = failed.get() || isEmptyWav || isUnfinished

            if (!isError && (finished || tailCompleted || emittedAny) &&
                streamMeta != null
            ) {
                // إتمام البث: يُقرأ ما تبقى بعد آخر دفعة ثم يُعلَّم
                // النجاح — لا مسار القراءة الكاملة (تجنّب بثٍّ مكرر).
                // والذيلُ المنجَز (بالجمود أو بالحجم المُعلَن أو
                // بانتهاء المهلة مع صوتٍ صادر) يسلك المسار نفسه،
                // فلا يُهدر صوتٌ بُثَّ فعلاً ولا يُبثّ مرّتين.
                val start = if (dataStart < 0) 0L else dataStart
                val remaining = tempFile.length() - start - readSoFar
                if (remaining > 0) {
                    try {
                        emitStreamChunk(
                            tempFile, start + readSoFar,
                            remaining.toInt(), volume, streamMeta,
                            onFormatInfo, onAudioChunk,
                            cacheKey, cachedParts, totalCacheBytes,
                            enginePackage
                        )
                        // بند ٢٦: تسجيل الذيل المُفرَّغ في التشخيص — كان
                        // هذا المسار يبثّ صوتاً بلا أي تسجيل للبايتات.
                        if (isSpeechFlow && remaining > 0) {
                            SpeechFlowDiagnostics
                                .recordAudioChunk(remaining.toInt())
                        }
                        if (ttfbMs == 0L) {
                            ttfbMs = SystemClock.uptimeMillis() - synthStartTime
                        }
                    } catch (e: Exception) {
                        Log.w(TAG,
                            "[Provider] stream remainder flush failed", e)
                    }
                }
                val canStoreCache = cacheKey != null &&
                    cachedParts.isNotEmpty() &&
                    totalCacheBytes[0] <= PCM_CACHE_MAX_BYTES &&
                    !cancelled.get() &&
                    (!specificVoiceRequested || voiceVerifiedForRequest)
                if (canStoreCache) {
                    val all = ByteArray(totalCacheBytes[0])
                    var pos = 0
                    for (part in cachedParts) {
                        System.arraycopy(part, 0, all, pos, part.size)
                        pos += part.size
                    }
                    storeInCache(
                        cacheKey!!, all,
                        streamMeta.sampleRateInHz, totalCacheBytes[0]
                    )
                    val reqLabel = requestedVoiceName.ifBlank { "<auto>" }
                    Log.d(
                        TAG,
                        "[ProviderCache] store hitable=true " +
                            "engine=${enginePackage ?: "unknown"} " +
                            "requested=$reqLabel " +
                            "actual=${actualVoiceName ?: "<none>"}"
                    )
                } else if (cacheKey != null && specificVoiceRequested &&
                    !voiceVerifiedForRequest
                ) {
                    Log.w(
                        TAG,
                        "[ProviderCache] skip store (unverified request) " +
                            "engine=${enginePackage ?: "unknown"} " +
                            "requested=$requestedVoiceName " +
                            "actual=${actualVoiceName ?: "<none>"}"
                    )
                }
                success = true
            } else if (!isError && finished && tempFile.exists()
                && tempFile.length() > 44
            ) {
                try {
                    // المسار الكامل التقليدي: قراءة الصوت من ملف التخليق
                    // (تخطّي رأس WAV وقائمة الخانات) دون تحميل الملف
                    // كاملاً ثم نسخه — كان ذلك يرفع ذروة الذاكرة 2-3× حجم
                    // الملف للنصوص الطويلة.
                    val extracted = extractPcm(tempFile)
                    if (extracted.pcm.isEmpty() ||
                        extracted.validLength == 0
                    ) {
                        Log.e(TAG, "[Provider] extractPcm returned empty")
                    } else {
                        if (ttfbMs == 0L) {
                            ttfbMs = SystemClock.uptimeMillis() - synthStartTime
                        }
                        // إبلاغ المتصل بالتنسيق الفعلي
                        // (معدل عينات/قنوات) قبل أي شريحة
                        // حتى يبدأ callback.start() بهما
                        // بدل 22050 الثابتة.
                        onFormatInfo(extracted.sampleRateInHz, 1)
                        // مستوى الصوت فقط يُعالج رقماً
                        // (المعامل المضاعف المحايد): السرعة
                        // والنبرة صارتا تخصان المحرك عبر
                        // setSpeechRate/setPitch.
                        val validLength = extracted.validLength
                        val scaledData = if (volume != 1.0f) {
                            applyVolume(
                                extracted.pcm, volume, validLength,
                                enginePackage
                            )
                        } else {
                            extracted.pcm
                        }
                        applyEqualizer(
                            scaledData,
                            validLength,
                            extracted.sampleRateInHz,
                            enginePackage
                        )
                        // منح البثّ إلى الكاش نسخةً مستقلة
                        // من البيانات (بند 19.1): المتلقي
                        // والمسبح قد يعيدان استخدام المخزن،
                        // فنسخة الكاش ثابتة.
                        val canStoreFull = cacheKey != null &&
                            validLength > 0 &&
                            validLength <= PCM_CACHE_MAX_BYTES &&
                            !cancelled.get() &&
                            (!specificVoiceRequested || voiceVerifiedForRequest)
                        if (canStoreFull) {
                            storeInCache(
                                cacheKey!!, scaledData,
                                extracted.sampleRateInHz, validLength
                            )
                            val reqLabel = requestedVoiceName.ifBlank {
                                "<auto>"
                            }
                            Log.d(
                                TAG,
                                "[ProviderCache] store(full)=true " +
                                    "engine=${enginePackage ?: "unknown"} " +
                                    "requested=$reqLabel " +
                                    "actual=${actualVoiceName ?: "<none>"}"
                            )
                        } else if (cacheKey != null &&
                            specificVoiceRequested &&
                            !voiceVerifiedForRequest
                        ) {
                            Log.w(
                                TAG,
                                "[ProviderCache] skip store(unverified) " +
                                    "engine=${enginePackage ?: "unknown"} " +
                                    "requested=$requestedVoiceName " +
                                    "actual=${actualVoiceName ?: "<none>"}"
                            )
                        }
                        // الطول الصالح صريح عبر المعامل الثاني:
                        // فقد يكون حجم مصفوفة الشريحة أكبر (مسبح
                        // مُعاد استخدامه) — والبيانات الصحيحة
                        // حتى validLength فقط.
                        onAudioChunk(scaledData, validLength)
                        // بند ٢٦: مسار الملف الكامل كان يبثّ بلا تسجيل —
                        // البايتات الصالحة تُسجَّل الآن في التشخيص.
                        if (isSpeechFlow && validLength > 0) {
                            SpeechFlowDiagnostics
                                .recordAudioChunk(validLength)
                        }
                        success = true
                        // المستهلك نسخ الشريحة (audioAvailable)
                        // ولم يُمسك بمرجعها — فنعيد كل مسبَّحٍ صاحبَ
                        // حقّ الردّ: `extracted.pcm` مسبَّح دائماً،
                        // والناتجُ الجديد من applyVolume مسبَّح أيضاً
                        // (يعيده إن اختلف عن المصدر) — وما لم يأتِ من
                        // المسبح لا يُعاد إليه (بند السباقات).
                        if (scaledData !== extracted.pcm) {
                            pcmPool.release(scaledData)
                        }
                        pcmPool.release(extracted.pcm)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "[Provider] read audio failed", e)
                }
            } else {
                success = false
                Log.e(
                    TAG,
                    "[Provider] synthesis rejected:" +
                        " emptyWav=$isEmptyWav" +
                        " unfinished=$isUnfinished" +
                        " failed=${failed.get()}" +
                        " size=$fileLen"
                )
            }
        } else {
            Log.e(TAG, "[Provider] synthesizeToFile status=$status")
        }
        val fileLen = if (tempFile.exists()) tempFile.length() else 0L
        val isEmptyWav = (fileLen <= 44L)
        // بند ٥: الذيل المُصَرَّف ليس «غير مكتمل» في سجل التشخيص أيضاً.
        val isUnfinished = (!failed.get() && !finished && !tailCompleted)
        val cancelReason = when {
            cancelled.get() -> "user_cancelled"
            isEmptyWav -> "empty_wav_44b"
            isUnfinished -> "unfinished_no_done"
            failed.get() -> "engine_error"
            !success -> "synthesis_failed"
            else -> "none"
        }
        val actualVoice = runCatching {
            engine.voice?.name
        }.getOrNull() ?: voice.id
        Log.i(
            TAG,
            "[SynthDiag] engine=${enginePackage ?: "unknown"}, " +
                "reqVoice=${desiredVoiceName ?: "default"}, " +
                "actualVoice=$actualVoice, " +
                "bindTimeMs=$bindTimeMs, " +
                "ttfbMs=$ttfbMs, " +
                "fileSize=$fileLen, " +
                "cancelReason=$cancelReason"
        )
        if (isSpeechFlow) {
            com.aymankhattab.nateq.core.audio.engine.SpeechFlowDiagnostics
                .recordCompletion(
                    "status=$status, reason=$cancelReason, size=$fileLen"
                )
        }
        if (success && enginePackage != null) {
            synthesizedEngines.add(enginePackage)
        }
        // ملفُ الجلسة خاص بها فيُحذف في كل المصائر — لا بقايا تتراكم في
        // الكاش بعد النطق، ولا يُمسّ ملفُ جلسةٍ أخرى (الأسماءُ فريدة).
        runCatching { tempFile.delete() }
        return success
    }

    /** عدّاد تزايدي لأسماء ملفات WAV المؤقتة الفريدة لكل جلسة تخليق (بند
     *  ب.txt 3.2/3.3): مع جلساتٍ متوازية على منفّذي [synthExecutor] لم يعد
     *  ملفٌ واحد ثابت الاسم آمناً — كل جلسة تكتب/تقرأ ملفها الخاص فلا يفسد
     *  بثٌّ على آخر. */
    private val sessionFileCounter = AtomicLong(0)

    /** ملف مؤقت فريد لحملة التخليق الحالية؛ يُحذف في نهايتها مهما كان
     *  المصير ([synthesizeInternal] في finally قبل العودة)، وبقاياه عاجزةٌ
     *  عن النطق يلتقطها [StartupTempSweeper] عند الإقلاع — لا يتعارض اسمٌ
     *  فريدٌ مع نشاطٍ لجلسةٍ أخرى. */
    private fun sessionWavFile(): java.io.File {
        val id = sessionFileCounter.incrementAndGet()
        return java.io.File(context.cacheDir, "nateq_tts_$id.wav")
    }

    /** ملفُ الاسم الثابت التاريخي — يُحذف دفاعياً في [shutdown]
     *  و[onActiveEngineSwitch] لأي بقايا عتيقة؛ التخليق الجديد لا يعود
     *  إليه (اسمٌ فريد لكل جلسة). */
    private fun tempWavFile(): java.io.File =
        java.io.File(context.cacheDir, "nateq_tts_session.wav")

    /**
     * تدفئة محركات TTS قبل أول نطقٍ فعلي (بند ب.txt 3.4-2): يربط مثيلاً لكل
     * محركٍ مطلوب على الخلفية دون أن ينتظر المتصلُ اكتمالَ الربط ولا أن يكسر
     * النطق لو تعثر. أول ربط [TextToSpeech] يكلف غالباً 150–800ms لدى بعض
     * المحركات — فإذا أقبل TalkBack وأولُ طلبٍ على محركٍ بارد، علِق أول نطق
     * على هذه الكلفة؛ التدفئة تجعل المثيل جاهزاً في [enginePool] قبل السؤال.
     * المثيلاتُ لا تُعرض للاختيار قبل نجاح onInit
     * (تُجمع في [prewarmingEngines]
     * ثم تُنقل)، والمحركات المربوطة أصلاً تُتجاوز — فاستدعاءٌ متكرر آمن.
     */
    fun prewarmEngines(engines: List<String>) {
        if (shutdownCalled || engines.isEmpty()) return
        val installed = EnginePicker.installedEnginePackages(context)
        val targets = engines.filter { it in installed }
        if (targets.isEmpty()) return
        // سقف التدفئة بالذاكرة أيضاً: لا تُربط مثيلات فوق طاقة
        // الجهاز.
        val capped = targets.take(
            resolvedPoolSize(targets.size, totalDeviceMemory(context))
        )
        if (capped.isEmpty()) return
        synthExecutor.execute {
            for (engine in capped) {
                if (shutdownCalled) return@execute
                var skip = false
                synchronized(ttsLock) {
                    if (shutdownCalled) return@execute
                    if (enginePool.containsKey(engine) ||
                        engine in prewarmingEngines
                    ) {
                        skip = true
                    } else {
                        prewarmingEngines.add(engine)
                        prewarmSignalFor(engine)
                    }
                }
                if (skip) continue
                Log.d(TAG, "[Provider] prewarm engine=$engine")
                val mainHandler = Handler(Looper.getMainLooper())
                val hold = arrayOfNulls<TextToSpeech>(1)
                // بند ٧: مهلة onInit فعلية في التدفئة. قبل هذا كان مثيلٌ
                // لا يُطلق onInit يبقى في prewarmingEngines للأبد، فيُعلِق
                // attemptWith في انتظار نضوجه بلا سقف (حلقة 100ms).
                val initSettled = AtomicBoolean(false)
                val instance = try {
                    SharedTtsClient.acquire(context, engine) { status ->
                        if (initSettled.getAndSet(true)) return@acquire
                        mainHandler.post {
                            val built = hold[0]
                            synchronized(ttsLock) {
                                if (built == null) {
                                    prewarmingEngines.remove(engine)
                                    completePrewarmSignal(engine, false)
                                    return@synchronized
                                }
                                when {
                                    shutdownCalled -> {
                                        SharedTtsClient.release(built)
                                    }
                                    status == TextToSpeech.SUCCESS -> {
                                        enginePool[engine] = built
                                    }
                                    else -> SharedTtsClient.release(built)
                                }
                                prewarmingEngines.remove(engine)
                                completePrewarmSignal(
                                    engine,
                                    status == TextToSpeech.SUCCESS &&
                                        !shutdownCalled
                                )
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(
                        TAG,
                        "[Provider] prewarm bind failed: $engine",
                        t
                    )
                    synchronized(ttsLock) {
                        prewarmingEngines.remove(engine)
                    }
                    completePrewarmSignal(engine, false)
                    continue
                }
                hold[0] = instance
                mainHandler.postDelayed({
                    if (!initSettled.getAndSet(true)) {
                        Log.w(TAG,
                            "[Provider] prewarm init timeout:" +
                            " ${INIT_TIMEOUT_MS}ms: $engine")
                        synchronized(ttsLock) {
                            prewarmingEngines.remove(engine)
                        }
                        completePrewarmSignal(engine, false)
                        SharedTtsClient.release(instance)
                    }
                }, INIT_TIMEOUT_MS)
            }
        }
    }

    /** يقرأ [len] بايتاً من موضع [start] في ملف التخليق النامي، يطبّق مستوى
     *  الصوت ثم يدفع البيانات للمتلقي ([onAudioChunk])، ويُجمِّع نسخةً
     *  مستقلة للكاش (بند 19.1) ضمن سقف [PCM_CACHE_MAX_BYTES] عند مرور
     *  [cacheKey]. يُبلَّغ التنسيق مرةً واحدة عبر [onFormatInfo] قبل أول
     *  شريحة. المتلقي ينسخ الشريحة قبل العودة فالمخزنُ يُردّ للمسبح. يرمي
     *  عند فشل القراءة فيتولى المتصلُ المصير (إتمام المتبقي أو التراجع). */
    private fun emitStreamChunk(
        file: java.io.File,
        start: Long,
        len: Int,
        volume: Float,
        meta: WavStreamMeta,
        onFormatInfo: (Int, Int) -> Unit,
        onAudioChunk: (ByteArray, Int) -> Unit,
        cacheKey: String?,
        cachedParts: ArrayList<ByteArray>,
        totalCacheBytes: IntArray,
        enginePackage: String? = null
    ) {
        val raw = ByteArray(len)
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            var i = 0
            while (i < len) {
                val n = raf.read(raw, i, len - i)
                if (n < 0) break
                i += n
            }
        }
        // بند 2.2: استيريو → مونو قبل البث (المتلقي أحادي القناة).
        val samples = if (meta.channelCount > 1) {
            downmixStereoToMono(raw, len)
        } else {
            raw
        }
        val samplesLen = samples.size
        onFormatInfo(meta.sampleRateInHz, 1)
        val scaledData = if (volume != 1.0f) {
            applyVolume(samples, volume, samplesLen, enginePackage)
        } else {
            samples
        }
        applyEqualizer(
            scaledData, samplesLen, meta.sampleRateInHz,
            enginePackage
        )
        if (cacheKey != null &&
            totalCacheBytes[0] + samplesLen <= PCM_CACHE_MAX_BYTES
        ) {
            cachedParts.add(scaledData.copyOf(samplesLen))
            totalCacheBytes[0] += samplesLen
        }
        onAudioChunk(scaledData, samplesLen)
        // لا يُعاد إلى المسبح إلا ما صدر عن المسبح فعلاً: عند مستوى الصوت
        // الكامل (volume == 1.0f) تُبث الشريحةُ الأصلية المدروسة مباشرةً —
        // وهي إما raw محلي أو ناتج downmixStereoToMono محلي — وأي محاولة
        // لإعادتها للمسبح تُدخله صفيفاً أجنبياً يُحوّله بعد ذلك لحاملِه
        // (استخدامٌ مزدوج لنفس الصفيف من مالكَين). الناتجُ المسبَّح وحده
        // (من applyVolume) صاحبُ حقّ الردّ.
        if (volume != 1.0f) pcmPool.release(scaledData)
    }

    /**
     * يستخرج بيانات PCM الخام ومعدل العينات الحقيقي من ملف WAV بتخطّي الرأس
     * وقائمة الخانات بصيغة آمنة، حتى مع رؤوس أطول من 44 بايتاً (ببعض المحركات
     * مثل MultiTTS). يقرأ من القرص مباشرة (RandomAccessFile) فيقرأ خانة data
     * وحدها دون نسخ الملف كاملاً إلى الذاكرة.
     *
     * معدل العينات يُقرأ من خانة `fmt ` (بايتات sampleRate في موضعها القياسي)
     * حتى يمررها المتصل لـ callback.start() بدل القيمة الثابتة 22050 التي كانت
     * تجعل Android يشغّل ملفات 24k/44.1k بسرعة ونبرة خاطئتين.
     * يُعاد [PcmExtract] بطول صالح صريح لأن مصفوفة المخزن قد تكون أكبر من
     * البيانات الفعلية (مسبح مُعاد استخدامه) — فيُستهلك حتى `validLength` فقط.
     * @return [PcmExtract] أو كائناً بمصفوفة/طول صالح صفري عند التعذر.
     */
    private fun extractPcm(file: java.io.File): PcmExtract =
        extractPcmFromFile(file, pcmPool)

    /**
     * مستوى الصوت يُطبَّق رقماً (كسبٌ مضاعف مجمَّع): التطبيع الأولي عبر
     *  [normalizedRmsGain] يجذب جهارةَ المحرك إلى هدفٍ موحّد (فمحركُ
     *  eSpeak يهمس ومحركٌ آخر يصرخ — المستخدم لا يضبط الجهارة لكل محرك)
     *  ثم يُضرب فوقه كسبُ المستخدم [volume]. السرعة والنبرة تخصان المحرك
     *  عبر setSpeechRate/setPitch — لا إعادة أخذ عينات يدوية كانت تشوّه.
     *
     *  يعالج فقط حتى [validLength] الصالح (لا
     *  `pcmData.size`): مع إعادة الاستخدام غير الحرفية
     *  من المسبح قد تكون المصفوفة أكبر من بياناتها
     *  الفعلية، ولا يُمرَّر القمامة. الناتج من المسبح
     *  (تجنّباً لإنشاء صفيفٍ جديد في كل إعلان).
     *
     *  **عقد الملكية:** الدالة لا تُعيد المصدر إلى المسبح
     *  أبداً — مصدرٌ قد يكون مخزناً مسبّحاً وقد يكون
     *  محلياً (raw/downmix)؛ «سكين» المصدر شأنُ المتصل
     *  الذي يعرف أصله (بند السباقات: إعادة مصفوفةٍ لم
     *  تأتِ من المسبح تفسده وتمزق استخدامَه المزدوج).
     */
    private fun applyVolume(
        pcmData: ByteArray,
        volume: Float,
        validLength: Int,
        enginePackage: String? = null
    ): ByteArray {
        val result = pcmPool.acquire(validLength)
        val gain = rmsGainFor(pcmData, volume, validLength, enginePackage)
        var i = 0
        while (i + 1 < validLength) {
            // Read 16-bit sample (little endian)
            val sample = (pcmData[i + 1].toInt() shl 8) or
                (pcmData[i].toInt() and 0xFF)
            // Apply combined RMS gain
            val scaled = (sample * gain).toInt().coerceIn(-32768, 32767)
            // Write back as little endian
            result[i] = (scaled and 0xFF).toByte()
            result[i + 1] = (scaled ushr 8).toByte()
            i += 2
        }
        return result
    }

    /**
     * كسب الشريحة مع المعايرة الدائمة لكل محرك (بند الأوامر د.3.3): بلا
     * محركٍ (قراءة ملف WAV) يُستخدم التطبيعُ اللحظي كما كان؛ ومع محركٍ
     * تُغذَّى المقاييسُ الصالحة لمجمّعِه حتى التجميد ثم يُثبَّت الكسبُ
     * ويُحفَظ — فلا يضخّم الصوتُ بين شرائح النطق الواحد. الصمتُ يبقى
     * بكسب المستخدم وحده دائماً (لا تضخيم للهمهمة).
     */
    private fun rmsGainFor(
        pcmData: ByteArray,
        volume: Float,
        validLength: Int,
        enginePackage: String?
    ): Float {
        if (enginePackage == null) {
            return normalizedRmsGain(pcmData, validLength, volume)
        }
        val live = rmsNormalizationScale(pcmData, validLength) ?: return volume
        val calibrator = calibratorFor(enginePackage)
        val wasSettled = calibrator.isSettled()
        calibrator.observe(live)
        val effective = if (calibrator.isSettled()) {
            calibrator.current() ?: live
        } else {
            live
        }
        if (!wasSettled && calibrator.isSettled()) {
            injectedSettings?.saveEngineRmsCalibration(
                enginePackage, effective
            )
        }
        return effective * volume
    }

    /** مجمّع المحرك (يُبذَر بالمحفوظ أول مرة) — مسار التخليق وحده يملكه. */
    private fun calibratorFor(enginePackage: String): RmsCalibrator =
        rmsCalibrators.getOrPut(enginePackage) {
            RmsCalibrator().also { calibrator ->
                rmsCalibrationOf(enginePackage)?.let { saved ->
                    calibrator.seed(saved)
                }
            }
        }

    /** المحفوظ مُحجَّماً لحدود المحرك — تالفٌ/غائب = بلا بذر (null). */
    private fun rmsCalibrationOf(enginePackage: String): Float? =
        injectedSettings?.getEngineRmsCalibration(enginePackage)
            ?.takeIf { it.isFinite() }
            ?.coerceIn(MIN_RMS_GAIN, MAX_RMS_GAIN)

    private val pcmEqualizer = PcmEqualizer()

    /**
     * تطبيق معادِل الصوت الخاص بالمحرك (بند 1) لمعالجة اختلاف بصمة الصوت.
     */
    private fun applyEqualizer(
        pcmData: ByteArray,
        validLength: Int,
        sampleRate: Int,
        enginePackage: String?
    ) {
        if (enginePackage == null || validLength < 2 || sampleRate <= 0) {
            return
        }
        val gains = injectedSettings?.getEngineEqualizerGains(enginePackage)
            ?: PcmEqualizer.defaultGainsFor(enginePackage)
        pcmEqualizer.process(pcmData, 0, validLength, sampleRate, gains)
    }
}

/**
 * نافذة تمديد مهلة البثّ بعد كل شريحة تُبثّ بنجاح (مرحلة 7): في السابق
 * كان [deadline] الأصلي (من [SystemVoiceProvider.synthesisTimeoutMs])
 * مطلقاً فالكتابةُ البطيئة المتقدمة تُقتَطع قبل اكتمالها رغم أن المحرك ما
 * زال يكتب — الآن كل شريحة تُبثّ بنجاح تُرجئ الـ deadline هذا المقدار،
 * فيبقى البثّ حياً ما تقدمت الكتابة فعلاً، ولا يُقطع إلا بجمود. 5 ثوانٍ
 * (لنصوصٍ أوسع) تعادل تقريباً مهلة أطول نص وتكفي لدورات جوجل المتعثرة
 * أن تُخطّ دون الجمود.
 */
internal const val STREAM_DEADLINE_EXTEND_MS = 5_000L

/**
 * يُرجئ مهلة البثّ [deadline] إن تقدّمت الكتابة فعلاً ([progressing]) —
 * نموُّ ملفِّ المحرك (شريحةً مُصدَرةً أو لا) علامةُ حياةٍ فلا يُقطع قبل
 * اكتمالها، بينما الجمودُ يُبقي الـ deadline الأصلي فيتحرر المدير.
 * منطقٌ نقي (التواقيت من [android.os.SystemClock]) قابل للاختبار الآلي.
 */
internal fun extendStreamDeadline(
    deadline: Long,
    progressing: Boolean,
    now: Long
): Long {
    return if (progressing) now + STREAM_DEADLINE_EXTEND_MS else deadline
}

/** جولاتُ استقرار حجم الملف بلا نمو قبل تصريف ذيلٍ اكتملت كتابتُه.
 *  النافذة العادية (10 جولات × 100ms = 1s)،
 *  والنافذة السريعة (3 جولات × 100ms = 300ms) للمحركات التي
 *  ثبت أنها أرسلت صوتاً وانتهى نمو الملف لتلافي تأخير onDone. */
internal const val STALL_GRACE_POLLS = 10
internal const val FAST_STALL_GRACE_POLLS = 3

/** أكبر ذيلٍ يُصرف فور الاستقرار: بحد عتبة الشريحة (16KB) فيُصرف
 *  المتبقي الصغير الأخيرُ (أو الصفر) دون انتظار onDone — والذيلُ الأكبر
 *  (كتابةٌ متوقفةٌ فعلاً في منتصف النطق) يبقى للـ deadline فلا يُقتطع. */
internal const val STALL_TAIL_MAX_BYTES = 16 * 1024L

/**
 * يُقرر تصريف ذيل البثّ عند جمود الكتابة بعد إتمامها دون إعلام onDone
 *  (إعلامٌ متأخر لدى سامسونج أو غائب لدى محركات أخرى): يُصرف فقط إذا
 *  صدر صوتٌ فعلاً ([emittedAny]) ولم يُعلِم المحرك بالاكتمال ([finished])
 *  واستقر حجمُ الملف [stallPolls] جولةً بلا نمو وكان المتبقي دون
 *  [maxTailBytes] (بحدٍّ صغير أو صفرٍ متبقٍّ — الكُلّ صُدر فعلاً).
 *  الاستقرارُ قبل أول بثّ = تخليقٌ ما زال يهيّئ فلا
 *  يُلمس؛ والذيلُ الأكبر = كتابةٌ متوقفةٌ في النطق فيعتمد على deadline.
 *  منطقٌ نقي قابل للاختبار الآلي (نفس نمط [extendStreamDeadline]).
 */
internal fun shouldFlushTailAfterStall(
    emittedAny: Boolean,
    finished: Boolean,
    stallPolls: Int,
    remainingBytes: Long,
    gracePolls: Int,
    maxTailBytes: Long
): Boolean {
    if (finished || !emittedAny) return false
    if (stallPolls < gracePolls) return false
    // remaining == 0 صحيحة أيضاً: صدر كل ما كُتب ومُعلِّم onDone متأخر —
    // نُعلِّم الذيل منجزاً لينجح المسار دون انتظاره.
    return remainingBytes in 0 until maxTailBytes
}

/**
 * يستخرج بيانات PCM الخام ومعدل العينات الحقيقي من ملف WAV بتخطّي الرأس
 * وقائمة الخانات بصيغة آمنة (حتى مع رؤوس أطول من 44 بايتاً لدى بعض
 * المحركات مثل MultiTTS). يقرأ من القرص مباشرة عبر [java.io.RandomAccessFile]:
 * قراءة 8 بايت لكل رأس خانة، ثم بيانات خانة `data` في مصفوفة مُسترجَعة من
 * مسبح [BytePool] — دون تحميل الملف كاملاً في الذاكرة (كان `readBytes`
 * يرفع ذروة التخصيص إلى 2-3× حجم الملف للنصوص الطويلة فيقل الضغط على GC).
 *
 * معدل العينات يُقرأ من خانة `fmt ` (بايتات sampleRate في موضعها القياسي)
 * حتى يمررها المتصل لـ callback.start() بدل القيمة الثابتة 22050 التي كانت
 * تجعل Android يشغّل ملفات 24k/44.1k بسرعة ونبرة خاطئتين.
 * يُعاد [SystemVoiceProvider.PcmExtract] بطول صالح صريح لأن مصفوفة المخزن
 * قد تكون أكبر من البيانات الفعلية (مسبح مُعاد استخدامه).
 * @return [SystemVoiceProvider.PcmExtract] أو كائناً بمصفوفة/طول صفريين
 *         عند التعذر.
 */
internal fun extractPcmFromFile(
    file: java.io.File,
    pool: BytePool
): SystemVoiceProvider.PcmExtract {
    return try {
        java.io.RandomAccessFile(file, "r").use {
            parseWavChunks(it, pool)
        }
    } catch (e: Exception) {
        // أي خطأ قراءة — نُرجع فارغاً فيتخلى المتصل عن الملف.
        SystemVoiceProvider.PcmExtract(
            ByteArray(0), SystemVoiceProvider.FALLBACK_SAMPLE_RATE, 0
        )
    }
}

/** يخفض عيّنات استيريو (16-بت، قناتان متداخلتان LR) إلى مونو وسطياً —
 *  (L+R)/2 — فلا تُبثّ القناتان تباعاً كما لو كانتا أحاديتين فيتشوّه
 *  الإيقاع ويَضطرب الزمن. بند 2.2. */
private fun downmixStereoToMono(
    stereo: ByteArray,
    length: Int,
    pool: BytePool? = null
): ByteArray {
    val frames = length / 4
    val mono = pool?.acquire(frames * 2) ?: ByteArray(frames * 2)
    var s = 0
    var m = 0
    while (s + 3 < length) {
        val left = (stereo[s + 1].toInt() shl 8) or
            (stereo[s].toInt() and 0xFF)
        val right = (stereo[s + 3].toInt() shl 8) or
            (stereo[s + 2].toInt() and 0xFF)
        val sample = (left + right) / 2
        mono[m] = (sample and 0xFF).toByte()
        mono[m + 1] = (sample ushr 8).toByte()
        s += 4
        m += 2
    }
    return mono
}

/** يمشي خانات WAV من القرص: خانة `data` تُقرأ مباشرة في المسبح، ومعدل
 *  العينات من خانة `fmt `، مع نهاية 44 بايت احتياطية عند غياب `data`. */
private fun parseWavChunks(
    raf: java.io.RandomAccessFile,
    pool: BytePool
): SystemVoiceProvider.PcmExtract {
    val fileLen = raf.length()
    val emptyExtract = { sampleRate: Int ->
        SystemVoiceProvider.PcmExtract(
            ByteArray(0), sampleRate, 0
        )
    }
    if (fileLen < 12) return emptyExtract(
        SystemVoiceProvider.FALLBACK_SAMPLE_RATE
    )

    val head = ByteArray(4)
    if (!readFully(raf, head, 0, 4)) {
        return emptyExtract(SystemVoiceProvider.FALLBACK_SAMPLE_RATE)
    }
    if (head[0] != 'R'.code.toByte()
        || head[1] != 'I'.code.toByte()
        || head[2] != 'F'.code.toByte()
        || head[3] != 'F'.code.toByte()
    ) {
        // ليس ملف WAV صالح — نُبقي البيانات كاملة
        // من المسبح دون نسخة وسيطة.
        val all = readFromPoolOrNull(raf, 0, fileLen.toInt(), pool)
            ?: return emptyExtract(SystemVoiceProvider.FALLBACK_SAMPLE_RATE)
        return SystemVoiceProvider.PcmExtract(
            all, SystemVoiceProvider.FALLBACK_SAMPLE_RATE, fileLen.toInt()
        )
    }

    var sampleRate = SystemVoiceProvider.FALLBACK_SAMPLE_RATE
    var numChannels = 1
    var offset = 12L // بعد "RIFF"+الحجم+"WAVE"
    val chunkHeader = ByteArray(8)
    val rateBuf = ByteArray(4)
    val chanBuf = ByteArray(2)
    while (offset + 8 <= fileLen) {
        raf.seek(offset)
        if (!readFully(raf, chunkHeader, 0, 8)) break
        val chunkId = String(chunkHeader, 0, 4, Charsets.US_ASCII)
        // حجم الخانة كقيمة **غير موقّعة** (اكتشاف البت 31):
        // قراءته إشارةً كان يجعل المؤشر ينقص في ملفٍ تالف
        // (مثل 0x80000000 = -2147483648) وقد يدخل في حلقة
        // لا نهائية تعيد نفس المواضع — الآن لا ينقص المؤشر
        // أبداً لأن الحجم Long في 0..2^32-1.
        val chunkSize = readLeInt(chunkHeader, 4).toLong() and 0xFFFFFFFFL
        if (chunkId == "data") {
            val dataStart = offset + 8
            val dataLen = minOf(
                chunkSize, fileLen - dataStart
            ).coerceAtLeast(0L).toInt()
            if (dataLen <= 0) return emptyExtract(sampleRate)
            val out = readFromPoolOrNull(raf, dataStart, dataLen, pool)
                ?: return emptyExtract(sampleRate)
            // بند 2.2: محركٌ قد يكتب استيريو رغم أحادية النطق — بثُّ
            // القناتين تباعاً كان يضاعف المدة ويشوّه الإيقاع؛ نُخفض
            // الملفات الاستيريو إلى مونو (مسار النطق أحادي القناة).
            if (numChannels > 1) {
                val mono = downmixStereoToMono(out, dataLen, pool)
                pool.release(out)
                return SystemVoiceProvider.PcmExtract(
                    mono, sampleRate, dataLen / 2
                )
            }
            return SystemVoiceProvider.PcmExtract(out, sampleRate, dataLen)
        }
        if (chunkId == "fmt "
            && chunkSize >= 16
            && offset + 24 <= fileLen
        ) {
            // تنسيق: معدل العيّنات في الموضع 4 من جسم الخانة
            // (وليس 8 الذي يحمل byteRate) — عينات سليمة
            // 14.1k–192k وإلا نحافظ على الاحتياطية.
            raf.seek(offset + 12)
            if (readFully(raf, rateBuf, 0, 4)) {
                val rate = readLeInt(rateBuf, 0)
                if (rate in 14100..192000) sampleRate = rate
            }
            // بند 2.2: عدد القنوات في الموضع 2 من جسم الخانة
            // (بعد audioFormat بايتين) — نقرأه لنخفض الاستيريو.
            raf.seek(offset + 10)
            if (readFully(raf, chanBuf, 0, 2)) {
                val channels = (chanBuf[1].toInt() shl 8) or
                    (chanBuf[0].toInt() and 0xFF)
                if (channels in 1..2) numChannels = channels
            }
        }
        // تقدمٌ حتميٌ موجَّب (chunkSize ≥ 0 دائماً) مع كسرٍ
        // إذا تجاوزت الخانة نهاية الملف (رأس تالف) بدل مواصلة
        // القراءة من مواقع عشوائية.
        val next = offset + 8 + chunkSize
        if (next > fileLen) break
        offset = next
    }
    // لم نعثر على خانة data — نعود لافتراض 44 بايت احتياطاً.
    if (fileLen > 44) {
        val dataLen = (fileLen - 44).toInt()
        val out = readFromPoolOrNull(raf, 44, dataLen, pool)
            ?: return emptyExtract(sampleRate)
        return SystemVoiceProvider.PcmExtract(out, sampleRate, dataLen)
    }
    return emptyExtract(sampleRate)
}

/** وصف رأس WAV للبثّ المجزّأ (بند ب.txt 3.2): موضع بداية بيانات الصوت
 *  ([dataStart]) ومعدل العينات من خانة `fmt ` حين تُعرف، وعددُ القنوات
 *  (بند 2.2) ليُخفض الاستيريو إلى مونو قبل البث.
 *
 *  [declaredDataBytes] حجمُ خانة `data` كما أعلنه المحرك (صفرٌ إن كان
 *  مؤقّتاً): إشارةُ اكتمالٍ قاطعة — متى بلغ الملفُ هذا الطول انتهت
 *  الكتابةُ فعلاً ولا يصحّ التسابقُ عليها بتخمينات. */
internal class WavStreamMeta(
    val dataStart: Long,
    val sampleRateInHz: Int,
    val channelCount: Int = 1,
    val declaredDataBytes: Long = 0L
) {
    companion object {
        /** حدّ أعلى/أدنى لمعدل عينات مقبول (يطابق [parseWavChunks]). */
        private const val MIN_RATE = 14_100
        private const val MAX_RATE = 192_000
    }
}

/** أقصى حجمٍ يُقبل كإعلانٍ لحجم خانة البيانات (سقفٌ واقعيٌّ
 *  لملف تخليقٍ معقول؛ وما فوقه فإعلانٌ مؤقّتٌ أو تالفٌ يُعامَل
 *  كالعدم فيبقى الحسمُ على إعلام onDone). */
private const val MAX_DECLARED_DATA_BYTES = 512L * 1024 * 1024

/**
 * اكتمالُ كتابة ملف WAV بالطريق القاطع: هل بلغ الملفُ الحجمَ
 * المُعلَن في خانة البيانات؟ وصفرُه يعني لا إعلانٍ فيبقى الحسمُ
 * على إعلام onDone أو على زمن الجمود.
 */
internal fun isWavWriteComplete(
    meta: WavStreamMeta?,
    fileLength: Long
): Boolean {
    if (meta == null) return false
    val declared = meta.declaredDataBytes
    if (declared <= 0L) return false
    return fileLength >= meta.dataStart + declared
}

/** يفحص [length] بايتاً من بداية ملف WAV (على نموّه أثناء كتابة المحرك)
 *  ويستخلص موضع خانة `data` ومعدل العينات. يرجع null إذا لم تتضح خانة
 *  الصوت بعد (المحرك ما زال يكتب الرأس) — سيعاد الفحص على الطول المحدَّث،
 *  وإذا لم يتضح أبداً تُترك القراءة للمسار الكامل التقليدي. منطقٌ نقيٌّ
 *  عن Android: قابل للاختبار مباشرة. */
internal fun readWavStreamMeta(
    bytes: ByteArray,
    length: Int
): WavStreamMeta? {
    if (length < 12) return null
    if (bytes[0] != 'R'.code.toByte()
        || bytes[1] != 'I'.code.toByte()
        || bytes[2] != 'F'.code.toByte()
        || bytes[3] != 'F'.code.toByte()
    ) {
        // ليس ملف WAV صالحاً: يتولاه المسار الكامل لاحقاً (لا بثّ مجزّأ).
        return null
    }
    var sampleRate = SystemVoiceProvider.FALLBACK_SAMPLE_RATE
    var channelCount = 1
    var offset = 12L
    while (offset + 8 <= length) {
        val chunkId = String(
            bytes, offset.toInt(), 4, Charsets.US_ASCII
        )
        val chunkSize = readLeLong(bytes, offset.toInt() + 4)
        if (chunkId == "data") {
            // إعلانُ حجم الخانة: قيمةٌ قاطعة فيُحسم الاكتمالُ عند
            // بلوغه، ومؤقّتةٌ (0xFFFFFFFF أو صفر) فيبقى الحسمُ
            // لإعلام onDone أو زمن الجمود.
            return WavStreamMeta(
                offset + 8, sampleRate, channelCount,
                if (chunkSize in 1..MAX_DECLARED_DATA_BYTES) {
                    chunkSize
                } else {
                    0L
                }
            )
        }
        if (chunkId == "fmt " && chunkSize >= 16 &&
            offset + 24 <= length
        ) {
            // بند 1.2: sampleRate في +12 (بعد audioFormat/channels
            // بايتان لكلٍّ) لا +16 الذي هو byteRate (2× للـ mono 16bit).
            val rate = readLeIntFrom(bytes, offset.toInt() + 12)
            if (rate in 14_100..192_000) sampleRate = rate
            // بند 2.2: عدد القنوات في +10 (بعد audioFormat بايتين).
            val channels = (bytes[offset.toInt() + 11].toInt() shl 8) or
                (bytes[offset.toInt() + 10].toInt() and 0xFF)
            if (channels in 1..2) channelCount = channels
        }
        val next = offset + 8 + chunkSize
        if (next > length || next <= offset) break
        offset = next
    }
    // خانة data لم تتضح بعد — يُعاد الفحص على النمو اللاحق.
    return null
}

/** قراءة عدد صحيح غير موقّع بطول 4 بايت (0..2^32-1) من مصفوفة. */
private fun readLeLong(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFF) or
        ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFF) shl 24)

/** قراءة عدد صحيح موقّع بطول 4 بايت من مصفوفة (little-endian). */
private fun readLeIntFrom(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

/** يقرأ [len] بايت من [start] في مصفوفة من [pool] ويعيدها؛ على فشل القراءة
 *  يعيد المصفوفة إلى المسبح ويعيد null — كانت المواضع الثلاثة تُسقط
 *  المصفوفة عند فشل readFully فيتسرب حملٌ من المسبح الثابت المعمّر مع كل
 *  ملفٍ منكور (تراكم ذاكرة بلا حد). */
private fun readFromPoolOrNull(
    raf: java.io.RandomAccessFile,
    start: Long,
    len: Int,
    pool: BytePool
): ByteArray? {
    val out = pool.acquire(len)
    raf.seek(start)
    if (!readFully(raf, out, 0, len)) {
        pool.release(out)
        return null
    }
    return out
}

/** يقرأ [len] بايت كاملة من [start] — [java.io.RandomAccessFile.read]
 *  قد يُرجع أقل من المطلوب، فنجمع حتى الاكتمال.
 *  تُرجع false عند نهاية الملف. */
private fun readFully(
    raf: java.io.RandomAccessFile,
    out: ByteArray,
    start: Int,
    len: Int
): Boolean {
    var read = 0
    while (read < len) {
        val n = raf.read(out, start + read, len - read)
        if (n < 0) return false
        read += n
    }
    return true
}

/** قراءة عدد صحيح صغير التدرج (little-endian) بطول 4 بايت */
private fun readLeInt(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)
