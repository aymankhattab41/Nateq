package com.aymankhattab.nateq.core.audio.engine

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** حارس عميل TTS المشترك: مثيل واحد لكل محرك، وإغلاق عند آخر مرجع. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SharedTtsClientTest {

    private val acquired = mutableListOf<TextToSpeech>()
    private var baseline = 0

    @Before
    fun setUp() {
        baseline = SharedTtsClient.activeInstanceCount
    }

    private fun acquire(
        context: Context,
        engine: String? = null
    ): TextToSpeech = SharedTtsClient.acquire(context, engine).also {
        acquired += it
    }

    @After
    fun tearDown() {
        for (tts in acquired) SharedTtsClient.release(tts)
        acquired.clear()
    }

    @Test
    fun sameEngineReturnsSameInstanceUntilLastReferenceReleased() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val key = "engine.same.${System.nanoTime()}"
        val first = acquire(context, key)
        val second = acquire(context, key)
        assertSame(first, second)
        assertEquals(baseline + 1, SharedTtsClient.activeInstanceCount)

        SharedTtsClient.release(first)
        acquired.remove(first)
        assertEquals(
            "المرجع الثاني ما زال حياً",
            baseline + 1,
            SharedTtsClient.activeInstanceCount
        )
        SharedTtsClient.release(second)
        acquired.remove(second)
        assertEquals(baseline, SharedTtsClient.activeInstanceCount)

        val after = acquire(context, key)
        assertNotSame(first, after)
    }

    @Test
    fun defaultEngineAndNamedEngineUseSeparateInstances() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val default = acquire(context)
        val named = acquire(context, "engine.other.${System.nanoTime()}")
        assertNotSame(default, named)
    }

    @Test
    fun twoPathsSameEngineAndLanguageShareOneClientAndReleaseOnClose() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val engine = "engine.paths.${System.nanoTime()}"
        val createdBefore = SharedTtsClient.createdSinceBootCount
        val reusedBefore = SharedTtsClient.reuseCount

        // المسار أول: استحواذ بنمط الإعلانات مع مستمع تهيئة.
        val first = SharedTtsClient.acquire(context, engine) { _ -> }
            .also { acquired += it }
        setLanguage(first, "ar")

        // المسار ثانٍ: استحواذ بنمط مزوّد النظام للمحرك واللغة نفسيهما.
        val second = SharedTtsClient.acquire(context, engine)
            .also { acquired += it }
        setLanguage(second, "ar")

        assertSame("المساران لا يُنشئان عميلين", first, second)
        assertEquals(baseline + 1, SharedTtsClient.activeInstanceCount)
        assertEquals(
            createdBefore + 1,
            SharedTtsClient.createdSinceBootCount
        )
        assertEquals(reusedBefore + 1, SharedTtsClient.reuseCount)

        // إغلاق مسار لا يُغلق العميل ما دام المسار الآخر مستخدماً.
        SharedTtsClient.release(first)
        acquired.remove(first)
        assertEquals(baseline + 1, SharedTtsClient.activeInstanceCount)

        // آخر مرجع يُحرِّر العميل فعلياً.
        SharedTtsClient.release(second)
        acquired.remove(second)
        assertEquals(baseline, SharedTtsClient.activeInstanceCount)
    }

    @Test
    fun invalidateForRebindKeepsOldInstanceUntilItsReferenceReleased() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val engine = "engine.rebind.${System.nanoTime()}"
        val old = acquire(context, engine)
        SharedTtsClient.invalidate(engine)
        val fresh = acquire(context, engine)
        assertNotSame("إعادة الربط تحتاج مثيلاً جديداً", old, fresh)
        assertEquals(baseline + 2, SharedTtsClient.activeInstanceCount)

        SharedTtsClient.release(old)
        acquired.remove(old)
        assertEquals(baseline + 1, SharedTtsClient.activeInstanceCount)
        SharedTtsClient.release(fresh)
        acquired.remove(fresh)
        assertEquals(baseline, SharedTtsClient.activeInstanceCount)
    }

    @Test
    fun diagnosticSummaryIncludesLiveCreatedAndReusedCounters() {
        val summary = SharedTtsClient.diagnosticSummary()
        assertTrue(summary.contains("active="))
        assertTrue(summary.contains("created="))
        assertTrue(summary.contains("reused="))
    }

    private fun setLanguage(tts: TextToSpeech, tag: String) {
        runCatching { tts.language = Locale.forLanguageTag(tag) }
    }
}
