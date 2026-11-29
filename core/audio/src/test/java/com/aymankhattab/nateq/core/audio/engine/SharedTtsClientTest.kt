package com.aymankhattab.nateq.core.audio.engine

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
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
}
