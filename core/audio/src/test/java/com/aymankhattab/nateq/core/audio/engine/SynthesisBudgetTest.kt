package com.aymankhattab.nateq.core.audio.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * العقدُ الحاكم لميزانية التخليق: **كل مهلةٍ خارجية لا تقلّ عن
 * ميزانيتها الداخلية**. هذا الاختبارُ هو ما يمنع تكرار الانقطاع
 * الجذري الذي عولج هنا: قبل v104 كانت مهلة الطلب في الخدمة أقصرَ
 * من ميزانية التخليق داخل المزوّد، فتُلغى الطلبات الطويلة في
 * منتصفها.
 */
class SynthesisBudgetTest {

    private val charCounts = listOf(
        0, 1, 29, 200, 301, 1_000, 5_000, 20_000
    )

    /** السقفُ المطلق لكل مهلة خارجية في المشروع. */
    private val absoluteCeiling = 15 * 60_000L

    @Test
    fun requestBudget_neverBelowProviderBudget() {
        for (chars in charCounts) {
            val request = NateqTtsService.synthesisTimeoutMs(chars)
            val internal = SynthesisBudget.pieceTimeoutMs(chars)
            assertTrue(
                "ميزانية الطلب ${request}ms أقلّ من ميزانية المزوّد" +
                    " ${internal}ms عند $chars حرفاً",
                request >= internal
            )
        }
    }

    /**
     * ع٢٩-5 — عقد المضيف: مهلة قراءة الأنبوب في
     * `EngineHostClient` ([SynthesisBudget.requestTimeoutMs]) يجب
     * أن تكون أكبرَ دائماً من ميزانية التوليد داخل `:engine_host`
     * ([SynthesisBudget.pieceTimeoutMs]) — وإلا أُغلق الأنبوب على
     * المضيف وهو يكتب فيتوسط النصّ.
     */
    @Test
    fun hostPipeReaderBudget_strictlyCoversHostGenerationBudget() {
        for (chars in charCounts) {
            val reader = SynthesisBudget.requestTimeoutMs(chars)
            val host = SynthesisBudget.pieceTimeoutMs(chars)
            assertTrue(
                "مهلة قارئ الأنبوب ${reader}ms ليست أكبر من ميزانية" +
                    " المضيف ${host}ms عند $chars حرفاً",
                reader > host
            )
        }
    }

    /**
     * ع٢٩-10 (2) — عقد المعاينة: مهلة المعاينة أقصرُ من مهلة الطلب
     * = عودة الانقطاع في مسارٍ آخر: تُلغى المعاينة وهي تكتب صوتاً
     * فيبدو «فشل» عام بلا سبب. فالمعاينة تغطّي الطلب دائماً +
     * هامش تجهيز/تفريغ AudioTrack.
     */
    @Test
    fun previewBudget_strictlyCoversRequestBudget() {
        for (chars in charCounts) {
            val preview = SynthesisBudget.previewTimeoutMs(chars)
            val request = SynthesisBudget.requestTimeoutMs(chars)
            assertTrue(
                "مهلة المعاينة ${preview}ms ليست أكبر من مهلة الطلب" +
                    " ${request}ms عند $chars حرفاً",
                preview > request
            )
            assertTrue(
                "مهلة المعاينة ${preview}ms عند $chars حرفاً أنقصُ" +
                    " من ميزانية المزوّد داخلها",
                preview > SynthesisBudget.pieceTimeoutMs(chars)
            )
        }
        // السقف: حدٌّ مطلقٌ للطلب + هامش ثابت للمعاينة فقط.
        assertTrue(
            SynthesisBudget.previewTimeoutMs(Int.MAX_VALUE) <=
                absoluteCeiling + 60_000L
        )
    }

    /**
     * **حارسُ فحص تسجيل المحرك المدمج:** ميزانيةُ الفحص + مهلةُ الطلب
     * يجب أن تبقى داخل مهلة المعاينة. كسرُ هذا العقد هو ما جعل المعاينة
     * تنتهي بعد ثلاثين ثانية بلا كودٍ واحد يُشخَّص: كان الفحص يمنح كل
     * مرشحٍ ستّ ثوانٍ كاملة (خمسة مرشحات = مهلة المعاينة كلُّها).
     */
    @Test
    fun registrationProbeBudget_fitsInsideThePreviewMargin() {
        val probe = SynthesisBudget.registrationProbeBudgetMs()
        assertTrue("ميزانية الفحص $probe ms غير موجبة", probe > 0L)
        for (chars in charCounts) {
            val request = SynthesisBudget.requestTimeoutMs(chars)
            val preview = SynthesisBudget.previewTimeoutMs(chars)
            assertTrue(
                "فحص التسجيل $probe ms + الطلب $request ms يتجاوز" +
                    " المعاينة $preview ms عند $chars حرفاً",
                probe + request <= preview
            )
        }
    }

