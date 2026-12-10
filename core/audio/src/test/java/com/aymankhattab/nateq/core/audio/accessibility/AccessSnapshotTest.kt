package com.aymankhattab.nateq.core.audio.accessibility

import com.aymankhattab.nateq.core.data.ProtectedApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * حارس البند 12: لقطة إعدادات إمكانية الوصول في الذاكرة، وعدّاد
 * قراءات الإعدادات التشخيصي.
 */
class AccessSnapshotTest {

    private fun snapshot(
        allowed: Set<String>? = setOf("com.whatsapp"),
        allowAll: Boolean = false,
        features: Set<String> = setOf(
            FeatureFlags.FEATURE_READ_MORE_EXPAND
        )
    ) = AccessSnapshot(
        allowedPackages = allowed,
        allowAllApps = allowAll,
        enabledFeatures = features,
        protectedApps = listOf(
            ProtectedApp("com.bank", "بنك", ProtectedApp.MODE_FULL_DISABLE)
        ),
        readMoreAllowedPackages = setOf("com.whatsapp"),
        autoSaveUnlabeledDescriptions = true,
        announcementSpeechRate = 1.2f,
        announcementPitch = 0.9f,
        announcementVolume = 0.8f,
        callKeysSwapped = true,
        loadedAtMs = 0L
    )

    @Test
    fun isPackageAllowed_usesSnapshotListWithoutSettingsRead() {
        val s = snapshot()
        assertTrue(s.isPackageAllowed("com.whatsapp"))
        assertFalse(s.isPackageAllowed("com.example.other"))
        assertFalse(s.isPackageAllowed(null))
        // التطبيقات الحساسة محجوبة دائماً حتى مع allow all.
        assertFalse(snapshot(allowAll = true).isPackageAllowed(
            "com.android.settings"
        ))
        assertTrue(snapshot(allowAll = true).isPackageAllowed(
            "com.example.other"
        ))
    }

    @Test
    fun protectedAppAndFeaturesAnswerFromSnapshot() {
        val s = snapshot()
        assertEquals("بنك", s.protectedApp("com.bank")?.label)
        assertNull(s.protectedApp("com.missing"))
        assertTrue(s.isProtectedApp("com.bank"))
        assertFalse(s.isProtectedApp(null))
        assertTrue(s.isFeatureEnabled(FeatureFlags.FEATURE_READ_MORE_EXPAND))
        assertFalse(s.isFeatureEnabled(FeatureFlags.FEATURE_TYPING_ECHO))
    }

    @Test
    fun storeInstallAndClear() {
        val s = snapshot()
        AccessSnapshotStore.installForTest(s)
        assertSame(s, AccessSnapshotStore.current)
        AccessSnapshotStore.clear()
        assertNull(AccessSnapshotStore.current)
    }

    @Test
    fun settingsReadCounter_countsReadsInLastMinute() {
        val before = BatteryDiagnosticsTracker.getSettingsReadsPerMinute()
        BatteryDiagnosticsTracker.recordSettingsRead()
        BatteryDiagnosticsTracker.recordSettingsRead()
        val after = BatteryDiagnosticsTracker.getSettingsReadsPerMinute()
        assertTrue(after >= before + 2)
        assertTrue(
            BatteryDiagnosticsTracker.buildBatteryReport()
                .contains("قراءات الإعدادات في الدقيقة")
        )
    }
}
