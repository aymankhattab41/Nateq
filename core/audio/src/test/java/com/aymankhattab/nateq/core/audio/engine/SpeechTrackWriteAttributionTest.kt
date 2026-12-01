package com.aymankhattab.nateq.core.audio.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * حارس إسناد قياسات AudioTrack: علامة الكتابة وتقدّم الرأس لا تُنسَب
 * لطلبٍ قديم، والقيمة المعروضة لا تتجاوز الزمن الكلي للطلب الذي أنتج
 * الصوت. يمنع عرض «١٢ دقيقة» لطلبٍ استغرق ثوانٍ معدودة.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechTrackWriteAttributionTest {

    @Before
    fun setUp() {
        SalmaSpeechTracker.clearForTest()
        UnifiedSpeechTracker.clearForTest()
    }

    @After
    fun tearDown() {
        SalmaSpeechTracker.clearForTest()
        UnifiedSpeechTracker.clearForTest()
    }

    @Test
    fun lateWriteMarker_doesNotCorruptOldCompletedRequest() {
        val old = SalmaSpeechTracker.startRequest(
            correlationId = "old_request",
            voiceName = "salma",
            text = "قديم"
        )
        old.onPcmChunkReceived(1024)
        old.complete(SalmaSpeechTracker.Status.SUCCESS)

        ShadowSystemClock.advanceBy(Duration.ofMinutes(12))

        val fresh = SalmaSpeechTracker.startRequest(
            correlationId = "new_request",
            voiceName = "salma",
            text = "جديد"
        )
        assertEquals(
            "المعرّف الحالي يجب أن يكون للطلب الجديد",
            "new_request",
            SalmaSpeechTracker.currentRequestId()
        )

        // علامة متأخرة من مسار قديم، لكن المزوّد يبلغ معرّف الطلب الجديد.
        SalmaSpeechTracker.noteFirstTrackWrite("new_request")
        val freshRecord = fresh.complete(SalmaSpeechTracker.Status.SUCCESS)
        assertNotNull(freshRecord)

        val oldRecord = SalmaSpeechTracker.getAllRecords()
            .first { it.correlationId == "old_request" }
        assertEquals(
            "لا يجوز إسناد علامة كتابة لطلبٍ أكمل منذ ١٢ دقيقة",
            -1L,
            oldRecord.firstTrackWriteMs
        )
        assertTrue(freshRecord!!.firstTrackWriteMs >= 0L)
        assertTrue(
            freshRecord.firstTrackWriteMs <= freshRecord.totalDurationMs
        )
    }

    @Test
    fun noteOnCompletedRecord_isCappedAtItsTotalDuration() {
        val req = SalmaSpeechTracker.startRequest(
            correlationId = "capped",
            voiceName = "salma",
            text = "نص"
        )
        req.onPcmChunkReceived(1024)
        val recorded = req.complete(SalmaSpeechTracker.Status.SUCCESS)
        assertNotNull(recorded)

        ShadowSystemClock.advanceBy(Duration.ofMinutes(12))

        SalmaSpeechTracker.noteFirstTrackWrite("capped")
        SalmaSpeechTracker.notePlaybackHeadAdvance("capped")

        val updated = SalmaSpeechTracker.getAllRecords()
            .first { it.correlationId == "capped" }
        assertEquals(
            "علامة الكتابة لا تتجاوز الزمن الكلي",
            recorded!!.totalDurationMs,
            updated.firstTrackWriteMs
        )
        assertEquals(
            "تقدّم الرأس لا يتجاوز الزمن الكلي",
            recorded.totalDurationMs,
            updated.playbackHeadStartMs
        )
    }

    @Test
    fun unifiedTracker_noteWithWrongId_leavesOtherEngineRecordUntouched() {
        val req = UnifiedSpeechTracker.startRequest(
            engine = UnifiedSpeechTracker.Engine.VOCALIZER,
            correlationId = "vocalizer_req",
            voiceName = "voice",
            textLength = 3
        )
        req.markFirstPcm()
        val recorded = req.complete(UnifiedSpeechTracker.Status.SUCCESS)
        assertNotNull(recorded)

        ShadowSystemClock.advanceBy(Duration.ofMinutes(9))

        UnifiedSpeechTracker.noteFirstTrackWrite(
            UnifiedSpeechTracker.Engine.VOCALIZER,
            "other_req"
        )
        val untouched = UnifiedSpeechTracker.getAllRecords()
            .first { it.correlationId == "vocalizer_req" }
        assertEquals(-1L, untouched.firstTrackWriteMs)

        UnifiedSpeechTracker.noteFirstTrackWrite(
            UnifiedSpeechTracker.Engine.VOCALIZER,
            "vocalizer_req"
        )
        val updated = UnifiedSpeechTracker.getAllRecords()
            .first { it.correlationId == "vocalizer_req" }
        assertEquals(
            recorded!!.totalDurationMs,
            updated.firstTrackWriteMs
        )
    }
}
