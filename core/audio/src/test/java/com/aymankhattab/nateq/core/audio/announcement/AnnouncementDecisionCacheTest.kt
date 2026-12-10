package com.aymankhattab.nateq.core.audio.announcement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * حارس البند 13: القرارات المخزَّنة والقياس.
 *
 * الكسر الذي يحرسه: عودةُ حساب القرار (وقراءة الإعدادات) عند كل إعلان، أو
 * تسجيل زمن أول عيّنة أكثر من مرة في الدورة الواحدة.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AnnouncementDecisionCacheTest {

    @Before
    fun setUp() {
        VoiceDecisionRevision.resetForTesting()
        AnnouncementLatencyTracker.resetForTesting()
    }

    @Test
    fun twentyAnnouncements_computeDecisionOnce() {
        var revision = 0L
        val cache = RevisionCache<String, Int>(64) { revision }
        var computeCount = 0

        repeat(20) {
            val value = cache.getOrCompute("voice") {
                computeCount++
                7
            }
            assertEquals(7, value)
        }

        assertEquals(
            "عشرون إعلانًا بنفس المفتاح يجب أن تحسب القرار مرة واحدة",
            1,
            computeCount
        )
    }

    @Test
    fun settingsWrite_invalidatesCachedDecision() {
        var revision = 0L
        val cache = RevisionCache<String, Int>(64) { revision }
        var computeCount = 0
        val compute = {
            computeCount++
            computeCount
        }

        assertEquals(1, cache.getOrCompute("k", compute))
        assertEquals(1, cache.getOrCompute("k", compute))
        assertEquals(1, computeCount)

        // كتابة إعدادات: مراجعة جديدة ⇒ قرار جديد.
        revision++
        assertEquals(2, cache.getOrCompute("k", compute))
        assertEquals(2, computeCount)
    }

    @Test
    fun explicitInvalidate_changesRevisionAndInvalidates() {
        val before = VoiceDecisionRevision.current()
        val revision = RevisionCache<String, Int>(8)
        var computeCount = 0
        revision.getOrCompute("k") { computeCount++; 1 }
        revision.getOrCompute("k") { computeCount++; 1 }
        assertEquals(1, computeCount)

        VoiceDecisionRevision.invalidate()
        assertTrue(VoiceDecisionRevision.current() > before)

        revision.getOrCompute("k") { computeCount++; 2 }
        assertEquals(2, computeCount)
    }

    @Test
    fun cache_isBoundedToMaxEntries() {
        var revision = 0L
        val cache = RevisionCache<String, Int>(2) { revision }
        cache.getOrCompute("a") { 1 }
        cache.getOrCompute("b") { 2 }
        cache.getOrCompute("c") { 3 }
        assertEquals(2, cache.size())
    }

    @Test
    fun twentyArrivals_recordTwentySamplesWithSummary() {
        repeat(20) {
            AnnouncementLatencyTracker.markArrival()
            val sample = AnnouncementLatencyTracker.noteFirstSample()
            assertNotNull("كل دورة يجب أن تسجل عيّنة", sample)
            assertTrue(sample!! >= 0)
        }

        val samples = AnnouncementLatencyTracker.samplesSnapshot()
        assertEquals(AnnouncementLatencyTracker.MAX_SAMPLES, samples.size)
        assertNotNull(AnnouncementLatencyTracker.averageMs())
        assertNotNull(AnnouncementLatencyTracker.maxMs())
        assertEquals(samples.last(), AnnouncementLatencyTracker.lastMs())

        val line = AnnouncementLatencyTracker.reportLine()
        assertTrue(line.contains("آخر 20"))
        assertTrue(line.contains("ms"))
    }

    @Test
    fun firstSample_isRecordedOncePerAnnouncement() {
        AnnouncementLatencyTracker.markArrival()
        AnnouncementLatencyTracker.markArrivalIfPending()
        assertNotNull(AnnouncementLatencyTracker.noteFirstSample())
        assertNull(
            "وحدات النطق التالية في نفس الإعلان لا تُسجَّل ثانية",
            AnnouncementLatencyTracker.noteFirstSample()
        )
        assertEquals(1, AnnouncementLatencyTracker.samplesSnapshot().size)
    }

    @Test
    fun directAnnouncement_startsCycleWhenNoPendingArrival() {
        AnnouncementLatencyTracker.markArrival()
        AnnouncementLatencyTracker.markArrivalIfPending()
        AnnouncementLatencyTracker.noteFirstSample()

        // إعلان مباشر جديد (بلا منسّق) يبدأ دورة قياس جديدة.
        AnnouncementLatencyTracker.markArrivalIfPending()
        assertNotNull(AnnouncementLatencyTracker.noteFirstSample())
        assertEquals(2, AnnouncementLatencyTracker.samplesSnapshot().size)
    }
}
