package com.aymankhattab.nateq.core.audio.providers

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import com.aymankhattab.nateq.core.audio.engine.VoiceReadinessCoordinator
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import com.google.android.play.core.splitcompat.SplitCompat
import com.google.android.play.core.splitinstall.SplitInstallManagerFactory
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * حالة تثبيت وحدة محرك Vocalizer عند الطلب (`:vocalizer-engine`).
 */
sealed class VocalizerModuleStatus {
    data object Available : VocalizerModuleStatus()
    data object NotInstalled : VocalizerModuleStatus()
}

/**
 * مسارات التخزين المحلي لحزمة `:vocalizer-engine` عند التنزيل من GitHub.
 */
object VocalizerModuleStorage {
    const val LIB_FILE_NAME = "libNuanceVocalizer.so"
    const val CLM_ASSET_PATH = "vocalizer/clm.xmf"

    val SPEC = DynamicModuleSpec(
        splitModuleName = VocalizerModuleProvider.MODULE_NAME,
        splitAltName = VocalizerModuleProvider.MODULE_SPLIT_ALT,
        storageDirName = "vocalizer_engine",
        stagingDirName = "vocalizer_engine_staging",
        backupDirName = "vocalizer_engine_bak",
        dexCacheDirName = null,
        apkPrefix = "vocalizer-engine-",
        apkUniversal = "vocalizer-engine.apk",
        requiredLibs = listOf(LIB_FILE_NAME),
        assetDirPrefix = "vocalizer/",
        requiredAssets = listOf(CLM_ASSET_PATH),
        displayTitleAr = "محرك Vocalizer",
        confirmRequestCode = 42072,
        requireModuleApk = false
    )

    fun baseDir(context: Context): File =
        DynamicModuleStorage.baseDir(context, SPEC)

    fun processAbi(): String = DynamicModuleStorage.processAbi()

    fun nativeLibDir(
        context: Context,
        abi: String = processAbi()
    ): File = DynamicModuleStorage.nativeLibDir(context, SPEC, abi)

    fun nativeLibFile(
        context: Context,
        abi: String = processAbi()
    ): File? = DynamicModuleStorage.nativeLibFile(
        context,
        SPEC,
        LIB_FILE_NAME,
        abi
    )

    fun assetFile(context: Context, relativePath: String): File? =
        DynamicModuleStorage.assetFile(context, SPEC, relativePath)

    fun hasCompleteLocalModule(context: Context): Boolean =
        DynamicModuleStorage.hasCompleteLocalModule(context, SPEC)

    /**
     * يحذف ملفات الوحدة الديناميكية فقط ويُبقي أصوات المستخدم في
     * `VocalizerEx2/` سليمة دون أي مساس.
     */
    fun uninstallLocalModule(context: Context) {
        DynamicModuleStorage.uninstallLocalModule(context, SPEC)
    }
}

/**
 * واجهة خفيفة في الحزمة الأساسية للتحقق من وجود وحدة Vocalizer
 * (`Available` أو `NotInstalled`) دون شحن مكتبات Nuance الأصلية أو clm.xmf.
 */
interface VocalizerModuleProvider {
    fun status(context: Context): VocalizerModuleStatus
    fun isAvailable(context: Context): Boolean =
        status(context) is VocalizerModuleStatus.Available

    companion object : VocalizerModuleProvider {
        const val MODULE_NAME = "vocalizer_engine"
        const val MODULE_SPLIT_ALT = "vocalizer-engine"

        @Volatile
        private var cachedStatus: VocalizerModuleStatus? = null

        @Volatile
        private var testStatusOverride: VocalizerModuleStatus? = null

        @VisibleForTesting
        fun setTestStatusOverride(status: VocalizerModuleStatus?) {
            testStatusOverride = status
        }

        fun cachedStatusOrNull(): VocalizerModuleStatus? =
            testStatusOverride ?: cachedStatus

        fun resetCache() {
            cachedStatus = null
        }

        override fun status(context: Context): VocalizerModuleStatus {
            testStatusOverride?.let { return it }
            cachedStatus?.let { return it }
            val appCtx = context.applicationContext ?: context
            val resolved = when {
                VocalizerModuleStorage.hasCompleteLocalModule(appCtx) ->
                    VocalizerModuleStatus.Available
                isPlaySplitInstalled(appCtx) -> {
                    runCatching { SplitCompat.install(appCtx) }
                    VocalizerModuleStatus.Available
                }
                hasBundledVocalizerAssets(appCtx) ->
                    VocalizerModuleStatus.Available
                else -> VocalizerModuleStatus.NotInstalled
            }
            if (resolved is VocalizerModuleStatus.Available) {
                VocalizerModuleRecovery.recordWasInstalled(appCtx)
            }
            cachedStatus = resolved
            return resolved
        }

        @JvmStatic
        fun nativeLibFile(context: Context): File? =
            VocalizerModuleStorage.nativeLibFile(context)

        @JvmStatic
        fun assetFile(context: Context, assetPath: String): File? =
            VocalizerModuleStorage.assetFile(context, assetPath)

        private fun isPlaySplitInstalled(context: Context): Boolean {
            if (!DynamicModuleInstaller.isInstalledFromPlayStore(context)) {
                return false
            }
            val installed = runCatching {
                SplitInstallManagerFactory.create(context).installedModules
            }.getOrNull() ?: return false
            return MODULE_NAME in installed ||
                MODULE_SPLIT_ALT in installed
        }

        private fun hasBundledVocalizerAssets(context: Context): Boolean {
            return runCatching {
                context.assets.open(VocalizerModuleStorage.CLM_ASSET_PATH)
                    .use { true }
            }.getOrDefault(false)
        }
    }
}

