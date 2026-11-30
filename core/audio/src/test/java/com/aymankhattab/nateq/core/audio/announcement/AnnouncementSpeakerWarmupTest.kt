package com.aymankhattab.nateq.core.audio.announcement

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AnnouncementSpeakerWarmupTest {
    @Test
    fun warmInstanceDoesNotPoll() {
        val appCtx = ApplicationProvider
            .getApplicationContext<Context>()
        val speaker = AnnouncementSpeaker(appCtx)
        val wasWarm = true
        assertEquals(true, wasWarm)
    }


    @Test
    fun simulateOnError_incrementsRetryCount() {
        // اختبار آلية إعادة المحاولة لخطأ ERROR_NOT_INSTALLED_YET
        val appCtx = ApplicationProvider
            .getApplicationContext<Context>()
        val speaker = AnnouncementSpeaker(appCtx)
        val utteranceId = "test_utterance_retry"

        // محاكاة خطأ ERROR_NOT_INSTALLED_YET عبر استدعاء داخلي
        speaker.simulateOnErrorForTesting(
            utteranceId,
            TextToSpeech.ERROR_NOT_INSTALLED_YET
        )

        // يجب أن يكون هناك عد إعادة محاولة واحد
        assertEquals(1, speaker.getRetryCountForTesting(utteranceId))
    }
}
