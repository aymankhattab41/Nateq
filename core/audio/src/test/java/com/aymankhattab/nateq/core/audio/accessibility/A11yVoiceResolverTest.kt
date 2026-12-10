package com.aymankhattab.nateq.core.audio.accessibility

import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.announcement.VoiceDecisionRevision
import com.aymankhattab.nateq.core.data.AppProfile
import com.aymankhattab.nateq.core.data.AppProfileStore
import com.aymankhattab.nateq.core.data.ContactVoiceStore
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.data.VoiceProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * اختبارات حسم أصوات إمكانية الوصول وفصل المفاتيح (ع٤٢-11).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class A11yVoiceResolverTest {

    private val context =
        ApplicationProvider.getApplicationContext<android.content.Context>()
    private val settings = SettingsRepository.create(context)

    @Before
    fun setUp() {
        // البند 13: ذاكرة حسم الصوت تبقى بين الاختبارات داخل العملية.
        VoiceDecisionRevision.resetForTesting()
        A11yVoiceResolver.clearCacheForTesting()
        VoiceResolutionTracker.clear()
        AccessibilityBridge.resetForTesting()
    }

    @Test
    fun singleFlagSufficiency_appProfilesAloneResolvesExplicitPackage() {
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES, true
        )
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_AUTO_PROFILE_SWITCH, false
        )
        val store = AppProfileStore.create(context)
        store.put(
            AppProfile(
                packageName = "com.test.app",
                voiceId = "testVoice",
                speechRate = 1.3f
            )
        )

        val resolved = A11yVoiceResolver.resolve(
            context = context,
            settings = settings,
            packageName = "com.test.app",
            senderName = null
        )
        assertNotNull(resolved)
        assertEquals("testVoice", resolved!!.voiceId)
        assertEquals(1.3f, resolved.speechRate!!, 0.001f)
        assertNull(resolved.pitch)
    }

    @Test
    fun autoSwitch_fallsBackToForegroundPackageWhenEnabled() {
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES, true
        )
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_AUTO_PROFILE_SWITCH, true
        )
        val store = AppProfileStore.create(context)
        store.put(
            AppProfile(
                packageName = "com.foreground.app",
                voiceId = "fgVoice"
            )
        )
        AccessibilityBridge.updateForeground(
            "com.foreground.app", "MainActivity"
        )

        val resolved = A11yVoiceResolver.resolve(
            context = context,
            settings = settings,
            packageName = null,
            senderName = null
        )
        assertNotNull(resolved)
        assertEquals("fgVoice", resolved!!.voiceId)
    }

    @Test
    fun autoSwitch_resolvesWhenAppProfilesEnabledEvenIfAutoSwitchDisabled() {
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES, true
        )
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_AUTO_PROFILE_SWITCH, false
        )
        val store = AppProfileStore.create(context)
        store.put(
            AppProfile(
                packageName = "com.foreground.app",
                voiceId = "fgVoice"
            )
        )
        AccessibilityBridge.updateForeground(
            "com.foreground.app", "MainActivity"
        )

        val resolved = A11yVoiceResolver.resolve(
            context = context,
            settings = settings,
            packageName = null,
            senderName = null
        )
        assertNotNull(resolved)
        assertEquals("fgVoice", resolved!!.voiceId)
        store.remove("com.foreground.app")
    }

    @Test
    fun manualAddedNonLauncherApp_resolvesSuccessfully() {
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES, true
        )
        val store = AppProfileStore.create(context)
        store.put(
            AppProfile(
                packageName = "com.internal.daemon",
                voiceId = "daemonVoice"
            )
        )
        AccessibilityBridge.updateForeground(
            "com.internal.daemon", "DaemonService"
        )

        val resolved = A11yVoiceResolver.resolve(
            context = context,
            settings = settings,
            packageName = null,
            senderName = null
        )
        assertNotNull(resolved)
        assertEquals("daemonVoice", resolved!!.voiceId)
        store.remove("com.internal.daemon")
    }

    @Test
    fun autoSwitch_returnsNullWhenAppProfilesDisabledAndPackageNull() {
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES, false
        )
        AccessibilityBridge.updateForeground(
            "com.foreground.app", "MainActivity"
        )

        val resolved = A11yVoiceResolver.resolve(
            context = context,
            settings = settings,
            packageName = null,
            senderName = null
        )
        assertNull(resolved)
    }

    @Test
    fun contactWithoutProfile_resolvesContactAlone() {
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES, false
        )
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_CONTACT_VOICES, true
        )
        val contactStore = ContactVoiceStore.create(context)
        contactStore.put("أحمد", VoiceProfile(voiceId = "ahmedVoice"))

        val resolved = A11yVoiceResolver.resolve(
            context = context,
            settings = settings,
            packageName = "com.whatsapp",
            senderName = "أحمد"
        )
        assertNotNull(resolved)
        assertEquals("ahmedVoice", resolved!!.voiceId)
        assertNull(resolved.engine)
        assertNull(resolved.speechRate)
        contactStore.remove("أحمد")
    }

    @Test
    fun priority_contactOverridesAppProfileAndRecordsToTracker() {
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES, true
        )
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_CONTACT_VOICES, true
        )
        val appStore = AppProfileStore.create(context)
        appStore.put(
            AppProfile(
                packageName = "com.chat.app",
                voiceId = "appVoice",
                speechRate = 1.1f
            )
        )
        val contactStore = ContactVoiceStore.create(context)
        contactStore.put(
            "سارة",
            VoiceProfile(
                voiceId = "sarahVoice",
                speechRate = 1.5f
            )
        )

        VoiceResolutionTracker.clear()
        val resolved = A11yVoiceResolver.resolve(
            context = context,
            settings = settings,
            packageName = "com.chat.app",
            senderName = "سارة"
        )
        assertNotNull(resolved)
        assertEquals("sarahVoice", resolved!!.voiceId)
        assertEquals(1.65f, resolved.speechRate!!, 0.001f)

        val recent = VoiceResolutionTracker.getRecent()
        assertTrue(recent.isNotEmpty())
        val last = recent.last()
        assertEquals("com.chat.app", last.packageName)
        assertEquals("سارة", last.senderName)
        assertEquals("جهة اتصال", last.winningLayer)

        appStore.remove("com.chat.app")
        contactStore.remove("سارة")
    }

    @Test
    fun voiceResolutionTracker_dedupesConsecutiveIdenticalEntries() {
        VoiceResolutionTracker.clear()
        for (i in 0 until 5) {
            VoiceResolutionTracker.record(
                packageName = "com.test.app",
                senderName = "user",
                winningLayer = "افتراضي",
                engine = null,
                voiceId = null,
                speechRate = null,
                pitch = null,
                volume = null,
                reason = "ميزة صوت التطبيقات معطلة"
            )
        }
        val recent = VoiceResolutionTracker.getRecent()
        assertEquals(1, recent.size)

        VoiceResolutionTracker.record(
            packageName = "com.test.app",
            senderName = "user",
            winningLayer = "ملف تطبيق",
            engine = "vocalizer",
            voiceId = "maged",
            speechRate = 1.0f,
            pitch = 1.0f,
            volume = 1.0f,
            reason = "صوت تطبيق مطبق"
        )
        assertEquals(2, VoiceResolutionTracker.getRecent().size)
    }

    @Test
    fun resolve_skipsTrackerWhenFeatureDisabledAndNoLayerResolved() {
        VoiceResolutionTracker.clear()
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES, false
        )
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_CONTACT_VOICES, false
        )

        val resolved = A11yVoiceResolver.resolve(
            context = context,
            settings = settings,
            packageName = "com.chat.app",
            senderName = null
        )
        assertNull(resolved)
        assertTrue(VoiceResolutionTracker.getRecent().isEmpty())
    }

    @Test
    fun twentyResolutions_computeDecisionOnceUntilInvalidation() {
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_APP_PROFILES, true
        )
        settings.setAccessibilityFeatureEnabled(
            FeatureFlags.FEATURE_CONTACT_VOICES, false
        )
        val appStore = AppProfileStore.create(context)
        appStore.put(
            AppProfile(
                packageName = "com.cache.app",
                voiceId = "cacheVoice",
                speechRate = 1.2f
            )
        )
        A11yVoiceResolver.clearCacheForTesting()
        A11yVoiceResolver.resolveComputeCount.set(0)

        repeat(20) {
            val resolved = A11yVoiceResolver.resolve(
                context = context,
                settings = settings,
                packageName = "com.cache.app",
                senderName = null
            )
            assertNotNull(resolved)
            assertEquals("cacheVoice", resolved!!.voiceId)
        }
        assertEquals(
            "عشرون إعلانًا متتاليًا تُحسم مرة واحدة",
            1,
            A11yVoiceResolver.resolveComputeCount.get()
        )

        VoiceDecisionRevision.bump()
        val afterWrite = A11yVoiceResolver.resolve(
            context = context,
            settings = settings,
            packageName = "com.cache.app",
            senderName = null
        )
        assertEquals("cacheVoice", afterWrite?.voiceId)
        assertEquals(
            "كتابة الإعدادات تُبطل الذاكرة فيُعاد الحساب",
            2,
            A11yVoiceResolver.resolveComputeCount.get()
        )
        appStore.remove("com.cache.app")
    }
}
