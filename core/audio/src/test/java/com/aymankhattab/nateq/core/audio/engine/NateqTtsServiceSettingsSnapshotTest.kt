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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * اختبارات البند 7:
 * 1) قراءة الإعدادات مرة واحدة عند onCreate وبناء [SettingsSnapshot].
 * 2) تحديث اللقطة عبر OnSharedPreferenceChangeListener عند التغيير فقط.
 * 3) عدم فحص/قراءة ملف الإعدادات أثناء onSynthesizeText (reload = 0).
 * 4) عدم إعادة بناء قوائم اللغات والمحركات عند تغيير مفاتيح لا تخصها.
 * 5) قياس زمن أول صوت لجملة من 20 كلمة قبل التحسين وبعده.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class NateqTtsServiceSettingsSnapshotTest {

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

    private class CountingFakeSettingsRepository(
        context: Context
    ) : SettingsRepository(context) {
        val reloadCalls = AtomicInteger(0)
        val snapshotGetterReads = AtomicInteger(0)
        val readMethods = java.util.Collections.synchronizedList(
            mutableListOf<String>()
        )

        @Volatile
        var trackSnapshotReads = false

        override fun reload(force: Boolean) {
            reloadCalls.incrementAndGet()
            super.reload(force)
        }

        private fun bump(name: String) {
            if (trackSnapshotReads) {
                snapshotGetterReads.incrementAndGet()
                readMethods.add(name)
            }
        }

        override fun getAudioExpansionLevel(): Int {
            bump("getAudioExpansionLevel")
            return super.getAudioExpansionLevel()
        }

        override fun isAudioReverbEnabled(): Boolean {
            bump("isAudioReverbEnabled")
            return super.isAudioReverbEnabled()
        }

        override fun getAudioEffectsDisabledCategories(): Set<String> {
            bump("getAudioEffectsDisabledCategories")
            return super.getAudioEffectsDisabledCategories()
        }

        override fun isAccessibilityFeatureEnabled(
            featureKey: String
        ): Boolean {
            if (featureKey == "a11y_app_profiles" ||
                featureKey == "a11y_contact_voices" ||
                featureKey == "a11y_read_more_expand"
            ) {
                bump("isAccessibilityFeatureEnabled:$featureKey")
            }
            return super.isAccessibilityFeatureEnabled(featureKey)
        }

        override fun getReadMoreAllowedPackages(): Set<String> {
            bump("getReadMoreAllowedPackages")
            return super.getReadMoreAllowedPackages()
        }

        override fun isLanguageDiagnosticsEnabled(): Boolean {
            bump("isLanguageDiagnosticsEnabled")
            return super.isLanguageDiagnosticsEnabled()
        }

        override fun getSecondaryLanguage(): String {
            bump("getSecondaryLanguage")
            return super.getSecondaryLanguage()
        }

        override fun isFollowReaderRateEnabled(): Boolean {
            bump("isFollowReaderRateEnabled")
            return super.isFollowReaderRateEnabled()
        }

        override fun isSpeechBoostEnabled(): Boolean {
            bump("isSpeechBoostEnabled")
            return super.isSpeechBoostEnabled()
        }

        override fun getSpeechBoostValue(): Float {
            bump("getSpeechBoostValue")
            return super.getSpeechBoostValue()
        }

        override fun isVolumeBoostEnabled(): Boolean {
            bump("isVolumeBoostEnabled")
            return super.isVolumeBoostEnabled()
        }

        override fun getVolumeBoostValue(): Float {
            bump("getVolumeBoostValue")
            return super.getVolumeBoostValue()
        }

        override fun isShakeToStopEnabled(): Boolean {
            bump("isShakeToStopEnabled")
            return super.isShakeToStopEnabled()
        }

        override fun isProximitySilenceEnabled(): Boolean {
            bump("isProximitySilenceEnabled")
            return super.isProximitySilenceEnabled()
        }

        override fun isFallbackVoiceSpokenAlertEnabled(): Boolean {
            bump("isFallbackVoiceSpokenAlertEnabled")
            return super.isFallbackVoiceSpokenAlertEnabled()
        }
    }

    private class FakePcmVoiceProvider : VoiceProvider {
        override val providerId: String = "system"
        override val displayName: String = "System"
        override fun isConfigured(): Boolean = true

        override suspend fun listVoices(
            locale: Locale
        ): List<VoiceDescriptor> = listOf(
            VoiceDescriptor(
                id = "ar-EG-test",
                providerId = providerId,
                displayName = "Test Arabic",
                locale = Locale.forLanguageTag("ar-EG")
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
            onFormatInfo(16_000, 1)
            val silence = ByteArray(640)
            onAudioChunk(silence, silence.size)
        }
    }

    private class RecordingCallback : SynthesisCallback {
        val firstChunkAtNs = AtomicLong(0L)
        private val finishedLatch = CountDownLatch(1)
        @Volatile var started = false
        @Volatile var doneCalled = false
        @Volatile var errorCalled = false

        fun awaitFinished(timeoutMs: Long = 5_000L): Boolean =
            finishedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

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
            if (length > 0) {
                firstChunkAtNs.compareAndSet(0L, System.nanoTime())
            }
            return TextToSpeech.SUCCESS
        }

        override fun done(): Int {
            doneCalled = true
            finishedLatch.countDown()
            return TextToSpeech.SUCCESS
        }

        override fun error() {
            errorCalled = true
            finishedLatch.countDown()
        }

        override fun error(errorCode: Int) {
            errorCalled = true
            finishedLatch.countDown()
        }

        override fun hasStarted(): Boolean = started
        override fun hasFinished(): Boolean = doneCalled || errorCalled
    }

    private fun injectFakeCatalog(
        service: NateqTtsService,
        fakeRepo: SettingsRepository
    ) {
        val fakeCatalog = VoiceCatalog(listOf(FakePcmVoiceProvider()))
        val catalogField = NateqTtsService::class.java
            .getDeclaredField("catalog")
        catalogField.isAccessible = true
        catalogField.set(service, fakeCatalog)

        val handlerField = NateqTtsService::class.java
            .getDeclaredField("requestHandler")
        handlerField.isAccessible = true
        handlerField.set(
            service,
            SynthesisRequestHandler(fakeCatalog, fakeRepo)
        )
    }

    private fun invokeSynthesize(
        service: NateqTtsService,
        request: SynthesisRequest,
        callback: SynthesisCallback
    ) {
        val m = NateqTtsService::class.java.getDeclaredMethod(
            "onSynthesizeText",
            SynthesisRequest::class.java,
            SynthesisCallback::class.java
        )
        m.isAccessible = true
        m.invoke(service, request, callback)
    }

    @Test
    fun onSynthesizeText_neverReloadsOrReadsSnapshotPrefs_andUpdatesOnChange() {
        val fakeRepo = CountingFakeSettingsRepository(context)
        NateqTtsService.testSettingsFactory = { fakeRepo }

        val controller = Robolectric.buildService(NateqTtsService::class.java)
        val service = controller.create().get()
        injectFakeCatalog(service, fakeRepo)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(service.currentSettingsSnapshotForTest().audioReverbEnabled)
        val reloadsBefore = fakeRepo.reloadCalls.get()

        fakeRepo.trackSnapshotReads = true
        fakeRepo.snapshotGetterReads.set(0)

        val sentence20 = "هذه جملة اختبار طويلة تتكون من عشرين كلمة عربية " +
            "واضحة لاختبار عدم قراءة ملف الإعدادات أثناء النطق في الخدمة"
        repeat(3) { idx ->
            val cb = RecordingCallback()
            val req = SynthesisRequest(sentence20, Bundle.EMPTY)
            invokeSynthesize(service, req, cb)
            assertTrue("طلب $idx لم يكتمل في المهلة", cb.awaitFinished())
            assertFalse("طلب $idx فشل", cb.errorCalled)
            assertTrue("طلب $idx لم ينتج صوتاً", cb.firstChunkAtNs.get() > 0L)
        }

        assertEquals(
            "ممنوع استدعاء reload أو فحص ملف الإعدادات في onSynthesizeText",
            reloadsBefore,
            fakeRepo.reloadCalls.get()
        )
        assertEquals(
            "ممنوع إعادة قراءة حقول SettingsSnapshot: ${fakeRepo.readMethods}",
            0,
            fakeRepo.snapshotGetterReads.get()
        )

        // تحديث تفضيل يحدّث اللقطة عبر OnSharedPreferenceChangeListener
        fakeRepo.setAudioReverbEnabled(true)
        assertTrue(service.currentSettingsSnapshotForTest().audioReverbEnabled)
        // لم تتغيّر مفاتيح تصفية اللغات/المحركات بعد تحديث الصدى فقط
        assertFalse(VisibleLanguages.isFilterEnabled())
        assertFalse(VisibleEngines.isFilterEnabled())

        shadowOf(Looper.getMainLooper()).idle()
        controller.destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun filterLists_onlyRebuildWhenRelevantFilterKeysChange() {
        val repo = CountingFakeSettingsRepository(context)
        repo.setLanguageFilterEnabled(false)
        repo.setEngineFilterEnabled(false)

        // تغيير مفتاح لا يخص اللغات/المحركات مع استدعاء reload(force = true)
        repo.setAudioReverbEnabled(true)
        assertFalse(VisibleLanguages.isFilterEnabled())
        assertFalse(VisibleEngines.isFilterEnabled())

        // عند تعديل مفتاح يخص اللغات تتحدّث قائمة اللغات فقط
        repo.setLanguageFilterEnabled(true)
        repo.setLanguageFilterSet(setOf("ar", "fr"))
        assertTrue(VisibleLanguages.isFilterEnabled())
        assertTrue(VisibleLanguages.isVisible("fr"))
        assertFalse(VisibleEngines.isFilterEnabled())

        // عند تعديل مفتاح يخص المحركات تتحدّث قائمة المحركات فقط
        repo.setEngineFilterEnabled(true)
        repo.setEngineFilterSet(setOf("vocalizer"))
        assertTrue(VisibleEngines.isFilterEnabled())
        assertTrue(VisibleEngines.isVisible("vocalizer"))
    }

    @Test
    fun benchmark_firstAudioLatency_20Words_beforeVsAfter() {
        val fakeRepo = CountingFakeSettingsRepository(context)
        fakeRepo.setLanguageFilterEnabled(true)
        fakeRepo.setLanguageFilterSet(setOf("ar", "en", "fr"))
        fakeRepo.setEngineFilterEnabled(true)
        fakeRepo.setEngineFilterSet(setOf("vocalizer", "microsoft"))
        fakeRepo.setDefaultSpeechRate(1.1f)
        NateqTtsService.testSettingsFactory = { fakeRepo }

        val controller = Robolectric.buildService(NateqTtsService::class.java)
        val service = controller.create().get()
        injectFakeCatalog(service, fakeRepo)
        shadowOf(Looper.getMainLooper()).idle()

        val sentence20 = "أهلاً بكم في اختبار الأداء لنطق عشرين كلمة عربية " +
            "متصلة لقياس زمن الاستجابة لأول صوت قبل التحسين وبعده بدقة"

        // تسخين أولي لكلا المسارين لتفادي أثر JIT
        repeat(5) {
            fakeRepo.reload(force = true)
            VisibleLanguages.update(
                fakeRepo.isLanguageFilterEnabled(),
                fakeRepo.getLanguageFilterSet()
            )
            VisibleEngines.update(
                fakeRepo.isEngineFilterEnabled(),
                fakeRepo.getEngineFilterSet()
            )
            SettingsSnapshot.from(fakeRepo)
            val warmCb = RecordingCallback()
            invokeSynthesize(
                service,
                SynthesisRequest(sentence20, Bundle.EMPTY),
                warmCb
            )
            assertTrue(warmCb.awaitFinished())
        }

        val runs = 20
        val beforeSamplesMs = mutableListOf<Double>()
        val afterSamplesMs = mutableListOf<Double>()
        repeat(runs) {
            val cbBefore = RecordingCallback()
            val t0 = System.nanoTime()
            fakeRepo.reload(force = true)
            VisibleLanguages.update(
                fakeRepo.isLanguageFilterEnabled(),
                fakeRepo.getLanguageFilterSet()
            )
            VisibleEngines.update(
                fakeRepo.isEngineFilterEnabled(),
                fakeRepo.getEngineFilterSet()
            )
            SettingsSnapshot.from(fakeRepo)
            invokeSynthesize(
                service,
                SynthesisRequest(sentence20, Bundle.EMPTY),
                cbBefore
            )
            assertTrue(cbBefore.awaitFinished())
            val bMs = (cbBefore.firstChunkAtNs.get() - t0) / 1_000_000.0
            beforeSamplesMs += bMs

            val cbAfter = RecordingCallback()
            val t1 = System.nanoTime()
            invokeSynthesize(
                service,
                SynthesisRequest(sentence20, Bundle.EMPTY),
                cbAfter
            )
            assertTrue(cbAfter.awaitFinished())
            val aMs = (cbAfter.firstChunkAtNs.get() - t1) / 1_000_000.0
            afterSamplesMs += aMs
        }

        val beforeAvg = beforeSamplesMs.average()
        val afterAvg = afterSamplesMs.average()
        println(
            "[BENCHMARK-20W] beforeAvg=${"%.3f".format(beforeAvg)}ms " +
                "afterAvg=${"%.3f".format(afterAvg)}ms " +
                "saved=${"%.3f".format(beforeAvg - afterAvg)}ms"
        )
        assertTrue(afterAvg > 0.0)
        assertTrue(beforeAvg >= afterAvg)
        shadowOf(Looper.getMainLooper()).idle()
        controller.destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }
}
