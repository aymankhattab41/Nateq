package com.aymankhattab.nateq.core.audio.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * حارس عقد «قياس استقرار سرعة النطق» (أمر الإصلاح 2 من 6).
 *
 * يمنع عودة الحالة التي كانت تُظهر «غير مقيس» دائماً في تقرير Acapela،
 * ويمنع القصّ المزدوج أو إشعارات السرعة المتكررة في كل نطق.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SpeechRateStabilityTest {

    @After
    fun tearDown() {
        SalmaSpeechTracker.clearForTest()
        SpeechRatePolicy.resetForTest()
        ShadowLog.clear()
    }

    @Test
    fun driftFromKnownSamples_isMeasuredAgainstRequestedRate() {
        val sps = SalmaSpeechTracker.computeSamplesPerSecond(
            48_000L,
            1000.0
        )
        assertEquals(48_000.0, sps, 0.001)

        // عينات عند السرعة المطلوبة تعني انحرافاً صفرياً.
        assertEquals(
            0.0,
            SalmaSpeechTracker.computeDriftPercent(
                48_000.0,
                24_000,
                2.0f
            ),
            0.001
        )
        assertEquals(
            10.0,
            SalmaSpeechTracker.computeDriftPercent(
                26_400.0,
                24_000,
                1.0f
            ),
            0.001
        )
        assertEquals(
            -1.0,
            SalmaSpeechTracker.computeDriftPercent(
                -1.0,
                24_000,
                1.0f
            ),
            0.001
        )
    }

    @Test
    fun internalRateChange_detectsOnlyShiftsAboveTenPercent() {
        assertTrue(
            SalmaSpeechTracker.isInternalRateChange(
                24_000.0,
                27_000.0
            )
        )
        assertFalse(
            SalmaSpeechTracker.isInternalRateChange(
                24_000.0,
                25_000.0
            )
        )
        assertFalse(
            SalmaSpeechTracker.isInternalRateChange(
                -1.0,
                24_000.0
            )
        )
    }

    @Test
    fun resolve_logsClampAndOverride_onceWhenValueChanges() {
        SpeechRatePolicy.resetForTest()
        ShadowLog.clear()

        SpeechRatePolicy.resolve(1.0f, null, 3.0f)
        SpeechRatePolicy.resolve(1.0f, null, 3.0f)
        val clamps = logsWith("[SpeechRateClamp]")
        assertEquals(1, clamps.size)
        assertTrue(clamps.first().msg!!.contains("requested=3.000x"))
        assertTrue(clamps.first().msg!!.contains("applied=2.500x"))
        assertEquals(2, SpeechRatePolicy.clampEventCount)

        SpeechRatePolicy.resolve(1.0f, null, 4.0f)
        assertEquals(2, logsWith("[SpeechRateClamp]").size)

        SpeechRatePolicy.resolve(1.0f, 1.4f, 1.0f)
        SpeechRatePolicy.resolve(1.0f, 1.4f, 1.0f)
        val overrides = logsWith("[VoiceRateOverride]")
        assertEquals(1, overrides.size)
        assertTrue(overrides.first().msg!!.contains("applied=1.400x"))
        assertTrue(
            overrides.first().msg!!.contains("سرعة الصوت المحلول")
        )
        assertEquals(2, SpeechRatePolicy.overrideEventCount)
    }

    @Test
    fun report_withoutPcm_printsUnmeasured_butNotEmptySection() {
        val stability =
            SalmaSpeechTracker.formatSpeechRateStability(emptyList())
        assertTrue(
            stability.contains("=== استقرار سرعة النطق ===")
        )
        assertTrue(stability.contains("غير مقيس"))
        assertTrue(
            stability.contains("لا توجد عينات PCM مقيسة")
        )
        assertFalse(stability.contains("• انحراف السرعة"))

        val full = SalmaSpeechTracker.formatAcapelaLatencySummary(
            emptyList()
        )
        assertTrue(full.contains("=== استقرار سرعة النطق ==="))
        assertTrue(full.contains("غير مقيس"))
    }

    @Test
    fun report_withMeasuredPcm_printsStatsAndLargestDriftId() {
        val rec = SalmaSpeechTracker.Record(
            correlationId = "req-42",
            requestStartTimeMs = 1_700_000_000_000L,
            category = SalmaSpeechTracker.Category.WARM,
            status = SalmaSpeechTracker.Status.SUCCESS,
            textLength = 20,
            voiceName = "salma",
            queueWaitMs = 0L,
            voiceResolveMs = 0L,
            discoveryVerifyMs = 0L,
            hostBindMs = 0L,
            engineInitMs = 0L,
            warmupMs = 0L,
            speakCallMs = 0L,
            firstPcmMs = 10L,
            firstTrackWriteMs = 12L,
            playbackHeadStartMs = 20L,
            totalDurationMs = 100L,
            samplesPerSecond = 26_400.0,
            driftPercent = 12.5,
            requestedRate = 1.0f,
            internalRateChangeCount = 1
        )
        val stability =
            SalmaSpeechTracker.formatSpeechRateStability(listOf(rec))
        assertTrue(stability.contains("متوسط=12.5"))
        assertTrue(stability.contains("وسيط=12.5"))
        assertTrue(stability.contains("p95=12.5"))
        assertTrue(stability.contains("req-42"))
        assertTrue(
            stability.contains("عبارات تغيّر معدلها داخلياً: 1")
        )
        assertFalse(stability.contains("غير مقيس"))
    }

    @Test
    fun planRate_withoutDynamicSpeed_ignoresRoleAndLengthFactors() {
        SpeechPlanner.clearPlannedSegmentsForTest()
        val plan = SpeechRatePolicy.planRate(
            userRate = 1.0f,
            dynamicSpeedEnabled = false,
            dynamicFactor = 1.15f,
            boost = 1.0f,
            role = SpeechRole.NARRATION
        )
        assertEquals(1.0f, plan.rateUser, 0.001f)
        assertEquals(1.0f, plan.ratePlanned, 0.001f)
        assertEquals(1.0f, plan.rateSent, 0.001f)
        assertEquals(1.0f, plan.appliedFactor, 0.001f)
        assertEquals("none", plan.factorSource)

        SpeechPlanner.plan(
            rawText = "نص طويل ".repeat(20),
            settings = null,
            defaultRate = 1.0f
        )
        val diag = SpeechPlanner.formatDialogueNarrationDiagnostics(null)
        assertTrue(diag.contains("rateUser=1.00"))
        assertTrue(diag.contains("ratePlanned=1.00"))
        assertTrue(diag.contains("rateSent=1.00"))
        assertTrue(diag.contains("المعامل=1.00"))
        assertTrue(diag.contains("المصدر=none"))
    }

    @Test
    fun report_withSingleChunkOrNegativeDrift_measuresMinMaxAndDiff() {
        val req = SalmaSpeechTracker.startRequest(
            category = SalmaSpeechTracker.Category.WARM,
            voiceName = "Mehdi",
            textLength = 12
        )
        req.noteRequestedRate(1.0f)
        req.notePcmFormat(22_050, 1)
        req.onPcmChunkReceived(4_410)
        val rec1 = req.complete(SalmaSpeechTracker.Status.SUCCESS)!!
        assertTrue(
            "العبارة ذات الشريحة الواحدة يجب أن تُقاس",
            rec1.samplesPerSecond > 0.0
        )

        val recSlow = rec1.copy(
            correlationId = "req-slow",
            samplesPerSecond = 20_000.0,
            driftPercent = -9.3
        )
        val recFast = rec1.copy(
            correlationId = "req-fast",
            samplesPerSecond = 24_500.0,
            driftPercent = 11.1
        )
        val stability = SalmaSpeechTracker.formatSpeechRateStability(
            listOf(recSlow, recFast)
        )
        assertFalse(stability.contains("غير مقيس"))
        assertTrue(stability.contains("أقل=20000.0/ث"))
        assertTrue(stability.contains("أعلى=24500.0/ث"))
        assertTrue(stability.contains("الفرق=4500.0/ث"))
    }

    private fun logsWith(marker: String) = ShadowLog.getLogs().filter {
        it.tag == "SpeechRatePolicy" &&
            it.msg?.contains(marker) == true
    }
}
