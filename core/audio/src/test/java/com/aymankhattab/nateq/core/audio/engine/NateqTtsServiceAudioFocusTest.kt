package com.aymankhattab.nateq.core.audio.engine

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.os.Looper
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.providers.VoiceDescriptor
import com.aymankhattab.nateq.core.audio.providers.VoiceProvider
import com.aymankhattab.nateq.core.common.VisibleEngines
import com.aymankhattab.nateq.core.common.VisibleLanguages
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.engine.PronunciationDictionary
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * بند 14: تركيزُ القراءة في [NateqTtsService] — طلب `AUDIOFOCUS_GAIN`
 * عند بدء التخليق، إعادةُ طلبه بعد فقدانٍ عابر (القراءة أولى من الإعلان)،
 * التخلي عنه عند انتهاء العمل، وتجاهله أثناء المكالمة، والإيقاف عند
 * الفقدان النهائي. لا ContentProvider ولا نبضةَ دورية في أيٍّ منها.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class NateqTtsServiceAudioFocusTest {

    private lateinit var context: Context

    private val audioManager: AudioManager
        get() = context.getSystemService(
            Context.AUDIO_SERVICE
        ) as AudioManager

    private val shadowAudio
        get() = shadowOf(audioManager)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PronunciationDictionary.resetSharedForTests()
        SettingsRepository.resetInstanceForTesting()
        VisibleLanguages.resetForTest()
        VisibleEngines.resetForTest()
    }

    @After
    fun tearDown() {
        NateqTtsService.testSettingsFactory = null
        SettingsRepository.resetInstanceForTesting()
        VisibleLanguages.resetForTest()
        VisibleEngines.resetForTest()
    }

    private class HoldingProvider(
        private val releaseSound: CountDownLatch,
        private val entered: CountDownLatch
    ) : VoiceProvider {
        override val providerId: String = "system"
        override val displayName: String = "System"
        override fun isConfigured(): Boolean = true

        override suspend fun listVoices(
            locale: Locale
        ): List<VoiceDescriptor> = listOf(
            VoiceDescriptor(
                id = "ar-test-voice",
                providerId = providerId,
                displayName = "Test Arabic",
                locale = Locale.forLanguageTag("ar")
            )
        )

        override suspend fun synthesize(
            text: String,
            voice: VoiceDescriptor,
            speechRate: Float,
            pitch: Float,
            volume: Float,
            onFormatInfo: (Int, Int) -> Unit,
            onAudioChunk: (ByteArray, Int) -> Unit,
            enginePackage: String?,
            voiceLocale: Locale?,
            desiredVoiceName: String?,
            category: String?
        ) {
            entered.countDown()
            releaseSound.await(2_000L, TimeUnit.MILLISECONDS)
            onFormatInfo(16_000, 1)
            val pcm = ByteArray(320) { 1 }
            onAudioChunk(pcm, pcm.size)
        }
    }

    private class AsyncTestCallback : SynthesisCallback {
        private val latch = CountDownLatch(1)
        @Volatile var doneCalled = false
        @Volatile var errorCalled = false

        fun awaitFinished(timeoutMs: Long = 5_000L): Boolean =
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)

        override fun getMaxBufferSize(): Int = 4096

        override fun start(sr: Int, fmt: Int, ch: Int): Int =
            TextToSpeech.SUCCESS

        override fun audioAvailable(
            buffer: ByteArray?,
            offset: Int,
            length: Int
        ): Int = TextToSpeech.SUCCESS

        override fun done(): Int {
            doneCalled = true
            latch.countDown()
            return TextToSpeech.SUCCESS
        }

        override fun error() {
            errorCalled = true
            latch.countDown()
        }

        override fun error(errorCode: Int) {
            errorCalled = true
            latch.countDown()
        }

        override fun hasStarted(): Boolean = true

        override fun hasFinished(): Boolean = doneCalled || errorCalled
    }

    private fun buildService(
        provider: VoiceProvider
    ): Pair<
        org.robolectric.android.controller.ServiceController<NateqTtsService>,
        NateqTtsService
        > {
        val repo = SettingsRepository.create(context)
        NateqTtsService.testSettingsFactory = { repo }
        val controller = Robolectric.buildService(NateqTtsService::class.java)
        val service = controller.create().get()
        val fakeCatalog = VoiceCatalog(listOf(provider))
        NateqTtsService::class.java.getDeclaredField("catalog").apply {
            isAccessible = true
            set(service, fakeCatalog)
        }
        NateqTtsService::class.java.getDeclaredField("requestHandler").apply {
            isAccessible = true
            set(service, SynthesisRequestHandler(fakeCatalog, repo))
        }
        shadowOf(Looper.getMainLooper()).idle()
        return controller to service
    }

    private fun invokeOnSynthesizeText(
        service: NateqTtsService,
        text: String,
        callback: SynthesisCallback
    ) {
        val method = NateqTtsService::class.java.getDeclaredMethod(
            "onSynthesizeText",
            SynthesisRequest::class.java,
            SynthesisCallback::class.java
        ).apply { isAccessible = true }
        method.invoke(
            service,
            SynthesisRequest(text, Bundle.EMPTY),
            callback
        )
    }

    /** انتظار شرط بلا نومٍ مصمت: نبضةُ latch قصيرة داخل سقفٍ صريح. */
    private fun awaitCondition(
        timeoutMs: Long = 2_000L,
        condition: () -> Boolean
    ): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            CountDownLatch(1).await(10L, TimeUnit.MILLISECONDS)
        }
        return condition()
    }

    @Test
    fun reader_requestsGainOnStart_andAbandonsWhenDone() {
        val releaseSound = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val provider = HoldingProvider(releaseSound, entered)
        val (controller, service) = buildService(provider)

        try {
            val callback = AsyncTestCallback()
            invokeOnSynthesizeText(service, "نصٌّ للقراءة", callback)

            assertTrue(
                "لم يبدأ التخليق في المهلة",
                entered.await(2_000L, TimeUnit.MILLISECONDS)
            )
            val requested = shadowAudio.getLastAudioFocusRequest()
            assertNotNull("القراءة تطلب التركيز من النظام", requested)
            assertEquals(
                "تركيز القراءة كامل (AUDIOFOCUS_GAIN)",
                AudioManager.AUDIOFOCUS_GAIN,
                requested?.audioFocusRequest?.focusGain
            )
            assertTrue(
                "الخدمة تملك تركيز القراءة",
                service.hasReaderAudioFocusForTesting()
            )

            releaseSound.countDown()
            assertTrue("لم يكتمل النطق", callback.awaitFinished())
            assertTrue(
                "استُدعي abandon للتركيز بعد انتهاء العمل",
                awaitCondition {
                    !service.hasReaderAudioFocusForTesting() &&
                        shadowAudio.getLastAbandonedAudioFocusRequest() != null
                }
            )
            assertNotNull(
                "سُجّل طلب التخلي عن التركيز",
                shadowAudio.getLastAbandonedAudioFocusRequest()
            )
        } finally {
            releaseSound.countDown()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun reader_reacquiresGainAfterTransientLoss() {
        val releaseSound = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val provider = HoldingProvider(releaseSound, entered)
        val (controller, service) = buildService(provider)

        try {
            val callback = AsyncTestCallback()
            invokeOnSynthesizeText(service, "نصٌّ طويل أثناء الإعلان", callback)
            assertTrue(entered.await(2_000L, TimeUnit.MILLISECONDS))
            assertTrue(service.hasReaderAudioFocusForTesting())

            // إعلاننا أخذ التركيز مؤقتاً (خفض) — القراءة تعيد طلب GAIN.
            service.onReaderFocusChangeForTesting(
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
            )
            assertTrue(
                "فُقد التركيز لحظياً",
                !service.hasReaderAudioFocusForTesting()
            )
            assertTrue(
                "القراءة استعادت التركيز بعد المهلة الوجيزة",
                awaitCondition(3_000L) {
                    service.hasReaderAudioFocusForTesting()
                }
            )

            releaseSound.countDown()
            assertTrue(callback.awaitFinished())
        } finally {
            releaseSound.countDown()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun reader_ignoresFocusRequestDuringCall() {
        val releaseSound = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val provider = HoldingProvider(releaseSound, entered)
        val (controller, service) = buildService(provider)

        try {
            audioManager.mode = AudioManager.MODE_IN_CALL
            val callback = AsyncTestCallback()
            invokeOnSynthesizeText(service, "نصٌّ أثناء مكالمة", callback)
            assertTrue(entered.await(2_000L, TimeUnit.MILLISECONDS))

            assertNull(
                "لا طلبَ تركيزٍ أثناء المكالمة حمايةً لصوتها",
                shadowAudio.getLastAudioFocusRequest()
            )
            assertTrue(
                "لا تملك القراءة تركيزاً في المكالمة",
                !service.hasReaderAudioFocusForTesting()
            )

            releaseSound.countDown()
            assertTrue(callback.awaitFinished())
        } finally {
            releaseSound.countDown()
            audioManager.mode = AudioManager.MODE_NORMAL
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun reader_stopsWhenFocusLostPermanently() {
        val releaseSound = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val provider = HoldingProvider(releaseSound, entered)
        val (controller, service) = buildService(provider)

        try {
            val callback = AsyncTestCallback()
            invokeOnSynthesizeText(service, "نصٌّ سيُقطع", callback)
            assertTrue(entered.await(2_000L, TimeUnit.MILLISECONDS))
            val generationBefore =
                service.getRequestGenerationForTesting().get()

            service.onReaderFocusChangeForTesting(
                AudioManager.AUDIOFOCUS_LOSS
            )
            assertTrue(
                "الفقدان النهائي يبطل الطلب الجاري",
                service.getRequestGenerationForTesting().get() >
                    generationBefore
            )
            assertTrue(
                "الفقدان النهائي يحرّر التركيز",
                !service.hasReaderAudioFocusForTesting()
            )

            releaseSound.countDown()
            assertTrue(
                "انتهى التخليق بعد الفقدان",
                awaitCondition(3_000L) {
                    service.getActiveJobForTesting() == null
                }
            )
        } finally {
            releaseSound.countDown()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
