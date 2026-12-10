package com.aymankhattab.nateq.core.audio.announcement

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import java.util.concurrent.atomic.AtomicLong

/**
 * البند 13: قياس زمن «من وصول الإعلان إلى أول عيّنة صوت».
 *
 * يُسجَّل الوصول في [markArrival] عند أول نقطةٍ يُعرف فيها أن الإعلان سيُنطق
 * (قبل تجهيز النص وحسم الصوت)، ويُسجَّل أول عيّنةٍ في
 * [noteFirstSample] من `UtteranceProgressListener.onStart`. القياسُ يُسجَّل
 * **مرةً واحدة لكل دورة** مهما تعددت وحدات النطق.
 *
 * الزمن تراكمي لأغراض التشخيص فقط (آخر [MAX_SAMPLES] إعلانًا) ويُعرض في
 * تقرير البطارية، فلا يمسّ مسار الصوت.
 */
object AnnouncementLatencyTracker {

    /** عدد العيّنات المحفوظة (المطلوب: عشرون إعلانًا متتاليًا). */
    const val MAX_SAMPLES = 20

    /** أقدمُ وصولٍ معلّق يُقبل بعدها كوصولٍ جديد (لا يُخلط إعلانٌ بإعلان). */
    private const val PENDING_TTL_NANOS = 30_000_000_000L

    private val cycleCounter = AtomicLong(0L)
    private val samples = ArrayDeque<Long>()
    private val lock = Any()

    @Volatile
    private var pendingCycle: Long = 0L

    @Volatile
    private var pendingArrivalNanos: Long = 0L

    @Volatile
    private var recordedCycle: Long = 0L

    /** يبدأ دورة قياس جديدة عند وصول الإعلان. @return رقم الدورة. */
    fun markArrival(): Long {
        val cycle = cycleCounter.incrementAndGet()
        pendingArrivalNanos = SystemClock.elapsedRealtimeNanos()
        pendingCycle = cycle
        return cycle
    }

    /**
     * يُستدعى من `AnnouncementSpeaker.speak`: يُبقي وصولَ المنسّق المعلّق إن
     * كان حديثًا (فالمسار بدأ قبل تجهيز النص)، وإلا يبدأ دورةً من هنا
     * (الإعلانات المباشرة: الوقت/البطارية/المتصل).
     */
    fun markArrivalIfPending(): Long {
        val cycle = pendingCycle
        if (cycle != 0L && cycle != recordedCycle) {
            val age = SystemClock.elapsedRealtimeNanos() - pendingArrivalNanos
            if (age in 0..PENDING_TTL_NANOS) return cycle
        }
        return markArrival()
    }

    /**
     * يُستدعى عند أول عيّنةٍ صوتية. @return الزمن بالمللي ثانية إن سُجّل
     * الآن، أو null إن كانت الدورة سُجّلت من قبل أو لا وصول معلّق.
     */
    fun noteFirstSample(): Long? {
        synchronized(lock) {
            val cycle = pendingCycle
            if (cycle == 0L || recordedCycle == cycle) return null
            val start = pendingArrivalNanos
            if (start == 0L) return null
            val elapsedNanos = SystemClock.elapsedRealtimeNanos() - start
            recordedCycle = cycle
            if (elapsedNanos < 0 || elapsedNanos > PENDING_TTL_NANOS) {
                return null
            }
            val elapsedMs = elapsedNanos / 1_000_000L
            samples.addLast(elapsedMs)
            while (samples.size > MAX_SAMPLES) {
                samples.removeFirst()
            }
            return elapsedMs
        }
    }

    /** نسخة العيّنات الحالية (الأقدم أولًا) — للاختبار والتشخيص. */
    fun samplesSnapshot(): List<Long> = synchronized(lock) { samples.toList() }

    fun averageMs(): Long? = synchronized(lock) {
        if (samples.isEmpty()) return null
        samples.sum() / samples.size
    }

    fun maxMs(): Long? = synchronized(lock) { samples.maxOrNull() }

    fun lastMs(): Long? = synchronized(lock) { samples.lastOrNull() }

    /** سطر التقرير التشخيصي — يُدمج في تقرير البطارية. */
    fun reportLine(): String {
        val snapshot = samplesSnapshot()
        if (snapshot.isEmpty()) {
            return "• زمن الإعلان حتى أول عيّنة: لا عيّنات بعد"
        }
        val last = snapshot.last()
        val average = snapshot.sum() / snapshot.size
        val max = snapshot.max()
        return "• زمن الإعلان حتى أول عيّنة (آخر ${snapshot.size}): " +
            "الأخير ${last}ms | المتوسط ${average}ms | الأقصى ${max}ms"
    }

    @VisibleForTesting
    fun resetForTesting() {
        synchronized(lock) {
            samples.clear()
            pendingCycle = 0L
            pendingArrivalNanos = 0L
            recordedCycle = 0L
            cycleCounter.set(0L)
        }
    }
}
