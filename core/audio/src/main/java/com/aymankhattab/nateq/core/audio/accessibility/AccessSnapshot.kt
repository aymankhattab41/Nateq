package com.aymankhattab.nateq.core.audio.accessibility

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.aymankhattab.nateq.core.data.ProtectedApp
import com.aymankhattab.nateq.core.data.SettingsRepository

/**
 * لقطة إعدادات إمكانية الوصول في الذاكرة (البند 12).
 *
 * تُقرأ الإعدادات مرة واحدة عند اتصال الخدمة، وتُحدَّث عند تغيّر
 * التفضيلات فقط عبر مراقب المحتوى. مسار [onAccessibilityEvent]
 * يقرأ منها فقط، فلا استعلام SharedPreferences لكل حدث.
 */
data class AccessSnapshot(
    val allowedPackages: Set<String>?,
    val allowAllApps: Boolean,
    val enabledFeatures: Set<String>,
    val protectedApps: List<ProtectedApp>,
    val readMoreAllowedPackages: Set<String>,
    val autoSaveUnlabeledDescriptions: Boolean,
    val announcementSpeechRate: Float,
    val announcementPitch: Float,
    val announcementVolume: Float,
    val callKeysSwapped: Boolean,
    val loadedAtMs: Long
) {
    fun isFeatureEnabled(feature: String): Boolean =
        enabledFeatures.contains(feature)

    fun protectedApp(pkg: String?): ProtectedApp? {
        if (pkg.isNullOrBlank()) return null
        return protectedApps.firstOrNull { it.packageName == pkg }
    }

    fun isProtectedApp(pkg: String?): Boolean = protectedApp(pkg) != null

    fun isPackageAllowed(pkg: String?): Boolean =
        AppPolicy.isAllowed(pkg, allowedPackages, allowAllApps)
}

/**
 * مخزن اللقطة الواحدة. لا يقرأ الإعدادات إلا في [load] الذي يُستدعى
 * عند الاتصال وعند إشعار تغيّر التفضيلات.
 */
object AccessSnapshotStore {

    private const val TAG = "NATEQ_A11Y"

    @Volatile
    private var snapshot: AccessSnapshot? = null

    val current: AccessSnapshot?
        get() = snapshot

    /** يقرأ الإعدادات مرة واحدة ويبني اللقطة. */
    fun load(context: Context): AccessSnapshot {
        val app = context.applicationContext
        val repo = SettingsRepository.create(app)
        val category = SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS
        val built = AccessSnapshot(
            allowedPackages = repo.getA11yAllowedPackages(),
            allowAllApps = repo.isA11yAllowAllApps(),
            enabledFeatures = FeatureFlags.ALL_FEATURES
                .filter { repo.isAccessibilityFeatureEnabled(it) }
                .toSet(),
            protectedApps = repo.getProtectedApps(),
            readMoreAllowedPackages = repo.getReadMoreAllowedPackages(),
            autoSaveUnlabeledDescriptions =
                repo.isAutoSaveUnlabeledDescriptionsEnabled(),
            announcementSpeechRate =
                repo.getSpeechRateForCategory(category),
            announcementPitch = repo.getPitchForCategory(category),
            announcementVolume = repo.getVolumeForCategory(category),
            callKeysSwapped = repo.isA11yCallKeysSwapped(),
            loadedAtMs = System.currentTimeMillis()
        )
        BatteryDiagnosticsTracker.recordSettingsRead()
        snapshot = built
        Log.i(
            TAG,
            "[A11ySnapshot] loaded: features=${built.enabledFeatures.size}, " +
                "allowed=${built.allowedPackages?.size}, " +
                "reads/min=" +
                BatteryDiagnosticsTracker.getSettingsReadsPerMinute()
        )
        return built
    }

    /** اللقطة الحالية، أو تحميل مرة واحدة إن لم تكن جاهزة. */
    fun currentOrLoad(context: Context): AccessSnapshot =
        snapshot ?: load(context)

    @VisibleForTesting
    fun installForTest(value: AccessSnapshot?) {
        snapshot = value
    }

    /** يمسح اللقطة عند فصل الخدمة. */
    fun clear() {
        snapshot = null
    }
}
