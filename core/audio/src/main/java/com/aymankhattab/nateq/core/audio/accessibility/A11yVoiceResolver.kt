package com.aymankhattab.nateq.core.audio.accessibility

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.aymankhattab.nateq.core.audio.announcement.RevisionCache
import com.aymankhattab.nateq.core.audio.announcement.VoiceDecisionRevision
import com.aymankhattab.nateq.core.data.AppProfileStore
import com.aymankhattab.nateq.core.data.EffectiveVoice
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.data.VoiceProfileResolver

/**
 * حسم تجاوزات الصوت لخدمات الشاشة (ع٤١-ب10.3، ب11.2، ع٤٢-11، ع٤٥).
 * يجمع ملفَ التطبيق الأمامي وصوتَ جهة الاتصال (باسم المرسِل أو مفتاح المحادثة)
 * على أساس `EffectiveVoice` الافتراضي، ثم يُمرَّر إلى منسّق النطق.
 *
 * **البند 13:** الحسمُ سبعُ طبقات، أثقلُها استعلامُ جهات اتصال النظام، وكان
 * يُعاد لكل إعلان. صار يُخزَّن في [RevisionCache] بمفتاح
 * (التطبيق، المرسِل، مفتاح المحادثة، مفتاحا الميزة) ويُبطَل عند كتابة
 * الإعدادات فقط — لا عند كل إعلان.
 */
object A11yVoiceResolver {

    private data class ResolveKey(
        val packageName: String?,
        val senderName: String?,
        val conversationKey: String?,
        val appProfilesEnabled: Boolean,
        val contactEnabled: Boolean
    )

    /** غلافٌ لتمييز «حُسم ولا تجاوز» عن «لم يُحسب بعد» في الذاكرة. */
    private data class ResolveEntry(val voice: EffectiveVoice?)

    private val cache = RevisionCache<ResolveKey, ResolveEntry>(64)

    /** عدّاد الحسابات الفعلية (لا الإصابات) — حارس اختبار البند 13. */
    @VisibleForTesting
    val resolveComputeCount = java.util.concurrent.atomic.AtomicInteger(0)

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
        VoiceDecisionRevision.ensureObserver(context)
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

        // الجولة 48 - الأمر 5: الاعتماد على FEATURE_APP_PROFILES وحده.
        val resolvedPackage = when {
            !packageName.isNullOrBlank() ->
                AccessibilityBridge.ResolvedPackageInfo(packageName, "مباشر")
            appProfilesEnabled ->
                AccessibilityBridge.resolveForegroundPackageWithSource()
            else -> AccessibilityBridge.ResolvedPackageInfo(null, "معطل")
        }
        val targetPackage = resolvedPackage.packageName
        val effectiveSender = senderName
            ?: AccessibilityBridge.currentSenderHint()

        val key = ResolveKey(
            packageName = targetPackage,
            senderName = effectiveSender,
            conversationKey = conversationKey,
            appProfilesEnabled = appProfilesEnabled,
            contactEnabled = contactEnabled
        )
        return cache.getOrCompute(key) {
            resolveComputeCount.incrementAndGet()
            ResolveEntry(
                computeResolution(
                    context = context,
                    targetPackage = targetPackage,
                    effectiveSender = effectiveSender,
                    conversationKey = conversationKey,
                    appProfilesEnabled = appProfilesEnabled,
                    contactEnabled = contactEnabled,
                    source = resolvedPackage.source
                )
            )
        }.voice
    }

    private fun computeResolution(
        context: Context,
        targetPackage: String?,
        effectiveSender: String?,
        conversationKey: String?,
        appProfilesEnabled: Boolean,
        contactEnabled: Boolean,
        source: String
    ): EffectiveVoice? {
        val app = if (appProfilesEnabled && !targetPackage.isNullOrBlank()) {
            AppProfileStore.create(context).get(targetPackage)?.toVoiceProfile()
        } else {
            null
        }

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

        // لا يُسجَّل في السجل إلا عند الحساب الفعلي؛ الإصابة في الذاكرة
        // تُعيد القرار نفسه والسجلُ يزيل التكرار المتتالي أصلًا.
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

    @VisibleForTesting
    internal fun clearCacheForTesting() {
        cache.clear()
    }
}