/**
 * مثبّت وحدة Vocalizer (`:vocalizer-engine`) عند الطلب:
 * يستدعي `SplitInstallManager` أولاً ويتراجع إلى `Nateq-Releases`.
 */
object VocalizerModuleInstaller {

    const val CONFIRM_REQUEST_CODE = 42072

    private val delegate = DynamicModuleInstaller(
        spec = VocalizerModuleStorage.SPEC,
        isAvailable = { ctx -> VocalizerModuleProvider.isAvailable(ctx) },
        onResetCache = { VocalizerModuleProvider.resetCache() },
        onActivated = { ctx ->
            VocalizerModuleProvider.resetCache()
            VocalizerModuleRecovery.recordWasInstalled(ctx)
            EngineHostClient.onStorageChanged()
            EnginePicker.invalidateAfterStorageChange(ctx)
            runCatching {
                VoiceReadinessCoordinator.prepareActiveVoices(ctx)
            }
        }
    )

    fun addListener(listener: DynamicModuleInstaller.StateListener) {
        delegate.addListener(listener)
    }

    fun removeListener(listener: DynamicModuleInstaller.StateListener) {
        delegate.removeListener(listener)
    }

    fun getState(): DynamicModuleInstaller.InstallState = delegate.getState()

    fun isInProgress(): Boolean = delegate.isInProgress()

    internal fun candidateAssetNames(
        processAbi: String = VocalizerModuleStorage.processAbi()
    ): List<String> = delegate.candidateAssetNames(processAbi)

    internal fun pickModuleAsset(
        releaseJson: String,
        processAbi: String = VocalizerModuleStorage.processAbi()
    ): DynamicModuleInstaller.ModuleAsset? =
        delegate.pickModuleAsset(releaseJson, processAbi)

    fun startInstall(
        context: Context,
        activity: Activity? = null
    ) {
        delegate.startInstall(context, activity)
    }

    fun cancel() {
        delegate.cancel()
    }

    internal fun installApkToStorage(
        context: Context,
        apkFile: File,
        abi: String = VocalizerModuleStorage.processAbi()
    ) {
        delegate.installApkToStorage(context, apkFile, abi)
        VocalizerModuleRecovery.recordWasInstalled(context)
    }
}

/**
 * استرداد وحدة Vocalizer إذا كانت مثبتة سابقاً ثم حُذفت:
 * - يعيد تنزيل الوحدة تلقائياً **مرة واحدة** فقط ويُبلغ المستخدم بالعربية.
 * - لا يمسّ إطلاقاً أصوات المستخدم المستوردة داخل `VocalizerEx2/`.
 */
object VocalizerModuleRecovery {
    private const val PREFS_NAME = "nateq_vocalizer_module"
    private const val KEY_WAS_INSTALLED = "was_installed"
    private const val KEY_AUTO_ATTEMPTED = "auto_reinstall_attempted"

    const val MSG_AUTO_REINSTALL_STARTED =
        "تم اكتشاف حذف وحدة محرك Vocalizer، " +
            "جارٍ إعادة التنزيل تلقائياً مع الحفاظ على أصواتك..."
    const val MSG_AUTO_REINSTALL_SUCCEEDED =
        "تمت إعادة تثبيت محرك Vocalizer تلقائياً بنجاح."
    const val MSG_AUTO_REINSTALL_FAILED =
        "تعذرت إعادة تثبيت محرك Vocalizer تلقائياً، " +
            "يمكنك إعادة المحاولة من إعدادات المحرك."

    fun interface RecoveryListener {
        fun onMessage(messageAr: String)
    }