    @Test
    fun announcementBudget_neverBelowSumOfUnitBudgets() {
        // قائمة وحدات إعلانات: مجموع ميزانياتها لا يجوز أن يتجاوز
        // سقف الحارس، وإلا قُطع الإعلان بعد وحداته بوقتٍ طويل.
        for (chars in charCounts) {
            val units = SpeechChunker.split("ا".repeat(chars))
            val watch = SynthesisBudget.unitsTimeoutMs(
                units.map { it.length }
            )
            val sum = units.sumOf { SynthesisBudget.pieceTimeoutMs(it.length) }
            assertTrue(
                "حارس الإعلانات $watch ms أقلّ من مجموع الوحدات" +
                    " $sum ms عند $chars حرفاً",
                watch >= sum
            )
        }
    }

    @Test
    fun pieceBudget_growsWithLengthAndIsCapped() {
        assertEquals(1_500L, SynthesisBudget.pieceTimeoutMs(1))
        assertEquals(1_500L, SynthesisBudget.pieceTimeoutMs(10))
        assertEquals(3_000L, SynthesisBudget.pieceTimeoutMs(80))
        assertEquals(8_000L, SynthesisBudget.pieceTimeoutMs(300))
        assertEquals(8_030L, SynthesisBudget.pieceTimeoutMs(301))
        assertEquals(5 * 60_000L, SynthesisBudget.pieceTimeoutMs(1_000_000))
        // فحص علاوة البدء البارد
        assertEquals(
            7_500L,
            SynthesisBudget.pieceTimeoutMs(10, isColdStart = true)
        )
        assertEquals(
            14_000L,
            SynthesisBudget.pieceTimeoutMs(300, isColdStart = true)
        )
        var previous = 0L
        for (chars in listOf(1, 50, 150, 400, 900, 2_500, 9_000)) {
            val current = SynthesisBudget.pieceTimeoutMs(chars)
            assertTrue(
                "ميزانية متناقصة عند $chars حرفاً",
                current >= previous
            )
            previous = current
        }
    }

    @Test
    fun readerBudget_coversEverySegmentNotJustTotalChars() {
        // **هذا هو الحارسُ الذي كان غائباً** وينتج عنه القطع.
        //
        // الاختبارُ القديم ([requestBudget_neverBelowProviderBudget])
        // قارن الطلبَ بميزانية **قطعةٍ واحدة** بطول النص كلِّه، وهو
        // ما لا يحدث في المسار الحقيقي: النصُّ يُقطَّع إلى عدة مقاطع،
        // وكل مقطعٍ له ميزانيتُه. فالمقارنةُ الصحيحة أن يُقارَن طلبٌ
        // محسوبٌ من الأطوالِ الفعلية بمجموع ميزانياتِ القطع.
        //
        // الأرقامُ من واقع المسار: نصٌّ عربيٌّ غنيٌّ بالأرقام
        // (URL، تواريخ، مبالغ) ينقسم إلى عشرات المقاطع القصيرة،
        // فيكون مجموعُ ميزانياتها **أكبرَ بمرات** من ميزانية الحروف
        // الإجمالية. وهذا يفسّر لماذا كان القصُّ يبتدئ بعد audiou
        // مقداره ويشتدّ كلما كثُرَت الأرقام.
        val chunkCounts = listOf(
            // نص قصير: مقطع واحد.
            listOf(120),
            // نص متوسط: قطعٌ قصيرة متعددة (نصٌّ كثير الأرقام).
            List(8) { 100 },
            List(20) { 90 },
            // نص طويل: قطع متوسطة.
            List(8) { 200 },
            List(15) { 400 },
            // نص طويل جداً.
            List(40) { 300 }
        )
        for (counts in chunkCounts) {
            val total = counts.sum()
            val readerTimeout =
                NateqTtsService.synthesisTimeoutMsForSegments(counts)
            val internal = counts.sumOf {
                SynthesisBudget.pieceTimeoutMs(it)
            }
            assertTrue(
                "مهلة القارئ ${readerTimeout}ms عند ${counts.size} قطعة" +
                    " (${total} حرفاً) أقلّ من مجموع ميزانيات القطع" +
                    " ${internal}ms — القطعُ مضمون",
                readerTimeout >= internal
            )
            // **وأهمّ:** لا يجوز أن تكون مهلةُ القارئ أقلّ من الحساب
            // القديم أبداً (قد نكون أخطأنا فجعلناها أضيق).
            assertTrue(
                "مهلة القارئ ${readerTimeout}ms أضيقُ من الحساب" +
                    " القديم عند ${counts.size} قطعة",
                readerTimeout >= NateqTtsService.synthesisTimeoutMs(total)
            )
        }
    }

