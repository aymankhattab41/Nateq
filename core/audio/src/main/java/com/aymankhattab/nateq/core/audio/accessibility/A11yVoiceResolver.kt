package com.aymankhattab.nateq.core.audio.accessibility

import android.content.Context
import com.aymankhattab.nateq.core.data.AppProfileStore
import com.aymankhattab.nateq.core.data.EffectiveVoice
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.data.VoiceProfileResolver

/**
 * حسم تجاوزات الصوت لخدمات الشاشة (ع٤١-ب10.3، ب11.2، ع٤٢-11، ع٤٥).
 * يجمع ملفَ التطبيق الأمامي وصوتَ جهة الاتصال (باسم المرسِل أو مفتاح المحادثة)
 * على أساس `EffectiveVoice` الافتراضي، ثم يُمرَّر إلى منسّق النطق.
 */
object A11yVoiceResolver {

    /**
     * @return التجاوزات المحسومة، أو null إن لم توجد أيُّ طبقة.
     * مسار غير حدثي (إشعارات/مفاتيح/إعدادات): يقرأ مفاتيح الميزات من
     * [SettingsRepository] مباشرةً.
     */
    fun resolve(
        context: Context,
        settings: SettingsRepository,
        packageName: String? = null,
        senderName: String? = null,
        conversationKey: String? = null
    ): EffectiveVoice? = resolveInternal(
        context = context,
        settings = settings,
        snapshot = null,
        packageName = packageName,
        senderName = senderName,
        conversationKey = conversationKey
    )

    /**
     * البند 12: مسار حدث إمكانية الوصول — مفاتيح الميزات من اللقطة
     * الجاهزة، فلا قراءة إعدادات لكل حدث.
     */
    fun resolve(
        context: Context,
        snapshot: AccessSnapshot,
        packageName: String? = null,
        senderName: String? = null,
        conversationKey: String? = null
    ): EffectiveVoice? = resolveInternal(
        context = context,
        settings = null,
        snapshot = snapshot,
        packageName = packageName,
        senderName = senderName,
        conversationKey = conversationKey
    )

    private fun resolveInternal(
        context: Context,
        settings: SettingsRepository?,
        snapshot: AccessSnapshot?,
        packageName: String?,
        senderName: String?,
        conversationKey: String?
    ): EffectiveVoice? {
        val appProfilesEnabled = snapshot?.isFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES
        ) ?: settings!!.isAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES
        )
        val contactEnabled = snapshot?.isFeatureEnabled(
            FeatureFlags.FEATURE_CONTACT_VOICES
        ) ?: settings!!.isAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_CONTACT_VOICES
        )

        // الجولة 48 - الأمر 5: الاعتماد على FEATURE_APP_PROFILES وحده
        val (targetPackage, source) = when {
            !packageName.isNullOrBlank() -> packageName to "مباشر"
            appProfilesEnabled -> {
                val res =
                    AccessibilityBridge.resolveForegroundPackageWithSource()
                res.packageName to res.source
            }
            else -> null to "معطل"
        }

        val app = if (appProfilesEnabled && !targetPackage.isNullOrBlank()) {
            AppProfileStore.create(context).get(targetPackage)?.toVoiceProfile()
        } else {
            null
        }

        val effectiveSender = senderName
            ?: AccessibilityBridge.currentSenderHint()
        val hasContactQuery =
            !effectiveSender.isNullOrBlank() || !conversationKey.isNullOrBlank()
        val contact = if (contactEnabled && hasContactQuery) {
            ContactVoiceLookup.find(
                context = context,
                keyOrName = effectiveSender.orEmpty(),
                conversationKey = conversationKey
            )
        } else {
            null
        }

        val winningLayer = when {
            contact != null -> "جهة اتصال"
            app != null -> "ملف تطبيق"
            else -> "افتراضي"
        }

        val effective = VoiceProfileResolver.effective(
            base = EffectiveVoice(),
            appProfile = app,
            contact = contact
        )

        val reason = when {
            contact != null -> "صوت جهة اتصال مطبق"
            app != null -> "صوت تطبيق مطبق"
            !appProfilesEnabled -> "ميزة صوت التطبيقات معطلة"
            targetPackage.isNullOrBlank() -> "لم يتم تحديد حزمة تطبيق"
            else -> "لا يوجد ملف صوتي محفوظ للتطبيق"
        }

        if (app == null && contact == null && !appProfilesEnabled) {
            return null
        }

        VoiceResolutionTracker.record(
            packageName = targetPackage,
            senderName = effectiveSender,
            winningLayer = winningLayer,
            engine = effective.engine,
            voiceId = effective.voiceId,
            speechRate = effective.speechRate,
            pitch = effective.pitch,
            volume = effective.volume,
            source = source,
            reason = reason
        )

        if (app == null && contact == null) return null
        return effective
    }
}
