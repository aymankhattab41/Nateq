package com.aymankhattab.nateq.core.audio.engine

import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * مصدر الحقيقة الوحيد لسرعة النطق.
 *
 * قصٌّ واحد في هذا المكان قبل الإرسال إلى المحرك، ثم تُمرَّر النتيجة
 * كما هي إلى كل المزوّدين (Acapela مدمج/كلاسيكي، Microsoft، Vocalizer،
 * النظام). لا يوجد أي قصّ آخر في طبقة المزوّدين أو في بروتوكول المحرك.
 *
 * كذلك يُسجِّل هذا الكائن:
 *  - إشعاراً واضحاً مرة واحدة عند تغيّر القيمة فقط (لا في كل نطق)
 *    عند تجاوز سرعة الصوت المحلول لسرعة الفئة، وعند القصّ؛
 *  - ما أُرسل للمحرك فعلاً بوحدته (x أو %) عند نقطة الإرسال.
 */
object SpeechRatePolicy {

    /** الحدّان الآمنان لسرعة النطق في وحدة المحرك (1.0 = طبيعي). */
    const val MIN_RATE = 0.25f
    const val MAX_RATE = 2.5f

    private const val TAG = "SpeechRatePolicy"
    private const val EPSILON = 0.0001f

    /** نتيجة حساب السرعة النهائية لمرة نطق واحدة. */
    data class Outcome(
        val categoryRate: Float,
        val resolvedVoiceRate: Float?,
        val boost: Float,
        val afterBoostRate: Float,
        val finalRate: Float,
        val clamped: Boolean,
        val overridden: Boolean
    )

    /**
     * خطة السرعة الموحّدة للمقطع: تفصل سرعة المستخدم الأصلية عن أي معامل
     * إضافي وتُثبت عدم تطبيق معامل دور أو طول نص إلا بتفعيل السرعة
     * الديناميكية صراحةً.
     */
    data class RatePlan(
        val rateUser: Float,
        val ratePlanned: Float,
        val rateSent: Float,
        val appliedFactor: Float,
        val factorSource: String
    )

    private data class Notice(
        val requested: Float,
        val applied: Float,
        val reason: String
    )

    private val lastOverride = AtomicReference<Notice?>(null)
    private val lastClamp = AtomicReference<Notice?>(null)
    private val overrideEvents = AtomicInteger(0)
    private val clampEvents = AtomicInteger(0)

    /** القصّ الوحيد لسرعة النطق. */
    fun clamp(rate: Float): Float = rate.coerceIn(MIN_RATE, MAX_RATE)

    /** تحويل السرعة النهائية إلى نسبة مئوية بلا أي قصّ إضافي. */
    fun percentOf(rate: Float): Int = (rate * 100f).roundToInt()

    /**
     * يخطّط سرعة المقطع من سرعة المستخدم للفئة/اللغة دون أي معامل دور
     * أو طول نص، إلا إذا كان مفتاح السرعة الديناميكية مفعّلاً صراحةً.
     */
    fun planRate(
        userRate: Float,
        dynamicSpeedEnabled: Boolean,
        dynamicFactor: Float = 1.0f,
        boost: Float = 1.0f,
        appFactor: Float = 1.0f,
        role: SpeechRole = SpeechRole.TEXT
    ): RatePlan {
        val isDialogueOrNarration = role == SpeechRole.DIALOGUE ||
            role == SpeechRole.NARRATION
        val effDynamic = if (dynamicSpeedEnabled && !isDialogueOrNarration) {
            dynamicFactor
        } else {
            1.0f
        }
        val safeBoost = if (boost > 0f) boost else 1.0f
        val safeApp = if (appFactor > 0f) appFactor else 1.0f
        val appliedFactor = effDynamic * safeBoost * safeApp
        val ratePlanned = userRate * appliedFactor
        val rateSent = clamp(ratePlanned)
        val sources = mutableListOf<String>()
        if (abs(effDynamic - 1.0f) > EPSILON) {
            sources.add("dynamic_speed")
        }
        if (abs(safeBoost - 1.0f) > EPSILON) {
            sources.add("speech_boost")
        }
        if (abs(safeApp - 1.0f) > EPSILON) {
            sources.add("app_profile")
        }
        val sourceStr = if (sources.isEmpty()) {
            "none"
        } else {
            sources.joinToString("+")
        }
        return RatePlan(
            rateUser = userRate,
            ratePlanned = ratePlanned,
            rateSent = rateSent,
            appliedFactor = appliedFactor,
            factorSource = sourceStr
        )
    }

    /**
     * يحسم السرعة النهائية: سرعة الصوت المحلول إن تجاوزت سرعة الفئة،
     * ثم معامل boost، ثم القصّ الوحيد. يُسجِّل الإشعارات عند التغيّر.
     */
    fun resolve(
        categoryRate: Float,
        resolvedVoiceRate: Float?,
        boost: Float
    ): Outcome {
        val overridden = resolvedVoiceRate != null &&
            resolvedVoiceRate > categoryRate + EPSILON
        val base = if (overridden) resolvedVoiceRate!! else categoryRate
        val boosted = base * boost
        val final = clamp(boosted)
        val clamped = abs(final - boosted) > EPSILON

        if (overridden) {
            overrideEvents.incrementAndGet()
            noteOnce(
                ref = lastOverride,
                requested = categoryRate,
                applied = base,
                reason = "سرعة الصوت المحلول تتجاوز سرعة الفئة",
                label = "VoiceRateOverride"
            )
        }
        if (clamped) {
            clampEvents.incrementAndGet()
            noteOnce(
                ref = lastClamp,
                requested = boosted,
                applied = final,
                reason = "قصّ على الحد الآمن $MIN_RATE..$MAX_RATE",
                label = "SpeechRateClamp"
            )
        }
        return Outcome(
            categoryRate = categoryRate,
            resolvedVoiceRate = resolvedVoiceRate,
            boost = boost,
            afterBoostRate = boosted,
            finalRate = final,
            clamped = clamped,
            overridden = overridden
        )
    }

    /** تسجيل ما أُرسل للمحرك فعلاً بوحدته، عند نقطة الإرسال. */
    fun noteSentToEngine(
        engine: String?,
        finalRate: Float,
        unit: String,
        sentValue: String
    ) {
        Log.i(
            TAG,
            "[SentToEngine] engine=${engine ?: "unknown"} " +
                "rate=${formatRate(finalRate)}x sent=$sentValue $unit"
        )
    }

    val clampEventCount: Int get() = clampEvents.get()
    val overrideEventCount: Int get() = overrideEvents.get()

    fun resetForTest() {
        lastOverride.set(null)
        lastClamp.set(null)
        overrideEvents.set(0)
        clampEvents.set(0)
    }

    private fun noteOnce(
        ref: AtomicReference<Notice?>,
        requested: Float,
        applied: Float,
        reason: String,
        label: String
    ) {
        val next = Notice(requested, applied, reason)
        if (ref.getAndSet(next) != next) {
            Log.i(
                TAG,
                "[$label] requested=${formatRate(requested)}x " +
                    "applied=${formatRate(applied)}x reason=$reason"
            )
        }
    }

    private fun formatRate(rate: Float): String =
        String.format(Locale.US, "%.3f", rate)
}