    /** حالةُ الانقطاع المرجعية: نصٌّ واحدٌ كبير vs ثماني قطع —
     *  يوثّق الفارق رقمياً فيبقى ظاهراً إن عاد الخلل. */
    @Test
    fun budgetGap_isVisibleForNumberDenseText() {
        val onePiece = NateqTtsService.synthesisTimeoutMs(800)
        val eightPieces = NateqTtsService.synthesisTimeoutMsForSegments(
            List(8) { 100 }
        )
        // الحسابُ القديم يظنّ أن العملَ قطعةٌ واحدة فيعطي ~25s،
        // والحقيقةُ ثماني وحداتٍ فيحتاج ~80s. الفارقُ هو العجزُ الذي
        // كان يقتل الطلب.
        assertTrue(
            "متوقّع فارقٌ جوهري، لكنه $onePiece مقابل $eightPieces",
            eightPieces > onePiece * 2
        )
    }

    /** **حارسُ المقطع الأحادي الطويل:** نصٌّ خالصٌ طويل (مقطعٌ واحد)
     *  يجب ألّا يُسلَّم كاملاً إلى المحرّك، بل يُقسَّم كالمختلط — وإلا
     *  بتره المحرّك عند عتبة تعثّره بلا خطأ. */
    @Test
    fun longSingleSegment_routesToSplitPath() {
        assertTrue(NateqTtsService.shouldSynthesizeSingle(listOf(200)))
        assertTrue(
            NateqTtsService.shouldSynthesizeSingle(
                listOf(SEGMENT_SPLIT_FALLBACK_CHARS)
            )
        )
        assertFalse(
            NateqTtsService.shouldSynthesizeSingle(
                listOf(SEGMENT_SPLIT_FALLBACK_CHARS + 1)
            )
        )
        assertFalse(NateqTtsService.shouldSynthesizeSingle(listOf(100, 100)))
        assertFalse(NateqTtsService.shouldSynthesizeSingle(listOf(4_000)))
        assertFalse(NateqTtsService.shouldSynthesizeSingle(emptyList()))
    }

    /** ميزانيةُ المقطع الأحادي الطويل تُشتقّ من **أجزائه بعد التقسيم**
     *  لا من طوله كاملاً — وإلا أُنقصت فقُطع. */
    @Test
    fun longSingleSegment_budgetCoversSplitPieces() {
        val long = "ا".repeat(4_000)
        val pieces = splitOnFailureBoundary(long).map { it.length }
        assertTrue("يجب أن يُقسَّم: ${pieces.size}", pieces.size > 1)
        val readerTimeout =
            NateqTtsService.synthesisTimeoutMsForSegments(pieces)
        val internal = pieces.sumOf { SynthesisBudget.pieceTimeoutMs(it) }
        assertTrue(
            "مهلة القارئ ${readerTimeout}ms أقلّ من مجموع الأجزاء" +
                " ${internal}ms",
            readerTimeout >= internal
        )
        assertTrue(
            "مهلة القارئ أضيقُ من حساب النصّ كقطعةٍ واحدة",
            readerTimeout >= NateqTtsService.synthesisTimeoutMs(4_000)
        )
    }

    @Test
    fun budgets_respectFloorAndAbsoluteCeiling() {
        // حدٌ أدنى معقولٌ لنصٍّ قصير (لا انتظار عبثيّ).
        assertTrue(NateqTtsService.synthesisTimeoutMs(0) >= 20_000L)
        // النصّ الشاذُّ يُقصّ على سقف الوحدة (5 دقائق) لا على
        // السقف المطلق (15 دقيقة) — أقصرُهما هو الحاكم.
        assertEquals(
            5 * 60_000L + 2_000L,
            NateqTtsService.synthesisTimeoutMs(Int.MAX_VALUE)
        )
        // وحارسُ الإعلانات على قائمةٍ هائلة يُقصّ على السقف المطلق.
        assertTrue(
            SynthesisBudget.unitsTimeoutMs(List(100_000) { 1_000 }) <=
                absoluteCeiling
        )
    }

