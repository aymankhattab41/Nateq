package com.aymankhattab.nateq.core.audio.engine

/**
 * ميزانية زمنية واحدة للتخليق يشاركها المزوّد (انتظارُ كتابة ملف WAV)
 * وخدمة TTS (انتظارُ اكتمال الطلب كلّه) وحارسُ الإعلانات — مصدرُ حقيقةٍ
 * واحد لا صيغتان متناقضتان.
 *
 * **لماذا كُدِّرت الثوابت:** قبل v104 كانت الخدمة تفرض مهلةً
 * `20s + 4ms/حرف` بينما المزوّد ينتظر `3s + 30ms/حرف` لنصٍّ واحد،
 * فالمهلةُ الخارجية أقصرُ دائماً من الميزانية الداخلية فتُلغى
 * الطلبات الطويلة في منتصفها. ثم اشتُقّ تقسيمٌ لمقاطع 200 حرف
 * فصار مجموعُ ميزانيات المقاطع (8s لكلٍّ منها) أكبرَ بكثير من
 * مهلة الطلب الواحدة، فيُقطع النطق بعد أوّل بضعة مقاطع. وهذه
 * ليست إلا نسخةٌ واحدة من الصنف نفسه: **مهلةٌ خارجية أقصرُ من
 * الميزانية الداخلية تقطع النصّ في منتصفه.**
 *
 * العقدُ الحاكم: **كل مهلةٍ خارجية ≥ ميزانيتها الداخلية**، ويضمنه
 * اختبارُ `SynthesisBudgetTest`، وهو ما يمنع تكرار الانقطاع.
 */
internal object SynthesisBudget {

    /** تكلفةٌ ثابتة لكل وحدة نطق: تبديلُ المحرك + فتحُ/حذفُ ملف WAV. */
    private const val UNIT_OVERHEAD_MS = 2_000L

    /** وحداتُ حمايةٍ فوق المحسوب (خطأُ التقسيم وتيّاراتُ النظام). */
    private const val UNIT_SLACK = 2

    /** حدّ أدنى لطلبٍ واحد مهما قصر نصّه (سلوكٌ تاريخيّ محفوظ). */
    private const val MIN_REQUEST_MS = 20_000L

    /** المهلة القصوى الافتراضية للجملة الواحدة في الطابور (10 ثوانٍ). */
    const val DEFAULT_SENTENCE_TIMEOUT_MS = 10_000L

    /**
     * مهلة الجملة الواحدة في طابور التخليق المتسلسل: 10 ثوانٍ افتراضياً
     * للجملة المفردة، وتتسع فقط لنصّ متعدّد المقاطع يتطلّب ميزانية
     * [segmentBudgetMs] أعلى مع التقيّد بالسقف المطلق.
     */
    fun queuedSentenceTimeoutMs(
        segmentBudgetMs: Long = DEFAULT_SENTENCE_TIMEOUT_MS,
        segmentCount: Int = 1
    ): Long {
        if (segmentCount <= 1) {
            return DEFAULT_SENTENCE_TIMEOUT_MS
        }
        return maxOf(DEFAULT_SENTENCE_TIMEOUT_MS, segmentBudgetMs)
            .coerceAtMost(ABSOLUTE_REQUEST_TIMEOUT_MS)
    }

    /** سقفُ ميزانية وحدةٍ واحدة (حمايةٌ من نصٍّ شاذٍّ بلا نهاية). */
    private const val MAX_UNIT_MS = 5 * 60_000L

    /** سقفُ مهلة الطلب الواحد — لا يُتجاوز مهما طال النص. */
    private const val MAX_REQUEST_MS = 15 * 60_000L

    /**
     * مهلة المعاينة فوق ميزانية الطلب: تجهيز AudioTrack وتفريغه
     * (سداسية ثوانٍ) — لا يدخل في ميزانية النطق الفعلي.
     */
    private const val PREVIEW_DRAIN_MARGIN_MS = 10_000L

