package com.aymankhattab.nateq

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.util.Base64
import android.util.Log

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * التحقق من سلامة التطبيق على مستويين (بند 16):
 *
 * 1. **فحص الإقلاع الخفيف** ([verifyStartupLocal]): التوقيع + فلاج
 *    debuggable فقط، على خيط خلفي وبلا شبكة — يبدأ بعد ظهور الواجهة ولا
 *    يؤجَّل.
 * 2. **الفحص الكامل الدوري** ([runFullCheck]): الطبقات الخمس أدناه، مرة
 *    بعد كل تثبيت/تحديث ثم كل 24 ساعة عبر [IntegrityCheckScheduler]،
 *    ونتيجته تُخزَّن مشفّرة في [IntegrityResultStore] وتُعاد استخدامها
 *    داخل المدة.
 *
 * الطبقات:
 * 1. توقيع الحزمة (Package Signature) — SHA-256 مقارنة بقيمة مرجعية.
 * 2. فلاج debuggable — يجب أن يكون false في Release.
 * 3. كشف الجذر (Root) — فحص مسارات su الشائعة + /proc mount points.
 * 4. كشف Frida/Xposed/أدوات التعديل — مكتبات أصلية محددة وملفات.
 * 5. Play Integrity API — تحقق تشخيصي غير حاجب (في الفحص الدوري فقط).
 */
object AppIntegrity {

    private const val TAG = "NateqIntegrity"

    // القيمة المرجعية لتوقيع SHA-256 للحزمة (Release keystore).
    const val PLACEHOLDER_SHA256 =
        "REPLACE_WITH_RELEASE_SIGNATURE_SHA256"

    internal var expectedSignatureSha256 =
        "79:3A:A5:31:F8:89:04:A1:9B:9C:1C:33:A6:7B:23:8F:31:42:92:63:" +
            "F5:D3:24:F9:5E:AE:CE:E8:81:1F:E8:C3"

