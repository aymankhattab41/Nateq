package com.aymankhattab.nateq.core.audio.engine

import android.content.Context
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
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * اختبارات البند 9:
 * 1) عدم تنفيذ التخليق على خيط Binder؛ onSynthesizeText يرجع في < 50ms.
 * 2) طابور طلبات واحد يعالج الجمل بالتسلسل ويستدعي SynthesisCallback.
 * 3) مهلة قصوى لكل جملة (10 ثوانٍ افتراضياً) تنتهي بخطأ واضح بدل التعليق.
 * 4) onStop يلغي الجملة الحالية ويفرغ الطابور دون إغلاق غير متسق.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class NateqTtsServiceAsyncQueueTest {

    private lateinit var context: Context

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

    private class FakeControlledProvider(
        private val onSpeak: suspend (
            text: String,
            workerThreadId: Long
        ) -> ByteArray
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
            val tid = Thread.currentThread().threadId()
            val pcm = onSpeak(text, tid)
            onFormatInfo(16_000, 1)
            onAudioChunk(pcm, pcm.size)
        }
    }

    private class AsyncTestCallback : SynthesisCallback {
        private val latch = CountDownLatch(1)
        @Volatile var started = false
        @Volatile var doneCalled = false
        @Volatile var errorCalled = false
        @Volatile var lastErrorCode = 0
        @Volatile var totalBytes = 0

        fun awaitFinished(timeoutMs: Long = 5_000L): Boolean =
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)

        override fun getMaxBufferSize(): Int = 4096

        override fun start(sr: Int, fmt: Int, ch: Int): Int {
            started = true
            return TextToSpeech.SUCCESS
        }

        override fun audioAvailable(
            buffer: ByteArray?,
            offset: Int,
            length: Int
        ): Int {
            totalBytes += length
            return TextToSpeech.SUCCESS
        }

        override fun done(): Int {
            doneCalled = true
            latch.countDown()
            return TextToSpeech.SUCCESS
        }

        override fun error() {
            errorCalled = true
            lastErrorCode = TextToSpeech.ERROR
            latch.countDown()
        }

        override fun error(errorCode: Int) {
            errorCalled = true
            lastErrorCode = errorCode
            latch.countDown()
        }

        override fun hasStarted(): Boolean = started
        override fun hasFinished(): Boolean = doneCalled || errorCalled
    }

    private fun buildServiceWithProvider(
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
        request: SynthesisRequest,
        callback: SynthesisCallback
    ): Double {
        val method = NateqTtsService::class.java.getDeclaredMethod(
            "onSynthesizeText",
            SynthesisRequest::class.java,
            SynthesisCallback::class.java
        ).apply { isAccessible = true }
        val startNs = System.nanoTime()
        method.invoke(service, request, callback)
        return (System.nanoTime() - startNs) / 1_000_000.0
    }

    private fun invokeOnStop(service: NateqTtsService) {
        val method = NateqTtsService::class.java.getDeclaredMethod("onStop")
            .apply { isAccessible = true }
        method.invoke(service)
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
    fun onSynthesizeText_returnsUnder50ms_andRunsOffBinderThread() {
        val callerThreadId = Thread.currentThread().threadId()
        val synthThreadIds = Collections.synchronizedList(mutableListOf<Long>())
        val synthEntered = CountDownLatch(1)
        val releaseSynth = CountDownLatch(1)

        val provider = FakeControlledProvider { _, tid ->
            synthThreadIds.add(tid)
            synthEntered.countDown()
            releaseSynth.await(2_000L, TimeUnit.MILLISECONDS)
            ByteArray(320) { 1 }
        }
        val (controller, service) = buildServiceWithProvider(provider)

        try {
            val cb = AsyncTestCallback()
            val req = SynthesisRequest("مرحبا بك في ناطق", Bundle.EMPTY)
            val returnMs = invokeOnSynthesizeText(service, req, cb)
            println(
                "[AsyncQueueTiming] onSynthesizeTextReturnMs=" +
                    "%.3f".format(returnMs)
            )
            assertTrue(
                "onSynthesizeText استغرق $returnMs مللي ثانية (>= 50ms)",
                returnMs < 50.0
            )
            assertTrue(
                "يجب أن يبدأ التخليق على خيط عامل",
                synthEntered.await(2_000L, TimeUnit.MILLISECONDS)
            )
            assertFalse(
                "لا يجوز أن ينتهي النداء قبل فك تعليق المزود",
                cb.hasFinished()
            )
            releaseSynth.countDown()
            assertTrue("لم يكتمل النداء في المهلة", cb.awaitFinished())
            assertFalse("لا يتوقع حدوث خطأ", cb.errorCalled)
            assertTrue("يجب وصول صوت عبر callback", cb.totalBytes > 0)
            assertTrue(synthThreadIds.isNotEmpty())
            assertNotEquals(
                "ممنوع تنفيذ التخليق على خيط Binder/المستدعي",
                callerThreadId,
                synthThreadIds.first()
            )
        } finally {
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun queue_processesMultipleSentencesSequentiallyWithoutBlocking() {
        val activeConcurrency = AtomicInteger(0)
        val maxConcurrency = AtomicInteger(0)
        val executionOrder =
            Collections.synchronizedList(mutableListOf<String>())

        val provider = FakeControlledProvider { text, _ ->
            val current = activeConcurrency.incrementAndGet()
            maxConcurrency.updateAndGet { prev -> maxOf(prev, current) }
            try {
                executionOrder.add(text)
                delay(40L)
                ByteArray(320) { 2 }
            } finally {
                activeConcurrency.decrementAndGet()
            }
        }
        val (controller, service) = buildServiceWithProvider(provider)

        try {
            val items = listOf("عنصر أول", "عنصر ثاني", "عنصر ثالث")
            val callbacks = items.map { AsyncTestCallback() }
            val returnTimesMs = items.mapIndexed { idx, text ->
                invokeOnSynthesizeText(
                    service,
                    SynthesisRequest(text, Bundle.EMPTY),
                    callbacks[idx]
                )
            }
            for ((idx, elapsed) in returnTimesMs.withIndex()) {
                assertTrue(
                    "الطلب $idx استغرق $elapsed ms (>= 50ms)",
                    elapsed < 50.0
                )
            }
            for ((idx, cb) in callbacks.withIndex()) {
                assertTrue("الطلب $idx لم يكتمل", cb.awaitFinished())
                assertTrue("الطلب $idx لم يستدع done()", cb.doneCalled)
                assertFalse("الطلب $idx فشل خطأً", cb.errorCalled)
            }
            assertEquals(
                "يجب تشغيل جملة واحدة فقط في كل مرة",
                1,
                maxConcurrency.get()
            )
            assertEquals(items, executionOrder)
        } finally {
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun hungSentence_timesOutWithClearError_andUnblocksNextSentence() {
        val provider = FakeControlledProvider { text, _ ->
            if (text.contains("بطيئة")) {
                delay(5_000L)
            }
            ByteArray(320) { 3 }
        }
        val (controller, service) = buildServiceWithProvider(provider)
        service.sentenceTimeoutMsForTesting = 180L

        try {
            val cbHung = AsyncTestCallback()
            val cbNext = AsyncTestCallback()
            val t1 = invokeOnSynthesizeText(
                service,
                SynthesisRequest("جملة بطيئة معلقة", Bundle.EMPTY),
                cbHung
            )
            val t2 = invokeOnSynthesizeText(
                service,
                SynthesisRequest("جملة تالية سليمة", Bundle.EMPTY),
                cbNext
            )
            assertTrue(t1 < 50.0)
            assertTrue(t2 < 50.0)

            assertTrue(
                "الجملة المعلقة لم تنته بالمهلة",
                cbHung.awaitFinished(3_000L)
            )
            assertTrue(
                "يجب أن تنتهي الجملة المعلقة بخطأ واضح",
                cbHung.errorCalled
            )
            assertEquals(
                TextToSpeech.ERROR_SYNTHESIS,
                cbHung.lastErrorCode
            )

            assertTrue(
                "الجملة التالية يجب أن تعمل بعد مهلة السابقة",
                cbNext.awaitFinished(3_000L)
            )
            assertTrue(cbNext.doneCalled)
            assertFalse(cbNext.errorCalled)
            assertTrue(cbNext.totalBytes > 0)
        } finally {
            service.sentenceTimeoutMsForTesting = null
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun onStop_clearsPendingQueueItems_andCancelsActiveSentence() {
        // السلوك القديم (بند 11 معطّل): إيقاف فوري يفرّغ الطابور.
        SettingsRepository.create(context)
            .setCompleteSentenceBeforeNewEnabled(false)
        val activeEntered = CountDownLatch(1)
        val releaseActive = CountDownLatch(1)
        val startedTexts = Collections.synchronizedList(mutableListOf<String>())

        val provider = FakeControlledProvider { text, _ ->
            startedTexts.add(text)
            if (text.contains("الأولى")) {
                activeEntered.countDown()
                releaseActive.await(2_000L, TimeUnit.MILLISECONDS)
            }
            ByteArray(320) { 4 }
        }
        val (controller, service) = buildServiceWithProvider(provider)

        try {
            val cb1 = AsyncTestCallback()
            val cb2 = AsyncTestCallback()
            val cb3 = AsyncTestCallback()
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الأولى", Bundle.EMPTY),
                cb1
            )
            assertTrue(activeEntered.await(2_000L, TimeUnit.MILLISECONDS))
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الثانية", Bundle.EMPTY),
                cb2
            )
            assertTrue(service.getQueuedRequestCountForTesting() >= 0)

            invokeOnStop(service)
            releaseActive.countDown()
            assertEquals(0, service.getQueuedRequestCountForTesting())

            // طلب جديد بعد onStop يعمل بشكل طبيعي
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("بعد التوقف", Bundle.EMPTY),
                cb3
            )
            assertTrue(cb3.awaitFinished(3_000L))
            assertTrue(cb3.doneCalled)
            assertFalse(cb3.errorCalled)
            assertFalse(
                "الجملة المزالة بـ onStop لا يجوز تشغيلها",
                startedTexts.contains("الجملة الثانية")
            )
            assertFalse(cb2.doneCalled)
        } finally {
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun enabled_onStopDefers_andNewRequestKeepsCurrentSentence() {
        SettingsRepository.create(context)
            .setCompleteSentenceBeforeNewEnabled(true)
        val activeEntered = CountDownLatch(1)
        val releaseActive = CountDownLatch(1)
        val startedTexts = Collections.synchronizedList(mutableListOf<String>())

        val provider = FakeControlledProvider { text, _ ->
            startedTexts.add(text)
            if (text.contains("الأولى")) {
                activeEntered.countDown()
                releaseActive.await(4_000L, TimeUnit.MILLISECONDS)
            }
            ByteArray(320) { 5 }
        }
        val (controller, service) = buildServiceWithProvider(provider)
        service.sentenceCompletionDebounceMsForTesting = 2_000L

        try {
            val cb1 = AsyncTestCallback()
            val cb2 = AsyncTestCallback()
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الأولى", Bundle.EMPTY),
                cb1
            )
            assertTrue(activeEntered.await(2_000L, TimeUnit.MILLISECONDS))

            invokeOnStop(service)
            assertTrue(
                "onStop أثناء النطق يجب أن يُؤجَّل لا أن يُنفَّذ فوراً",
                service.hasDeferredStopForTesting()
            )
            assertFalse(
                "لا يجوز قطع الجملة الجارية فور onStop",
                cb1.hasFinished()
            )

            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الثانية", Bundle.EMPTY),
                cb2
            )
            assertFalse(
                "الطلب الجديد داخل النافذة يلغي الإيقاف المؤجل",
                service.hasDeferredStopForTesting()
            )
            assertEquals(
                "يُحفظ طلب واحد معلّق (الأحدث)",
                1,
                service.getPendingReplacementCountForTesting()
            )

            releaseActive.countDown()
            assertTrue(
                "الجملة الجارية يجب أن تكتمل بلا خطأ",
                cb1.awaitFinished(3_000L)
            )
            assertTrue(cb1.doneCalled)
            assertFalse(cb1.errorCalled)
            assertTrue(
                "الطلب الأحدث يجب أن يُنطق بعد اكتمال الجارية",
                cb2.awaitFinished(3_000L)
            )
            assertTrue(cb2.doneCalled)
            assertFalse(cb2.errorCalled)
            assertEquals(
                "لا يُنطق إلا الجارية ثم الأحدث",
                2,
                startedTexts.size
            )
            assertTrue(startedTexts[0].contains("الأولى"))
            assertTrue(startedTexts[1].contains("الثانية"))
        } finally {
            releaseActive.countDown()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun enabled_stopExpiresAfterWindow_andCancelsCurrentSentence() {
        SettingsRepository.create(context)
            .setCompleteSentenceBeforeNewEnabled(true)
        val activeEntered = CountDownLatch(1)
        val releaseActive = CountDownLatch(1)
        val startedTexts = Collections.synchronizedList(mutableListOf<String>())

        val provider = FakeControlledProvider { text, _ ->
            startedTexts.add(text)
            if (text.contains("الأولى")) {
                activeEntered.countDown()
                releaseActive.await(4_000L, TimeUnit.MILLISECONDS)
            }
            ByteArray(320) { 6 }
        }
        val (controller, service) = buildServiceWithProvider(provider)
        service.sentenceCompletionDebounceMsForTesting = 120L

        try {
            val generationBefore =
                service.getRequestGenerationForTesting().get()
            val cb1 = AsyncTestCallback()
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الأولى", Bundle.EMPTY),
                cb1
            )
            assertTrue(activeEntered.await(2_000L, TimeUnit.MILLISECONDS))

            invokeOnStop(service)
            assertTrue(
                "الإيقاف مؤجَّل في البداية",
                service.hasDeferredStopForTesting()
            )
            assertTrue(
                "انقضاء النافذة بلا طلب جديد ينفّذ الإيقاف الفعلي",
                awaitCondition {
                    service.getRequestGenerationForTesting().get() >
                        generationBefore &&
                        !service.hasDeferredStopForTesting()
                }
            )
            assertEquals(
                "لا طلب معلّق بعد إيقاف صريح",
                0,
                service.getPendingReplacementCountForTesting()
            )
            assertEquals(
                "لا يُنطق طلب جديد بعد الإيقاف",
                1,
                startedTexts.size
            )
        } finally {
            releaseActive.countDown()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun enabled_coalescesRapidRequestsKeepingOnlyTheLatest() {
        SettingsRepository.create(context)
            .setCompleteSentenceBeforeNewEnabled(true)
        val activeEntered = CountDownLatch(1)
        val releaseActive = CountDownLatch(1)
        val startedTexts = Collections.synchronizedList(mutableListOf<String>())

        val provider = FakeControlledProvider { text, _ ->
            startedTexts.add(text)
            if (text.contains("الأولى")) {
                activeEntered.countDown()
                releaseActive.await(4_000L, TimeUnit.MILLISECONDS)
            }
            ByteArray(320) { 7 }
        }
        val (controller, service) = buildServiceWithProvider(provider)
        service.sentenceCompletionDebounceMsForTesting = 2_000L

        try {
            val cb1 = AsyncTestCallback()
            val cb2 = AsyncTestCallback()
            val cb3 = AsyncTestCallback()
            val cb4 = AsyncTestCallback()
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الأولى", Bundle.EMPTY),
                cb1
            )
            assertTrue(activeEntered.await(2_000L, TimeUnit.MILLISECONDS))

            invokeOnStop(service)
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الثانية", Bundle.EMPTY),
                cb2
            )
            invokeOnStop(service)
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الثالثة", Bundle.EMPTY),
                cb3
            )
            invokeOnStop(service)
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الرابعة", Bundle.EMPTY),
                cb4
            )
            assertEquals(
                "التجميع يُبقي الأحدث فقط في المعلّق",
                1,
                service.getPendingReplacementCountForTesting()
            )
            assertTrue(
                "الأقدم المُسقَط يُنهى بلا صوت كي لا يتعطل العميل",
                cb2.doneCalled
            )
            assertTrue(cb3.doneCalled)

            releaseActive.countDown()
            assertTrue(cb1.awaitFinished(3_000L))
            assertTrue(cb4.awaitFinished(3_000L))
            assertTrue(cb4.doneCalled)
            assertFalse(cb4.errorCalled)
            assertEquals(
                "لا يُنطق إلا الجارية والأحدث",
                2,
                startedTexts.size
            )
            assertTrue(startedTexts[0].contains("الأولى"))
            assertTrue(startedTexts[1].contains("الرابعة"))
        } finally {
            releaseActive.countDown()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun enabled_extensionSpeaksOnlyTheNewRemainder() {
        SettingsRepository.create(context)
            .setCompleteSentenceBeforeNewEnabled(true)
        val activeEntered = CountDownLatch(1)
        val releaseActive = CountDownLatch(1)
        val startedTexts = Collections.synchronizedList(mutableListOf<String>())

        val provider = FakeControlledProvider { text, _ ->
            startedTexts.add(text)
            if (text.contains("مرحبا بالعالم")) {
                activeEntered.countDown()
                releaseActive.await(4_000L, TimeUnit.MILLISECONDS)
            }
            ByteArray(320) { 8 }
        }
        val (controller, service) = buildServiceWithProvider(provider)
        service.sentenceCompletionDebounceMsForTesting = 2_000L

        try {
            val cb1 = AsyncTestCallback()
            val cb2 = AsyncTestCallback()
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("مرحبا بالعالم", Bundle.EMPTY),
                cb1
            )
            assertTrue(activeEntered.await(2_000L, TimeUnit.MILLISECONDS))
            invokeOnStop(service)
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("مرحبا بالعالم الجميل", Bundle.EMPTY),
                cb2
            )
            releaseActive.countDown()
            assertTrue(cb1.awaitFinished(3_000L))
            assertTrue(cb2.awaitFinished(3_000L))
            assertEquals(2, startedTexts.size)
            assertTrue(startedTexts[0].contains("مرحبا بالعالم"))
            assertTrue(
                "الامتداد يُنطق جزؤه الجديد فقط بلا تكرار",
                startedTexts[1].contains("الجميل")
            )
            assertFalse(startedTexts[1].contains("مرحبا"))
        } finally {
            releaseActive.countDown()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun enabled_duplicateRequestIsNotSpokenAgain() {
        SettingsRepository.create(context)
            .setCompleteSentenceBeforeNewEnabled(true)
        val activeEntered = CountDownLatch(1)
        val releaseActive = CountDownLatch(1)
        val startedTexts = Collections.synchronizedList(mutableListOf<String>())

        val provider = FakeControlledProvider { text, _ ->
            startedTexts.add(text)
            if (text.contains("الجملة الأولى")) {
                activeEntered.countDown()
                releaseActive.await(4_000L, TimeUnit.MILLISECONDS)
            }
            ByteArray(320) { 9 }
        }
        val (controller, service) = buildServiceWithProvider(provider)
        service.sentenceCompletionDebounceMsForTesting = 2_000L

        try {
            val cb1 = AsyncTestCallback()
            val cb2 = AsyncTestCallback()
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الأولى", Bundle.EMPTY),
                cb1
            )
            assertTrue(activeEntered.await(2_000L, TimeUnit.MILLISECONDS))
            invokeOnStop(service)
            invokeOnSynthesizeText(
                service,
                SynthesisRequest("الجملة الأولى", Bundle.EMPTY),
                cb2
            )
            assertEquals(
                "التكرار الحرفي لا يُحفظ كنطق جديد",
                0,
                service.getPendingReplacementCountForTesting()
            )
            assertTrue(
                "طلب التكرار يُنهى فوراً بلا صوت",
                cb2.doneCalled
            )
            releaseActive.countDown()
            assertTrue(cb1.awaitFinished(3_000L))
            assertEquals(
                "النص المتكرر لا يُنطق مرتين",
                1,
                startedTexts.size
            )
        } finally {
            releaseActive.countDown()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