    /** الحد الأدنى لمهلة خمول التقدّم للبدء البارد (15 ثانية). */
    const val IDLE_TIMEOUT_FLOOR_COLD_MS = 15_000L

    /** الحد الأدنى لمهلة خمول التقدّم للمحرك الدافئ (6 ثوانٍ). */
    const val IDLE_TIMEOUT_FLOOR_WARM_MS = 6_000L

    /**
     * الحد الأدنى الافتراضي لمهلة خمول التقدّم (15 ثانية للتوافق القديم).
     */
    const val IDLE_TIMEOUT_FLOOR_MS = IDLE_TIMEOUT_FLOOR_COLD_MS

    /** سقفٌ مطلق لحارس التخليق (30 دقيقة) لحماية النظام من التعليق الدائم. */
    const val ABSOLUTE_REQUEST_TIMEOUT_MS = 30 * 60_000L

    /**
     * مهلة حارس الخمول: تُلغى المهمة فقط إن لم يصل أي صوت خلال
     * max(floor, 3 × مدة آخر قطعة).
     * يكون الحد الأدنى متكيفاً: 6 ثوانٍ إن كان المحرك دافئاً،
     * و15 ثانية للبدء البارد.
     */
    fun idleTimeoutMs(
        lastPieceDurationMs: Long = 0L,
        isWarm: Boolean = false
    ): Long {
        val floor = if (isWarm) {
            IDLE_TIMEOUT_FLOOR_WARM_MS
        } else {
            IDLE_TIMEOUT_FLOOR_COLD_MS
        }
        return maxOf(floor, 3L * lastPieceDurationMs)
    }

    /**
     * ميزانية إضافية للمحرك البارد عند أول تخليق للمثيل (علاوة بدء بارد).
     */
    const val COLD_START_EXTRA_MS = 6_000L

    /**
     * ميزانية **خمول المحرك** لنصٍّ طوله [chars] حرفاً: أرضيةُ
     * [IDLE_TIMEOUT_FLOOR_MS] أو ميزانية تخليقه، أيّهما أطول.
     *
     * يحتاجها حارسُ المضيف ([pieceTimeoutMs] وحدها تقصّر عن نصٍّ
     * قصيرٍ لمحركٍ بارد)، ونافذةُ النداء الأصليّ المتزامن التي
     * تُرسَل فيها نبضاتُ التقدّم. مصدرٌ واحد للرقمين فلا تختلف
     * نافذتان على الميزانية نفسها.
     */
    fun inactivityBudgetMs(chars: Int, isWarm: Boolean = false): Long {
        val floor = if (isWarm) {
            IDLE_TIMEOUT_FLOOR_WARM_MS
        } else {
            IDLE_TIMEOUT_FLOOR_COLD_MS
        }
        return maxOf(floor, pieceTimeoutMs(chars))
    }

    /**
     * ميزانية تخليق **نصٍّ واحد** بطول [chars] حرفاً: تُنتظر فيها
     * كتابةُ ملف WAV كاملاً من المحرك.
     *
     * عتبةُ 8 ثوانٍ حتى 300 حرف مقصودة: النصُّ يُسلَّم الآن للمركّب
     * طلباً واحداً متّصلاً، فمهلةُ 3 ثوانٍ الموروثة من زمن النصّ
     * القصير كانت تقتل جملةً طبيعيةً على محركٍ بطيء أو باردِ
     * الشبكة، فتُسقط كلماتٍ كاملةً بصمت.
     * عند أول تخليق للمثيل ([isColdStart] = true) تُمنح علاوة بدء بارد
     * ([COLD_START_EXTRA_MS]).
     */
    fun pieceTimeoutMs(chars: Int, isColdStart: Boolean = false): Long {
        val base = when {
            chars <= 10 -> 1_500L
            chars <= 80 -> 3_000L
            chars <= 300 -> 8_000L
            else -> (8_000L + (chars - 300) * 30L)
                .coerceAtMost(MAX_UNIT_MS)
        }
        val extra = if (isColdStart) COLD_START_EXTRA_MS else 0L
        return (base + extra).coerceAtMost(MAX_UNIT_MS)
    }

