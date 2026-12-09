package com.aymankhattab.nateq.core.audio.engine

/**
 * بند 11 — سياسة «إكمال الجملة قبل الجملة الجديدة».
 *
 * منطق نقي بلا حالة، مستخرج من [NateqTtsService] ليُختبر وحده:
 * - كشف امتداد النص (نفس العنصر يصل مجزّأً أو موسّعاً) كي يُنطق الجزء
 *   الجديد فقط بدل إعادة الجملة كاملة.
 * - كشف التكرار الحرفي فلا يُعاد نطق نصٍّ هو نفسه الجاري.
 * - نافذة التجميع (debounce) لطلبات القراءة المتتابعة.
 *
 * التطبيع يوحّد المسافات (بما فيها الأسطر والأطراف) لأن قارئ الشاشة
 * قد يعيد إرسال النص نفسه بفروق مسافات لا تمسّ المعنى.
 */
internal object SentenceCompletionPolicy {

    /** نافذة تجميع الطلبات المتتابعة قبل اعتبار الإيقاف نهائياً. */
    const val DEBOUNCE_MS = 300L

    private val whitespace = Regex("\\s+")

    fun normalize(text: String): String =
        text.replace(whitespace, " ").trim()

    /** هل [newText] امتدادٌ لـ[activeText] (يبدأ به ويزيد عليه)؟ */
    fun isExtension(activeText: String, newText: String): Boolean {
        val active = normalize(activeText)
        val new = normalize(newText)
        if (active.isEmpty() || new.isEmpty()) return false
        return new.length > active.length && new.startsWith(active)
    }

    /**
     * الجزءُ الجديد فقط من الامتداد (بلا تكرار ما نُطق). إن لم يكن
     * امتداداً يُعاد النص كما هو بعد التطبيع.
     */
    fun extensionRemainder(activeText: String, newText: String): String {
        val active = normalize(activeText)
        val new = normalize(newText)
        if (!isExtension(active, new)) return new
        return new.substring(active.length).trim()
    }

    /** هل النصان متطابقان بعد تطبيع المسافات (تكرار حرفي)؟ */
    fun isDuplicate(activeText: String, newText: String): Boolean {
        val active = normalize(activeText)
        if (active.isEmpty()) return false
        return active == normalize(newText)
    }

    /** هل انقضت مهلة التجميع (تُقبل الاستجابة داخل النافذة)؟ */
    fun withinDebounce(elapsedMs: Long): Boolean =
        elapsedMs in 0..DEBOUNCE_MS
}
