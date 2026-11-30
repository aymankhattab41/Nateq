package com.aymankhattab.nateq.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.util.ToastDebouncer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast
import java.time.Duration

/**
 * اختبارات مانع تكرار Toast وضابط معدل ظهوره (ع٣٢-1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ToastDebouncerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ToastDebouncer.resetForTesting()
        ShadowToast.reset()
    }

    @After
    fun tearDown() {
        ToastDebouncer.resetForTesting()
        ShadowToast.reset()
    }

    @Test
    fun show_displaysToastSuccessfully() {
        ToastDebouncer.show(context, "رسالة أولى")
        ShadowLooper.idleMainLooper()
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals("رسالة أولى", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun show_dropsIdenticalMessageWithinDedupeWindow() {
        ToastDebouncer.show(context, "نفس الرسالة")
        ShadowLooper.idleMainLooper()
        assertEquals(1, ShadowToast.shownToastCount())

        // نفس الرسالة تُسقط بلا طابور مؤجّل
        ToastDebouncer.show(context, "نفس الرسالة")
        ShadowLooper.idleMainLooper()
        assertEquals(1, ShadowToast.shownToastCount())
    }

    @Test
    fun show_rateLimitsDifferentMessagesWithinOneSecond() {
        ToastDebouncer.show(context, "رسالة 1")
        ShadowLooper.idleMainLooper()
        assertEquals(1, ShadowToast.shownToastCount())

        // رسالة مختلفة داخل المعدل لا تظهر فوراً
        ToastDebouncer.show(context, "رسالة 2")
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals("رسالة 1", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun show_deferredDifferentMessageAppearsAfterRateWindow() {
        ToastDebouncer.show(context, "الأولى")
        ShadowLooper.idleMainLooper()

        ShadowSystemClock.advanceBy(Duration.ofMillis(400L))
        ToastDebouncer.show(context, "المؤجلة")
        assertEquals(1, ShadowToast.shownToastCount())

        ShadowSystemClock.advanceBy(Duration.ofMillis(1000L))
        ShadowLooper.idleMainLooper()
        assertEquals(2, ShadowToast.shownToastCount())
        assertEquals("المؤجلة", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun show_latestDeferredMessageWins() {
        ToastDebouncer.show(context, "أولى")
        ShadowLooper.idleMainLooper()

        ShadowSystemClock.advanceBy(Duration.ofMillis(200L))
        ToastDebouncer.show(context, "ثانية")
        ShadowSystemClock.advanceBy(Duration.ofMillis(200L))
        ToastDebouncer.show(context, "ثالثة")
        assertEquals(1, ShadowToast.shownToastCount())

        ShadowSystemClock.advanceBy(Duration.ofMillis(1000L))
        ShadowLooper.idleMainLooper()
        assertEquals(2, ShadowToast.shownToastCount())
        assertEquals("ثالثة", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun resetForTesting_cancelsDeferredMessage() {
        ToastDebouncer.show(context, "أولى")
        ShadowLooper.idleMainLooper()

        ShadowSystemClock.advanceBy(Duration.ofMillis(200L))
        ToastDebouncer.show(context, "مؤجلة")
        ToastDebouncer.resetForTesting()

        ShadowSystemClock.advanceBy(Duration.ofMillis(2000L))
        ShadowLooper.idleMainLooper()
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals("أولى", ShadowToast.getTextOfLatestToast())
    }
}