    /**
     * ميزانية **الطلب الواحد** كاملاً: ميزانيةُ تخليق نصّه
     * ([pieceTimeoutMs]) مضافاً إليها تكلفةُ الوحدة الثابتة.
     *
     * بهامشٍ واحدٍ فقط، لا بمجموع المقاطع: لم يعد القارئ يقسّم
     * النصّ، فيُسلَّم كلُّه طلباً واحداً. ويجب ألّا تقلّ هذه القيمة
     * عن ميزانية المزوّد الداخلية أبداً — وإلا أُلغي الطلبُ من
     * الخارج قبل اكتمال الكتابة، وهو الانقطاعُ الجذري المُعالَج.
     */
    fun requestTimeoutMs(totalChars: Int): Long =
        (pieceTimeoutMs(totalChars) + UNIT_OVERHEAD_MS)
            .coerceIn(MIN_REQUEST_MS, MAX_REQUEST_MS)

    /**
     * ميزانية **قائمة وحدات نطق** (إعلانات تُسلَّم وحدةً وحدةً): مجموع
     * ميزانيات وحداتها ([pieceTimeoutMs] لكلٍّ) مضافاً إليها تكلفةُ كل
     * وحدة ([UNIT_OVERHEAD_MS]) وهامشُ وحداتٍ زائدة ([UNIT_SLACK]).
     *
     * يحتاجها حارسُ الإعلانات: حارسٌ بسقفٍ ثابت (سابقاً 120 ثانية)
     * كان يقطع إعلاناً طويلاً بعد وحداته بوقتٍ طويل لأن مجموع
     * ميزانياتها يتجاوزه — الانقطاعُ نفسه في مسارٍ آخر.
     */
    fun unitsTimeoutMs(charCounts: List<Int>): Long {
        val sum = charCounts.sumOf { pieceTimeoutMs(it) + UNIT_OVERHEAD_MS }
        return (sum + UNIT_SLACK * UNIT_OVERHEAD_MS)
            .coerceIn(MIN_REQUEST_MS, MAX_REQUEST_MS)
    }

    /**
     * سقفُ **فحص بيانات تسجيل** محركٍ مدمج — خطوةٌ تُنفَّذ قبل النطق،
     * لا نصّاً يُنطق.
     *
     * **لماذا هامشُ المعاينة ناقص تكلفة وحدة:** الفحص يقع داخل الطلب
     * نفسه، فمجموعه مع مهلة الطلب يجب أن يبقى داخل مهلة المعاينة
     * ([previewTimeoutMs]) التي لا تمنح إلا هامش التفريغ فوق الطلب.
     * الحسابُ القديم (ست ثوانٍ لكل مرشح × خمسة = ثلاثون ثانية) بلغ
     * مهلة المعاينة كلَّها فانتهت المعاينة قبل أن يظهر أول صوت —
     * «انتهت مهلة المعاينة» بلا كود واحد يُشخَّص.
     */
    fun registrationProbeBudgetMs(): Long =
        PREVIEW_DRAIN_MARGIN_MS - UNIT_OVERHEAD_MS

    /**
     * مهلة **المعاينة** (ع٢٩-10 بند 2): ميزانية الطلب نفسه
     * ([requestTimeoutMs]) مضافاً إليها هامشُ تجهيز AudioTrack
     * وتفريغه بعد آخر دفعة (حلقة تفريغٍ بسقف 3 ثوانٍ في مساعد
     * المعاينة). لا معادلة مستقلّة: المعاينة لا تُلغى قبل ما لا
     * يُلغى النطق، ثم تزيد بفارق التمثيل الصوتي فقط.
     */
    fun previewTimeoutMs(totalChars: Int): Long =
        requestTimeoutMs(totalChars) + PREVIEW_DRAIN_MARGIN_MS
}