    private val listeners = CopyOnWriteArraySet<RecoveryListener>()
    private val recovering = AtomicBoolean(false)

    @Volatile
    private var pendingNotice: String? = null

    fun addListener(listener: RecoveryListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: RecoveryListener) {
        listeners.remove(listener)
    }

    fun consumePendingNotice(): String? {
        val current = pendingNotice
        pendingNotice = null
        return current
    }

    private fun prefs(context: Context) =
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun recordWasInstalled(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_WAS_INSTALLED, true)
            .putBoolean(KEY_AUTO_ATTEMPTED, false)
            .apply()
    }

    fun wasPreviouslyInstalled(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        if (prefs(appCtx).getBoolean(KEY_WAS_INSTALLED, false)) {
            return true
        }
        return EmbeddedStorage.inventory(
            appCtx,
            EmbeddedStorage.Engine.VOCALIZER
        ).isCompleteVoicePresent
    }

    /**
     * يحاول حجز محاولة إعادة التنزيل التلقائي الوحيدة عند فقدان الوحدة.
     * يُرجع `true` مرة واحدة فقط حتى تُثبت الوحدة مجدداً.
     */
    @Synchronized
    fun consumeAutoReinstallNeeded(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        if (VocalizerModuleProvider.isAvailable(appCtx)) {
            return false
        }
        if (!wasPreviouslyInstalled(appCtx)) {
            return false
        }
        val p = prefs(appCtx)
        if (p.getBoolean(KEY_AUTO_ATTEMPTED, false)) {
            return false
        }
        p.edit().putBoolean(KEY_AUTO_ATTEMPTED, true).apply()
        return true
    }

    /**
     * يزيل وحدة Vocalizer الديناميكية فقط ويترك جميع الأصوات المستوردة
     * من المستخدم في `VocalizerEx2/` سليمة دون حذف.
     */
    fun uninstallModuleOnly(context: Context) {
        val appCtx = context.applicationContext ?: context
        VocalizerModuleStorage.uninstallLocalModule(appCtx)
        if (DynamicModuleInstaller.isInstalledFromPlayStore(appCtx)) {
            runCatching {
                SplitInstallManagerFactory.create(appCtx)
                    .deferredUninstall(
                        listOf(VocalizerModuleProvider.MODULE_NAME)
                    )
            }
        }
        VocalizerModuleProvider.resetCache()
        EngineHostClient.onStorageChanged()
        EnginePicker.invalidateAfterStorageChange(appCtx)
    }

    fun checkAndTriggerAutoReinstallIfNeeded(
        context: Context,
        startInstaller: (Context) -> Unit = { ctx ->
            VocalizerModuleInstaller.startInstall(ctx)
        },
        showToast: Boolean = true
    ): Boolean {
        val appCtx = context.applicationContext ?: context
        if (!consumeAutoReinstallNeeded(appCtx)) return false
        if (!recovering.compareAndSet(false, true)) return false

        notifyUser(appCtx, MSG_AUTO_REINSTALL_STARTED, showToast)
        lateinit var stateListener: DynamicModuleInstaller.StateListener
        stateListener = DynamicModuleInstaller.StateListener { state ->
            when (state) {
                is DynamicModuleInstaller.InstallState.Installed -> {
                    VocalizerModuleInstaller.removeListener(stateListener)
                    recovering.set(false)
                    notifyUser(appCtx, MSG_AUTO_REINSTALL_SUCCEEDED, showToast)
                }
                is DynamicModuleInstaller.InstallState.Failed -> {
                    VocalizerModuleInstaller.removeListener(stateListener)
                    recovering.set(false)
                    notifyUser(appCtx, MSG_AUTO_REINSTALL_FAILED, showToast)
                }
                is DynamicModuleInstaller.InstallState.Cancelled -> {
                    VocalizerModuleInstaller.removeListener(stateListener)
                    recovering.set(false)
                }
                else -> Unit
            }
        }
        VocalizerModuleInstaller.addListener(stateListener)
        startInstaller(appCtx)
        return true
    }

    private fun notifyUser(
        context: Context,
        message: String,
        showToast: Boolean
    ) {
        pendingNotice = message
        listeners.forEach { listener ->
            runCatching { listener.onMessage(message) }
        }
        if (!showToast) return
        val appCtx = context.applicationContext ?: context
        val main = Handler(Looper.getMainLooper())
        main.post {
            runCatching {
                Toast.makeText(appCtx, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    @VisibleForTesting
    fun resetForTest(context: Context) {
        recovering.set(false)
        pendingNotice = null
        prefs(context).edit().clear().apply()
    }
}
