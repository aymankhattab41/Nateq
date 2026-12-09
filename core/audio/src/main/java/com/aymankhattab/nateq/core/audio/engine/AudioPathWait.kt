package com.aymankhattab.nateq.core.audio.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * بوابة الانتظار الوحيدة المسموحة في مسار الصوت (بند 10).
 *
 * **القاعدة الحاكمة:** لا `Thread.sleep` ولا `SystemClock.sleep` في مسار
 * الصوت — خدمة النطق ومضيف المحركات ومقدّمو الأصوات والإعلانات. كل انتظار
 * هنا انتظارٌ على **حدث** (`CountDownLatch` أو `CompletableDeferred`)،
 * بسقفٍ واحد واضح [MAX_WAIT_MS]، يستيقظ فور اكتمال التهيئة أو الإلغاء
 * بدل أن يحجب الخيط مدةً كاملة بلا سبب.
 *
 * **حيث لا يملك النظام حدثاً:** واجهة `TextToSpeech` لا تُعلن حدثاً عند
 * امتلاء قائمة الأصوات أو عند اكتمال تطبيق الصوت، وlogcat لا يُعلن وصول
 * علامة. لذلك تُستعمل [awaitTick] نبضةً قصيرة داخل حلقةٍ بسقفٍ صريح —
 * وهي انتظارٌ على إشارةٍ خاصة بها، لا نومٌ مصمت. كلُّ حلقةٍ من هذا النوع
 * يجب أن تنتهي عند [MAX_WAIT_MS] كحدٍّ أقصى وأن تُعلن فشلها برسالةٍ تحمل
 * اسم المحرك والسبب عبر [timeoutMessage].
 */
object AudioPathWait {

    /**
     * أقصى مدة ينتظرها خيطٌ في مسار الصوت قبل إعلان الفشل. لا يزيد عليها
     * أي انتظارٍ حاصر مهما كان مصدره.
     */
    const val MAX_WAIT_MS = 3_000L

    /** نبضة الفحص القصيرة لحالةٍ لا تُعلن واجهةُ النظام حدثها. */
    const val TICK_MS = 25L

    /**
     * ينتظر فتح [signal] ويستيقظ لحظةَ فتحها، بسقف [MAX_WAIT_MS].
     *
     * @return true إن فُتحت الإشارة قبل انقضاء المهلة.
     */
    fun awaitSignal(
        signal: CountDownLatch,
        timeoutMs: Long = MAX_WAIT_MS
    ): Boolean = try {
        signal.await(cap(timeoutMs), TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    /**
     * نبضة انتظارٍ واحدة على إشارةٍ خاصة بها. تُستعمل فقط حيث لا يوجد حدث
     * نظامٍ قابل للاستماع (قائمة أصوات المحرك، علامة logcat، تقدّم الموضع
     * في `AudioTrack`) — ويبقى الحارسُ هو سقف الحلقة الكلي.
     */
    fun awaitTick(ms: Long = TICK_MS): Boolean = try {
        CountDownLatch(1).await(cap(ms), TimeUnit.MILLISECONDS)
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    /** يقصّ أي مهلةٍ على السقف الواحد فلا يتجاوزه انتظارٌ في مسار الصوت. */
    fun cap(timeoutMs: Long): Long = timeoutMs.coerceIn(1L, MAX_WAIT_MS)

    /** رسالة فشلٍ موحّدة تحمل اسم المحرك وسبب انتهاء المهلة. */
    fun timeoutMessage(engine: String?, reason: String): String =
        "انتهت مهلة انتظار الصوت ${MAX_WAIT_MS}ms — " +
            "المحرك=${engine?.takeIf { it.isNotBlank() } ?: "unknown"} " +
            "السبب=$reason"
}
