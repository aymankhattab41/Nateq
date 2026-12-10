package com.aymankhattab.nateq.core.audio.accessibility

import android.content.Context
import com.aymankhattab.nateq.core.audio.announcement.AnnouncementLatencyTracker
import com.aymankhattab.nateq.core.audio.announcement.AnnouncementSpeaker
import com.aymankhattab.nateq.core.audio.engine.SpeechEntryPoints
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.util.AccessibilityUtils
import java.util.Locale

/**
 * منسق النطق مع قارئ الشاشة TalkBack (ع٢٧-10).
 * يضمن عدم تداخل الصوت بين خدمات الشاشة وقارئ الشاشة.
 */
object A11ySpeechCoordinator {

    @Volatile
    var isSuppressed: Boolean = false

    /**
     * البند 13: إعلانٌ جُهّز نصُّه (قاموس/أرقام/إيموجي) قبل حسم الصوت.
     * الفصلُ يسمح بتجهيز النص عند وصول الرسالة بدل تأخيره إلى النطق.
     */
    class PreparedAnnouncement internal constructor(
        val text: String,
        val source: SpeechEntryPoints.Source
    )

    /**
     * هل يُسمح بالنطق الفوري دون تعارض مع قارئ الشاشة؟
     */
    fun canSpeak(context: Context, isInterruptAllowed: Boolean): Boolean {
        if (isSuppressed) return false
        if (ProtectedAppTimelineTracker.isInQuietPeriod()) return false
        val isScreenReaderActive =
            AccessibilityUtils.isScreenReaderEnabled(context)
        if (!isScreenReaderActive) return true
        return isInterruptAllowed
    }

    /**
     * البند 13: تجهيز النص **عند وصول الإعلان** وتسجيل لحظة الوصول.
     * @return الإعلان الجاهز، أو null إن لم يُسمح بالنطق (فتُلغى الدورة).
     */
    fun prepareArrival(
        context: Context,
        text: String,
        source: SpeechEntryPoints.Source =
            SpeechEntryPoints.Source.LORD_SYSTEM,
        isInterruptAllowed: Boolean = false
    ): PreparedAnnouncement? {
        if (!canSpeak(context, isInterruptAllowed)) return null
        AnnouncementLatencyTracker.markArrival()
        val prepared = SpeechEntryPoints.prepare(text, source, context)
        return PreparedAnnouncement(prepared, source)
    }

    /**
     * نطق إعلان خدمات الشاشة عبر مكبر الإعلانات المركزي المنسق.
     * يمكن تمرير تجاوزات صوتية (ع٤١-ب10/ب11): صوتٌ ومحركٌ وسرعة/نبرة/مستوى
     * لجهة الاتصال أو ملف التطبيق؛ والقيم null تبقى على إعدادات الفئة.
     */
    fun speakAnnouncement(
        context: Context,
        text: String,
        isInterruptAllowed: Boolean = false,
        voiceId: String? = null,
        engineOverride: String? = null,
        speechRate: Float? = null,
        pitch: Float? = null,
        volume: Float? = null,
        source: SpeechEntryPoints.Source = SpeechEntryPoints.Source.LORD_SYSTEM
    ) {
        val prepared = prepareArrival(
            context = context,
            text = text,
            source = source,
            isInterruptAllowed = isInterruptAllowed
        ) ?: return
        speakPrepared(
            context = context,
            prepared = prepared,
            voiceId = voiceId,
            engineOverride = engineOverride,
            speechRate = speechRate,
            pitch = pitch,
            volume = volume
        )
    }

    /**
     * البند 13: نطق نصٍّ جُهّز مسبقًا — لا يُعاد تجهيزه هنا، ولا تُقرأ
     * الإعدادات إلا من لقطة إمكانية الوصول الجاهزة.
     */
    fun speakPrepared(
        context: Context,
        prepared: PreparedAnnouncement,
        voiceId: String? = null,
        engineOverride: String? = null,
        speechRate: Float? = null,
        pitch: Float? = null,
        volume: Float? = null
    ) {
        val speaker = AnnouncementSpeaker.getInstance(context)
        if (voiceId != null) speaker.resetVoice(voiceId)
        val notifCat = SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS
        // البند 12: الصوت والسرعة من اللقطة، لا قراءة إعدادات لكل حدث.
        // قبل تحميل اللقطة تبقى القيم الافتراضية (1.0) فلا قراءة هنا إطلاقاً.
        val snapshot = AccessSnapshotStore.current
        val effRate = speechRate ?: snapshot?.announcementSpeechRate ?: 1.0f
        val effPitch = pitch ?: snapshot?.announcementPitch ?: 1.0f
        val effVolume = volume ?: snapshot?.announcementVolume ?: 1.0f
        speaker.speak(
            text = prepared.text,
            locale = Locale.getDefault(),
            speechRate = effRate,
            pitch = effPitch,
            volume = effVolume,
            engineOverride = engineOverride,
            category = notifCat,
            source = prepared.source,
            isPrepared = true
        )
    }
}
