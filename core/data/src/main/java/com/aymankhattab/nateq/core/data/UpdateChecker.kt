package com.aymankhattab.nateq.core.data

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import com.aymankhattab.nateq.core.common.AppDispatchers
import com.aymankhattab.nateq.util.NateqJson
import com.aymankhattab.nateq.util.optArray
import com.aymankhattab.nateq.util.optLong
import com.aymankhattab.nateq.util.optMember
import com.aymankhattab.nateq.util.optObject
import com.aymankhattab.nateq.util.optString
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * فحص التحديثات وتنزيل الـ APK الجديد من GitHub Releases.
 * يستخدم مستودع المشروع العام كخادم توزيع.
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val REPO = "aymankhattab41/Nateq-Releases"
    private const val RELEASES_API =
        "https://api.github.com/repos/$REPO/releases/latest"
    const val APK_NAME = "nateq.apk"

    /** بادئة أسماء مرفقات الـAPK المبنيّة لكل معمارية: `nateq-<abi>.apk`
     *  (انظر `splits.abi` و`outputFileName` في `app/build.gradle.kts`). */
    private const val ABI_APK_PREFIX = "nateq-"

    /** مدة بقاء نتيجة الفحص المخزَّنة قبل إعادة الاتصال (6 ساعات). */
    internal const val CACHE_TTL_MS = 6L * 60 * 60 * 1000

    /** عدد محاولات الفحص (أوليّ + إعادة على خطأ شبكة عابر). */
    private const val RETRY_ATTEMPTS = 2

    /** مهلة الانتظار قبل إعادة المحاولة بعد خطأ شبكة. */
    private const val RETRY_DELAY_MS = 1500L

    /** نتيجة فحص محفوظة — لا يُضغط واجهة GitHub إلا عند انقضاء المهلة. */
    private class CheckedAt(
        val timeMs: Long,
        val versionChecked: String,
        val result: CheckResult
    )

    @Volatile
    private var checkCache: CheckedAt? = null

    /** مصدر الزمن — حقنة اختبار لتقادم الكاش. */
    internal var nowProvider: () -> Long = { System.currentTimeMillis() }

    /** حفظ نتيجة للحصاد لاحقاً — خطأ الشبكة والجاهزية الناقصة لا يُخزَّنان. */
    internal fun rememberCheck(
        result: CheckResult,
        versionChecked: String,
        now: Long
    ) {
        if (result is CheckResult.NetworkError ||
            result is CheckResult.ReleaseNotReady
        ) {
            return
        }
        checkCache = CheckedAt(now, versionChecked, result)
    }

    /** تصفير الكاش يدوياً للاختبار أو التحديث الفوري. */
    internal fun clearCache() {
        checkCache = null
    }

    /** استرجاع نتيجة الفحص المخزَّنة ضمن [CACHE_TTL_MS] ولنفس النسخة، فقط
     *  للفحوص التلقائية ([preferCache]) — الفحص اليدوي يلتفّ عليه دائماً. */
    internal fun cachedCheck(
        versionChecked: String,
        now: Long,
        preferCache: Boolean
    ): CheckResult? = checkCache?.let { cached ->
        if (preferCache &&
            cached.versionChecked == versionChecked &&
            now - cached.timeMs < CACHE_TTL_MS
        ) {
            cached.result
        } else {
            null
        }
    }

    /** يجرد بادئة إصدار واحدة (v/V) إن وُجدت — لا حاجة إلا لها. */
    private fun stripVersionPrefix(value: String): String {
        val s = value.trim()
        return if (s.isNotEmpty() &&
            (s.first() == 'v' || s.first() == 'V')) {
            s.drop(1)
        } else {
            s
        }
    }

    /** مكوّنات نسخة كأرقام بعد نزع البادئة (غير الرقمية تتساقط). */
    private fun components(value: String): List<Int> =
        stripVersionPrefix(value).split('.').mapNotNull { it.toIntOrNull() }

    /** خلال مرحلة 0.x يُقصَد بالوسم الأحادي «v6» الإصدار «0.6.0» (الرقم هو
     *  الجزء الأوسط) — بلا هذه التسوية يُحسب «v6» أحدثَ من «0.6.0» خطأً
     *  رغم تطابقهما في الواقع. خارج مرحلة الصفر تبقى المقارنة SemVer قياسية. */
    private fun alignZeroRelease(
        remote: List<Int>, current: List<Int>
    ): Pair<List<Int>, List<Int>> = when {
        remote.size == 1 && current.size >= 2 && current[0] == 0 ->
            listOf(0, remote[0]) to current
        remote.size >= 2 && current.size == 1 && remote[0] == 0 ->
            remote to listOf(0, current[0])
        else -> remote to current
    }

    /** مقارنة SemVer لعنصري إصدار («v0.4.1»/«0.4.1») بلا البادئة: يرجع true
     *  إذا كان [remote] أحدث فعلاً من [current]. مكوّنٌ مكوّن بالأرقام مع
     *  تسوية مرحلة الصفر أعلاه، والجزء غير الرقمي في مكوّن يُتجاهل، والمكوّن
     *  المنقوص يُكمَّل بصفر. وسمٌ بلا أي رقم (مثل «latest») ليس تحديثاً أبداً.
     *  منطق نقي قابل للاختبار بلا أندرويد. */
    fun isNewerVersion(remote: String, current: String): Boolean {
        val (rParts, cParts) = alignZeroRelease(
            components(remote), components(current)
        )
        if (rParts.isEmpty()) return false
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }

    /** يحوّل اسم معمارية النظام إلى الاسم المطابق في مرفق الـAPK:
     *  `armeabi` تنسدل إلى `armeabi-v7a` (الاسم المبني)، وغير المعماريتين
     *  المدعومتين يُتجاهل. منطق نقي قابل للاختبار. */
    internal fun canonicalAbi(abi: String): String? = when (
        abi.trim().lowercase()
    ) {
        "arm64-v8a" -> "arm64-v8a"
        "armeabi-v7a", "armeabi" -> "armeabi-v7a"
        else -> null
    }

    /** أسماء أرفاق الـAPK المرشّحة لمعمارية الجهاز بترتيب الأفضلية، مشتقةٌ
     *  من [supportedAbis] (أولها المفضّل — 64-بت على الأجهزة الحديثة)،
     *  فلا يُنزَّل مرفق 32-بت فوق جهاز 64. منطق نقي قابل للاختبار. */
    internal fun deviceApkCandidates(
        supportedAbis: List<String> = Build.SUPPORTED_ABIS.toList()
    ): List<String> = supportedAbis
        .mapNotNull { canonicalAbi(it) }
        .distinct()
        .map { "$ABI_APK_PREFIX$it.apk" }

    /** نتيجة اختيار مرفق الـ APK. التمييز بين [Matched] و[Universal] يوضّح
     *  سبب القبول، أمّا [NoCompatible] فيمنع تقديم مرفق معمارية أخرى. */
    internal sealed class ApkPick<out T> {
        /** مرفق معمارية الجهاز (واحد من أسماء الأفضلية). */
        data class Matched<out T>(val asset: T) : ApkPick<T>()

        /** المرفق العام الشامل لكل المعماريات — متوافق دائماً. */
        data class Universal<out T>(val asset: T) : ApkPick<T>()

        /** لا مرفق متوافق: لا مطابق ولا عام، والموجود معمارية أخرى. */
        object NoCompatible : ApkPick<Nothing>()

        /** الملف القابل للتنزيل، أو null إن لم يوجد مرفق متوافق. */
        val assetOrNull: T?
            get() = when (this) {
                is Matched -> asset
                is Universal -> asset
                NoCompatible -> null
            }
    }

    /** مرفق معمارية بعينه (`nateq-<abi>.apk`) — غير المرفق العام
     *  `nateq.apk`. هذا بالضبط ما لا يجوز تقديمه لجهاز بمعمارية أخرى. */
    private fun isAbiSpecificApk(name: String): Boolean =
        name.endsWith(".apk", ignoreCase = true) &&
            !name.equals(APK_NAME, ignoreCase = true) &&
            name.startsWith(ABI_APK_PREFIX, ignoreCase = true)

    /** اختيار مرفق الـ APK المتوافق: معمارية الجهاز أولاً بترتيب الأفضلية
     *  ([preferredNames])، ثم المرفق العام الشامل ([APK_NAME]) — وهو متوافق
     *  مع كل معمارية — ثم الاسم القديم غير المرتبط بمعمارية. **لا** يُسقط
     *  إلى أي `.apk` عشوائي: مرفق `nateq-<abi>.apk` بمعمارية أخرى يُرفض
     *  صراحةً بـ[ApkPick.NoCompatible] بدل تنزيل ملف خاطئ. منطق نقي. */
    internal fun <T> pickApkAsset(
        assets: List<T>,
        preferredNames: List<String> = emptyList(),
        nameOf: (T) -> String
    ): ApkPick<T> {
        val apkAssets = assets.filter {
            nameOf(it).endsWith(".apk", ignoreCase = true)
        }
        if (apkAssets.isEmpty()) return ApkPick.NoCompatible
        for (preferred in preferredNames) {
            apkAssets.firstOrNull {
                nameOf(it).equals(preferred, ignoreCase = true)
            }?.let { return ApkPick.Matched(it) }
        }
        apkAssets.firstOrNull {
            nameOf(it).equals(APK_NAME, ignoreCase = true)
        }?.let { return ApkPick.Universal(it) }
        // اسم قديم عام (مثل legacy_app.apk) يبقى شاملاً ومتوافقاً؛ أما
        // nateq-<abi>.apk غير المطابق فهو معمارية مختلفة ولا يُقدَّم.
        apkAssets.firstOrNull { !isAbiSpecificApk(nameOf(it)) }
            ?.let { return ApkPick.Universal(it) }
        return ApkPick.NoCompatible
    }

    /** مرفق APK مكتمل التنزيل والرفع وجاهز للتوزيع. */
    internal data class CompletedApkAsset(
        val name: String,
        val downloadUrl: String,
        val size: Long,
        val state: String,
        val digest: String? = null,
        val rawObject: JsonObject? = null
    )

    /**
     * استخراج مرفقات الـ APK المكتملة فقط:
     * - ينتهي الاسم بـ `.apk`
     * - الحالة `state == "uploaded"` (استبعاد starter وما شابه)
     * - الحجم `size > 0` ورابط التنزيل غير فارغ
     */
    internal fun parseCompletedApkAssets(
        assetsArray: JsonArray?
    ): List<CompletedApkAsset> {
        if (assetsArray == null || assetsArray.size() == 0) {
            return emptyList()
        }
        val list = mutableListOf<CompletedApkAsset>()
        for (i in 0 until assetsArray.size()) {
            val obj = assetsArray.get(i).optObject() ?: continue
            val name = obj.optString("name")
            val state = obj.optString("state")
            val size = obj.optLong("size", 0L)
            val downloadUrl = obj.optString("browser_download_url")
            val isApk = name.endsWith(".apk", ignoreCase = true) &&
                !name.startsWith("neural-engine", ignoreCase = true) &&
                !name.startsWith("vocalizer-engine", ignoreCase = true) &&
                !name.startsWith("acapela-engine", ignoreCase = true) &&
                !name.startsWith("ocr", ignoreCase = true)
            val isUploaded = state.equals("uploaded", ignoreCase = true)
            if (isApk && isUploaded && size > 0L && downloadUrl.isNotBlank()) {
                val digest = obj.optMember("digest")?.optString()
                list.add(
                    CompletedApkAsset(
                        name = name,
                        downloadUrl = downloadUrl,
                        size = size,
                        state = state,
                        digest = digest,
                        rawObject = obj
                    )
                )
            }
        }
        return list
    }

    sealed class CheckResult {
        data class UpdateAvailable(
            val tag: String,
            val apkUrl: String,
            /** بصمة SHA-256 سداسية (بلا «sha256:») للـ APK المنشور، إن وردت
             *  في `assets[].digest` من GitHub. مطلوبة قبل التثبيت، وغيابها أو
             *  فراغها يُرفض صريحاً في `processCompletedDownload`. */
            val expectedSha256Hex: String? = null
        ) : CheckResult()
        object UpToDate : CheckResult()
        object NetworkError : CheckResult()

        /**
         * إصدار أحدث منشور لكنه قيد التجهيز أو لم تكتمل ملفاته بعد
         * (مرفقات فارغة، حالة starter، صفر بايت، أو غير APK).
         */
        data class ReleaseNotReady(
            val tag: String,
            val reason: String = ""
        ) : CheckResult()

        /** إصدار أحدث منشور لكن كل مرفقاته بمعمارية أخرى — لا يوجد ملف
         *  متوافق مع الجهاز، فلا يُقدَّم للمستخدم مرفق خاطئ. */
        object NoCompatibleVersion : CheckResult()
    }

    suspend fun check(
        currentVersionName: String,
        preferCache: Boolean = false,
        githubPat: String? = null
    ): CheckResult {
        val now = nowProvider()
        cachedCheck(currentVersionName, now, preferCache)?.let {
            return it
        }
        var result: CheckResult = CheckResult.NetworkError
        var attempt = 0
        while (attempt < RETRY_ATTEMPTS) {
            result = checkOnce(currentVersionName, githubPat)
            if (result !is CheckResult.NetworkError) break
            attempt++
            if (attempt < RETRY_ATTEMPTS) delay(RETRY_DELAY_MS)
        }
        rememberCheck(result, currentVersionName, nowProvider())
        return result
    }

    private suspend fun checkOnce(
        currentVersionName: String,
        githubPat: String? = null
    ): CheckResult =
        withContext(AppDispatchers.io) {
            try {
                val conn = URL(RELEASES_API)
                    .openConnection() as HttpURLConnection
                try {
                    conn.connectTimeout = 10_000
                    conn.readTimeout = 10_000
                    // GitHub يرفض الطلبات المجهولة (403 بتقييد المعدل): ترويسات
                    // هوية واضحة + Accept للنسخة الثالثة
                    // الحالية من واجهة Releases.
                    conn.setRequestProperty(
                        "User-Agent",
                        "Nateq/UpdateChecker"
                    )
                    conn.setRequestProperty(
                        "Accept",
                        "application/vnd.github.v3+json"
                    )
                    // GitHub PAT للمستودع الخاص — يضيف Authorization header
                    githubPat?.let { pat ->
                        if (pat.isNotBlank()) {
                            conn.setRequestProperty(
                                "Authorization", "Bearer $pat"
                            )
                        }
                    }
                    if (conn.responseCode != 200) {
                        return@withContext CheckResult.NetworkError
                    }
                    val body = conn.inputStream.bufferedReader()
                        .use { it.readText() }
                    // تجزئة استجابة GitHub عبر مظلة JSON الموحّدة (البند 3):
                    // استجابة فاسدة/غير كائنية تُعامل كخطأ شبكة
                    // كما كان JSONObject سابقاً.
                    val root = NateqJson.parseObject(body)
                        ?: return@withContext CheckResult.NetworkError
                    val tag = root.optString("tag_name")
                    // مقارنة SemVer مكوّن مكوّن (لا قراءةٌ حرفية للرقم
                    // الأول كما كان takeWhile الأمعور — كان يعلّق «v0.4.1»
                    // على الرقم 0 فيُعطَّل التنبيه لكل اللهجات SemVer).
                    if (!isNewerVersion(tag, currentVersionName)) {
                        return@withContext CheckResult.UpToDate
                    }
                    val assets = root.optArray("assets")
                    val rawAssetsCount = assets?.size() ?: 0
                    if (rawAssetsCount == 0) {
                        return@withContext CheckResult.ReleaseNotReady(
                            tag = tag,
                            reason = "EMPTY_ASSET_LIST"
                        )
                    }
                    val completedApkAssets = parseCompletedApkAssets(assets)
                    if (completedApkAssets.isEmpty()) {
                        return@withContext CheckResult.ReleaseNotReady(
                            tag = tag,
                            reason = "NO_COMPLETED_UPLOADED_ASSETS"
                        )
                    }
                    // معمارية الجهاز أولاً ثم المرفق العام الشامل — ولا شيء
                    // بعدهما: مرفق معمارية أخرى لا يُقدَّم كتحديث.
                    val apkAsset = pickApkAsset(
                        completedApkAssets,
                        preferredNames = deviceApkCandidates(),
                        nameOf = { it.name }
                    ).assetOrNull
                    // إصدار أحدث لكن بلا مرفق متوافق مع معمارية الجهاز:
                    // نُعلن عدم التوافق بدل تنزيل ملف معمارية أخرى.
                    if (apkAsset == null) {
                        return@withContext CheckResult.NoCompatibleVersion
                    }
                    val downloadUrl = apkAsset.downloadUrl
                    if (downloadUrl.isBlank()) {
                        return@withContext CheckResult.NetworkError
                    }
                    // بصمة الـ APK من `digest` الخاص بأصل GitHub: تُسجَّل
                    // ليُتحققَ منها بعد التنزيل وقبل فتح شاشة التثبيت.
                    // **بند 7.3:** GitHub لا يزوّد `assets[].digest` للـ APK
                    // (ميزة محجوزة لحاويات Docker) فكانت القيمة null دائماً
                    // ويتجاوز الفحص؛ نُكمل من سطر «SHA-256: …» في ملاحظات
                    // الإصدار الذي يدرجه سكربت النشر، أو بصمة من ملف
                    // SHA256SUMS مرفقٍ بالإصدار إن وُجد في نص الملاحظات.
                    val digestFromAsset = apkAsset.digest
                        ?.takeIf { it.startsWith("sha256:") }
                        ?.removePrefix("sha256:")
                    val expectedSha = digestFromAsset
                        ?: extractSha256FromReleaseNote(
                            root.optString("body"),
                            apkAsset.name
                        )
                    CheckResult.UpdateAvailable(
                        tag, downloadUrl, expectedSha
                    )
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                CheckResult.NetworkError
            }
        }

    /** مسار مجلد التخزين المحلي للتنزيلات.
     *  يستخدم التخزين الخارجي المُخصَّص للتطبيق (getExternalFilesDir) لأن
     *  DownloadManager على أندرويد 10+ يرفض الوجهات داخل app_internal
     *  (SecurityException: Unsupported path) ويقبل فقط مسارات
     *  التخزين الخارجي. قد يُعيد getExternalFilesDir null (تخزين مشفَّر
     *  أو ممتلئ) — نتداركه بمسار داخلي بدل انهيار File(null, …). */
    private fun downloadsDir(context: Context): File {
        val base = context.getExternalFilesDir(null)
            ?: context.filesDir
        return File(base, "downloads").apply {
            mkdirs()
        }
    }

    /** مسار ملف الـ APK المُنزَل. */
    fun downloadedApk(context: Context): File =
        File(downloadsDir(context), APK_NAME)

    data class DownloadProgress(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val percent: Int,
        val status: Int,
        val reason: Int
    )

    sealed class DownloadResult {
        data class Success(
            val apkFile: File,
            val sha256Verified: Boolean = true
        ) : DownloadResult()
        object ChecksumMismatch : DownloadResult()
        data class Failed(val status: Int, val reason: Int) : DownloadResult()
    }

    /**
     * حساب نسبة التنزيل المئوية بدقة وضمن المجال [0, 100].
     */
    fun calculatePercent(downloadedBytes: Long, totalBytes: Long): Int {
        if (totalBytes <= 0L || downloadedBytes <= 0L) return 0
        return ((downloadedBytes * 100L) / totalBytes)
            .toInt()
            .coerceIn(0, 100)
    }

    /**
     * استعلام تقدم التنزيل الحالي من DownloadManager.
     */
    fun queryProgress(
        context: Context,
        downloadId: Long
    ): DownloadProgress? {
        val dm = context.getSystemService(
            Context.DOWNLOAD_SERVICE
        ) as? DownloadManager ?: return null
        val cursor = runCatching {
            dm.query(DownloadManager.Query().setFilterById(downloadId))
        }.getOrNull() ?: return null

        return cursor.use { c ->
            if (c.moveToFirst()) {
                val sIdx = c.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val rIdx = c.getColumnIndex(DownloadManager.COLUMN_REASON)
                val dIdx = c.getColumnIndex(
                    DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR
                )
                val tIdx = c.getColumnIndex(
                    DownloadManager.COLUMN_TOTAL_SIZE_BYTES
                )
                val status = if (sIdx >= 0) c.getInt(sIdx) else -1
                val reason = if (rIdx >= 0) c.getInt(rIdx) else -1
                val downloaded = if (dIdx >= 0) c.getLong(dIdx) else 0L
                val total = if (tIdx >= 0) c.getLong(tIdx) else 0L
                val percent = calculatePercent(downloaded, total)

                DownloadProgress(
                    downloadedBytes = downloaded,
                    totalBytes = total,
                    percent = percent,
                    status = status,
                    reason = reason
                )
            } else {
                null
            }
        }
    }

    /**
     * إلغاء تنزيل جارٍ وحذف أي ملف جزئي.
     */
    fun cancelDownload(context: Context, downloadId: Long) {
        val dm = context.getSystemService(
            Context.DOWNLOAD_SERVICE
        ) as? DownloadManager
        runCatching { dm?.remove(downloadId) }
        val targetApk = downloadedApk(context)
        if (targetApk.exists()) {
            runCatching { targetApk.delete() }
        }
    }

    /**
     * يبدأ تنزيل الـ APK عبر DownloadManager ويُعيد معرّف التنزيل.
     * المستدعي يسجّل مستمع ACTION_DOWNLOAD_COMPLETE ويتفقّد الملف عند اكتماله.
     *
     * التفضيل الافتراضي Wi-Fi حصراً ([allowMetered]=false) يحفظ بيانات
     * المستخدم — يمر عبر [allowMetered]=true فقط حين يقر المستخدم صراحةً
     * وهو على شبكة هاتف مدفوعة؛ ولا يُسمح بالتجوال أبداً.
     */
    fun enqueueDownload(
        context: Context,
        apkUrl: String,
        allowMetered: Boolean = false,
        notificationVisibility: Int =
            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
    ): Long {
        val manager = context.getSystemService(
            Context.DOWNLOAD_SERVICE
        ) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle("Lord TTS update")
            .setAllowedOverMetered(allowMetered)
            .setAllowedOverRoaming(false)

        runCatching {
            request.setNotificationVisibility(notificationVisibility)
        }

        val destination = downloadedApk(context)
        if (destination.exists()) destination.delete()
        destination.parentFile?.mkdirs()
        val directOk = runCatching {
            request.setDestinationUri(Uri.fromFile(destination))
        }.isSuccess

        if (!directOk) {
            val publicOk = runCatching {
                request.setDestinationInExternalPublicDir(
                    android.os.Environment.DIRECTORY_DOWNLOADS,
                    APK_NAME
                )
            }.isSuccess

            if (!publicOk) {
                val extFiles = context.getExternalFilesDir(null)
                if (extFiles != null) {
                    val dest = File(downloadsDir(context), APK_NAME)
                    if (dest.exists()) dest.delete()
                    runCatching {
                        request.setDestinationUri(Uri.fromFile(dest))
                    }
                }
            }
        }

        return manager.enqueue(request)
    }

    /**
     * معالجة التنزيل المكتمل: الاستعلام من DownloadManager والتأكد من
     * نجاح الحالة ونسخ المحتوى والتحقق من SHA-256.
     */
    fun processCompletedDownload(
        context: Context,
        downloadId: Long,
        expectedSha256Hex: String?
    ): DownloadResult {
        // بصمة مفقودة أو فارغة تعني أنه لا يوجد ما يُتحقَّق منه: رفض صريح
        // بدل إرجاع نجاح غير موثّق (sha256Verified = false سابقاً).
        if (expectedSha256Hex.isNullOrBlank()) {
            Log.w(
                TAG,
                "Update rejected: expected SHA-256 digest is missing or blank"
            )
            return DownloadResult.ChecksumMismatch
        }

        val dm = context.getSystemService(
            Context.DOWNLOAD_SERVICE
        ) as? DownloadManager ?: return DownloadResult.Failed(-1, -1)

        val cursor = dm.query(
            DownloadManager.Query().setFilterById(downloadId)
        ) ?: return DownloadResult.Failed(-1, -1)

        var status = -1
        var reason = -1
        var localUriStr: String? = null
        cursor.use { c ->
            if (c.moveToFirst()) {
                val sIdx = c.getColumnIndex(DownloadManager.COLUMN_STATUS)
                if (sIdx >= 0) status = c.getInt(sIdx)
                val rIdx = c.getColumnIndex(DownloadManager.COLUMN_REASON)
                if (rIdx >= 0) reason = c.getInt(rIdx)
                val uIdx = c.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                if (uIdx >= 0) localUriStr = c.getString(uIdx)
            }
        }

        if (status != DownloadManager.STATUS_SUCCESSFUL) {
            return DownloadResult.Failed(status, reason)
        }

        val targetApk = downloadedApk(context)
        val srcFile = localUriStr?.let { Uri.parse(it) }?.let { uri ->
            if (uri.scheme == "file") uri.path?.let { File(it) } else null
        }
        val isSameFile = srcFile != null &&
            runCatching {
                srcFile.canonicalPath == targetApk.canonicalPath
            }.getOrDefault(false)

        val computedDigest: String?
        if (!isSameFile) {
            if (targetApk.exists()) targetApk.delete()
            computedDigest = copyDownloadToFileWithDigest(
                context, dm, downloadId, localUriStr, targetApk
            )
            if (computedDigest == null || !targetApk.isFile ||
                targetApk.length() == 0L
            ) {
                runCatching { dm.remove(downloadId) }
                return DownloadResult.Failed(status, reason)
            }
        } else {
            computedDigest = null
            if (!targetApk.isFile || targetApk.length() == 0L) {
                runCatching { dm.remove(downloadId) }
                return DownloadResult.Failed(status, reason)
            }
        }

        val matches = if (computedDigest != null) {
            constantTimeEquals(
                computedDigest.lowercase(),
                expectedSha256Hex.trim().lowercase()
            )
        } else {
            verifyApkSha256(targetApk, expectedSha256Hex)
        }

        if (!matches) {
            targetApk.delete()
            runCatching { dm.remove(downloadId) }
            return DownloadResult.ChecksumMismatch
        }

        if (!isSameFile) {
            runCatching { dm.remove(downloadId) }
        }
        return DownloadResult.Success(
            targetApk,
            sha256Verified = matches
        )
    }

    private fun copyDownloadToFileWithDigest(
        context: Context,
        dm: DownloadManager,
        downloadId: Long,
        localUriStr: String?,
        targetFile: File
    ): String? {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)

        fun copyStream(input: java.io.InputStream): Boolean = runCatching {
            DigestInputStream(input, md).use { dis ->
                targetFile.outputStream().use { fos ->
                    var r: Int
                    while (dis.read(buffer).also { r = it } != -1) {
                        fos.write(buffer, 0, r)
                    }
                }
            }
            true
        }.getOrDefault(false)

        // المحاولة 1: عبر openDownloadedFile المعتمدة رسمياً
        val pfdSuccess = runCatching {
            dm.openDownloadedFile(downloadId)?.use { pfd ->
                java.io.FileInputStream(pfd.fileDescriptor).use { input ->
                    copyStream(input)
                }
            } ?: false
        }.getOrDefault(false)

        if (pfdSuccess && targetFile.length() > 0L) {
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        // المحاولة 2: عبر مسار ملف محلي من COLUMN_LOCAL_URI
        if (!localUriStr.isNullOrBlank()) {
            val uri = Uri.parse(localUriStr)
            if (uri.scheme == "file") {
                val srcFile = uri.path?.let { File(it) }
                if (srcFile != null && srcFile.isFile &&
                    srcFile.length() > 0L
                ) {
                    val ok = runCatching {
                        srcFile.inputStream().use { input -> copyStream(input) }
                    }.getOrDefault(false)
                    if (ok && targetFile.length() > 0L) {
                        return md.digest().joinToString("") {
                            "%02x".format(it)
                        }
                    }
                }
            }
            // المحاولة 3: عبر ContentResolver إن كان المسار content://
            val contentOk = runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    copyStream(input)
                } ?: false
            }.getOrDefault(false)
            if (contentOk && targetFile.length() > 0L) {
                return md.digest().joinToString("") { "%02x".format(it) }
            }
        }

        return null
    }

    /**
     * التحقق من اسم الحزمة وتطابق التوقيع مع التطبيق الحالي قبل التثبيت.
     */
    fun verifyApkPackageAndSignature(
        context: Context,
        apkFile: File
    ): Boolean {
        if (!apkFile.isFile || apkFile.length() == 0L) return false
        val pm = context.packageManager
        val archiveInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNATURES
                )
            }
        }.getOrNull() ?: return false

        // 1. فحص اسم الحزمة المتوقع
        if (archiveInfo.packageName != context.packageName) {
            return false
        }

        // 2. فحص التوقيع المتوقع: غياب أي طرف رفض، لا قبول صامت
        val currentSignatures = getPackageSignatures(
            context,
            context.packageName
        )
        val archiveSignatures = extractSignaturesFromArchive(archiveInfo)
        return signaturesMatch(currentSignatures, archiveSignatures)
    }

    /** مقارنة شهادات التوقيع: غياب أي طرف مقارنة رفضٌ صريح، ولا يُعدّ
     *  غيابُ الطرفين تطابقاً. تُسجَّل أسباب الرفض فقط — لا بايتات الشهادات.
     *  منطق نقي قابل للاختبار بلا أندرويد. */
    internal fun signaturesMatch(
        current: List<ByteArray>,
        archive: List<ByteArray>
    ): Boolean {
        if (current.isEmpty()) {
            Log.w(
                TAG,
                "Signature check rejected: local certificates absent"
            )
            return false
        }
        if (archive.isEmpty()) {
            Log.w(
                TAG,
                "Signature check rejected: archive certificates absent"
            )
            return false
        }
        val matched = current.any { local ->
            archive.any { it.contentEquals(local) }
        }
        if (!matched) {
            Log.w(TAG, "Signature check rejected: certificates do not match")
        }
        return matched
    }

    private fun getPackageSignatures(
        context: Context,
        pkgName: String
    ): List<ByteArray> {
        return runCatching {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pi = pm.getPackageInfo(
                    pkgName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
                val info = pi.signingInfo ?: return emptyList()
                val list = mutableListOf<ByteArray>()
                info.apkContentsSigners?.forEach {
                    list.add(it.toByteArray())
                }
                info.signingCertificateHistory?.forEach {
                    list.add(it.toByteArray())
                }
                list
            } else {
                @Suppress("DEPRECATION")
                val pi = pm.getPackageInfo(
                    pkgName,
                    PackageManager.GET_SIGNATURES
                )
                pi.signatures?.map { it.toByteArray() } ?: emptyList()
            }
        }.getOrDefault(emptyList())
    }

    private fun extractSignaturesFromArchive(
        archiveInfo: PackageInfo
    ): List<ByteArray> {
        val list = mutableListOf<ByteArray>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = archiveInfo.signingInfo
            info?.apkContentsSigners?.forEach { list.add(it.toByteArray()) }
            info?.signingCertificateHistory?.forEach {
                list.add(it.toByteArray())
            }
        }
        if (list.isEmpty()) {
            @Suppress("DEPRECATION")
            archiveInfo.signatures?.forEach { list.add(it.toByteArray()) }
        }
        return list
    }

    /** فتح شاشة تثبيت النظام لملف APK محلي عبر FileProvider بعد التحقق. */
    fun promptInstall(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists() || apkFile.length() == 0L) return false
        if (!verifyApkPackageAndSignature(context, apkFile)) {
            return false
        }
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** يتحقق أن بصمة SHA-256 للـ APK المُنزَّل تطابق [expectedHex] المتوقعة
     *  (من `digest` في واجهة Releases). يعود false عند أي ملف مفقود/فارغ/
     *  غير مقروء أو تطابقٍ غير متحقق — والمقارنة سداسية ثابتة الزمن لمنع
     *  استنتاج أجزاء البصمة بالقياس. منطق نقي (لا أندرويد) قابل للاختبار. */
    fun verifyApkSha256(apkFile: File, expectedHex: String): Boolean {
        val expected = expectedHex.trim().lowercase()
        if (expected.isEmpty()) return false
        if (!apkFile.isFile || apkFile.length() == 0L) return false
        val actual = try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            apkFile.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var read = input.read(buffer)
                while (read >= 0) {
                    if (read > 0) digest.update(buffer, 0, read)
                    read = input.read(buffer)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            return false
        }
        return constantTimeEquals(actual, expected)
    }

    /** استخراج بصمة SHA-256 سداسية (64 حرفاً) من نص ملاحظات الإصدار —
     *  GitHub لا يوفر `assets[].digest` للـ APK (خاص بحاويات Docker)؛
     *  سكربت النشر يُدرج إما سطر «SHA-256: …» أو محتوى ملف SHA256SUMS
     *  (سطر يبدأ بالبصمة ثم اسم الملف): يُقبل النمطان معاً. تُعاد null
     *  عند غياب بصمة صالحة. منطق نقي. */
    fun extractSha256FromReleaseNote(
        text: String?,
        fileName: String = APK_NAME
    ): String? {
        if (text.isNullOrBlank()) return null
        val target = fileName.ifBlank { APK_NAME }
        // تُقبل البصمة فقط حين ترتبط صراحةً بالهدف (بند 3.9): إما سطر
        // «SHA-256: …» (أو «SHA-256=»)، وإما تنسيق SHA256SUMS
        // («البصمة  <اسم المرفق المختار>»). هكذا لا تُلتقط بصمةٌ عشوائية
        // من الملاحظات — كملف المصدر أو mapping — فتثبيت فاشل.
        val prefixed = Regex(
            "(?im)^[ \\t`]*SHA-?256[ \\t`]*[:=][ \\t`]*" +
                "([0-9a-f]{64})(?![0-9a-f])"
        ).find(text)
        prefixed?.let { return it.groupValues[1].lowercase() }
        val sums = Regex(
            "(?im)^[ \\t`]*([0-9a-f]{64})[` \\t]+" +
                Regex.escape(target)
        ).find(text)
        return sums?.groupValues?.get(1)?.lowercase()
    }

    /** مقارنة سداسية ثابتة الزمن (لا تقطع عند أول اختلاف). */
    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }
}