package com.aymankhattab.nateq.core.audio.announcement

import android.util.Log
import com.aymankhattab.nateq.core.audio.engine.SpeechRatePolicy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * متتبع صوت كل إعلان حدث في التطبيق
 * (الجولة 52 - الأمر 3).
 * يسجل آخر 50 إعلاناً مع تفاصيل الفئة
 * والصوت المحفوظ والمحرك والمزود والتراجع.
 */
object EventVoiceTrace {

    private const val MAX_ENTRIES = 50
    private const val TAG = "EventVoiceTrace"

    data class TraceEntry(
        val timestampMs: Long,
        val category: String,
        val savedVoiceId: String?,
        val resolvedEngine: String?,
        val dispatchedVoiceId: String?,
        val executingProvider: String?,
        val fallbackReason: String?,
        val textSnippet: String,
        val categoryRate: Float? = null,
        val resolvedVoiceRate: Float? = null,
        val boost: Float = 1f,
        val afterBoostRate: Float? = null,
        val finalRate: Float? = null,
        val sentToEngine: String? = null,
        val textLength: Int = 0
    ) {
        fun formatLine(): String {
            val sdf = SimpleDateFormat("HH:mm:ss", Locale.US)
            val timeStr = sdf.format(Date(timestampMs))
            val savedStr = savedVoiceId ?: "غير محدد"
            val dispStr = dispatchedVoiceId ?: "افتراضي"
            val engStr = resolvedEngine ?: "تلقائي"
            val provStr = executingProvider ?: "غير معروف"
            val fallStr = if (!fallbackReason.isNullOrBlank()) {
                " [تراجع: $fallbackReason]"
            } else ""
            return "[$timeStr][$category] صوت: $savedStr ← مرسل: " +
                "$dispStr | محرك: $engStr | مزود: $provStr" +
                "$fallStr | \"$textSnippet\""
        }

        /** سطر السرعة: بلا أي نص منطوق ولا جزء منه. */
        fun formatRateLine(): String {
            val rate = formatRate(finalRate)
            val sent = sentToEngine ?: "لم يُرسل بعد"
            return "category=$category " +
                "categoryRate=${formatRate(categoryRate)} " +
                "resolvedVoiceRate=${formatRate(resolvedVoiceRate)} " +
                "boost=${fixed3(boost)}x " +
                "afterBoost=${formatRate(afterBoostRate)} " +
                "final=$rate engine=${resolvedEngine ?: "تلقائي"} " +
                "voice=${dispatchedVoiceId ?: "افتراضي"} " +
                "textLength=$textLength sentToEngine=$sent"
        }

        private fun formatRate(value: Float?): String =
            if (value == null) "غير مقيس" else "${fixed3(value)}x"

        private fun fixed3(value: Float): String =
            String.format(Locale.US, "%.3f", value)
    }

    private val entries = ConcurrentLinkedQueue<TraceEntry>()

    fun formatWithTashkeelHex(text: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val w = Character.charCount(cp)
            i += w
            if ((cp in 0x064B..0x0652) || cp == 0x0670 ||
                (cp in 0xE000..0xF8FF)
            ) {
                sb.append(String.format("[U+%04X]", cp))
            } else {
                sb.appendCodePoint(cp)
            }
        }
        return sb.toString()
    }

    fun record(
        category: String,
        savedVoiceId: String?,
        resolvedEngine: String?,
        dispatchedVoiceId: String?,
        executingProvider: String? = null,
        fallbackReason: String? = null,
        textSnippet: String = "",
        categoryRate: Float? = null,
        resolvedVoiceRate: Float? = null,
        boost: Float = 1f,
        afterBoostRate: Float? = null,
        finalRate: Float? = null,
        textLength: Int = 0
    ) {
        val snippet = textSnippet.take(120).replace('\n', ' ')
        val entry = TraceEntry(
            timestampMs = System.currentTimeMillis(),
            category = category,
            savedVoiceId = savedVoiceId,
            resolvedEngine = resolvedEngine,
            dispatchedVoiceId = dispatchedVoiceId,
            executingProvider = executingProvider,
            fallbackReason = fallbackReason,
            textSnippet = snippet,
            categoryRate = categoryRate,
            resolvedVoiceRate = resolvedVoiceRate,
            boost = boost,
            afterBoostRate = afterBoostRate,
            finalRate = finalRate,
            textLength = textLength
        )
        entries.add(entry)
        while (entries.size > MAX_ENTRIES) {
            entries.poll()
        }
        // سطر واحد لكل نطق بمستوى I — بلا أي نص منطوق أو جزء منه.
        Log.i(TAG, entry.formatRateLine())
    }

    /** يكمل سطر النطق بما أُرسل للمحرك فعلاً بوحدته. */
    fun noteSentToEngine(
        finalRate: Float,
        unit: String,
        sentValue: String
    ) {
        val last = entries.lastOrNull() ?: return
        // سطر واحد لكل نطق: أول إرسال فعلي فقط يُسجَّل ويُحدَّث.
        if (last.sentToEngine != null) return
        entries.remove(last)
        val updated = last.copy(sentToEngine = "$sentValue $unit")
        entries.add(updated)
        SpeechRatePolicy.noteSentToEngine(
            engine = updated.resolvedEngine,
            finalRate = finalRate,
            unit = unit,
            sentValue = sentValue
        )
    }

    fun updateExecutingProvider(
        category: String,
        providerName: String?,
        fallbackReason: String? = null
    ) {
        val last = entries.lastOrNull { it.category == category } ?: return
        entries.remove(last)
        entries.add(
            last.copy(
                executingProvider = providerName ?: last.executingProvider,
                fallbackReason = fallbackReason ?: last.fallbackReason
            )
        )
    }

    fun getRecent(limit: Int = MAX_ENTRIES): List<TraceEntry> {
        return entries.toList().takeLast(limit)
    }

    fun formatReport(): String {
        val list = getRecent()
        if (list.isEmpty()) {
            return "لا توجد سجلات تتبع صوتية للأحداث حتى الآن."
        }
        val sb = StringBuilder()
        sb.appendLine("=== سجل تتبع صوت الأحداث (EventVoiceTrace) ===")
        list.forEachIndexed { i, entry ->
            sb.appendLine("${i + 1}. ${entry.formatLine()}")
        }
        return sb.toString().trimEnd()
    }

    fun clear() {
        entries.clear()
    }
}
