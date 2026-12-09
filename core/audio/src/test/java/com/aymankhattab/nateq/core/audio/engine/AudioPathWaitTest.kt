package com.aymankhattab.nateq.core.audio.engine

import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * حارس بوابة الانتظار الوحيدة في مسار الصوت (بند 10): السقف ثلاث ثوانٍ،
 * والاستيقاظ على الحدث، ورسالة مهلة تحمل اسم المحرك والسبب.
 */
class AudioPathWaitTest {

    @Test
    fun maxWait_neverExceedsThreeSeconds() {
        assertTrue(
            "سقف الانتظار يجب ألا يتجاوز 3 ثوانٍ",
            AudioPathWait.MAX_WAIT_MS <= 3_000L
        )
        assertEquals(3_000L, AudioPathWait.cap(Long.MAX_VALUE))
        assertEquals(1L, AudioPathWait.cap(0L))
        assertEquals(750L, AudioPathWait.cap(750L))
    }

    @Test
    fun awaitSignal_wakesImmediatelyWhenEventCompletes() {
        val latch = CountDownLatch(1)
        latch.countDown()
        val started = System.nanoTime()
        assertTrue(AudioPathWait.awaitSignal(latch))
        val spentMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(
            "الاستيقاظ على حدثٍ مكتمل استغرق $spentMs ms",
            spentMs < 500L
        )
    }

    @Test
    fun awaitSignal_respectsCapWhenNeverSignalled() {
        val started = System.nanoTime()
        assertFalse(AudioPathWait.awaitSignal(CountDownLatch(1), 150L))
        val spentMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(
            "انتظر $spentMs ms فوق السقف المطلوب",
            spentMs < 2_000L
        )
    }

    @Test
    fun awaitTick_returnsTrueAfterPulse() {
        val started = System.nanoTime()
        assertTrue(AudioPathWait.awaitTick(40L))
        val spentMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(
            "النبضة عادت فوراً بلا انتظار: $spentMs ms",
            spentMs >= 20L
        )
    }

    @Test
    fun timeoutMessage_namesEngineAndReason() {
        val message = AudioPathWait.timeoutMessage(
            "com.example.engine",
            "قائمة الأصوات غير جاهزة"
        )
        assertTrue(message.contains("com.example.engine"))
        assertTrue(message.contains("قائمة الأصوات غير جاهزة"))
        assertTrue(message.contains("${AudioPathWait.MAX_WAIT_MS}"))
        assertTrue(
            "المحرك المجهول يجب أن يُصرَّح به",
            AudioPathWait.timeoutMessage("", "سبب").contains("unknown")
        )
    }
}