    // قائمة المسارات الشائعة لـ su/binaries الجذر
    private val rootPaths = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/system/sbin/su",
        "/sbin/su",
        "/vendor/bin/su",
        "/su/bin/su",
        "/magisk/.core/bin/su",
        "/data/local/tmp/su",
        "/data/local/su",
        "/system/sd/xbin/su",
        "/system/bin/failsafe/su",
        "/data/local/xbin/su",
        "/data/local/bin/su",
        "/system/usr/we-need-root/su",
        "/system/app/Superuser.apk",
        "/system/app/Magisk.apk",
        "/system/xbin/daemonsu",
        "/system/etc/init.d/99SuperSUDaemon",
        "/cache/su",
        "/data/su"
    )

    // حزم أدوات الجذر المعروفة
    private val rootPackages = setOf(
        "com.noshufou.android.su",
        "com.noshufou.android.su.elite",
        "eu.chainfire.supersu",
        "com.koushikdutta.superuser",
        "com.thirdparty.superuser",
        "com.yellowes.su",
        "com.topjohnwu.magisk",
        "com.koushikdutta.rommanager",
        "com.koushikdutta.rommanager.license",
        "com.dimonvideo.luckypatcher",
        "com.chelpus.lackypatcher",
        "com.ramdroid.appquarantine",
        "com.ramdroid.appquarantinepro",
        "com.koushikdutta.superuser",
        "com.android.vending.billing.InAppBillingService.COIN"
    )

    // مكتبات أدوات التعديل والحقن المؤكدة (مطابقة الاسم المجرد فقط)
    internal val confirmedHookLibraries = setOf(
        "libfrida-gadget.so",
        "frida-agent.so",
        "frida-gadget.so",
        "libfrida.so",
        "frida-agent-32.so",
        "frida-agent-64.so",
        "frida-gadget-32.so",
        "frida-gadget-64.so",
        "libxposed.so",
        "libxposed_art.so",
        "libedhook.so",
        "libedhook-art.so",
        "libsandhook.so",
        "libsandhook-native.so",
        "libyahfa.so",
        "libpine.so",
        "libepic.so",
        "libwhale.so",
        "libsubstrate.so",
        "libdobby.so",
        "libdexmakerjfifre.so"
    )

    // أنماط مشبوهة لأسماء المكتبات فقط (تعتبر اشتباهاً تشخيصياً
    // لا دليلاً قاطعاً على التلاعب)
    private val suspiciousModulePatterns = listOf(
        "frida",
        "xposed",
        "substrate"
    )

    sealed class HookEvidence {
        object None : HookEvidence() {
            override fun toString(): String = "NONE"
        }

        data class Suspicion(
            val rule: String,
            val moduleName: String
        ) : HookEvidence() {
            override fun toString(): String = "SUSPICION($rule:$moduleName)"
        }

        data class Confirmed(
            val rule: String,
            val moduleName: String
        ) : HookEvidence() {
            override fun toString(): String = "CONFIRMED($rule:$moduleName)"
        }
    }

    data class IntegrityResult(
        val signaturePassed: Boolean,
        val nonDebuggablePassed: Boolean,
        val rootDetected: Boolean,
        val hookEvidence: HookEvidence,
        val playIntegrity: PlayIntegrityDiagnostic,
        val isOverallSafe: Boolean
    )

    enum class PlayIntegrityDiagnostic(val labelAr: String) {
        LIBRARY_NOT_FOUND("مكتبة Play Integrity غير مثبتة"),
        REQUEST_FAILED("فشل طلب رمز السلامة"),
        TOKEN_RECEIVED_UNVERIFIED(
            "تم استلام الرمز بدون تصديق خادمي موثوق"
        ),
        UNAVAILABLE("غير متوفر")
    }

    // ===== نقطة الدخول الرئيسية =====

    /** صلاحية النتيجة المخزنة قبل إعادة الفحص الكامل (24 ساعة). */
    const val FULL_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L

    @Volatile
    private var cachedResult: CachedResult? = null

    @Volatile
    private var resultStore: IntegrityResultStore? = null

    @Volatile
    private var lastLoggedSummary: String? = null

    private val fullCheckMutex = Mutex()

    private data class CachedResult(
        val result: IntegrityResult,
        val checkedAtMillis: Long,
        val versionCode: Long
    )

    /**
     * فحص الإقلاع الخفيف: التوقيع المحلي فقط (بلا شبكة ولا فحص
     * جذر/Hooks) على خيط خلفي. الفحص الكامل مؤجّل إلى [runFullCheck]
     * الدوري فلا يدفع التطبيق ثمنه في كل فتح.
     */
    suspend fun verifyStartupLocal(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            val signatureOk = checkSignature(context)
            val debuggableOk = !isDebuggable(context)
            val ok = signatureOk && debuggableOk
            if (!ok) {
                Log.e(
                    TAG,
                    "Startup integrity check FAILED — بيئة غير موثوقة"
                )
            }
            ok
        }

    /**
     * هل يلزم فحص كامل الآن؟ نعم في أول تشغيل بعد التثبيت/التحديث
     * (اختلاف versionCode المخزّن) أو بعد انقضاء [FULL_CHECK_INTERVAL_MS].
     */
    fun shouldRunFullCheck(
        context: Context,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        val stored = readStored(context) ?: return true
        if (stored.versionCode != currentVersionCode(context)) return true
        return !isFresh(stored.checkedAtMillis, nowMillis)
    }

    /**
     * الفحص الكامل (الدوري): التوقيع + debuggable + الجذر + Hooks +
     * Play Integrity، مع إعادة استخدام النتيجة المخزنة داخل 24 ساعة
     * لنفس الإصدار. [force] يتجاوز إعادة الاستخدام عند الحاجة.
     */
    suspend fun runFullCheck(
        context: Context,
        force: Boolean = false
    ): IntegrityResult = withContext(Dispatchers.IO) {
        fullCheckMutex.withLock { computeOrReuse(context, force) }
    }

    private fun computeOrReuse(
        context: Context,
        force: Boolean
    ): IntegrityResult {
        val now = System.currentTimeMillis()
        val versionCode = currentVersionCode(context)
        if (!force) {
            cachedResult?.let { cached ->
                if (cached.versionCode == versionCode &&
                    isFresh(cached.checkedAtMillis, now)
                ) {
                    return cached.result
                }
            }
            readStored(context)?.let { stored ->
                if (stored.versionCode == versionCode &&
                    isFresh(stored.checkedAtMillis, now)
                ) {
                    val result = storedToResult(stored)
                    cachedResult = CachedResult(
                        result,
                        stored.checkedAtMillis,
                        stored.versionCode
                    )
                    return result
                }
            }
        }

        val signatureOk = checkSignature(context)
        val debuggableOk = !isDebuggable(context)
        val rootDetected = isRooted(context)
        val hookEvidence = detectHooks(context)
        val piDiag = checkPlayIntegrityDiagnostic(context)

        // الاشتباه التشخيصي لا يعد عبثاً قاطعاً
        val isHookConfirmed = hookEvidence is HookEvidence.Confirmed
        val allOk = signatureOk && debuggableOk && !isHookConfirmed

        val result = IntegrityResult(
            signaturePassed = signatureOk,
            nonDebuggablePassed = debuggableOk,
            rootDetected = rootDetected,
            hookEvidence = hookEvidence,
            playIntegrity = piDiag,
            isOverallSafe = allOk
        )
        val checkedAt = System.currentTimeMillis()
        store(context).write(
            IntegrityResultStore.Stored(
                checkedAtMillis = checkedAt,
                versionCode = versionCode,
                signaturePassed = signatureOk,
                nonDebuggablePassed = debuggableOk,
                rootDetected = rootDetected,
                hookEvidence = hookEvidence.toString(),
                playIntegrity = piDiag.name,
                isOverallSafe = allOk
            )
        )
        cachedResult = CachedResult(result, checkedAt, versionCode)
        logIntegrityResult(result)
        return result
    }

    private fun isFresh(checkedAtMillis: Long, nowMillis: Long): Boolean {
        val age = nowMillis - checkedAtMillis
        return age >= 0L && age < FULL_CHECK_INTERVAL_MS
    }

    private fun store(context: Context): IntegrityResultStore {
        resultStore?.let { return it }
        val created = IntegrityResultStore(context.applicationContext)
        resultStore = created
        return created
    }

    private fun readStored(
        context: Context
    ): IntegrityResultStore.Stored? =
        runCatching { store(context).read() }.getOrNull()

    /**
     * وقت آخر فحص كامل مخزّن، أو null إن لم يوجد — يُشتقّ منه موعد
     * المنبه الدوري القادم في [IntegrityCheckScheduler.ensureScheduled].
     */
    internal fun lastFullCheckAtMillis(context: Context): Long? =
        readStored(context)?.checkedAtMillis?.takeIf { it > 0L }

    private fun currentVersionCode(context: Context): Long = try {
        val info = context.packageManager.getPackageInfo(
            context.packageName, 0
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    } catch (_: Exception) {
        -1L
    }

    private fun storedToResult(
        stored: IntegrityResultStore.Stored
    ): IntegrityResult = IntegrityResult(
        signaturePassed = stored.signaturePassed,
        nonDebuggablePassed = stored.nonDebuggablePassed,
        rootDetected = stored.rootDetected,
        hookEvidence = parseHookEvidence(stored.hookEvidence),
        playIntegrity = PlayIntegrityDiagnostic.values().firstOrNull {
            it.name == stored.playIntegrity
        } ?: PlayIntegrityDiagnostic.UNAVAILABLE,
        isOverallSafe = stored.isOverallSafe
    )

    /** يعيد بناء دليل الـ Hooks من نصّه المخزّن (NONE/SUSPICION/CONFIRMED). */
    internal fun parseHookEvidence(raw: String?): HookEvidence {
        if (raw.isNullOrBlank() || raw == "NONE") return HookEvidence.None
        val open = raw.indexOf('(')
        val close = raw.lastIndexOf(')')
        if (open <= 0 || close <= open) return HookEvidence.None
        val kind = raw.substring(0, open)
        val body = raw.substring(open + 1, close)
        val rule = body.substringBefore(':', "")
        val module = body.substringAfter(':', "")
        if (rule.isEmpty() || module.isEmpty()) return HookEvidence.None
        return when (kind) {
            "CONFIRMED" -> HookEvidence.Confirmed(rule, module)
            "SUSPICION" -> HookEvidence.Suspicion(rule, module)
            else -> HookEvidence.None
        }
    }

    /** يصفّر الحالة الثابتة بين الاختبارات فقط. */
    @androidx.annotation.VisibleForTesting
    internal fun resetForTesting() {
        cachedResult = null
        resultStore = null
        lastLoggedSummary = null
    }

    private fun logIntegrityResult(result: IntegrityResult) {
        val summary = "${result.signaturePassed}|" +
            "${result.nonDebuggablePassed}|" +
            "${result.rootDetected}|" +
            "${result.hookEvidence}|" +
            "${result.playIntegrity.name}|" +
            "${result.isOverallSafe}"

        if (summary == lastLoggedSummary) return
        lastLoggedSummary = summary

        val logMsg = "Integrity check: " +
            "signaturePassed=${result.signaturePassed} " +
            "nonDebuggablePassed=${result.nonDebuggablePassed} " +
            "rootDetected=${result.rootDetected} " +
            "hookEvidence=${result.hookEvidence} " +
            "playIntegrity=${result.playIntegrity.name} => " +
            "isOverallSafe=${result.isOverallSafe}"

        Log.i(TAG, logMsg)
        if (!result.isOverallSafe) {
            Log.e(TAG, "INTEGRITY WARNING — $logMsg")
        }
    }

    // ===== 1. تحقق التوقيع =====
    internal fun checkSignature(context: Context): Boolean {
        if (expectedSignatureSha256 == PLACEHOLDER_SHA256 ||
            expectedSignatureSha256.isBlank()
        ) {
            Log.e(TAG, "Signature check failed: placeholder signature")
            return false
        }
        try {
            val pkgInfo: PackageInfo = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
            val sigInfo = pkgInfo.signingInfo
            val signatures = mutableListOf<Signature>()
            sigInfo?.let { info ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.apkContentsSigners?.let { signatures.addAll(it) }
                    info.signingCertificateHistory?.let {
                        signatures.addAll(it)
                    }
                }
            }
            @Suppress("DEPRECATION")
            pkgInfo.signatures?.let { signatures.addAll(it.toList()) }

            if (signatures.isEmpty()) {
                Log.e(TAG, "No signatures found")
                return false
            }
            val digest = MessageDigest.getInstance("SHA-256")
            for (sig in signatures) {
                val bytes = sig.toByteArray()
                val hash = digest.digest(bytes)
                val hex = hash.joinToString(":") { "%02X".format(it) }
                if (hex.equals(expectedSignatureSha256, ignoreCase = true)) {
                    return true
                }
            }
            Log.e(TAG, "Signature mismatch")
            return false
        } catch (e: Exception) {
            Log.e(TAG, "Signature check failed", e)
            return false
        }
    }

    // ===== 2. فلاج debuggable =====
    private fun isDebuggable(context: Context): Boolean {
        val flags = context.applicationInfo.flags
        return (flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    // ===== 3. كشف الجذر =====
    private fun isRooted(context: Context): Boolean {
        for (path in rootPaths) {
            if (File(path).exists()) {
                val base = File(path).name
                Log.w(TAG, "Root binary found: $base")
                return true
            }
        }
        val pm = context.packageManager
        for (pkg in rootPackages) {
            try {
                pm.getPackageInfo(pkg, 0)
                Log.w(TAG, "Root package found: $pkg")
                return true
            } catch (_: PackageManager.NameNotFoundException) {
                // متوقع — الحزمة غير موجودة
            }
        }
        if (checkSystemRwMount()) return true
        if (hasTestKeysBuild() || hasDebugBuildType()) {
            Log.w(TAG, "Suspicious build configuration detected")
            return true
        }
        return false
    }

    // Build.TAGS/Build.TYPE بديل موثوق لخصائص النظام الداخلية على أندرويد.
    private fun hasTestKeysBuild(): Boolean =
        Build.TAGS?.contains("test-keys", ignoreCase = true) == true

    private fun hasDebugBuildType(): Boolean =
        Build.TYPE.lowercase(Locale.ROOT) in setOf("eng", "userdebug")

    private fun checkSystemRwMount(): Boolean {
        return try {
            val file = File("/proc/mounts")
            if (!file.exists()) false
            else {
                file.readText(StandardCharsets.UTF_8).lines().any { line ->
                    line.contains("/system") && line.contains("rw")
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    // ===== 4. كشف الـ Hooks والمكتبات المشبوهة بدقة =====
    internal fun detectHooks(context: Context): HookEvidence {
        val mapsEvidence = scanMapsForSuspiciousLibs()
        if (mapsEvidence is HookEvidence.Confirmed) return mapsEvidence

        val filesEvidence = checkFridaFiles()
        if (filesEvidence is HookEvidence.Confirmed) return filesEvidence

        val xposedEvidence = checkXposedFiles()
        if (xposedEvidence is HookEvidence.Confirmed) return xposedEvidence

        val pkgEvidence = checkFridaPackages(context)
        if (pkgEvidence is HookEvidence.Confirmed) return pkgEvidence

        // إن وُجد اشتباه من الـ maps يوثَّق تشخيصياً
        if (mapsEvidence is HookEvidence.Suspicion) return mapsEvidence
        if (filesEvidence is HookEvidence.Suspicion) return filesEvidence
        if (xposedEvidence is HookEvidence.Suspicion) return xposedEvidence

        return HookEvidence.None
    }

    internal fun scanMapsForSuspiciousLibs(): HookEvidence {
        val file = File("/proc/self/maps")
        if (!file.exists() || !file.canRead()) return HookEvidence.None
        return try {
            val lines = file.readLines(StandardCharsets.UTF_8)
            analyzeMapsLines(lines.asSequence())
        } catch (_: Exception) {
            HookEvidence.None
        }
    }

    /**
     * تحليل أسطر /proc/self/maps دون البحث السطحي في المسارات الكاملة
     * لتلافي الإيجابيات الكاذبة من مسارات عادية تحوي كلمة hook أو sandbox.
     */
    internal fun analyzeMapsLines(lines: Sequence<String>): HookEvidence {
        var suspicion: HookEvidence.Suspicion? = null
        for (line in lines) {
            val evidence = parseMapsLineForHook(line) ?: continue
            if (evidence is HookEvidence.Confirmed) {
                return evidence
            }
            if (evidence is HookEvidence.Suspicion && suspicion == null) {
                suspicion = evidence
            }
        }
        return suspicion ?: HookEvidence.None
    }

    internal fun parseMapsLineForHook(line: String): HookEvidence? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null
        val tokens = trimmed.split(Regex("\\s+"), limit = 6)
        if (tokens.size < 6) return null
        val rawPath = tokens[5].trim()
        if (!rawPath.startsWith("/")) return null

        val pathWithoutDeleted = if (rawPath.endsWith(" (deleted)")) {
            rawPath.removeSuffix(" (deleted)").trim()
        } else {
            rawPath
        }

        val baseName = File(pathWithoutDeleted).name.lowercase(Locale.ROOT)
        if (baseName.isEmpty()) return null

        // 1. مطابقة المكتبات المؤكدة
        if (confirmedHookLibraries.contains(baseName)) {
            return HookEvidence.Confirmed("CONFIRMED_HOOK_MODULE", baseName)
        }

        // 2. فحص الأنماط المشبوهة لاسم المكتبة فقط
        for (pattern in suspiciousModulePatterns) {
            if (baseName.contains(pattern)) {
                return HookEvidence.Suspicion(
                    "SUSPICIOUS_MODULE_NAME",
                    baseName
                )
            }
        }

        return null
    }

    private fun checkFridaFiles(): HookEvidence {
        val fridaFiles = listOf(
            "/data/local/tmp/frida-server",
            "/data/local/tmp/frida-server-",
            "/data/local/tmp/re.frida.server",
            "/data/data/re.frida.server",
            "/data/data/com.frida.frida-server"
        )
        for (f in fridaFiles) {
            val file = File(f)
            if (file.exists()) {
                val sanitized = file.name
                return HookEvidence.Confirmed("FRIDA_SERVER_FILE", sanitized)
            }
        }
        return HookEvidence.None
    }

    internal fun checkXposedFiles(): HookEvidence {
        if (File("/system/bin/init.xposed").exists() ||
            File("/system/xbin/init.xposed").exists()
        ) {
            return HookEvidence.Confirmed("XPOSED_INIT_BINARY", "init.xposed")
        }
        return HookEvidence.None
    }

    private fun checkFridaPackages(context: Context): HookEvidence {
        val pm = context.packageManager
        val fridaPackages = setOf(
            "re.frida.server",
            "com.frida.frida-server",
            "org.frida.frida-server"
        )
        for (pkg in fridaPackages) {
            try {
                pm.getPackageInfo(pkg, 0)
                return HookEvidence.Confirmed("FRIDA_PACKAGE", pkg)
            } catch (_: PackageManager.NameNotFoundException) {
                // متوقع
            }
        }
        return HookEvidence.None
    }

    // ===== 5. Play Integrity API (فحص تشخيصي غير حاجز) =====
    private fun checkPlayIntegrityDiagnostic(
        context: Context
    ): PlayIntegrityDiagnostic {
        return try {
            val integrityManagerFactoryClass = Class.forName(
                "com.google.android.play.integrity.IntegrityManagerFactory"
            )
            val integrityManagerClass = Class.forName(
                "com.google.android.play.integrity.IntegrityManager"
            )
            val integrityTokenRequestClass = Class.forName(
                "com.google.android.play.integrity.IntegrityTokenRequest"
            )
            val integrityTokenResponseClass = Class.forName(
                "com.google.android.play.integrity.IntegrityTokenResponse"
            )
            val tasksClass = Class.forName(
                "com.google.android.gms.tasks.Tasks"
            )
            val taskClass = Class.forName(
                "com.google.android.gms.tasks.Task"
            )

            val createMethod = integrityManagerFactoryClass.getMethod(
                "create", Context::class.java
            )
            val integrityManager = createMethod.invoke(null, context)

            val builderClass = Class.forName(
                "com.google.android.play.integrity." +
                    "IntegrityTokenRequest\$Builder"
            )
            val builder = integrityTokenRequestClass
                .getMethod("builder").invoke(null)
            builderClass.getMethod(
                "setCloudProjectNumber", Long::class.java
            ).invoke(builder, 0L)
            builderClass.getMethod("setNonce", String::class.java)
                .invoke(builder, generateNonce())
            val request = builderClass.getMethod("build").invoke(builder)

            val requestMethod = integrityManagerClass.getMethod(
                "requestIntegrityToken",
                integrityTokenRequestClass
            )
            val task = requestMethod.invoke(integrityManager, request)

            val awaitMethod = tasksClass.getMethod(
                "await",
                taskClass,
                java.lang.Long.TYPE,
                java.util.concurrent.TimeUnit::class.java
            )
            val response = awaitMethod.invoke(
                null,
                task,
                5L,
                java.util.concurrent.TimeUnit.SECONDS
            )

            val tokenMethod = integrityTokenResponseClass
                .getMethod("token")
            val token = tokenMethod.invoke(response) as? String
            if (!token.isNullOrEmpty()) {
                Log.i(
                    TAG,
                    "Play Integrity token received (len=${token.length}) — " +
                        "تشخيص محلي بدون تصديق خادمي"
                )
                PlayIntegrityDiagnostic.TOKEN_RECEIVED_UNVERIFIED
            } else {
                PlayIntegrityDiagnostic.REQUEST_FAILED
            }
        } catch (_: ClassNotFoundException) {
            PlayIntegrityDiagnostic.LIBRARY_NOT_FOUND
        } catch (e: Exception) {
            Log.w(TAG, "Play Integrity diagnostic check: ${e.message}")
            PlayIntegrityDiagnostic.REQUEST_FAILED
        }
    }

    private fun generateNonce(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP)
    }
}