    @Test
    fun idleBudget_respectsFloorAndDynamicDuration() {
        assertEquals(15_000L, SynthesisBudget.idleTimeoutMs(0L))
        assertEquals(15_000L, SynthesisBudget.idleTimeoutMs(1_000L))
        assertEquals(15_000L, SynthesisBudget.idleTimeoutMs(5_000L))
        assertEquals(18_000L, SynthesisBudget.idleTimeoutMs(6_000L))
        assertEquals(30_000L, SynthesisBudget.idleTimeoutMs(10_000L))

        // فحص السلوك المتكيف للمحرك الدافئ (6 ثوانٍ كحد أدنى)
        assertEquals(
            6_000L,
            SynthesisBudget.idleTimeoutMs(0L, isWarm = true)
        )
        assertEquals(
            6_000L,
            SynthesisBudget.idleTimeoutMs(1_000L, isWarm = true)
        )
        assertEquals(
            6_000L,
            SynthesisBudget.idleTimeoutMs(2_000L, isWarm = true)
        )
        assertEquals(
            9_000L,
            SynthesisBudget.idleTimeoutMs(3_000L, isWarm = true)
        )
        assertEquals(
            18_000L,
            SynthesisBudget.idleTimeoutMs(6_000L, isWarm = true)
        )

        assertEquals(
            30 * 60_000L,
            SynthesisBudget.ABSOLUTE_REQUEST_TIMEOUT_MS
        )
    }

    /** **حارسُ خمول المحرك:** نصٌّ قصيرٌ لا يمنح المحرّك مهلةً أقصرَ من
     *  أرضية الحارس (وإلا قُطع نطقٌ سليم)، والنصُّ الطويلُ يُشتقّ من
     *  ميزانية تخليقه. */
    @Test
    fun inactivityBudget_neverDropsBelowTheFloor() {
        assertEquals(15_000L, SynthesisBudget.inactivityBudgetMs(0))
        assertEquals(15_000L, SynthesisBudget.inactivityBudgetMs(10))
        assertEquals(15_000L, SynthesisBudget.inactivityBudgetMs(300))
        assertEquals(15_000L, SynthesisBudget.inactivityBudgetMs(301))
        // 8s + 30ms/char منذ 300 حرف: 600 حرفاً = 17s.
        assertEquals(17_000L, SynthesisBudget.inactivityBudgetMs(600))
        // فوق الأرضية: مساوٍ لميزانية القطعة نفسها.
        assertEquals(
            SynthesisBudget.pieceTimeoutMs(20_000),
            SynthesisBudget.inactivityBudgetMs(20_000)
        )

        // فحص للمحرك الدافئ
        assertEquals(
            6_000L,
            SynthesisBudget.inactivityBudgetMs(0, isWarm = true)
        )
        assertEquals(
            6_000L,
            SynthesisBudget.inactivityBudgetMs(10, isWarm = true)
        )

        for (chars in charCounts) {
            assertTrue(
                "خمول المحرك عند $chars حرفاً أقصر من الأرضية",
                SynthesisBudget.inactivityBudgetMs(chars) >=
                    SynthesisBudget.IDLE_TIMEOUT_FLOOR_MS
            )
            assertTrue(
                "خمول المحرك عند $chars حرفاً أقصر من ميزانية القطعة",
                SynthesisBudget.inactivityBudgetMs(chars) >=
                    SynthesisBudget.pieceTimeoutMs(chars)
            )
        }
    }

    @Test
    fun queuedSentenceTimeout_defaultsToTenSeconds() {
        assertEquals(10_000L, SynthesisBudget.DEFAULT_SENTENCE_TIMEOUT_MS)
        assertEquals(
            10_000L,
            SynthesisBudget.queuedSentenceTimeoutMs(
                segmentBudgetMs = 20_000L,
                segmentCount = 1
            )
        )
        assertEquals(
            35_000L,
            SynthesisBudget.queuedSentenceTimeoutMs(
                segmentBudgetMs = 35_000L,
                segmentCount = 3
            )
        )
    }
}