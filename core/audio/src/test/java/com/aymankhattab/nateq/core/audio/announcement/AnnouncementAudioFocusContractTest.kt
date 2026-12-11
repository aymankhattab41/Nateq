package com.aymankhattab.nateq.core.audio.announcement

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.data.SettingsRepository
import java.util.Locale
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * بند 14: عقدُ التركيز الصوتي للإعلانات بعد إزالة قفل ContentProvider.
 *
 * - الإعلان يطلب من النظام `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` فعلاً
 *   (لا Zero-Ducking، ولا قراءة/كتابة على `content://…/speaking`).
 * - غيرُ العاجل ينتظر نافذة استقرار [FOCUS_STABILITY_WINDOW_MS] بعد المنح،
 *   فإن فقد التركيز خلالها أُلغي الإعلانُ بصمت (لا تراكب مع القارئ).
 * - العاجل (المتصل/البطارية الحرجة) ينطق فوراً بلا نافذة.
 * - فقدانُ التركيز أثناء النطق يوقف الإعلان ويحرّر التركيز.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AnnouncementAudioFocusContractTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val appContext: Context get() = context.applicationContext

    private val audioManager: AudioManager
        get() = appContext.getSystemService(
            Context.AUDIO_SERVICE
        ) as AudioManager

    private val shadowAudio
        get() = shadowOf(audioManager)

    private val arLocale = Locale.forLanguageTag("ar")

    private fun speaker(): AnnouncementSpeaker = AnnouncementSpeaker(appContext)

    private fun fieldOf(instance: Any, name: String): Any? {
        val field = instance.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(instance)
    }

    private fun boolField(s: AnnouncementSpeaker, name: String): Boolean =
        fieldOf(s, name) as Boolean

    private fun pendingActionIsNull(s: AnnouncementSpeaker): Boolean =
        fieldOf(s, "pendingFocusAction") == null

    private fun ttsIsNull(s: AnnouncementSpeaker): Boolean =
        fieldOf(s, "tts") == null

    @Test
    fun announcement_requestsTransientMayDuckFromSystem() {
        // تشغيلٌ منافس (قارئ شاشة) على مسار الوسائط → نافذة الاستقرار تلزم.
        shadowAudio.setIsMusicActive(true)
        val s = speaker()
        s.speak("إعلانٌ عادي", arLocale, 1f, 1f, 1f)

        val requested = shadowAudio.getLastAudioFocusRequest()
        assertNotNull("الإعلان يطلب التركيز من النظام", requested)
        assertEquals(
            "التركيز المطلوب مؤقت مع خفض وسائط الغير",
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            requested?.audioFocusRequest?.focusGain
        )
        assertTrue(
            "مع تشغيلٍ منافس ينتظر نافذة الاستقرار قبل النطق",
            !pendingActionIsNull(s)
        )
        s.shutdown()
    }

    @Test
    fun idleDevice_speaksWithoutStabilityWindow() {
        // لا تشغيلَ منافس → لا تأخير ثابت (بند 26): النطق فوراً.
        shadowAudio.setIsMusicActive(false)
        val s = speaker()
        s.speak("إعلانٌ على جهازٍ خامل", arLocale, 1f, 1f, 1f)
        assertTrue(
            "الخمول لا ينتظر نافذة استقرار",
            pendingActionIsNull(s)
        )
        assertTrue(
            "أُرسل النطق فوراً",
            s.speechDispatchedCount > 0L
        )
        s.shutdown()
    }

    @Test
    fun focusLossInsideStabilityWindow_cancelsAnnouncementSilently() {
        shadowAudio.setIsMusicActive(true)
        val s = speaker()
        s.speak("إعلانٌ يوازي قراءةً جارية", arLocale, 1f, 1f, 1f)
        assertTrue("الإعلان معلّق داخل النافذة", !pendingActionIsNull(s))

        // القارئ استعاد التركيز (GAIN) خلال النافذة → إلغاء الإعلان.
        s.onAudioFocusChangeForTesting(AudioManager.AUDIOFOCUS_LOSS)
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS)

        assertTrue("أُلغي الإجراء المعلّق", pendingActionIsNull(s))
        assertFalse(
            "لا تملك تركيزاً بعد الفقدان",
            boolField(s, "hasAudioFocus")
        )
        assertTrue(
            "لم يُهيَّأ محرك نطقٍ للإعلان الملغى",
            ttsIsNull(s)
        )
        assertNotNull(
            "أُخلي طلب التركيز بعد الإلغاء",
            shadowAudio.getLastAbandonedAudioFocusRequest()
        )
        s.shutdown()
    }

    @Test
    fun urgentCallerAnnouncement_skipsStabilityWindow() {
        // حتى مع تشغيلٍ منافس، العاجل لا ينتظر النافذة.
        shadowAudio.setIsMusicActive(true)
        val s = speaker()
        s.speak(
            "مكالمة من أحمد",
            arLocale, 1f, 1f, 1f,
            category = SettingsRepository.ANNOUNCE_CATEGORY_CALLER
        )
        assertTrue(
            "العاجل ينطق فوراً بلا نافذة استقرار",
            pendingActionIsNull(s)
        )
        // لا نؤكّد احتفاظه بالتركيز هنا: النطق يحدث فوراً، وفشلُ تهيئة
        // محرك النطق داخل Robolectric يستدعي releaseAudioFocus() تلقائياً.
        // المهم أنه لم ينتظر النافذة وأُرسل للنطق فعلاً.
        assertTrue(
            "العاجل أُرسل للنطق فعلاً",
            s.speechDispatchedCount > 0L
        )
        s.shutdown()
    }

    @Test
    fun focusLossAfterSpeechStarted_stopsAndReleasesFocus() {
        val s = speaker()
        s.speak("إعلانٌ بدأ فعلاً", arLocale, 1f, 1f, 1f)
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertTrue("بدأ النطق بعد النافذة", pendingActionIsNull(s))

        s.onAudioFocusChangeForTesting(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(
            "فقدان التركيز يُوقف النطق",
            boolField(s, "nowSpeaking")
        )
        assertFalse(
            "فقدان التركيز يُحرّر التركيز",
            boolField(s, "hasAudioFocus")
        )
        s.shutdown()
    }

    @Test
    fun transientLoss_stopsAnnouncementAndReleasesFocus() {
        val s = speaker()
        s.speak("إعلانٌ عابر", arLocale, 1f, 1f, 1f)
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)

        s.onAudioFocusChangeForTesting(
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        )
        assertFalse(
            "الفقدان العابر يُوقف الإعلان",
            boolField(s, "nowSpeaking")
        )
        assertFalse(
            "hasAudioFocus=false بعد الفقدان العابر",
            boolField(s, "hasAudioFocus")
        )
        s.shutdown()
    }

    @Test
    fun stabilityWindow_agendaIsShortAndBounded() {
        // عقدٌ زمني: النافذة قصيرة (لا تأجيل محسوس للحدث) ولا صفر.
        val field = AnnouncementSpeaker::class.java
            .getDeclaredField("FOCUS_STABILITY_WINDOW_MS")
        field.isAccessible = true
        val windowMs = (field.get(null) as Long)
        assertTrue("النافذة موجبة: $windowMs", windowMs > 0L)
        assertTrue("النافذة قصيرة: $windowMs", windowMs <= 250L)
    }
}
