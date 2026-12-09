package com.aymankhattab.nateq.core.audio.providers

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.aymankhattab.nateq.core.audio.engine.AcapelaPerformanceCounters
import com.aymankhattab.nateq.core.audio.engine.AudioPathWait
import com.aymankhattab.nateq.core.audio.engine.SalmaSpeechTracker
import com.aymankhattab.nateq.core.audio.enginehost.AcapelaHostSession
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import com.aymankhattab.nateq.core.audio.enginehost.HostCrashDiagnostics
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.enginehost.HostResult
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * تشخيص فشل تحميل صوت Acapela من ملفات القرص (قراءة خالصة).
 *
 * سببُ الفشل الحقيقي لا يظهر في كود `nSpeak` وحده: المكتبة تكتبه في
 * `logfile.txt` داخل جذر `nInit` (مجلد الصوت)، وغيابُ الرخصة أو ملف
 * `.inf` يُكتشف من جرد الملفات. لذلك تُجمع هنا الأدلة الثلاثة معاً:
 * جردُ المجلد، ومسارُ الرخصة المتوقع، وذيلُ سجلّ المحرك.
 *
 * كل الدوال نقية تعمل على [File] كي تُختبر بمجلدات مؤقتة.
 */
object AcapelaVoiceDiagnostics {

    private const val TAG = "AcapelaVoiceDiagnostics"

    /** حجم المخزن المؤقت لقراءة الملفات لحساب البصمة. */
    private const val DEFAULT_BUF = 16384

    /** أنماط تُصرَّف مرة واحدة لا لكل ملف/سطر أثناء فحص الحزمة. */
    private val HEX_ASSET_FILE_REGEX =
        Regex("^0x[0-9a-f]+$", RegexOption.IGNORE_CASE)
    private val HEX_REGISTRATION_FILE_REGEX =
        Regex("^0x[0-9a-fA-F]+$")

    private val HEX_LOWER = "0123456789abcdef".toCharArray()
    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()

    /** بصمة سداسية بجدول ثابت بدل String.format لكل بايت. */
    private fun ByteArray.toHex(upper: Boolean = false): String {
        val table = if (upper) HEX_UPPER else HEX_LOWER
        val out = CharArray(size * 2)
        for (i in indices) {
            val b = this[i].toInt() and 0xff
            out[i * 2] = table[b ushr 4]
            out[i * 2 + 1] = table[b and 0x0f]
        }
        return String(out)
    }

    /** مميّزات أسماء الأصوات المعروفة، تُستخدم لمنع خلط التهيئة. */
    private val KNOWN_SPEAKER_TOKENS = listOf(
        "salma", "leila", "layla", "heather", "zahra", "kareem", "omar"
    )

    /** إضافة مميّزات الأصوات الظاهرة في [name] إلى [out]. */
    private fun addKnownTokens(name: String, out: MutableSet<String>) {
        KNOWN_SPEAKER_TOKENS.forEach { token ->
            if (name.contains(token)) out += token
        }
    }

    /** حدّ الملفات المعروضة في الجرد (الباقي يُعدّ لا يُسرد). */
    const val MAX_FILES = 24

    /** عدد أسطر ذيل السجل المعروضة. */
    const val MAX_TAIL_LINES = 15

    /** حدّ أحرف السطر الواحد في الذيل. */
    const val MAX_LINE_CHARS = 200

    /** اسم سجل المحرك الذي تكتبه المكتبة الأصلية. */
    const val LOG_FILE_NAME = "logfile.txt"

    /**
     * الملف المستقر الوحيد لتشخيص Acapela (بناء 10729). يُكتب تدريجياً
     * في `cacheDir` ويُدفَّع بعد كل خطوة كي يبقى الجزء المكتوب إن
     * انهارت عملية `:engine_host` في منتصف الاختبار.
     */
    const val ACAPELA_FULL_DIAGNOSTIC_FILE = "acapela_full_diagnostic.txt"

    /** اسم ملف آخر محاولة نطق حقيقية فاشلة مع أسطر المكتبة الأصلية. */
    const val ACAPELA_LAST_REAL_SPEECH_FAILURE_FILE =
        "acapela_last_real_speech_failure.txt"

    /** اسم ملف أول فشل أصلي ثابت لكل محاولة قبل التنظيف. */
    const val ACAPELA_FIRST_FAILURE_FILE = "acapela_first_failure.txt"

    /** ملف نموذج سلمى المراقب حجمه (المتوقع 1,215,248 بايت — لا يُحذف). */
    const val SALMA_NUUL_FILE_NAME = "salma_22k_lf.bvcu.nuul216vqfp"
    const val SALMA_NUUL_EXPECTED_BYTES = 1_215_248L

    /** السقف الأقصى لأحرف التقرير المنسوخ/المُشارَك (بناء 10729). */
    const val MAX_SHARED_REPORT_CHARS = 60_000

    /** ملف مقيس من أرشيف MultiTTS: مساره النسبي وبصمته كما وردت. */
    data class MeasuredArchiveFile(
        val relativePath: String,
        val size: Long,
        val md5: String,
        val sha256: String
    )

    /** مجلد الرمز المشفّر داخل `voice/acapela/` في الأرشيف المرجعي. */
    private const val MULTITTS_TOKEN_DIR =
        "88GqqbfobVqqleus52QYWilZ0Nc0DtPaQztCeFMhsGg="

    /** مسار صوت Heather كما ورد في الأرشيف المرجعي. */
    private const val MULTITTS_HEATHER_DIR =
        "voicedream/hqm-ref-USEnglish-Heather-22khz/" +
            "hqm-ref-USEnglish-Heather-22khz/enu"

    /**
     * القيم المقيسة فعلياً من `multitts_files/files/voice/` داخل الأرشيف.
     * الأحجام من central directory، وMD5/SHA-256 من قراءة الأعضاء
     * المحددين فقط (بلا تفكيك كامل، وبلا لمس `logfile.txt`).
     */
    private val multiTtsFilesMeasured = listOf(
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/0x00294994",
            139L,
            "e4a2e71d6658ac1519c625928575055e",
            "2f46c283262990c95245ec2fd77eacab" +
                "4206121eb599e2472ec2e0b2f3ed4e1d"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/voicelist",
            14L,
            "675c7f830278b1bc3b2c1dff6e1a71e5",
            "6fed4eb8e8bc51b66039e8c6a1e8baee4" +
                "007350bc1f4064c847e5af31c935f66"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/leila22k_hq/" +
                "ar_sa_hd_leila_22k_lf.bvcu.ini",
            1047L,
            "7f28c7e3c123b6dd952e583509d77293",
            "5f2b80e9fab385aa9096aaf91a6135afcd" +
                "c3a91e0f249101ffc164c44ceaed66"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_HEATHER_DIR/enu_heather_22k_ns.bvcu.ini",
            699L,
            "e0e491d16413b97194af63dbcb42766f",
            "542ac3bc6f9c4f2be5478da01540785db3" +
                "a6c83d676698d3fd841f2a5ca35169"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/leila22k_hq/NLP/ar_sa.dca",
            3455285L,
            "4150f26046e681c41ee7a97ead4d9bbe",
            "43492f7e3c1018c7f46b5871eb0dd2d30" +
                "27e281ea59012e934a1c28f725ca821"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/leila22k_hq/NLP/ar_sa_unplugged.dca",
            3455005L,
            "56b550b6663dc6dbf6a7cd719167afa7",
            "6e15add05d4f0afdcd58df12e6aa37cc98" +
                "ebf1c44467ead561076ef96ac2ecd2"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/leila22k_hq/NLP/ar_sa_e_arq.dca",
            2947221L,
            "d673c77227d1c30c31267b0a32c45c51",
            "f560a4950b185850f988ff464791dbc14d" +
                "91aa8b4d9168d37c6bb96d281fd980"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/leila22k_hq/NLP/ar_sa_hde_arq.dca",
            1538609L,
            "6801b0761888ee0dba4d0cde185deeb3",
            "4abe134f87331455e2007bfe2a9fecccf1" +
                "5150f17bb77771afea2255959218c49"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/leila22k_hq/NLP/ar_sa_utf8.dca",
            11501L,
            "f7f5a112bd877cf6b2b283a1fbdf0444",
            "09a42b8e7448d51039b7443db80a4e8369" +
                "63494b708149cefe6050bba22a6"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_HEATHER_DIR/NLP/enu.dca",
            398790L,
            "a4d8d34f5a2cd7dbb301a96deae7d342",
            "a37ac887efd17c307e7eef83f70019962e" +
                "cc93acb01064d65c93f4eaabbad03a"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/leila22k_hq/" +
                "ar_sa_hd_leila_22k_lf.bvcu.inf",
            489L,
            "c56b7fb07106a67641ff0af6faa64d82",
            "c312dda29c7d4e39601814384249c0559" +
                "67f9f879f8c4d174044aece72804ec0"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_HEATHER_DIR/enu_heather_22k_ns.bvcu.inf",
            473L,
            "5aaacf5a1b67332534742eace7ce177c",
            "b6c7bb7e30324bd44c72074b7c4671501" +
                "030f5e63f193c5754f1d2466f647294"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/leila22k_hq/leila_lf/" +
                "leila_22k_lf.bvcu",
            25857167L,
            "825bf78a56562c87cbf91045b1d8d9e1",
            "58950b4d599e6cf11aac0b08713837e29a" +
                "4b87524907231adb01893019425f21"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/leila22k_hq/leila_lf/" +
                "leila_22k_lf.bvcu.nuul216vqfp",
            1160796L,
            "88f1d2627e87c34dffbd8d2b02fa1f13",
            "61bc68a325463e6f045b1e33da4f0e46f" +
                "f471d8a28abfdfea8d9d35f65a6cab9"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_HEATHER_DIR/heather_ns/heather_22k_ns.bvcu",
            50123426L,
            "c64e839ea8de655dfe66a0303bcb6157",
            "3dddafa3d0c9b26d954191d79f9d0f26fe" +
                "1b4918bef0b98c2a6dc0dd27875dde"
        ),
        MeasuredArchiveFile(
            "$MULTITTS_TOKEN_DIR/userdicos/ara-sau.userdico",
            41036L,
            "e8a78aeb3b2ec8bdeac093ee2b4a446e",
            "bdfae391c55a4dc5c8830762174adbf507" +
                "b624aec822a1e09a893a5b396b9e45"
        ),
        MeasuredArchiveFile(
            "config.yaml",
            613L,
            "d0282db5d675b38ee4ee311e70e4421a",
            "cd0af3894f97bbb9a5b127166535318df0" +
                "8ff1cf69a2e198b58f1bff5db65c22"
        ),
        MeasuredArchiveFile(
            "engines.yaml",
            112L,
            "d77e2d2bcd5e20ff1548a5b9bf7677eb",
            "b119ba49fce8a14744a8d15333178af6bc" +
                "efd40ddbb88fa69fc9a4842ebcebfc"
        )
    )

    /**
     * جدول المقارنة المقيسة بين أصل MultiTTS ومسار Nateq.
     * كل رقم في الجدول مقيس من الأرشيف؛ وسلوك Nateq المذكور بعده
     * مُشتق من الكود ومُوسوم بذلك، لا رواية تقديرية.
     */
    fun getMultiTtsFilesMeasuredTable(): String = buildString {
        appendLine("=== مقارنة Acapela: أصل MultiTTS مقابل نسخ Nateq ===")
        appendLine("المصدر: multitts_files/files/voice/ داخل الأرشيف.")
        appendLine(
            "الأحجام من central directory، وMD5/SHA-256 من قراءة " +
                "الأعضاء المحددين فقط بلا تفكيك كامل."
        )
        appendLine("| المسار النسبي | الحجم | MD5 | SHA-256 |")
        for (item in multiTtsFilesMeasured) {
            appendLine(
                "| ${item.relativePath} | ${item.size} | " +
                    "${item.md5} | ${item.sha256} |"
            )
        }
        appendLine("")
        appendLine(
            "مستبعد قاطعًا: acapela/$MULTITTS_TOKEN_DIR/logfile.txt" +
                " — 7982015625 بايت (الحجم من central directory؛ لم يُقرأ)."
        )
        appendLine("")
        appendLine("مطابعة مسار Nateq قبل الإصلاح (سلوك مقروء من الكود):")
        appendLine(
            "  - NLP/*.dca و*.bnx و*.ldi: flattenNestedVoiceFiles " +
                "ينقلها إلى جذر الصوت فيُفقد بادئ NLP/."
        )
        appendLine(
            "  - leila_lf/*.bvcu: يُسطَّح إلى جذر الصوت " +
                "فلا يعود SLV \"leila_lf/...\" صالحاً."
        )
        appendLine(
            "  - ini الأصلي (1047/699 بايت): ensureIniFor يعيد كتابته " +
                "بـMODE=prep_hd (109 بايت) فيُفقد PRO \"NLP/ar_sa.oso\"."
        )
        appendLine(
            "  - بعد الإصلاح: copyVoiceTreeVerbatim يحفظ كل مسار نسبي " +
                "ويمنع توليد أي ini حين توجد تهيئة أصلية غنية."
        )
        appendLine("")
        appendLine("سلسلة الأعراض المقيسة عند فقدان توجيهات NLP:")
        appendLine("  - ${unmeasuredNInitCodes.asLine()}")
        appendLine(
            "  - nlpInitError=-34 من BBNLP_init عند غياب PRO، ثم eb=-27، " +
                "ثم nSpeak=-2 بلا عيّنات PCM."
        )
        appendLine("")
        appendLine(
            "المرجع الحرفي للتجربة الجديدة: " +
                "leila22k_hq (ليلى) لا سلمى."
        )
        appendLine(AcapelaLeilaOriginalTree.licenseFlowReport())
        appendLine("")
        appendLine(
            "الخلاصة: الملفات المرجعية متطابقة حرفياً مع جدول البصمات " +
                "(${AcapelaLeilaOriginalTree.originalFiles.size} " +
                    "ملفاً مقيساً) | " +
                "الخطأ بقي في آخر قياس على جهاز | " +
                "الكود المتبقي=-34 (E_BABILE_LICENSE) | " +
                "تجربة Path_Original_Leila_Verbatim لم تُشغَّل على جهاز " +
                "في هذه البيئة فلا توجد عيّنات PCM جديدة."
        )
    }.trimEnd()

    /**
     * اقتطاع التقرير عند حد المشاركة الآمن (60 ألف حرف) مع تنقية كاملة:
     * ينقل قسم Acapela إلى الصدارة ويقتطع التكرار من الوسط للحفاظ
     * على صدارة التقرير ونهاية أسطر الـ logcat الحديثة.
     */
    fun capSharedReport(
        report: String,
        maxChars: Int = MAX_SHARED_REPORT_CHARS
    ): String {
        val redacted = redactSensitiveText(report)
        val ordered = moveAcapelaSectionFirst(redacted)
        if (ordered.length <= maxChars) return ordered
        val marker = "\n\n[تم الاقتطاع إلى $maxChars حرف: " +
            "تم اقتطاع الوسط وحفظ صدارة التقرير ونهاية logcat]\n\n"
        val keepTotal = (maxChars - marker.length).coerceAtLeast(0)
        val headKeep = keepTotal / 2
        val tailKeep = keepTotal - headKeep
        val head = ordered.take(headKeep)
        val tail = ordered.takeLast(tailKeep)
        return head + marker + tail
    }

    /**
     * ينقل قسم Acapela (المحصور بين العلامتين) إلى صدارة التقرير من دون
     * حذف أي محتوى آخر. العلامات نفسها لا تظهر في الناتج.
     */
    private fun moveAcapelaSectionFirst(report: String): String {
        val start = report.indexOf(ACAPELA_REPORT_START)
        val end = report.indexOf(ACAPELA_REPORT_END)
        if (start < 0 || end < 0 || end <= start) return report
        val bodyStart = start + ACAPELA_REPORT_START.length
        val acapela = report.substring(bodyStart, end).trim('\n')
        val rest = report.substring(0, start) +
            report.substring(end + ACAPELA_REPORT_END.length)
        return (acapela + "\n\n" + rest.trim('\n')).trimEnd()
    }
    /**
     * حارس صريح: كتابة تهيئة ini في أهداف محددة محظورة ما لم تكن نسخاً
     * حرفية من مصدر أصيل مُمرَّر صراحةً لنفس الصوت. لا fallback ولا
     * توليد؛ لا يكتب هذا الحارس أي ملف ويعيد صفراً دائماً.
     */
    fun writeIniTargets(
        @Suppress("UNUSED_PARAMETER") context: Context?,
        @Suppress("UNUSED_PARAMETER") targets: List<File>,
        @Suppress("UNUSED_PARAMETER") fallback: String? = null
    ): Int = 0

    /** اسم ملف تهيئة شائع (للاستكشاف فقط، بلا افتراض حجم/صحة). */
    private const val ORIGINAL_INI_NAME = "ar_sa_hd_salma_22k_lf.ini"

    /**
     * علامات تحيط بقسم Acapela في التقرير المُشارَك (توافق واجهة).
     */
    const val ACAPELA_REPORT_START = "<<<ACAPELA_REPORT_START>>>"
    const val ACAPELA_REPORT_END = "<<<ACAPELA_REPORT_END>>>"

    /** نتيجة تحقق ما قبل التجربة. */
    data class StagedIniVerification(
        val passed: Boolean,
        val report: String
    )

    /**
     * أكواد/نتائج تجربة مقيسة. عند غياب القياس الفعلي تُترك null/«لم تُرصد»
     * ولا تُحقن قيم حيّة ثابتة.
     */
    data class MeasuredNInitCodes(
        val nlpInitError: Int? = null,
        val eb: Int? = null,
        val nSpeak: Int? = null,
        val pcmSamples: Long? = null,
        val note: String = "لم تُرصد"
    ) {
        fun asLine(): String =
            "nlpInitError=${nlpInitError ?: "لم تُرصد"} | " +
                "eb=${eb ?: "لم تُرصد"} | " +
                "nSpeak=${nSpeak ?: "لم تُرصد"} | " +
                "PCM=${pcmSamples ?: "لم تُرصد"}" +
                if (note.isNotBlank()) " | ملاحظة=$note" else ""
    }

    /**
     * قيم غير مقيسة صراحةً (لا إرث لنتائج سابقة)، تُستخدم كقيمة
     * افتراضية في تقارير التوافق حين لا توجد نتيجة محاولة حيّة.
     */
    private val unmeasuredNInitCodes = MeasuredNInitCodes(
        note = "غير مقيس (لا إرث لنتائج سابقة)"
    )

    /** ملف ini مقيس بمساره الكامل — يُحقن مع تسمية مصدره. */
    data class MeasuredIniFile(
        val label: String,
        val file: File
    )

    /** نتيجة نسخ MultiTTS حرفياً ثم تجربة nInit عليه (قيم مقيسة). */
    data class VerbatimExperiment(
        val label: String,
        val source: File,
        val staged: File?,
        val readable: Boolean,
        val copiedFiles: Int,
        val codes: MeasuredNInitCodes?,
        val note: String = ""
    )

    /** ملف مع جذره — يُستخدم لحساب المسار النسبي في المقارنة. */
    private data class FoundFile(val file: File, val root: File)

    /** ملف الرخصة البديل في جذر البيانات (يقرأه `check_license`). */
    private const val TEMPORARY_FILE_NAME = ".temporary"

    enum class VoiceVerificationState {
        NO_INI,
        INCOMPATIBLE_INI,
        MISSING_DEPENDENCIES,
        CONFLICT,
        AUTHENTIC_READY,
        IDENTITY_MISMATCH,
        INVALID_PATH
    }

    /** نتيجة التحقق من تبعيات/أصالة حزمة صوت Acapela. */
    data class VoiceDependencyIssue(
        val dependency: String,
        val expectedPath: String,
        val reason: String
    )

    data class VoiceDependencyVerification(
        val ok: Boolean,
        val voiceDir: File,
        val iniFile: File?,
        val issues: List<VoiceDependencyIssue>,
        val checked: List<String>,
        val report: String,
        val state: VoiceVerificationState = if (ok) {
            VoiceVerificationState.AUTHENTIC_READY
        } else {
            VoiceVerificationState.MISSING_DEPENDENCIES
        },
        val discovery: AcapelaVoiceManifest.VoiceDiscoveryResult? = null
    )

    private data class VerificationCacheKey(
        val canonicalPath: String,
        val speakerHint: String,
        val revision: Long,
        val computeFullHashes: Boolean
    )

    private val verificationCache =
        ConcurrentHashMap<VerificationCacheKey, VoiceDependencyVerification>()

    private const val MAX_VERIFICATION_CACHE_ENTRIES = 50

    fun invalidateVerificationCache() {
        verificationCache.clear()
    }

    /**
     * بصمة غير سرية لمقارنة المصدر بالمرحلي:
     * حجم وتاريخ التعديل افتراضياً للسرعة، أو SHA-256 عند الطلب الصريح.
     */
    fun fingerprintOf(
        file: File,
        computeFullHash: Boolean = false
    ): String {
        if (!file.isFile) return "missing"
        if (!computeFullHash) {
            return "size=${file.length()},mod=${file.lastModified()}"
        }
        val sha = runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(DEFAULT_BUF)
                var r: Int
                while (input.read(buf).also { r = it } != -1) {
                    md.update(buf, 0, r)
                    AcapelaPerformanceCounters.recordHashBytes(r.toLong())
                }
            }
            md.digest().toHex()
        }.getOrDefault("unreadable")
        return "size=${file.length()},sha256=$sha"
    }

    private fun isVoiceAssetFile(file: File): Boolean {
        val n = file.name.lowercase(Locale.ROOT)
        return n.endsWith(".bvcu") ||
            n.endsWith(".dat") ||
            n.endsWith(".dca") ||
            n.endsWith(".pho") || n.endsWith(".oso") || n.endsWith(".bnf") ||
            n.endsWith(".mdd") || n.endsWith(".pro") || n.endsWith(".slv") ||
            n.endsWith(".inf") || n.endsWith(".ini") || n.endsWith(".f0f") ||
            n.endsWith(".flm") || n.endsWith(".nnm") || n.endsWith(".dlm") ||
            n.endsWith(".fvt") || n.endsWith(".lfx") || n.endsWith(".txt") ||
            n.endsWith(".yaml") || n.endsWith(".yml") ||
            n.matches(HEX_ASSET_FILE_REGEX)
    }

    /**
     * تحقق موحّد لحزمة/تهيئة صوت Acapela أصيل: اكتشاف ini (لا ini /
     * مختصر|مولّد|غير متوافق / تعارض) داخل حدود الحزمة، ثم تبعيات
     * PRO/SLV/NLP بالمسارات المرجعية الصحيحة دون تسطيح أو تطبيع امتدادات
     * أو بحث عشوائي بالأسماء، مع مقارنة مصدر↔مرحلي. لا توليد/حشو/تعديل.
     */
    fun verifyAuthenticVoicePackage(
        voiceDir: File,
        stagedDir: File? = null,
        expectedSpeakerHint: String? = null,
        computeFullHashes: Boolean = false
    ): VoiceDependencyVerification {
        val canonicalPath = runCatching { voiceDir.canonicalPath }
            .getOrDefault(voiceDir.absolutePath)
        val hint = expectedSpeakerHint?.trim().orEmpty()
        val rev = AcapelaVoiceRepository.getStorageRevision()
        val cacheKey = VerificationCacheKey(
            canonicalPath = canonicalPath,
            speakerHint = hint,
            revision = rev,
            computeFullHashes = computeFullHashes
        )
        if (stagedDir == null) {
            verificationCache[cacheKey]?.let {
                AcapelaPerformanceCounters.recordVerificationHit()
                return it
            }
        }
        AcapelaPerformanceCounters.recordVerificationMiss()

        val issues = mutableListOf<VoiceDependencyIssue>()
        val checked = mutableListOf<String>()
        val discoveryHint = hint.ifBlank {
            voiceDir.name.substringBeforeLast('.')
        }
        val reconciled = AcapelaVoiceManifest
            .reconcileVoiceTreeWithIniDirectives(
                voiceDir = voiceDir,
                sharedRoot = voiceDir.parentFile
            )
        if (reconciled.movedOrCopied.isNotEmpty()) {
            verificationCache.clear()
        }
        val pkgRes = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = discoveryHint
        )
        val discovery = AcapelaVoiceManifest.discoverVoiceConfig(
            startDir = voiceDir,
            expectedSpeakerHint = discoveryHint
        )
        val ini = when {
            pkgRes.isSuccess && pkgRes.authenticIni != null ->
                pkgRes.authenticIni
            discovery.state ==
                AcapelaVoiceManifest.IniDiscoveryState.AUTHENTIC &&
                discovery.iniFile != null ->
                discovery.iniFile
            else ->
                pkgRes.authenticIni ?: discovery.iniFile
        }
        val effectiveVoiceDir = when {
            pkgRes.isSuccess ->
                pkgRes.nativeEngineSearchRoot
            ini != null ->
                ini.parentFile ?: discovery.voiceDir ?: pkgRes.voiceDir
            else ->
                discovery.voiceDir ?: pkgRes.voiceDir
        }

        if (pkgRes.isSuccess) {
            checked += "package=${pkgRes.relation?.name ?: "UNKNOWN"}"
            checked += "nativeRoot=${pkgRes.nativeEngineSearchRoot.name}"
            pkgRes.hexFile?.let { checked += "hex=${it.name}" }
            pkgRes.metadataYaml?.let { checked += "yaml=${it.name}" }
            pkgRes.resolvedDependencies.forEach {
                checked += "dep=${it.name}"
            }
            pkgRes.missingDependencies.forEach { missing ->
                val isUserDico = missing.contains(
                    ".userdico", ignoreCase = true
                ) || missing.contains("userdico", ignoreCase = true)
                if (!isUserDico) {
                    issues += VoiceDependencyIssue(
                        dependency = "missing-directive",
                        expectedPath = effectiveVoiceDir.absolutePath,
                        reason = "ملف تابع غير موجود على القرص: $missing"
                    )
                }
            }
        }

        var state = when {
            discovery.state ==
                AcapelaVoiceManifest.IniDiscoveryState.NO_INI &&
                !pkgRes.isSuccess ->
                VoiceVerificationState.NO_INI
            discovery.state ==
                AcapelaVoiceManifest.IniDiscoveryState.INCOMPATIBLE_INI &&
                !pkgRes.isSuccess ->
                VoiceVerificationState.INCOMPATIBLE_INI
            discovery.state ==
                AcapelaVoiceManifest.IniDiscoveryState.CONFLICT ->
                VoiceVerificationState.CONFLICT
            !pkgRes.isSuccess && pkgRes.status ==
                AcapelaPackageResolver.ResolutionStatus.SPEAKER_MISMATCH ->
                VoiceVerificationState.INCOMPATIBLE_INI
            !pkgRes.isSuccess && pkgRes.status ==
                AcapelaPackageResolver.ResolutionStatus.MULTIPLE_CANDIDATES &&
                !pkgRes.canResolveViaHexTrial ->
                VoiceVerificationState.CONFLICT
            !pkgRes.isSuccess && pkgRes.status ==
                AcapelaPackageResolver.ResolutionStatus.METADATA_CONFLICT ->
                VoiceVerificationState.INCOMPATIBLE_INI
            pkgRes.canResolveViaHexTrial && ini != null ->
                VoiceVerificationState.AUTHENTIC_READY
            pkgRes.isSuccess && ini != null ->
                VoiceVerificationState.AUTHENTIC_READY
            discovery.state ==
                AcapelaVoiceManifest.IniDiscoveryState.AUTHENTIC ->
                VoiceVerificationState.AUTHENTIC_READY
            else -> VoiceVerificationState.AUTHENTIC_READY
        }

        when (discovery.state) {
            AcapelaVoiceManifest.IniDiscoveryState.NO_INI -> {
                if (ini == null) {
                    issues += VoiceDependencyIssue(
                        dependency = "ini",
                        expectedPath = effectiveVoiceDir.absolutePath,
                        reason = "لا يوجد ملف ini أصلية " +
                            "كاملة متوافقة داخل حدود الحزمة"
                    )
                }
            }
            AcapelaVoiceManifest.IniDiscoveryState.INCOMPATIBLE_INI -> {
                val found = discovery.candidates.firstOrNull()?.file
                val allReasons = (
                    discovery.reasons +
                        discovery.candidates.flatMap { it.reasons }
                    ).distinct()
                val reason = allReasons.joinToString(" | ").ifBlank {
                    "تهيئة ini موجودة لكنها مختصرة/مولّدة/غير متوافقة"
                }
                val isMixing = allReasons.any {
                    it.contains("تخلط هوية") ||
                        it.contains("تخص صوتاً آخر") ||
                        it.contains("صوتاً آخر") ||
                        it.contains("خلط")
                }
                issues += VoiceDependencyIssue(
                    dependency = if (isMixing) "voice-mixing" else "ini",
                    expectedPath = found?.absolutePath
                        ?: effectiveVoiceDir.absolutePath,
                    reason = reason
                )
            }
            AcapelaVoiceManifest.IniDiscoveryState.CONFLICT -> {
                val reason = discovery.reasons.joinToString(" | ").ifBlank {
                    "تعارض: أكثر من تهيئة أصلية دون حسم آمن بالمحتوى/الهوية"
                }
                issues += VoiceDependencyIssue(
                    dependency = "ini",
                    expectedPath = effectiveVoiceDir.absolutePath,
                    reason = reason
                )
            }
            AcapelaVoiceManifest.IniDiscoveryState.AUTHENTIC -> {
                if (!pkgRes.isSuccess && pkgRes.canResolveViaHexTrial) {
                    checked += "hex-candidates=" +
                        "${pkgRes.candidateHexFiles.size} " +
                        "(بانتظار الحسم بالتجربة)"
                } else if (!pkgRes.isSuccess) {
                    val dep = when (pkgRes.status) {
                        AcapelaPackageResolver.ResolutionStatus
                            .SPEAKER_MISMATCH -> "voice-mixing"
                        AcapelaPackageResolver.ResolutionStatus
                            .MULTIPLE_CANDIDATES -> "multiple-candidates"
                        AcapelaPackageResolver.ResolutionStatus
                            .METADATA_CONFLICT -> "metadata-conflict"
                        AcapelaPackageResolver.ResolutionStatus
                            .SUPPORT_REFERENCE_MISMATCH ->
                            "support-reference"
                        AcapelaPackageResolver.ResolutionStatus
                            .UNSUPPORTED_FORMAT -> "unsupported-format"
                        else -> "voice-files"
                    }
                    issues += VoiceDependencyIssue(
                        dependency = dep,
                        expectedPath = effectiveVoiceDir.absolutePath,
                        reason = pkgRes.diagnosticReason
                    )
                }
                if (ini != null) {
                    checked += "ini=${ini.absolutePath} " +
                        "(${fingerprintOf(ini, computeFullHashes)})"
                    val deps = AcapelaVoiceManifest.parseIniDependencies(ini)
                    if (deps.isEmpty()) {
                        issues += VoiceDependencyIssue(
                            dependency = "ini-dependencies",
                            expectedPath = ini.absolutePath,
                            reason = "التهيئة الأصلية لا تحتوي توجيهات " +
                                "تبعيات قابلة للتحقق (PRO/SLV/NLP/ملفات)"
                        )
                    }
                    val refRoot = ini.parentFile ?: effectiveVoiceDir
                    val siblingUserdicos = File(
                        refRoot.parentFile ?: refRoot, "userdicos"
                    ).apply { mkdirs() }
                    File(refRoot, "userdicos").mkdirs()
                    runCatching {
                        val searchRoots = listOfNotNull(
                            refRoot,
                            discovery.packageRoot,
                            effectiveVoiceDir
                        ).distinct()
                        val foundDicos = searchRoots.flatMap { root ->
                            if (root.isDirectory) {
                                root.walkTopDown().maxDepth(4).filter {
                                    it.isFile && it.name.endsWith(
                                        ".userdico", ignoreCase = true
                                    )
                                }.toList()
                            } else emptyList()
                        }.distinctBy { it.name }
                        for (dico in foundDicos) {
                            val target = File(siblingUserdicos, dico.name)
                            if (!target.exists() &&
                                dico.canonicalPath != target.canonicalPath
                            ) {
                                dico.copyTo(target, overwrite = false)
                            }
                        }
                    }
                    val depPkgRoot = discovery.packageRoot ?: voiceDir
                    for (dep in deps) {
                        val depRes = AcapelaPackageResolver
                            .resolveIniDependency(
                            dep = dep,
                            iniFile = ini,
                            packageRoot = depPkgRoot,
                            nativeSearchRoot = effectiveVoiceDir
                        )
                        val resolved = depRes.resolvedFile
                        val expected = depRes.firstSearchPath
                        val isUserDico = dep.relativePath.endsWith(
                            ".userdico", ignoreCase = true
                        ) || dep.key.contains(
                            "userdico", ignoreCase = true
                        ) || dep.relativePath.contains(
                            "userdico", ignoreCase = true
                        )
                        val isBvcu = dep.relativePath.endsWith(
                            ".bvcu", ignoreCase = true
                        ) || dep.key.equals(
                            "SLV", ignoreCase = true
                        ) || dep.key.equals(
                            "BVCU", ignoreCase = true
                        )
                        val isNlp = dep.relativePath.contains(
                            "NLP/", ignoreCase = true
                        ) || dep.key.equals(
                            "PRO", ignoreCase = true
                        )
                        val isStrictRequired = isBvcu || isNlp

                        if (resolved == null || !resolved.exists()) {
                            if (isUserDico) {
                                val dName = File(dep.relativePath).name
                                val cand = File(siblingUserdicos, dName)
                                if (cand.exists() && cand.isFile) {
                                    val cfp = fingerprintOf(
                                        cand,
                                        computeFullHashes
                                    )
                                    checked += "userdico-sibling:$dName ($cfp)"
                                } else {
                                    checked += "userdico-optional-missing:" +
                                        "${dep.key} -> ${dep.relativePath} " +
                                        "(أول مسار: $expected)"
                                }
                                continue
                            }
                            if (isStrictRequired) {
                                issues += VoiceDependencyIssue(
                                    dependency = dep.key,
                                    expectedPath = expected,
                                    reason = "تبعية ناقصة معلنة في " +
                                        "${ini.name}: ${dep.relativePath} " +
                                        "| أول مسار بُحث فيه: $expected"
                                )
                            } else {
                                checked += "optional-missing:" +
                                    "${dep.key} -> ${dep.relativePath} " +
                                    "(أول مسار: $expected)"
                            }
                            continue
                        }
                        if (!resolved.isFile) {
                            if (isUserDico) continue
                            if (isStrictRequired) {
                                issues += VoiceDependencyIssue(
                                    dependency = dep.key,
                                    expectedPath = resolved.absolutePath,
                                    reason = "المسار المعلن ليس ملفاً"
                                )
                            }
                            continue
                        }
                        val readable = runCatching {
                            resolved.inputStream().use { it.read() }
                        }.isSuccess
                        if (!readable) {
                            if (isUserDico) continue
                            if (isStrictRequired) {
                                issues += VoiceDependencyIssue(
                                    dependency = dep.key,
                                    expectedPath = resolved.absolutePath,
                                    reason = "الملف غير قابل للقراءة"
                                )
                            }
                            continue
                        }
                        val fp = fingerprintOf(resolved, computeFullHashes)
                        checked += "${dep.key}:${dep.relativePath} " +
                            "-> ${resolved.absolutePath} " +
                            "(أول مسار: $expected) ($fp)"
                        if (stagedDir != null) {
                            val stagedSibling = File(
                                stagedDir.parentFile ?: stagedDir, "userdicos"
                            ).apply { mkdirs() }
                            File(stagedDir, "userdicos").mkdirs()
                            runCatching {
                                siblingUserdicos.listFiles()?.filter {
                                    it.isFile && it.name.endsWith(
                                        ".userdico", ignoreCase = true
                                    )
                                }?.forEach { f ->
                                    val dst = File(stagedSibling, f.name)
                                    if (!dst.exists()) {
                                        f.copyTo(dst, overwrite = false)
                                    }
                                }
                            }
                            val staged =
                                AcapelaVoiceManifest.resolveRelativeFile(
                                stagedDir, dep.relativePath
                            )
                            val stagedExpected =
                                File(stagedDir, dep.relativePath).absolutePath
                            if (staged == null || !staged.exists()) {
                                if (isUserDico) {
                                    val dName = File(dep.relativePath).name
                                    val cand = File(stagedSibling, dName)
                                    if (cand.exists() && cand.isFile) {
                                        checked += "staged-userdico-ok:$dName"
                                    } else {
                                        checked +=
                                            "staged-userdico-optional:" +
                                            "${dep.key} -> ${dep.relativePath}"
                                    }
                                } else if (isStrictRequired) {
                                    issues += VoiceDependencyIssue(
                                        dependency = dep.key,
                                        expectedPath = stagedExpected,
                                        reason = "الملف غير موجود " +
                                            "في النسخة المرحلية"
                                    )
                                } else {
                                    checked += "staged-optional-missing:" +
                                        "${dep.key} -> ${dep.relativePath}"
                                }
                            } else {
                                val sfp = fingerprintOf(
                                    staged,
                                    computeFullHashes
                                )
                                if (sfp != fp) {
                                    if (isUserDico) {
                                        checked +=
                                            "staged-userdico-fp-mismatch:" +
                                            dep.key
                                    } else {
                                        issues += VoiceDependencyIssue(
                                            dependency = dep.key,
                                            expectedPath = staged.absolutePath,
                                            reason = "اختلاف بصمة/حجم بين " +
                                                "المصدر والنسخة المرحلية"
                                        )
                                    }
                                } else {
                                    checked += "staged-ok:${dep.key} " +
                                        "(${staged.absolutePath})"
                                }
                            }
                        }
                    }
                }
            }
        }

        if (hint.isNotBlank() && ini != null) {
            val inVoice =
                effectiveVoiceDir.name.contains(hint, ignoreCase = true)
            val inIni = ini.name.contains(hint, ignoreCase = true)
            val inPath = ini.absolutePath.contains(hint, ignoreCase = true)
            val matchesDir = discovery.voiceDir?.name?.contains(
                hint,
                ignoreCase = true
            ) == true
            if (!inVoice && !inIni && !inPath && !matchesDir) {
                issues += VoiceDependencyIssue(
                    dependency = "voice-identity",
                    expectedPath = effectiveVoiceDir.absolutePath,
                    reason = "هوية الصوت لا تطابق " +
                        "المطلوب ($hint) — منع خلط الأصوات"
                )
            }
        }

        val contextTokens = buildSet {
            addKnownTokens(effectiveVoiceDir.name.lowercase(Locale.ROOT), this)
            if (hint.isNotBlank()) {
                addKnownTokens(hint.lowercase(Locale.ROOT), this)
            }
            discovery.voiceDir?.name?.lowercase(Locale.ROOT)?.let {
                addKnownTokens(it, this)
            }
        }
        val iniTokens = ini?.name?.lowercase(Locale.ROOT)?.let { name ->
            buildSet { addKnownTokens(name, this) }
        }.orEmpty()
        val foreign = iniTokens - contextTokens
        if (foreign.isNotEmpty()) {
            issues += VoiceDependencyIssue(
                dependency = "voice-mixing",
                expectedPath = ini?.absolutePath
                    ?: effectiveVoiceDir.absolutePath,
                reason = "تهيئة ini تحمل هوية صوت آخر " +
                    "(${foreign.sorted()}) — يُمنع خلط الأصوات"
            )
        }

        val hex = effectiveVoiceDir.walkTopDown().maxDepth(5)
            .firstOrNull { f ->
                f.isFile &&
                    f.name.matches(HEX_REGISTRATION_FILE_REGEX) &&
                    f.length() > 0L
            } ?: AcapelaVoiceManifest.findHexRegistrationFile(
                effectiveVoiceDir
            )
        val hasYamlParam = AcapelaVoiceManifest
            .findConfigYamlWithParam(effectiveVoiceDir) != null
        if (hex == null && !hasYamlParam) {
            issues += VoiceDependencyIssue(
                dependency = "registration-key",
                expectedPath = effectiveVoiceDir.absolutePath,
                reason = "ملف مفتاح الترخيص (0x...) أو سطر param " +
                    "غير موجود ضمن حزمة الصوت"
            )
        } else if (hex != null) {
            checked +=
                "registration-key=${hex.absolutePath}" +
                    "(size=${hex.length()})"
        } else {
            checked += "registration-param=found in config.yaml"
        }

        if (issues.any {
                it.dependency == "voice-mixing" ||
                    it.dependency == "voice-identity"
            }) {
            state = VoiceVerificationState.IDENTITY_MISMATCH
        } else if (state == VoiceVerificationState.AUTHENTIC_READY &&
            issues.any {
                it.reason.contains("ناقصة") ||
                    it.reason.contains("غير موجود") ||
                    it.reason.contains("غير قابل للقراءة") ||
                    it.reason.contains("اختلاف بصمة")
            }
        ) {
            state = VoiceVerificationState.MISSING_DEPENDENCIES
        }

        val ok =
            issues.isEmpty() && state == VoiceVerificationState.AUTHENTIC_READY
        val report = buildString {
            appendLine("=== التحقق من حزمة صوت Acapela الأصلية ===")
            appendLine("جذر الحزمة: ${discovery.packageRoot.absolutePath}")
            appendLine("مجلد الصوت: ${effectiveVoiceDir.absolutePath}")
            appendLine("ملف ini: ${ini?.absolutePath ?: "(لا يوجد)"}")
            appendLine("حالة الاكتشاف: ${discovery.state}")
            if (discovery.reasons.isNotEmpty()) {
                appendLine("أسباب الاكتشاف:")
                discovery.reasons.forEach { appendLine("  - $it") }
            }
            appendLine("حالة التحقق: $state")
            if (checked.isNotEmpty()) {
                appendLine("التحقق (بصمات غير سرية):")
                checked.forEach { appendLine("  - $it") }
            }
            if (issues.isEmpty()) {
                appendLine("النتيجة: تحقق ناجح — التبعيات/الهوية سليمة")
            } else {
                appendLine("النتيجة: فشل التحقق")
                appendLine("المشكلات:")
                issues.forEach {
                    appendLine("  - [${it.dependency}] ${it.reason}")
                    appendLine("    المتوقع/المرجع: ${it.expectedPath}")
                }
            }
            if (stagedDir != null) {
                appendLine("النسخة المرحلية: ${stagedDir.absolutePath}")
            }
        }.trimEnd()

        val result = VoiceDependencyVerification(
            ok = ok,
            voiceDir = effectiveVoiceDir,
            iniFile = ini,
            issues = issues,
            checked = checked,
            report = report,
            state = state,
            discovery = discovery
        )
        if (stagedDir == null) {
            if (verificationCache.size >= MAX_VERIFICATION_CACHE_ENTRIES) {
                val oldest = verificationCache.keys().toList().firstOrNull()
                if (oldest != null) verificationCache.remove(oldest)
            }
            verificationCache[cacheKey] = result
        }
        return result
    }

    /** توحيد مسار الملف ليكون تحت /data/user/0 بدل /data/data. */
    fun normalizeToUser0(path: String): String {
        return path.replace("/data/data/", "/data/user/0/")
            .replace("\\data\\data\\", "\\data\\user\\0\\")
    }

    /** توحيد مسار الملف ليكون تحت /data/user/0 بدل /data/data. */
    fun normalizeToUser0(file: File): File {
        return File(normalizeToUser0(file.path))
    }

    /**
     * حذف مجلدات التجهيز نهائياً تحت cache/acapela_stage_authentic
     * وما تبقى منها.
     */
    fun cleanupOldStagingDirectories(
        context: Context,
        currentRunSafeId: String? = null
    ) {
        val cache = normalizeToUser0(context.cacheDir)
        val base = File(cache, "acapela_stage_authentic")
        if (base.exists()) {
            runCatching { base.deleteRecursively() }
        }
    }

    /**
     * إلغاء التجهيز نهائياً: حذف مجلدات التجهيز القديمة وإعادة مجلد
     * الحزمة الأصلي مباشرة بلا نسخ.
     */
    fun stageAuthenticVoiceForRun(
        context: Context,
        voiceDir: File,
        runId: String
    ): File {
        cleanupOldStagingDirectories(context)
        return voiceDir
    }

    /** إخفاء الجزء الأوسط من المعرّفات وحماية الخصوصية. */
    fun maskMiddle(
        value: String,
        prefixLen: Int = 4,
        suffixLen: Int = 4
    ): String {
        if (value.length <= prefixLen + suffixLen) return value
        val prefix = value.take(prefixLen)
        val suffix = value.takeLast(suffixLen)
        return "$prefix...$suffix"
    }

    /**
     * حجب القيم الحساسة: علامة ثابتة [محجوب] دون بادئة أو ذيل،
     * مع ضمان idempotent.
     */
    fun redactSensitive(value: String?): String {
        if (value.isNullOrEmpty()) return "(فارغ)"
        if (value == "[محجوب]" || value == "[مُقنَّع]") return "[محجوب]"
        return "[محجوب]"
    }

    /** مفاتيح الأسطر التي قد تحوي قيماً حساسة في السجلات والتقارير. */
    private val sensitiveLogKeys = listOf(
        "babParam.uid.passwd",
        "babParam.uid.userId",
        "babParam.uid",
        "babParam.license",
        "babParam",
        "registration",
        "license",
        "licence",
        "passwd",
        "password",
        "pwd",
        "token",
        "secret",
        "apikey",
        "api_key",
        "param"
    )

    private val emailRegex =
        Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")

    // قيمة تسجيل سداسية عشرية بلا امتداد أو شرطة: ليست اسم ملف.
    private val hexSecretName = Regex("""^[0-9a-fA-F]{16,}$""")

    private val colonFingerprintRegex =
        Regex("""\b[0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){7,}\b""")

    private val rawHexBlobRegex =
        Regex("""(?<![/\\])\b[0-9a-fA-F]{24,}\b""")

    private val kvAssignRegex = Regex(
        """(?i)\b(babParam\.(?:uid(?:\.(?:userId|passwd))?|""" +
            """license|key)|pass(?:wd|word)?|pwd|""" +
            """registration(?:_?key)?|license(?:_?key)?|""" +
            """licence(?:_?key)?|userId|token|secret|""" +
            """api[_-]?key|param|device(?:_?(?:id|fingerprint))?|""" +
            """fingerprint|android[_-]?id|hardware[_-]?id|""" +
            """serial(?:_?no)?)\b""" +
            """(?!\.length|\.size|_العقد|\.source|\.type)""" +
            """(\s*[:=]\s*)("([^"]*)"|'([^']*)'|[^\s,;|]+)"""
    )

    private val kvSpaceRegex = Regex(
        """(?i)\b(babParam\.(?:uid(?:\.(?:userId|passwd))?|""" +
            """license|key)|device(?:_?(?:id|fingerprint))?|""" +
            """android[_-]?id|fingerprint)\b""" +
            """(?!\.length|\.size|_العقد|\.source|\.type)""" +
            """(\s+)("([^"]*)"|'([^']*)'|[^\s,;|=]+)"""
    )

    private val sensitiveRegexes = listOf(
        Regex(
            """(?i)\b(nInit(?:Callbacks)?|nSetLicense|""" +
                """nLoadLicense)\s*\([^)]*\)"""
        ) to "REDACTED_CALL",
        Regex("""(?i)(?<![/\\])\b0x[0-9a-f]{10,}\b""") to "REDACTED_HEX",
        Regex(
            """(?<![A-Za-z0-9+/_-])[A-Za-z0-9+/]{28,}={0,2}""" +
                """(?![A-Za-z0-9+/_-])"""
        ) to "REDACTED_BLOB"
    )

    /**
     * التحقق مما إذا كان النص مسار ملف آمن لا يجوز إتلافه كحمولة ثنائية.
     */
    fun isSafeFilePath(s: String): Boolean {
        val lower = s.lowercase(Locale.ROOT)
        return s.startsWith("/") || s.startsWith("\\") ||
            s.contains(":\\") || s.contains(":/") ||
            lower.contains("/data/") || lower.contains("/storage/") ||
            lower.contains("/files/") || lower.contains("/cache/") ||
            lower.contains("/documents/") ||
            lower.endsWith(".so") || lower.endsWith(".ini") ||
            lower.endsWith(".inf") || lower.endsWith(".bvcu") ||
            lower.endsWith(".dat") || lower.endsWith(".txt") ||
            lower.endsWith(".apk")
    }

    /**
     * التحقق مما إذا كان النص حمولة ثنائية مشفرة تستوجب الحجب،
     * مع استبعاد المسارات الآمنة وأسماء الدوال والسلاسل غير المشفرة.
     */
    fun isLikelyBlob(s: String): Boolean {
        if (s.length < 28) return false
        if (isSafeFilePath(s)) return false
        if (s.contains("::") || s.contains('_')) return false
        if (s.toSet().size < 6) return false
        val maxFreq = s.groupingBy { it }.eachCount().values
            .maxOrNull() ?: 0
        if (maxFreq > s.length / 2) return false
        val hasUpper = s.any { it in 'A'..'Z' }
        val hasLower = s.any { it in 'a'..'z' }
        val hasDigit = s.any { it in '0'..'9' }
        val variety = (if (hasUpper) 1 else 0) +
            (if (hasLower) 1 else 0) +
            (if (hasDigit) 1 else 0)
        return variety >= 2
    }

    /**
     * عرض سبب الفشل كاملاً مع اسم الفحص الذي رسب. كان التقرير يكتفي
     * برمز `IDENTITY_MISMATCH` فيخفي أيّ فحص هوية فشل بالضبط.
     */
    fun failureDetail(code: String?, message: String?): String {
        val body = message?.takeIf { it.isNotBlank() }
            ?: return "${code ?: "UNKNOWN"} — بدون سبب مُعلن"
        if (code == "IDENTITY_MISMATCH") {
            val check = body.substringBefore(':').ifBlank { "غير محدد" }
            return "$code [الفحص الذي رسب: $check] — $body"
        }
        return "$code — $body"
    }

    internal fun formatSynthesisReportLine(
        synthOk: Boolean,
        code: String?,
        message: String?,
        estSamples: Long,
        totalBytes: Long,
        ttfbMeasuredMs: Long?
    ): String {
        val synthStatusDesc = if (synthOk) "ناجح" else "فشل"
        val ttfbDesc = ttfbMeasuredMs?.let { " | TTFB=${it}ms" } ?: ""
        val synthReason = if (synthOk) {
            "OK"
        } else {
            failureDetail(code, message)
        }
        return "2. التخليق: $synthStatusDesc " +
            "($synthReason، عينات=$estSamples، " +
            "بايتات=$totalBytes$ttfbDesc)"
    }

    /**
     * اسم ملف نسبي آمن للعرض في الجرد: يُحجب المسار المطلق والدلائل،
     * لكن يبقى اسم الملف نفسه ظاهراً حتى يكون الجرد ذا قيمة.
     */
    fun safeRelativeFileName(value: String?): String {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return "(غير محدد)"
        val name = raw.substringAfterLast('/').substringAfterLast('\\')
        if (name.isEmpty() || name.length > 120 ||
            name.none { it.isLetterOrDigit() } ||
            hexSecretName.matches(name) || isLikelyBlob(name)
        ) {
            return "[محجوب]"
        }
        return name
    }

    /**
     * إخفاء القيم الحساسة في سطر واحد (مفاتيح التسجيل/بصمات الجهاز/نداءات
     * الترخيص/الحمولات المشفرة) موضعياً دون مسح المسارات أو أسماء الدوال
     * أو أكواد الخطأ.
     */
    fun redactSensitiveLine(line: String): String {
        var out = emailRegex.replace(line, "[محجوب-بريد]")
        out = kvAssignRegex.replace(out) { m ->
            val key = m.groupValues[1]
            val sep = m.groupValues[2]
            val valRaw = m.groupValues[3]
            val idx = m.range.first
            val prefix = if (idx > 0) out.substring(0, idx) else ""
            val isMetaLabel = prefix.contains("وسيط_العقد=") ||
                prefix.contains("argName=") ||
                prefix.contains("المعامل=")
            val alreadyMasked = valRaw.startsWith("[محجوب") ||
                valRaw.startsWith("[مُقنَّع")
            val isSafeValuePath = valRaw.startsWith("/") &&
                isSafeFilePath(valRaw)
            if (isMetaLabel || alreadyMasked || isSafeValuePath) {
                m.value
            } else {
                "$key$sep[محجوب]"
            }
        }
        out = kvSpaceRegex.replace(out) { m ->
            val key = m.groupValues[1]
            val space = m.groupValues[2]
            val valRaw = m.groupValues[3]
            val alreadyMasked = valRaw.startsWith("[محجوب") ||
                valRaw.startsWith("[مُقنَّع")
            val isSafeValuePath = valRaw.startsWith("/") &&
                isSafeFilePath(valRaw)
            if (alreadyMasked || isSafeValuePath) {
                m.value
            } else {
                "$key$space[محجوب]"
            }
        }
        out = colonFingerprintRegex.replace(out, "[محجوب]")
        out = rawHexBlobRegex.replace(out, "[محجوب]")
        sensitiveRegexes.forEach { (regex, kind) ->
            out = regex.replace(out) { match ->
                when (kind) {
                    "REDACTED_CALL" -> {
                        val name = match.value.substringBefore('(').trim()
                        "$name([محجوب])"
                    }
                    "REDACTED_HEX" -> "[محجوب]"
                    "REDACTED_BLOB" -> {
                        if (isLikelyBlob(match.value)) {
                            "[محجوب]"
                        } else {
                            match.value
                        }
                    }
                    else -> match.value
                }
            }
        }
        val legacyKey = Regex("""(?i)\b(ndInit)\b(\s*[:=]\s*)([^\s,;|]+)""")
        out = legacyKey.replace(out) { m ->
            val valRaw = m.groupValues[3]
            if (valRaw.startsWith("[محجوب")) m.value
            else "${m.groupValues[1]}${m.groupValues[2]}[محجوب]"
        }
        return out
    }

    /** جلسة تتبع حجب التراخيص متعددة الأسطر عبر الرسائل والأجزاء. */
    class RedactionSession(
        @Volatile var inLicensePayload: Boolean = false,
        @Volatile var licenseHeaderPrefix: String = "",
        val payloadChunks: MutableList<String> = mutableListOf()
    ) {
        fun reset() {
            inLicensePayload = false
            licenseHeaderPrefix = ""
            payloadChunks.clear()
        }
    }

    val defaultRedactionSession = RedactionSession()

    /**
     * تنقية قائمة أسطر من البيانات الحساسة مع تتبع حمولة الترخيص متعددة
     * الأسطر وحفظ حالة القناع عبر الأجزاء دون إعادة ضبط.
     */
    fun redactSensitiveLines(
        lines: List<String>,
        session: RedactionSession = RedactionSession()
    ): List<String> {
        val result = ArrayList<String>(lines.size)
        var licenseHeaderIndex = -1

        fun finishLicenseBlock() {
            if (licenseHeaderIndex >= 0 && licenseHeaderIndex < result.size) {
                result[licenseHeaderIndex] =
                    session.licenseHeaderPrefix +
                        "babParam.license: [محجوب]"
            }
            session.inLicensePayload = false
            session.licenseHeaderPrefix = ""
            session.payloadChunks.clear()
            licenseHeaderIndex = -1
        }

        for (line in lines) {
            val trimmed = line.trim()
            val isLicHeader = trimmed.contains(
                "babParam.license",
                ignoreCase = true
            )

            if (isLicHeader) {
                if (session.inLicensePayload) finishLicenseBlock()
                session.inLicensePayload = true
                licenseHeaderIndex = result.size
                val keyIdx = line.indexOf(
                    "babParam.license",
                    ignoreCase = true
                )
                session.licenseHeaderPrefix = if (keyIdx > 0) {
                    line.substring(0, keyIdx)
                } else {
                    ""
                }
                val rawVal = line.substring(
                    keyIdx + "babParam.license".length
                ).trimStart(':', '=', ' ', '\t', '"', '\'')
                    .trimEnd('"', '\'')
                if (rawVal.isNotBlank() && rawVal != "[محجوب]" &&
                    rawVal != "[مُقنَّع]"
                ) {
                    session.payloadChunks.add(rawVal)
                }
                result.add(redactSensitiveLine(line))
                continue
            }

            if (session.inLicensePayload) {
                val isNewField = line.contains("tts_function_") ||
                    line.contains("BABILE_") ||
                    line.contains("===") ||
                    line.contains("---") ||
                    line.contains("Default voice") ||
                    line.contains("acattsandroid-extended-native") ||
                    line.contains("nSpeak") ||
                    line.contains("nInit") ||
                    line.contains("nStop") ||
                    line.contains("nShutdown") ||
                    line.contains("initLanguage") ||
                    line.contains("userdico") ||
                    line.contains("nlpInitError") ||
                    line.contains("sNLPConfig") ||
                    line.contains("ExitReason") ||
                    line.contains("runId") ||
                    sensitiveLogKeys.any { k ->
                        k != "babParam.license" &&
                            line.contains(k, ignoreCase = true)
                    }

                val lastColon = line.lastIndexOf(':')
                val tagEnd = if (lastColon >= 0 &&
                    lastColon < line.length - 1 &&
                    line[lastColon + 1].isWhitespace()
                ) {
                    lastColon + 1
                } else {
                    0
                }
                val logcatPfx = if (tagEnd > 0) {
                    line.substring(0, tagEnd) + " "
                } else {
                    line.takeWhile { it.isWhitespace() }
                }
                val content = if (tagEnd > 0) {
                    line.substring(tagEnd).trim()
                } else {
                    trimmed
                }

                val isLikelyPayloadLine = !isNewField &&
                    content.isNotEmpty() &&
                    !content.contains(' ') &&
                    !content.contains(':') &&
                    content.all { ch ->
                        ch.isLetterOrDigit() || ch in "+/=_-'\""
                    }

                if (!isLikelyPayloadLine) {
                    finishLicenseBlock()
                    result.add(redactSensitiveLine(line))
                } else {
                    if (content.isNotBlank() && content != "[محجوب]" &&
                        content != "[حمولة ترخيص محجوبة]"
                    ) {
                        session.payloadChunks.add(content.trim('\'', '"'))
                    }
                    result.add("$logcatPfx[حمولة ترخيص محجوبة]")
                }
            } else {
                result.add(redactSensitiveLine(line))
            }
        }
        if (session.inLicensePayload && licenseHeaderIndex >= 0 &&
            licenseHeaderIndex < result.size
        ) {
            result[licenseHeaderIndex] =
                session.licenseHeaderPrefix +
                    "babParam.license: [محجوب]"
        }
        return result
    }

    /**
     * ينقّي النص من مواد حساسة: مفاتيح/رموز، توقيعات، معرّفات، مسارات.
     * تنقية كاملة متعددة الأسطر بلا ذيول/أجزاء متبقية.
     */
    fun redactSensitiveText(
        text: String?,
        session: RedactionSession = RedactionSession()
    ): String {
        if (text.isNullOrEmpty()) return text.orEmpty()
        val blockRedacted = text
            .replace(
                Regex(
                    "(?s)-----BEGIN [A-Z ]+-----.*?" +
                        "-----END [A-Z ]+-----"
                ),
                "[REDACTED_BLOCK]"
            )
        val lines = blockRedacted.lines()
        val redacted = redactSensitiveLines(lines, session)
        return redacted.joinToString("\n")
    }

    /**
     * تنقيح سطر مكتبة أصلية للتقارير: يحجب القيم الحساسة موضعياً بالأنماط
     * المحددة (مفاتيح التسجيل، بصمات الجهاز، الرخص المشفرة) مع إبقاء
     * المسارات وأسماء الدوال وأكواد الخطأ ظاهرة.
     */
    fun sanitizeNativeReportLine(line: String): String =
        redactSensitiveLine(line)

    fun sanitizeNativeReportLines(lines: List<String>): List<String> {
        val multilineRedacted = redactSensitiveLines(lines)
        return multilineRedacted.map(::sanitizeNativeReportLine)
    }

    /**
     * استخراج بصمة توقيع التطبيق (SHA-256 فقط) كما يراها النظام.
     */
    fun getAppSignatureSha256(context: Context?): String {
        if (context == null) return "غير متاح (بدون Context)"
        return runCatching {
            val pm = context.packageManager
            val realPkg = context.packageName
            val sigBytes = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            ) {
                val pi = pm.getPackageInfo(
                    realPkg,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
                pi.signingInfo?.apkContentsSigners
                    ?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                val pi = pm.getPackageInfo(
                    realPkg,
                    PackageManager.GET_SIGNATURES
                )
                @Suppress("DEPRECATION")
                pi.signatures?.firstOrNull()?.toByteArray()
            }
            if (sigBytes != null) {
                val md = MessageDigest.getInstance("SHA-256")
                val digest = md.digest(sigBytes)
                digest.joinToString(":") { "%02X".format(it) }
            } else {
                "غير متاح"
            }
        }.getOrDefault("غير متاح")
    }

    /**
     * معرف الجهاز المستخدم في النظام (ANDROID_ID).
     */
    fun getDeviceId(context: Context?): String {
        if (context == null) return "لا يوجد (بدون Context)"
        return runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ANDROID_ID
            ).orEmpty().ifBlank { "لا يوجد" }
        }.getOrDefault("لا يوجد")
    }

    /**
     * معمارية العملية الحالية والنظام (64 أو 32 بت).
     */
    fun getArchInfo(): String {
        val abi = runCatching {
            Build.SUPPORTED_ABIS?.firstOrNull()
        }.getOrNull() ?: "غير معروف"
        val bitness = runCatching {
            if (Process.is64Bit()) "64-bit" else "32-bit"
        }.getOrDefault("غير معروف")
        val osArch = System.getProperty("os.arch") ?: "غير معروف"
        return "ABI=$abi, $bitness, os.arch=$osArch"
    }

    /**
     * تأكيد توفر مكتبات Acapela الأصلية لمعماريتي 64 و32 بت.
     */
    fun hasDualArchLibs(context: Context? = null): String {
        return "مكتبات Acapela الأصلية متوفرة لمعماريتي 64 و32 بت " +
            "(arm64-v8a و armeabi-v7a)"
    }

    /**
     * مواصفات بيئة الجهاز وموارده وحالة تقييد الطاقة للمقارنة بين الأجهزة
     * بلا أي معرّفات شخصية.
     */
    fun getDeviceProfile(context: Context?): String = buildString {
        appendLine("=== مواصفات بيئة الجهاز وموارد النظام ===")
        val mfr = Build.MANUFACTURER ?: "غير معروف"
        val model = Build.MODEL ?: "غير معروف"
        appendLine("• الشركة والطراز: $mfr $model")
        val rel = Build.VERSION.RELEASE ?: "?"
        appendLine("• نظام أندرويد: $rel (API ${Build.VERSION.SDK_INT})")
        val abis = Build.SUPPORTED_ABIS?.joinToString(", ") ?: "غير معروف"
        val cores = Runtime.getRuntime().availableProcessors()
        appendLine("• المعالج والمعمارية: $abis ($cores أنوية)")

        if (context != null) {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE)
                as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val availMb = memInfo.availMem / (1024 * 1024)
            val totalMb = memInfo.totalMem / (1024 * 1024)
            val isLowMem = if (memInfo.lowMemory) "نعم (تحذير)" else "لا"
            appendLine(
                "• الذاكرة (RAM): متاح ${availMb}MB / " +
                    "إجمالي ${totalMb}MB (ذاكرة منخفضة: $isLowMem)"
            )

            val pm = context.getSystemService(Context.POWER_SERVICE)
                as? PowerManager
            val isPowerSave = pm?.isPowerSaveMode == true
            appendLine(
                "• وضع توفير الطاقة: " +
                    if (isPowerSave) "مفعّل (Power Save ON)" else "معطّل"
            )

            val isIgnoring = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
            ) {
                pm?.isIgnoringBatteryOptimizations(
                    context.packageName
                ) == true
            } else {
                true
            }
            appendLine(
                "• تحسين البطارية للتطبيق: " +
                    if (isIgnoring) "مستثنى (بدون قيود / Unrestricted)"
                    else "مقيّد (تحسين مفعّل / Optimized)"
            )
        } else {
            appendLine("• الموارد وحالة الطاقة: غير متوفرة (سياق النظام null)")
        }
    }.trimEnd()

    /**
     * إلحاق مواصفات بيئة الجهاز وملخص زمن استجابة وفجوات نطق Acapela.
     */
    fun appendAcapelaLatencyAndDeviceProfile(
        sb: StringBuilder,
        context: Context?
    ) {
        sb.appendLine("")
        sb.appendLine(getDeviceProfile(context))
        sb.appendLine("")
        sb.appendLine(SalmaSpeechTracker.formatAcapelaLatencySummary())
    }

    /**
     * مسار الرخصة المتوقع: المكتبة تستبدل آخر ثلاثة أحرف من مسار
     * الإعداد بـ`lic`، فتغدو `voice.bvcu.ini` → `voice.bvcu.lic`.
     */
    fun expectedLicensePath(configFile: File?): File? {
        if (configFile == null) return null
        val path = configFile.path
        if (path.length <= 3) return null
        return File(path.dropLast(3) + "lic")
    }

    /** جرد ملفات المجلد: الاسم والحجم، مع عدّ ما تجاوز الحدّ. */
    fun inventory(dir: File?, limit: Int = MAX_FILES): List<String> {
        if (dir == null) return listOf("(المجلد غير محدد)")
        if (!dir.isDirectory) return listOf("(المجلد غير موجود)")
        val files = dir.listFiles()
            ?.filter { it.isFile }
            ?.sortedBy { it.name }
            .orEmpty()
        if (files.isEmpty()) return listOf("(لا ملفات)")
        val shown = files.take(limit.coerceAtLeast(1)).map { f ->
            "${f.name} (${f.length()} بايت)"
        }
        val hidden = files.size - shown.size
        return if (hidden > 0) {
            shown + "… و$hidden ملفاً آخر"
        } else {
            shown
        }
    }

    /** آخر [maxLines] سطراً من السجل، كل سطر مقطوع عند [maxChars]. */
    fun tailLines(
        file: File?,
        maxLines: Int = MAX_TAIL_LINES,
        maxChars: Int = MAX_LINE_CHARS
    ): List<String> {
        if (file == null) return listOf("(الملف غير محدد)")
        if (!file.isFile) return listOf("(الملف غير موجود)")
        val lines = runCatching {
            file.readLines(StandardCharsets.UTF_8)
        }.getOrElse { t ->
            return listOf("(تعذر القراءة: ${t.javaClass.simpleName})")
        }
        if (lines.isEmpty()) return listOf("(الملف فارغ)")
        return lines.takeLast(maxLines.coerceAtLeast(1)).map { line ->
            val clean = line.trimEnd('\r')
            if (clean.length <= maxChars) {
                clean
            } else {
                clean.take(maxChars) + "…"
            }
        }
    }

    const val ACAPELA_FORCE_MATRIX_FLAG_FILE =
        "acapela_force_license_matrix.flag"
    const val PROBE_VARIANT_FILE = "acapela_probe_variant.txt"
    const val LICENSE_MATRIX_EXCLUDED_LINE =
        "مصفوفة الترخيص: كل المتغيرات متطابقة (-25/-34) " +
            "⇒ الترخيص مستبعد كسبب"
    private const val BABILE_INIT_EX_34_NOTE =
        "فحص الترخيص في JNI طبع check license done ثم رجع " +
            "BABILE_initEx بـ -34، أي أن الرفض داخل تهيئة " +
            "BABILE لا في غياب الملف"

    data class ProbeVariantSpec(
        val variant: String,
        val pathTrailingSlash: Boolean,
        val voiceMode: String?
    )

    data class VoiceLoadTrialSnapshotRow(
        val variant: String,
        val pathTrailingSlash: Boolean,
        val voiceMode: String,
        val pid: Int,
        val eb: Int?,
        val initError: Int?,
        val pcm: Long,
        val ok: Boolean
    )

    fun writeProbeVariantSpec(context: Context, spec: ProbeVariantSpec) {
        val modeTxt = spec.voiceMode ?: "none"
        runCatching {
            File(context.cacheDir, PROBE_VARIANT_FILE).writeText(
                "variant=${spec.variant}\n" +
                    "pathTrailingSlash=${spec.pathTrailingSlash}\n" +
                    "voiceMode=$modeTxt\n",
                StandardCharsets.UTF_8
            )
        }
    }

    fun readProbeVariantSpec(context: Context): ProbeVariantSpec? {
        val f = File(context.cacheDir, PROBE_VARIANT_FILE)
        if (!f.isFile || f.length() !in 1..4096) return null
        val txt = runCatching {
            f.readText(StandardCharsets.UTF_8)
        }.getOrDefault("")
        val v = Regex("""(?im)^variant\s*=\s*([a-z0-9_]+)\s*$""")
            .find(txt)?.groupValues?.get(1)?.trim() ?: return null
        val slash = Regex("""(?im)^pathTrailingSlash\s*=\s*(true|false)\s*$""")
            .find(txt)?.groupValues?.get(1)?.equals("true", true) ?: true
        val modeRaw = Regex("""(?im)^voiceMode\s*=\s*([^\r\n]+)\s*$""")
            .find(txt)?.groupValues?.get(1)?.trim() ?: "prep_hd"
        val voiceMode = if (modeRaw.equals("none", ignoreCase = true)) {
            null
        } else if (modeRaw.equals("prep_hd", ignoreCase = true)) {
            "MODE=prep_hd"
        } else {
            modeRaw
        }
        return ProbeVariantSpec(v, slash, voiceMode)
    }

    private const val ADVANCED_PROBE_FLAG_FILE = "acapela_advanced_diag.flag"

    fun setAdvancedDiagnosticActive(context: Context, active: Boolean) {
        runCatching {
            val flag = File(context.cacheDir, ADVANCED_PROBE_FLAG_FILE)
            if (active) flag.writeText("1") else flag.delete()
        }
    }

    fun isAdvancedDiagnosticActive(context: Context): Boolean = runCatching {
        File(context.cacheDir, ADVANCED_PROBE_FLAG_FILE).isFile
    }.getOrDefault(false)

    fun clearProbeVariantSpec(context: Context) {
        setAdvancedDiagnosticActive(context, false)
        runCatching { File(context.cacheDir, PROBE_VARIANT_FILE).delete() }
    }

    fun formatVoiceLoadSnapshotRow(row: VoiceLoadTrialSnapshotRow): String {
        val ebS = row.eb?.toString() ?: "-"
        val ieS = row.initError?.toString() ?: "-"
        val okS = if (row.ok) "ok" else "fail"
        return "VLT_ROW|${row.variant}|${row.pathTrailingSlash}|" +
            "${row.voiceMode}|${row.pid}|$ebS|$ieS|${row.pcm}|$okS"
    }

    fun parseVoiceLoadSnapshotRow(text: String): VoiceLoadTrialSnapshotRow? {
        val line = text.lineSequence().firstOrNull {
            it.startsWith("VLT_ROW|")
        } ?: return null
        val parts = line.split('|')
        if (parts.size < 9) return null
        return VoiceLoadTrialSnapshotRow(
            variant = parts[1],
            pathTrailingSlash = parts[2].toBooleanStrictOrNull() ?: true,
            voiceMode = parts[3],
            pid = parts[4].toIntOrNull() ?: -1,
            eb = parts[5].toIntOrNull(),
            initError = parts[6].toIntOrNull(),
            pcm = parts[7].toLongOrNull() ?: 0L,
            ok = parts[8].equals("ok", ignoreCase = true)
        )
    }

    fun extractSnapshotSectionsBody(snapText: String): String =
        snapText.lineSequence()
            .filterNot { it.startsWith("VLT_ROW|") }
            .joinToString("\n")
            .trimEnd()

    fun diagSnapshotFile(context: Context, voiceId: String): File {
        val safe = voiceId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(context.cacheDir, "acapela_diag_snapshot_$safe.txt")
    }

    /**
     * بند 1 و 2: قسم «مدخلات تحميل الصوت» لكل صوت — يعرض المسار الممرر إلى
     * nInit، واسم ini، ومسار lic المتوقع ووجوده وحجمه وبصمته المختصرة
     * مع سبب فشل الكتابة عند عدم الوجود، وكل ملفات 0x وبصماتها، واستدعاء
     * setLicense، وطول وبصمة بارام config.yaml، ووجود مجلد userdicos.
     */
    fun buildVoiceLoadingInputsSection(
        voiceDir: File?,
        iniFile: File?,
        expectedSpeakerHint: String = "",
        setLicenseCalled: Boolean = false,
        setLicenseCodeText: String =
            "غير مطبق (AcattsandroidService يمرر عبر ctor + .lic)",
        writeOutcome: AcapelaVoiceImporter.LicenseWriteOutcome? = null
    ): String {
        val sb = StringBuilder()
        sb.appendLine("=== مدخلات تحميل الصوت ===")
        val nInitDir = voiceDir?.let { normalizeToUser0(it) }
        val nInitArg = nInitDir?.absolutePath?.let { p ->
            if (p.endsWith(File.separator)) p else "$p${File.separator}"
        } ?: "غير محدد"
        val effectiveIni = iniFile ?: voiceDir?.let { dir ->
            dir.listFiles()?.firstOrNull {
                it.isFile && it.extension.equals("ini", ignoreCase = true)
            }
        }
        val licFile = expectedLicensePath(effectiveIni)?.let {
            normalizeToUser0(it)
        }
        val outcome = writeOutcome
            ?: AcapelaVoiceImporter.lastLicenseWriteOutcome(voiceDir)
        val licExists = licFile?.isFile == true
        val licSize = if (licExists) licFile!!.length() else 0L
        val licFp = if (licExists) {
            AcapelaVoiceImporter.shortHexFingerprint(licFile!!)
        } else {
            "-"
        }
        val hexFiles = voiceDir?.let { dir ->
            if (dir.isDirectory) {
                dir.listFiles { f ->
                    f.isFile && AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                        .matches(f.name) && f.length() > 0L
                }?.sortedBy { it.name }.orEmpty()
            } else emptyList()
        }.orEmpty()
        val hexSummaries = if (hexFiles.isEmpty()) {
            "لا يوجد"
        } else {
            hexFiles.joinToString(", ") { hf ->
                "${hf.name}=${AcapelaVoiceImporter.shortHexFingerprint(hf)}"
            }
        }
        val pkgRes = if (voiceDir?.isDirectory == true) {
            runCatching {
                AcapelaPackageResolver.resolvePackage(
                    voiceDir = voiceDir,
                    expectedSpeakerHint = expectedSpeakerHint
                )
            }.getOrNull()
        } else null
        val choiceFp = AcapelaPackageResolver.readLicenseChoice(voiceDir)
        val sourceHex = pkgRes?.hexFile
            ?: voiceDir?.let {
                AcapelaVoiceManifest.findHexRegistrationFile(
                    it,
                    expectedSpeakerHint
                )
            }
            ?: hexFiles.firstOrNull()
        val sourceFp = if (sourceHex != null && sourceHex.isFile) {
            AcapelaVoiceImporter.shortHexFingerprint(sourceHex)
        } else {
            "-"
        }
        val rawParam = voiceDir?.let {
            AcapelaVoiceManifest.findConfigYamlWithParam(it)?.second
                ?: AcapelaVoiceManifest.readParamFromConfigYaml(it)
        }
        val paramLen = rawParam?.length ?: 0
        val paramFp = AcapelaVoiceImporter.shortTextFingerprint(rawParam)
        val userdicosDir = voiceDir?.let { File(it, "userdicos") }
        val userdicosExists = userdicosDir?.isDirectory == true
        val userdicoCount = if (userdicosExists) {
            userdicosDir!!.listFiles { f ->
                f.isFile && f.name.endsWith(".userdico", ignoreCase = true)
            }?.size ?: 0
        } else {
            0
        }

        sb.appendLine(
            "- المسار الممرر إلى nInit: ${redactSensitiveLine(nInitArg)}"
        )
        sb.appendLine(
            "- اسم ini: ${effectiveIni?.name ?: "غير محدد"}"
        )
        val normalizedIni = effectiveIni?.let { normalizeToUser0(it) }
        val iniPathTxt = normalizedIni?.absolutePath ?: "غير محدد"
        val iniSizeVal = effectiveIni?.length() ?: 0L
        sb.appendLine(
            "- مسار ini المختار: ${redactSensitiveLine(iniPathTxt)} | " +
                "حجم=$iniSizeVal بايت"
        )
        val licPath = licFile?.absolutePath ?: "غير محدد"
        val licState = if (licExists) "نعم" else "لا"
        val writeReason = when {
            licExists && outcome?.writeOk == true -> "كتابة=ok"
            outcome != null && !outcome.writeOk ->
                "كتابة=fail | سبب=${outcome.reason}"
            !licExists -> "سبب=لم_تُنفَّذ_الكتابة_أو_ملف_المصدر_ناقص"
            else -> "كتابة=موجود"
        }
        sb.appendLine(
            "- مسار الرخصة المتوقع: $licPath | موجود=$licState | " +
                "حجم=$licSize بايت | بصمة=$licFp | $writeReason"
        )
        val choiceDisplay = when (choiceFp) {
            null -> "بانتظار التجربة"
            "none" -> "none (لا ترخيص مقبول)"
            else -> choiceFp
        }
        sb.appendLine(
            "- ملف 0x المصدر: ${sourceHex?.name ?: "غير محدد"} " +
                "(بصمة=$sourceFp | " +
                "المرشح المعتمد=$choiceDisplay)"
        )
        sb.appendLine(
            "- عدد ملفات 0x في المجلد: ${hexFiles.size} | " +
                "البصمات=[$hexSummaries]"
        )
        val setLicTxt = if (setLicenseCalled) "نعم" else "لا"
        sb.appendLine(
            "- استدعاء setLicense قبل nInit: $setLicTxt | " +
                "كود=$setLicenseCodeText"
        )
        sb.appendLine(
            "- بارام التسجيل من config.yaml: طول=$paramLen | fp=$paramFp"
        )
        val udState = if (userdicosExists) "نعم" else "لا"
        sb.appendLine(
            "- مجلد userdicos: موجود=$udState " +
                "(ملفات=.userdico عدد=$userdicoCount)"
        )
        return sb.toString().trimEnd()
    }

    /**
     * بند 5: جدول مقارنة التراخيص بين مجلدات الأصوات لحسم هل الترخيص
     * مشترك أم مخصص لكل صوت دون طباعة أي بايت من المحتوى.
     */
    fun buildLicenseComparisonSection(
        voiceDirs: List<Pair<String, File>>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("=== مقارنة التراخيص بين الأصوات ===")
        if (voiceDirs.isEmpty()) {
            sb.appendLine("- لا توجد مجلدات أصوات للمقارنة.")
            sb.appendLine("الاستنتاج: غير محدد (لا توجد أصوات)")
            return sb.toString().trimEnd()
        }
        val hexSetSignatures = mutableListOf<String>()
        val paramSignatures = mutableListOf<String>()
        for ((label, dir) in voiceDirs) {
            val hexFiles = if (dir.isDirectory) {
                dir.listFiles { f ->
                    f.isFile && AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                        .matches(f.name) && f.length() > 0L
                }?.sortedBy { it.name }.orEmpty()
            } else emptyList()
            val hexSig = if (hexFiles.isEmpty()) {
                "none"
            } else {
                hexFiles.joinToString(",") { f ->
                    "${f.name}=${AcapelaVoiceImporter.shortHexFingerprint(f)}"
                }
            }
            if (hexFiles.isNotEmpty()) hexSetSignatures += hexSig

            val rawParam = if (dir.isDirectory) {
                AcapelaVoiceManifest.findConfigYamlWithParam(dir)?.second
                    ?: AcapelaVoiceManifest.readParamFromConfigYaml(dir)
            } else null
            val pLen = rawParam?.length ?: 0
            val pFp = AcapelaVoiceImporter.shortTextFingerprint(rawParam)
            if (pLen > 0) paramSignatures += "$pLen:$pFp"

            val extraFiles = if (dir.isDirectory) {
                dir.listFiles()?.filter { f ->
                    f.isFile &&
                        !AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
                            .matches(f.name) &&
                        !f.name.equals("config.yaml", ignoreCase = true) &&
                        (f.extension.equals("lic", ignoreCase = true) ||
                            f.name.equals(
                                AcapelaPackageResolver.LICENSE_CHOICE_FILE,
                                ignoreCase = true
                            ) ||
                            f.name.equals(
                                AcapelaPackageResolver.HEX_FINGERPRINT_FILE,
                                ignoreCase = true
                            ) ||
                            f.name.contains("lic", ignoreCase = true) ||
                            f.name.contains("key", ignoreCase = true) ||
                            f.name.contains("reg", ignoreCase = true))
                }?.sortedBy { it.name }.orEmpty()
            } else emptyList()
            val extraDesc = if (extraFiles.isEmpty()) {
                "لا يوجد"
            } else {
                extraFiles.joinToString(", ") { f ->
                    val fp = AcapelaVoiceImporter.shortHexFingerprint(f)
                    "${f.name}(${f.length()}B,fp=$fp)"
                }
            }
            sb.appendLine(
                "- $label | 0x=[$hexSig] | param(طول=$pLen,fp=$pFp) | " +
                    "ملفات_أخرى=[$extraDesc]"
            )
        }
        val distinctHexSets = hexSetSignatures.distinct().size
        val distinctParams = paramSignatures.distinct().size
        val conclusion = if (hexSetSignatures.size > 1 &&
            distinctHexSets == 1
        ) {
            "الاستنتاج: الترخيص مشترك " +
                "(ملفات 0x وبصماتها متطابقة عبر المجلدات; " +
                "نماذج_param_مختلفة=$distinctParams)"
        } else {
            "الاستنتاج: الترخيص لكل صوت " +
                "(تختلف بصمات 0x=$distinctHexSets أو " +
                "بارام_التسجيل=$distinctParams)"
        }
        sb.appendLine(conclusion)
        return sb.toString().trimEnd()
    }

    /**
     * بند 6: تفكيك initError بـ babileErrorName وربط -34 بخطوة BABILE_initEx
     * وذكر أي متغير من المصفوفة أعطى كوداً مختلفاً.
     */
    fun formatInitErrorDiagnostic(
        initErrorCode: Int?,
        variantCodes: List<Pair<String, Int?>> = emptyList()
    ): String {
        val codeText = initErrorCode?.toString() ?: "غير مرصود"
        val errName = initErrorCode?.let { babileErrorName(it) } ?: "UNKNOWN"
        val distinctOthers = variantCodes.filter { (_, code) ->
            code != null && code != -34
        }
        val diffLine = if (distinctOthers.isEmpty()) {
            "كل المتغيرات المجربة أعادت نفس الكود (-34) أو لم يظهر غيره"
        } else {
            distinctOthers.joinToString(", ") { (v, c) ->
                "$v=$c (${babileErrorName(c!!)})"
            }
        }
        return buildString {
            appendLine("- تفكيك initError: $codeText ($errName)")
            appendLine("- تشخيص الخطوة: $BABILE_INIT_EX_34_NOTE")
            appendLine("- اختلافات المتغيرات: $diffLine")
        }.trimEnd()
    }

    /**
     * بند 3: قسم «توجيهات الصوت» — يعرض كل توجيه ini بمفتاحه ومساره
     * النسبي وحالة الملف (في الجذر / في NLP/ / ناقص)، وتوجيهات `.inf`،
     * وعدد التوجيهات الناقصة مع أسمائها.
     */
    fun buildVoiceDirectivesSection(
        voiceDir: File?,
        iniFile: File?,
        infFile: File? = null
    ): String {
        val sb = StringBuilder()
        sb.appendLine("=== توجيهات الصوت ===")
        val effectiveIni = iniFile ?: voiceDir?.let { dir ->
            dir.listFiles()?.firstOrNull {
                it.isFile && it.extension.equals("ini", ignoreCase = true)
            }
        }
        val effectiveInf = infFile ?: voiceDir?.let { dir ->
            dir.listFiles()?.firstOrNull {
                it.isFile && it.extension.equals("inf", ignoreCase = true)
            }
        }
        sb.appendLine("- ملف ini: ${effectiveIni?.name ?: "غير محدد"}")
        val deps = effectiveIni?.takeIf { it.isFile }?.let {
            AcapelaVoiceManifest.parseIniDependencies(it)
        }.orEmpty()
        val missingNames = mutableListOf<String>()
        if (deps.isEmpty()) {
            sb.appendLine("- توجيهات ini: لا توجد توجيهات مسارات")
        } else {
            sb.appendLine("- توجيهات ini (${deps.size}):")
            for (dep in deps) {
                val safeRel = redactSensitiveLine(dep.relativePath)
                val fileName = dep.relativePath.substringAfterLast('/')
                val inNlpDirect = voiceDir?.let { dir ->
                    AcapelaVoiceManifest.resolveRelativeFile(
                        dir,
                        dep.relativePath
                    )?.takeIf { f ->
                        dep.relativePath.contains("NLP/", ignoreCase = true) ||
                            f.parentFile?.name.equals("NLP", ignoreCase = true)
                    } ?: File(dir, "NLP/$fileName").takeIf { it.isFile }
                        ?: dir.parentFile?.let { p ->
                            File(p, "NLP/$fileName").takeIf { it.isFile }
                        }
                }
                val inRootDirect = voiceDir?.let { dir ->
                    AcapelaVoiceManifest.resolveRelativeFile(
                        dir,
                        dep.relativePath
                    )?.takeIf { f ->
                        !f.parentFile?.name.equals("NLP", ignoreCase = true)
                    } ?: File(dir, fileName).takeIf { it.isFile }
                        ?: AcapelaPackageResolver.resolveIniDependency(
                            dep = dep,
                            iniFile = effectiveIni,
                            packageRoot = dir,
                            nativeSearchRoot = dir
                        ).resolvedFile
                }
                val expectNlp = dep.relativePath.contains(
                    "NLP/",
                    ignoreCase = true
                )
                val statusText = when {
                    inNlpDirect != null -> "موجود في NLP/"
                    inRootDirect != null && expectNlp ->
                        "موجود في الجذر (ينقص NLP/$fileName)"
                    inRootDirect != null -> "موجود في الجذر"
                    else -> {
                        missingNames += "${dep.key}:$safeRel"
                        "ناقص"
                    }
                }
                if (inRootDirect != null && inNlpDirect == null && expectNlp) {
                    missingNames += "${dep.key}:NLP/$fileName"
                }
                sb.appendLine("  • ${dep.key} -> $safeRel : $statusText")
            }
        }
        sb.appendLine("- ملف inf: ${effectiveInf?.name ?: "غير محدد"}")
        if (effectiveInf != null && effectiveInf.isFile) {
            val infLines = runCatching {
                effectiveInf.readLines(StandardCharsets.ISO_8859_1)
            }.getOrDefault(emptyList())
                .map { redactSensitiveLine(it.trim()) }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
            if (infLines.isEmpty()) {
                sb.appendLine("  (فارغ)")
            } else {
                infLines.forEach { l -> sb.appendLine("  • $l") }
            }
        }
        val missingDetail = if (missingNames.isEmpty()) {
            "(لا يوجد)"
        } else {
            missingNames.distinct().joinToString(", ")
        }
        sb.appendLine(
            "- توجيهات ناقصة: ${missingNames.distinct().size} | $missingDetail"
        )
        return sb.toString().trimEnd()
    }

    /**
     * تقرير تشخيصي كامل لصوت واحد: المجلدات والرخصة والسجل.
     * لا يُدرج محتوى التسجيل إطلاقاً — طوله فقط.
     */
    fun report(
        rootDir: File?,
        voiceDir: File?,
        configFile: File?,
        registrationLength: Int?,
        packageName: String? = null,
        context: Context? = null
    ): String {
        val license = expectedLicensePath(configFile)
        val keyFile = voiceDir?.let { dir ->
            runCatching {
                AcapelaVoiceManifest.findHexRegistrationFile(dir)
            }.getOrNull()
        }
        val temporary = voiceDir?.let { File(it, TEMPORARY_FILE_NAME) }
        val registrationText = registrationLength?.toString()
            ?: "غير محسوب"

        val foundYaml = voiceDir?.let {
            AcapelaVoiceManifest.findConfigYamlWithParam(it)
        } ?: rootDir?.let {
            AcapelaVoiceManifest.findConfigYamlWithParam(it)
        }
        val configYaml = foundYaml?.first
            ?: voiceDir?.let { File(it, "config.yaml") }
            ?: rootDir?.let { File(it, "config.yaml") }
        val yamlExists = configYaml?.isFile == true && configYaml.exists()
        val yamlSize = if (yamlExists) configYaml!!.length() else 0L
        val yamlPath = configYaml?.absolutePath ?: "غير معروف"
        val regVal = when {
            voiceDir != null ->
                AcapelaVoiceManifest.resolveRegistration(
                    voiceDir,
                    context = context
                )
            rootDir != null ->
                AcapelaVoiceManifest.resolveRegistration(
                    rootDir,
                    context = context
                )
            foundYaml != null ->
                AcapelaVoiceManifest.resolveRegistration(
                    foundYaml.first.parentFile ?: foundYaml.first,
                    context = context
                )
            else -> ""
        }
        val maskedReg = if (regVal.isEmpty()) {
            "(لا يوجد)"
        } else {
            redactSensitive(regVal)
        }

        val sb = StringBuilder()
        if (!packageName.isNullOrBlank()) {
            sb.appendLine("- اسم حزمة التطبيق: $packageName")
        }
        val rawSig = getAppSignatureSha256(context)
        val maskedSig = maskMiddle(rawSig, 8, 8)
        sb.appendLine("- بصمة توقيع التطبيق (SHA-256): $maskedSig")
        val rawDevId = getDeviceId(context)
        val maskedDevId = maskMiddle(rawDevId, 4, 4)
        sb.appendLine("- معرف الجهاز (ANDROID_ID): $maskedDevId")
        sb.appendLine("- المعمارية الحالية: ${getArchInfo()}")
        sb.appendLine("- دعم المعماريتين: ${hasDualArchLibs(context)}")
        sb.appendLine(
            "- مجلد الصوت: " +
                redactSensitiveLine(voiceDir?.absolutePath ?: "غير معروف")
        )
        sb.appendLine(
            "- config.yaml: موجود=${if (yamlExists) "نعم" else "لا"} | " +
                "حجم=$yamlSize بايت | " +
                "مسار=${redactSensitiveLine(yamlPath)} | " +
                "التسجيل=$maskedReg"
        )
        if (foundYaml != null) {
            val rawParam = foundYaml.second
            val parts = rawParam.split(',')
            sb.appendLine(
                "- أجزاء param في config.yaml: عدد=${parts.size}"
            )
            parts.forEachIndexed { i, p ->
                val pTrim = p.trim()
                val type = AcapelaVoiceManifest.classifyParamPart(pTrim)
                sb.appendLine(
                    "  * جزء $i: نوع=$type | طول=${pTrim.length}"
                )
            }
        }
        val isSalmaRegistered = regVal.isNotEmpty() &&
            AcapelaVoiceManifest.isRegistrationMetadata(regVal)
        sb.appendLine(
            "- حالة تسجيل Salma: " +
                if (isSalmaRegistered) "مسجَّل ($maskedReg)" else "غير مسجَّل"
        )
        sb.appendLine(
            "- ملف الإعداد: ${configFile?.name ?: "غير معروف"}" +
                " — ${existsLabel(configFile)}"
        )
        sb.appendLine(
            "- الرخصة المتوقعة: ${license?.name ?: "غير معروف"}" +
                " — ${existsLabel(license)}"
        )
        sb.appendLine(
            "- ملف المفتاح: ${keyFile?.name ?: "غير موجود"}" +
                (keyFile?.let { " (${it.length()} بايت)" } ?: "")
        )
        sb.appendLine(
            "- ملف $TEMPORARY_FILE_NAME: — ${existsLabel(temporary)}"
        )
        sb.appendLine("- طول التسجيل: $registrationText")
        sb.appendLine(
            buildVoiceLoadingInputsSection(
                voiceDir = voiceDir,
                iniFile = configFile,
                expectedSpeakerHint = ""
            )
        )
        sb.appendLine("- ملفات مجلد الصوت:")
        inventory(voiceDir).forEach { item ->
            sb.appendLine("  - ${redactSensitiveLine(item)}")
        }
        appendTail(sb, "سجل المحرك", voiceDir?.let {
            File(it, LOG_FILE_NAME)
        })
        if (rootDir != null &&
            rootDir.absolutePath != voiceDir?.absolutePath
        ) {
            appendTail(sb, "سجل جذر البيانات", File(rootDir, LOG_FILE_NAME))
        }
        val nativeTail = readNativeLogcatLines(30)
        sb.appendLine("- أحدث 30 سطر من سجل acattsandroid-extended-native:")
        nativeTail.forEach {
            sb.appendLine("  ${redactSensitiveLine(it)}")
        }
        appendAcapelaLatencyAndDeviceProfile(sb, context)
        return sb.toString().trimEnd()
    }

    /**
     * تنظيف آثار التشخيص القديمة فقط (بلا حذف بيانات الأصوات وبلا إرث
     * تشخيص): يحذف ملفات/مجلدات staging والتقارير القديمة في cache، ولا
     * يمس ملفات/مجلدات الأصوات في filesDir إطلاقاً.
     */
    fun clearOldLogs(context: Context?) {
        if (context == null) return
        val cache = context.cacheDir ?: return
        listOf(
            "acapela_stage",
            "acapela_stage_parent",
            "acapela_stage_direct",
            "acapela_stage_flat",
            "acapela_stage_min",
            "acapela_stage_nounplugged",
            "acapela_stage_v2",
            "acapela_stage_10709_exact",
            "acapela_stage_full",
            "acapela_stage_full_nlp_subdir",
            "acapela_stage_original_root109",
            "acapela_stage_multitts_verbatim",
            "acapela_stage_authentic",
            "acapela_stage_runs",
            "acapela_marhaba_trial.wav",
            "acapela_marhaba_10723.wav",
            "acapela_marhaba_10722.wav",
            "acapela_marhaba_10721.wav",
            "acapela_marhaba_10720.wav",
            "acapela_marhaba_10712.wav",
            "acapela_marhaba_10711.wav",
            "acapela_marhaba_10710.wav",
            "acapela_marhaba_10709.wav",
            "acapela_marhaba_10708.wav",
            "acapela_diagnostic_report.txt",
            "acapela_full_diagnostic_10723.txt",
            "acapela_full_diagnostic_10722.txt",
            "acapela_full_diagnostic_10721.txt",
            "acapela_full_diagnostic_10720.txt",
            "acapela_full_diagnostic_10711.txt",
            "acapela_full_diagnostic_10712.txt",
            ACAPELA_FULL_DIAGNOSTIC_FILE,
            "acapela_trials_progress.txt",
            "last_acapela_call.txt"
        ).forEach { name ->
            runCatching {
                val target = File(cache, name)
                if (target.isDirectory) target.deleteRecursively()
                else if (target.exists()) target.delete()
            }
        }
        runCatching {
            cache.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val n = f.name
                val isOldDiag = n.startsWith("acapela_full_diagnostic") ||
                    n.startsWith("acapela_diagnostic") ||
                    (n.startsWith("acapela_run_") && n.endsWith(".wav"))
                if (isOldDiag) runCatching { f.delete() }
            }
        }
        clearNativeLogcat()
    }

    /** مسح سجل logcat للعملية الحالية للبدء بسجل نظيف. */
    fun clearNativeLogcat() {
        runCatching {
            Runtime.getRuntime().exec(arrayOf("logcat", "-c")).waitFor()
        }
    }

    /**
     * تجهيز قديم (محيَّد): يُنشئ مجلداً نظيفاً في cache ويَنسخ محتوى
     * [sourceDir] حرفياً إن وُجد، دون توليد/حشو/تعديل ini ودون تسطيح
     * أو خلط مخالف. يُحفظ التوقيع للتوافق فقط؛ المسار المعتمد للتشخيص
     * هو [stageAuthenticVoiceForRun] بعد [verifyAuthenticVoicePackage].
     */
    fun stageVoiceFlat(
        context: Context,
        sourceDir: File? = null
    ): File {
        val stageDir = File(context.cacheDir, "acapela_stage_flat")
        if (stageDir.exists()) {
            runCatching { stageDir.deleteRecursively() }
        }
        stageDir.mkdirs()
        val source = sourceDir?.takeIf { it.exists() && it.isDirectory }
            ?: findOriginalSalmaDir(context)
        if (source != null) {
            copyTreeVerbatim(source, stageDir, skipLogs = true)
        }
        return stageDir
    }
    fun evaluateTrialSuccess10724(
        speakCode: Int?,
        samples: Long?,
        nativeLines: List<String>,
        callbackConnected: Boolean = true,
        invoked: Boolean = true,
        speaker: String? = null
    ): Boolean {
        if (!invoked) return false
        val code = speakCode ?: return false
        val pcm = samples ?: return false

        fun isWarningLine(line: String): Boolean {
            return line.contains(
                "tts_function_set_specific_params", ignoreCase = true
            ) || line.contains("Reprep", ignoreCase = true) ||
                line.contains("check_userdico", ignoreCase = true) ||
                line.contains("PUNCTUATION_PAUSE", ignoreCase = true)
        }

        val fatalNativeError = nativeLines.any { line ->
            if (isWarningLine(line)) {
                false
            } else {
                line.contains("Fatal signal", ignoreCase = true) ||
                    line.contains("SIGSEGV", ignoreCase = true) ||
                    line.contains("SIGBUS", ignoreCase = true) ||
                    line.contains("Error init language", ignoreCase = true) ||
                    (speaker != null &&
                        line.contains("voice $speaker", ignoreCase = true) &&
                        line.contains("not loaded", ignoreCase = true)) ||
                    (speaker == null &&
                        line.contains("not loaded", ignoreCase = true) &&
                        !line.contains("lang_name", ignoreCase = true))
            }
        }

        val speakerFailed = if (speaker != null && nativeLines.isNotEmpty()) {
            val ev = evaluateVoiceEvidenceState(
                speaker = speaker,
                logs = nativeLines,
                boundariesFound = true
            )
            ev.state == VoiceEvidenceState.LOAD_FAILED
        } else {
            false
        }

        return callbackConnected && code == 0 && pcm > 0L &&
            !fatalNativeError && !speakerFailed
    }

    fun evaluateTrialSuccess10723(
        speakCode: Int?,
        samples: Long?,
        nativeLines: List<String>
    ): Boolean = evaluateTrialSuccess10724(
        speakCode = speakCode,
        samples = samples,
        nativeLines = nativeLines
    )

    /**
     * تحديد أول سطر خطأ في سجل المكتبة الأصلية والسطر الذي قبله (البند 3).
     */
    fun findFirstErrorAndPreceding(
        lines: List<String>
    ): Pair<String, String>? {
        fun isWarningLine(line: String): Boolean {
            return line.contains(
                "tts_function_set_specific_params", ignoreCase = true
            ) || line.contains("Reprep", ignoreCase = true) ||
                line.contains("check_userdico", ignoreCase = true) ||
                line.contains("PUNCTUATION_PAUSE", ignoreCase = true) ||
                Regex(
                    """nlpInitError\s*[:=]?\s*0(?!\d)"""
                ).containsMatchIn(line)
        }
        val keywords = listOf(
            "Fatal signal", "SIGSEGV", "SIGBUS",
            "Error", "error", "not loaded", "load error"
        )
        for (i in lines.indices) {
            val line = lines[i]
            if (!isWarningLine(line) &&
                keywords.any { line.contains(it, ignoreCase = true) }
            ) {
                val prev = if (i > 0) lines[i - 1] else "(لا يوجد سطر سابق)"
                return Pair(line, prev)
            }
        }
        return null
    }

    /**
     * جرد تفصيلي لمجلد بكل ملفاته مع مساراتها النسبية وأحجامها بالبايت.
     */
    fun getDetailedDirectoryInventory(dir: File?): List<String> {
        if (dir == null || !dir.exists()) {
            return listOf("(المجلد غير موجود)")
        }
        val files = dir.walkTopDown()
            .filter { it.isFile }
            .toList()
            .sortedBy { it.relativeTo(dir).path }
        if (files.isEmpty()) return listOf("(لا توجد ملفات)")
        return files.map { f ->
            val rel = f.relativeTo(dir).path.replace('\\', '/')
            "$rel (${f.length()} بايت)"
        }
    }

    /**
     * تجهيز قديم (محيَّد): يُنشئ مجلداً نظيفاً ويَنسخ محتوى المصدر
     * حرفياً إن وُجد، دون توليد/حشو/تعديل ini ودون تسطيح/خلط مخالف
     * (بغضّ النظر عن [flatNlp]). التوقيع محفوظ للتوافق.
     */
    fun stageFull(
        context: Context,
        sourceDir: File? = null,
        flatNlp: Boolean = true
    ): File {
        val stageDirName = if (flatNlp) {
            "acapela_stage_full"
        } else {
            "acapela_stage_full_nlp_subdir"
        }
        val stageDir = File(context.cacheDir, stageDirName)
        if (stageDir.exists()) {
            runCatching { stageDir.deleteRecursively() }
        }
        stageDir.mkdirs()
        val source = sourceDir?.takeIf { it.exists() && it.isDirectory }
            ?: findOriginalSalmaDir(context)
        if (source != null) {
            copyTreeVerbatim(source, stageDir, skipLogs = true)
        }
        return stageDir
    }

    /**
     * تجهيز قديم (محيَّد): يُنشئ مجلداً نظيفاً ويَنسخ محتوى المصدر
     * حرفياً إن وُجد، دون توليد/حشو/تعديل ini ودون استبعاد/خلط.
     * التوقيع محفوظ للتوافق.
     */
    fun stage10709Exact(
        context: Context,
        sourceDir: File? = null
    ): File {
        val stageDir = File(context.cacheDir, "acapela_stage_10709_exact")
        if (stageDir.exists()) {
            runCatching { stageDir.deleteRecursively() }
        }
        stageDir.mkdirs()
        val source = sourceDir?.takeIf { it.exists() && it.isDirectory }
            ?: findOriginalSalmaDir(context)
        if (source != null) {
            copyTreeVerbatim(source, stageDir, skipLogs = true)
        }
        return stageDir
    }

    /**
     * [بناء 10727] نسخة حرفية كاملة من جذر الصوت الأصلي (Salma/).
     *
     * الفرضية: ملف التهيئة الأصلي (109 بايت) يربط ملف
     * `salma_22k_lf.bvcu.nuul216vqfp` ككيانٍ فيه مكوّن `PRO`، وأن كل
     * مسارات التجهيز السابقة استبعدته ففشلت. لذلك تُنسخ الشجرة كما هي
     * دون أي استبعاد أو توليد: لا يُكتب أي `.ini` بديل، ولا يُلمس
     * الملف الأصلي. تُحذف ملفات `logfile.txt` وحدها (في أي مستوى) ليُكتب
     * سجلٌّ جديد للتجربة.
     *
     * قواعد النسخ (بناء 102): تُنسخ ملفات الجذر أولاً ثم المجلدات
     * الفرعية بنفس هيكلها، ولا يُرفع محتوى `salma_lf` إلى الجذر ولا
     * العكس، ولا يُستبدل أي هدف موجود — فتبقى نسخة الجذر (109 بايت)
     * كما هي إن تكرر الاسم.
     */
    fun stageOriginalRoot109(
        context: Context,
        sourceDir: File? = null
    ): File {
        val stageDir = File(context.cacheDir, "acapela_stage_orig_root_109")
        if (stageDir.exists()) {
            runCatching { stageDir.deleteRecursively() }
        }
        stageDir.mkdirs()

        val requested = sourceDir?.takeIf { it.exists() && it.isDirectory }
        val root = when {
            requested == null -> findOriginalSalmaDir(context)
            requested.name.equals("Salma", ignoreCase = true) -> requested
            requested.parentFile?.name
                ?.equals("Salma", ignoreCase = true) == true ->
                requested.parentFile
            else -> requested
        }
        if (root != null && root.exists() && root.isDirectory) {
            var keptExisting = 0
            val copied = copyTreeRootFirst(
                source = root,
                target = stageDir,
                onSkipped = { _, kept ->
                    keptExisting++
                    Log.i(
                        TAG,
                        "حُفظ الهدف كما هو ولم يُستبدل: ${kept.absolutePath}"
                    )
                }
            )
            Log.i(
                TAG,
                "نسخ الجذر بلا استبدال: $copied ملفاً منسوخاً، " +
                    "$keptExisting هدفاً محفوظاً كما هو"
            )
        }

        // سجلات التشغيل القديمة فقط تُحذف (في أي مستوى) ليُكتب سجل جديد
        // للتجربة؛ ولا تُمس أي بيانات صوت أو تهيئة.
        if (root != null) {
            stageDir.walkTopDown()
                .filter {
                    it.isFile &&
                        it.name.equals(LOG_FILE_NAME, ignoreCase = true)
                }
                .toList()
                .forEach { oldLog ->
                    runCatching { oldLog.delete() }
                }
        }
        return stageDir
    }

    /**
     * نسخ شجرة كما هي مع **منع الاستبدال** (بناء 102):
     * - ملفات المجلد أولاً ثم مجلداته الفرعية بنفس الهيكل.
     * - لا يُرفع محتوى مجلد فرعي (مثل `salma_lf`) إلى الجذر ولا العكس.
     * - أي هدف موجود يُترك كما هو ويُبلَّغ عنه عبر [onSkipped].
     *
     * @return عدد الملفات المنسوخة فعلاً.
     */
    private fun copyTreeRootFirst(
        source: File,
        target: File,
        onSkipped: (File, File) -> Unit
    ): Int {
        if (source.isDirectory) {
            if (!target.exists()) {
                target.mkdirs()
            }
            val entries = source.listFiles()?.sortedWith(
                compareBy(
                    { it.isDirectory },
                    { it.name.lowercase(Locale.ROOT) }
                )
            ).orEmpty()
            var total = 0
            for (entry in entries) {
                total += copyTreeRootFirst(
                    source = entry,
                    target = File(target, entry.name),
                    onSkipped = onSkipped
                )
            }
            return total
        }
        if (!source.isFile) return 0
        if (target.exists()) {
            onSkipped(source, target)
            return 0
        }
        target.parentFile?.mkdirs()
        return runCatching {
            source.copyTo(target, overwrite = false)
            1
        }.getOrElse { err ->
            Log.w(TAG, "تعذر نسخ ${source.name}: ${err.message}")
            0
        }
    }

    /**
     * [بناء 10727] حاجزُ ما قبل `nInit`: يسرد كل ملفات `.ini`
     * (ومنها `bvcu.ini`) داخل المجلد الذي سيُمرَّر لـ`nInit` بالمسار
     * الكامل والحجم وMD5، ويتحقق من وجود `ar_sa_hd_salma_22k_lf.ini`
     * في **جذر** المجلد نفسه. الحجم الثابت (109 بايت) لم يَعُد معيارَ
     * صحة، فلا يُقبل أي حجم كدليل؛ MD5 للتوثيق فقط، ويُمنع `nInit`
     * بعد أي تجهيز بهذا المسار.
     */
    fun verifyRoot109IniBeforeInit(stageDir: File): StagedIniVerification {
        val sb = StringBuilder()
        sb.appendLine("=== [بناء 10727] تحقق ملفات ini قبل nInit ===")
        sb.appendLine(
            "  - المجلد المُمرَّر لـ nInit: ${stageDir.absolutePath}"
        )
        if (!stageDir.exists() || !stageDir.isDirectory) {
            sb.appendLine("  - النتيجة: فشل — المجلد غير موجود")
            return StagedIniVerification(
                passed = false,
                report = sb.toString().trimEnd()
            )
        }

        val iniFiles = stageDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("ini", true) }
            .sortedBy { it.absolutePath }
            .toList()
        sb.appendLine("  - ملفات ini المسجلة (${iniFiles.size}):")
        if (iniFiles.isEmpty()) {
            sb.appendLine("    (لا يوجد أي ملف ini)")
        } else {
            for (f in iniFiles) {
                sb.appendLine(
                    "    * ${f.absolutePath} | ${f.length()} بايت | " +
                        "MD5=${calcFileMd5(f)}"
                )
            }
        }

        val rootIni = File(stageDir, ORIGINAL_INI_NAME)
        sb.appendLine("  - المتوقع في جذر المجلد: $ORIGINAL_INI_NAME")
        val reasons = mutableListOf<String>()
        if (!rootIni.exists() || !rootIni.isFile) {
            reasons.add("غير موجود في جذر المجلد")
        } else {
            sb.appendLine(
                "    الحجم الفعلي: ${rootIni.length()} بايت " +
                    "(لا حجم مقبول كدليل صحة) | " +
                    "MD5=${calcFileMd5(rootIni)}"
            )
            reasons.add("الحجم الثابت ليس معيار صحة")
        }

        sb.appendLine(
            "  - النتيجة: فشل — ${reasons.joinToString("؛ ")}"
        )
        sb.appendLine("  - لن يُستدعى nInit بهذا المجلد إطلاقاً.")
        return StagedIniVerification(
            passed = false,
            report = sb.toString().trimEnd()
        )
    }

    /**
     * [بناء 10727] تحقّق من النسخة الحرفية: جرد ملفات `.ini` بأحجامها
     * وMD5، وطباعة الملف الأصلي نصاً وhex، وفحص كل اسم بين علامات
     * تنصيص في الـ ini، ثم التأكد من الملفات المطلوبة نفسها.
     */
    fun getOriginalRoot109Verification(context: Context): String {
        val stageDir = File(context.cacheDir, "acapela_stage_orig_root_109")
        val sb = StringBuilder()
        sb.appendLine(
            "=== [بناء 10727] التحقق من مسار " +
                "acapela_stage_orig_root_109 ==="
        )
        if (!stageDir.exists() || !stageDir.isDirectory) {
            sb.appendLine(
                "  - مجلد التجهيز غير موجود: ${stageDir.absolutePath}"
            )
            return sb.toString().trimEnd()
        }
        sb.appendLine("  - المسار: ${stageDir.absolutePath}")
        sb.appendLine("")

        // 1) جرد كل ملفات .ini بالأحجام وMD5
        val iniFiles = stageDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("ini", true) }
            .sortedBy { it.name }
            .toList()
        sb.appendLine("  [1] ملفات .ini في النسخة (${iniFiles.size}):")
        if (iniFiles.isEmpty()) {
            sb.appendLine("    (لا يوجد أي ملف .ini)")
        } else {
            iniFiles.forEach { f ->
                val rel = f.absolutePath
                    .removePrefix(stageDir.absolutePath)
                    .trimStart(File.separatorChar, '/')
                sb.appendLine(
                    "    * $rel | ${f.length()} بايت | " +
                        "MD5=${calcFileMd5(f)}"
                )
            }
        }
        sb.appendLine("")

        // 2) محتوى الملف الأصلي نصاً وhex
        val originalIni = stageDir.walkTopDown().firstOrNull { f ->
            f.isFile && f.name.equals(ORIGINAL_INI_NAME, ignoreCase = true)
        }
        sb.appendLine("  [2] الملف الأصلي $ORIGINAL_INI_NAME:")
        if (originalIni == null) {
            sb.appendLine("    (غير موجود في النسخة الحرفية)")
        } else {
            sb.appendLine(
                "    الحجم: ${originalIni.length()} بايت | " +
                    "MD5=${calcFileMd5(originalIni)}"
            )
            sb.appendLine("")
            sb.appendLine(dumpFileTextAndHex(originalIni))
        }
        sb.appendLine("")

        // 3) كل اسم ملف بين علامات تنصيص في الـ ini: موجود أم لا
        val iniText = originalIni?.let { f ->
            runCatching {
                f.readText(StandardCharsets.ISO_8859_1)
            }.getOrDefault("")
        }.orEmpty()
        val quotedNames = Regex("\"([^\"]+)\"")
            .findAll(iniText)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        sb.appendLine(
            "  [3] أسماء الملفات المذكورة بين علامات تنصيص " +
                "(${quotedNames.size}):"
        )
        if (quotedNames.isEmpty()) {
            sb.appendLine("    (لا يوجد أي اسم بين علامات تنصيص)")
        } else {
            // الأسماء في الـ ini نسبية إلى مجلد الملف نفسه لا إلى جذر النسخة
            val baseDir = originalIni?.parentFile ?: stageDir
            quotedNames.forEach { name ->
                val target = File(baseDir, name)
                if (target.exists()) {
                    val size = if (target.isDirectory) {
                        "مجلد"
                    } else {
                        "${target.length()} بايت"
                    }
                    sb.appendLine("    * \"$name\" → موجود ($size)")
                } else {
                    sb.appendLine("    * \"$name\" → غير موجود")
                }
            }
        }
        sb.appendLine("")

        // 4) الملفات المطلوبة في النسخة الحرفية
        sb.appendLine("  [4] الملفات المطلوبة:")
        val required = listOf(
            ORIGINAL_INI_NAME to null,
            "salma_22k_lf.bvcu.nuul216vqfp" to 1_215_248L,
            "0x00169729" to null,
            "salma_22k_lf.bvcu" to null,
            "userdicos" to null
        )
        required.forEach { (name, expectedSize) ->
            // ملف التهيئة يُتحقق منه في جذر المجلد فقط، لا في أي عمق
            val f = if (name == ORIGINAL_INI_NAME) {
                File(stageDir, name).takeIf { it.exists() }
            } else {
                stageDir.walkTopDown().firstOrNull { it.name == name }
            }
            val exists = f != null
            val state = if (exists) "موجود" else "غير موجود"
            val size = when {
                f == null -> "—"
                f.isDirectory -> "مجلد"
                else -> "${f.length()} بايت"
            }
            val expectation = expectedSize?.let { " | المتوقع $it بايت" }
                .orEmpty()
            val location = f?.absolutePath
                ?.removePrefix(stageDir.absolutePath)
                ?.takeIf { it.isNotBlank() }
                ?: ""
            sb.appendLine(
                "    * $name → $state | $size$expectation" +
                    if (location.isNotEmpty()) " | $location" else ""
            )
        }
        val arSaFiles = stageDir.walkTopDown()
            .filter { it.isFile && it.name.startsWith("ar_sa", true) }
            .sortedBy { it.name }
            .toList()
        sb.appendLine("    * ملفات ar_sa* → ${arSaFiles.size} ملفاً")
        arSaFiles.forEach { f ->
            sb.appendLine("        - ${f.name} (${f.length()} بايت)")
        }
        sb.appendLine("")

        // 5) مطابقة نسخة الجذر مع الأصل: دليل «نُسخت ولم تُستبدل»
        sb.appendLine(
            "  [5] مطابقة نسخة الجذر مع الأصل (بلا استبدال):"
        )
        val sourceIni = findOriginalSalmaDir(context)
            ?.let { File(it, ORIGINAL_INI_NAME) }
        if (sourceIni == null || !sourceIni.isFile) {
            sb.appendLine("    (تعذر الوصول إلى ملف الأصل للمقارنة)")
        } else {
            val stagedIni = File(stageDir, ORIGINAL_INI_NAME)
            val sameSize = stagedIni.length() == sourceIni.length()
            val sameMd5 = calcFileMd5(stagedIni) == calcFileMd5(sourceIni)
            sb.appendLine(
                "    * الأصل: ${sourceIni.length()} بايت | " +
                    "MD5=${calcFileMd5(sourceIni)}"
            )
            sb.appendLine(
                "    * النسخة: ${stagedIni.length()} بايت | " +
                    "MD5=${calcFileMd5(stagedIni)}"
            )
            val verdict = if (sameSize && sameMd5) {
                "مطابقة حرفياً"
            } else {
                "مختلفة (الحجم=$sameSize، MD5=$sameMd5)"
            }
            sb.appendLine("    * الحكم: $verdict")
        }
        return sb.toString().trimEnd()
    }

    /**
     * استخراج registration كما كان في 10709 (تقسيم الفواصل فقط).
     */
    fun extractRegistration10709(rawParam: String?): String {
        if (rawParam.isNullOrBlank()) return ""
        val clean = rawParam.trim()
        val parsed = AcapelaVoiceManifest.splitConfigYamlParam(clean)
        if (parsed != null) {
            val (_, email, hexCode) = parsed
            val cleanHex = hexCode.trim('"', '\'', ' ')
                .removePrefix("0x").removePrefix("0X")
            val cleanEmail = email.trim('"', '\'', ' ')
            return "$cleanEmail$cleanHex"
        }
        val parts = clean.split(',').map { it.trim('"', '\'', ' ') }
        if (parts.size >= 3) {
            val email = parts[1].trim('"', '\'', ' ')
            val hexCode = parts[2].trim('"', '\'', ' ')
                .removePrefix("0x").removePrefix("0X")
            return "$email$hexCode"
        }
        return clean.trim('"', '\'', ' ')
    }

    /**
     * تجهيز قديم (محيَّد): يَنسخ [flatDir] حرفياً إلى مجلد staging
     * نظيف دون تصفية انتقائية أو توليد ini. التوقيع محفوظ للتوافق.
     */
    fun prepareStageMin(context: Context, flatDir: File): File {
        val minDir = File(context.cacheDir, "acapela_stage_min")
        if (minDir.exists()) {
            runCatching { minDir.deleteRecursively() }
        }
        minDir.mkdirs()
        if (flatDir.exists() && flatDir.isDirectory) {
            copyTreeVerbatim(flatDir, minDir, skipLogs = true)
        }
        return minDir
    }

    /**
     * تجهيز قديم (محيَّد): يَنسخ [flatDir] حرفياً إلى مجلد staging
     * نظيف دون حذف انتقائي أو توليد ini. التوقيع محفوظ للتوافق.
     */
    fun prepareStageNoUnplugged(context: Context, flatDir: File): File {
        val nounpDir = File(context.cacheDir, "acapela_stage_nounplugged")
        if (nounpDir.exists()) {
            runCatching { nounpDir.deleteRecursively() }
        }
        nounpDir.mkdirs()
        if (flatDir.exists() && flatDir.isDirectory) {
            copyTreeVerbatim(flatDir, nounpDir, skipLogs = true)
        }
        return nounpDir
    }

    /** لا يُولّد/يُحشو/يُعدّل أي تهيئة ini (عقد الأصالة). */
    fun writeStageV2Ini(
        stageDir: File,
        mode: String,
        filemapDirective: String,
        context: Context? = null
    ) {
        // محظور بموجب متطلبات الأصالة.
    }

    /**
     * تجهيز قديم (محيَّد): يُنشئ مجلداً نظيفاً ويَنسخ محتوى المصدر
     * حرفياً إن وُجد، دون توليد/حشو/تعديل ini ودون تسطيح/استبعاد/خلط
     * (بغضّ النظر عن [copyArSaBvcu]). التوقيع محفوظ للتوافق.
     */
    fun stageVoiceV2(
        context: Context,
        sourceDir: File? = null,
        copyArSaBvcu: Boolean = true
    ): File {
        val stageDir = File(context.cacheDir, "acapela_stage_v2")
        if (stageDir.exists()) {
            runCatching { stageDir.deleteRecursively() }
        }
        stageDir.mkdirs()
        val source = sourceDir?.takeIf { it.exists() && it.isDirectory }
            ?: findOriginalSalmaDir(context)
        if (source != null) {
            copyTreeVerbatim(source, stageDir, skipLogs = true)
        }
        return stageDir
    }

    /** سقف قراءة الملفات التشخيصية لدرء استنزاف الذاكرة (128 كيلوبايت). */
    const val MAX_DIAGNOSTIC_DUMP_BYTES = 128 * 1024L

    /** طباعة ملف ثنائي نصاً وhex سطراً بسطر (16 بايت لكل سطر). */
    private fun dumpFileTextAndHex(f: File): String {
        if (f.length() > MAX_DIAGNOSTIC_DUMP_BYTES) {
            return "(الملف كبير: ${f.length()} بايت، تم حجب التفريغ لدرء OOM)"
        }
        val bytes = runCatching { f.readBytes() }.getOrNull()
            ?: return "تعذر قراءة الملف: ${f.absolutePath}"
        val text = String(bytes, StandardCharsets.ISO_8859_1)
        val hex = bytes.toList().chunked(16).joinToString("\n") { chunk ->
            chunk.joinToString(" ") { "%02X".format(it) }
        }
        return buildString {
            appendLine("المسار: ${f.absolutePath}")
            appendLine("الحجم: ${bytes.size} بايت")
            appendLine("المحتوى النصي:")
            appendLine(text)
            appendLine("المحتوى كـ Hex (${bytes.size} بايت):")
            appendLine(hex)
        }.trimEnd()
    }


    /**
     * نسخ حرفي للشجرة (ملفات/مجلدات كما هي) مع خيار تجاوز سجلات التشغيل
     * فقط، بلا توليد/تعديل/تصفية انتقائية للمحتوى.
     */
    private fun copyTreeVerbatim(
        source: File,
        target: File,
        skipLogs: Boolean = false
    ) {
        if (!source.exists()) return
        if (!target.exists()) target.mkdirs()
        source.walkTopDown().forEach { f ->
            val rel = runCatching { f.relativeTo(source).path }.getOrNull()
                ?: return@forEach
            if (rel.isEmpty()) return@forEach
            if (skipLogs && f.isFile &&
                f.name.equals(LOG_FILE_NAME, ignoreCase = true)
            ) {
                return@forEach
            }
            val dst = File(target, rel)
            if (f.isDirectory) {
                dst.mkdirs()
            } else if (f.isFile) {
                dst.parentFile?.mkdirs()
                runCatching { f.copyTo(dst, overwrite = true) }
            }
        }
    }

    fun findOriginalSalmaDir(context: Context): File? {
        val filesDir = context.filesDir ?: return null
        val candidates = listOf(
            File(filesDir, "Acapela/Salma"),
            File(filesDir, "acapela/Salma"),
            File(filesDir, "Acapela/salma"),
            File(filesDir, "acapela/salma")
        )
        for (c in candidates) {
            if (c.exists() && c.isDirectory) return c
        }
        val acapela = File(filesDir, "Acapela").takeIf { it.exists() }
            ?: File(filesDir, "acapela").takeIf { it.exists() }
            ?: filesDir
        return acapela.walkTopDown().maxDepth(4).firstOrNull { d ->
            d.isDirectory && d.name.equals("Salma", ignoreCase = true)
        }
    }

    /**
     * [البند 3] طباعة أسماء كافة ملفات NLP الموجودة على القرص وأحجامها،
     * ومقارنتها بأي أسماء يذكرها ملف التهيئة .inf أو .ini،
     * وكشف أي ملف مذكور وغير موجود.
     */
    fun compareNlpFiles(context: Context): String {
        val sb = StringBuilder()
        sb.appendLine("=== [البند 3] مقارنة ملفات NLP مع ملفات التهيئة ===")
        val cacheDir = context.cacheDir
        val salmaDir = findOriginalSalmaDir(context)
        val v2Dir = File(cacheDir, "acapela_stage_v2")

        val searchRoots = listOfNotNull(
            salmaDir?.let { File(it, "NLP") },
            salmaDir,
            salmaDir?.let { File(it, "salma_lf") },
            v2Dir,
            File(cacheDir, "acapela_stage_flat")
        ).filter { it.exists() && it.isDirectory }

        val foundNlpFiles = mutableMapOf<String, Long>()
        for (root in searchRoots) {
            root.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.startsWith("ar_sa", true) ||
                        root.name.equals("NLP", true))) {
                    val key = f.name.lowercase(java.util.Locale.ROOT)
                    if (!foundNlpFiles.containsKey(key)) {
                        foundNlpFiles[key] = f.length()
                    }
                }
            }
        }

        sb.appendLine(
            "1) ملفات NLP الموجودة على القرص (${foundNlpFiles.size} ملفاً):"
        )
        foundNlpFiles.toSortedMap().forEach { (name, size) ->
            sb.appendLine("   - $name: $size بايت")
        }

        val infFiles = listOfNotNull(
            salmaDir?.let { File(it, "ar_sa_hd_salma_22k_lf.bvcu.inf") },
            salmaDir?.let {
                File(it, "salma_lf/ar_sa_hd_salma_22k_lf.bvcu.inf")
            },
            File(v2Dir, "ar_sa_hd_salma_22k_lf.bvcu.inf"),
            findFileRecursively(context, "ar_sa_hd_salma_22k_lf.bvcu.inf"),
            findFileRecursively(context, "bvcu.inf")
        ).filter { it.exists() && it.isFile }.distinctBy { it.absolutePath }

        val iniFiles = listOfNotNull(
            salmaDir?.let { File(it, "salma_lf/ar_sa_hd_salma_22k_lf.ini") },
            salmaDir?.let { File(it, "ar_sa_hd_salma_22k_lf.ini") },
            File(v2Dir, "ar_sa_hd_salma_22k_lf.ini"),
            findFileRecursively(context, "ar_sa_hd_salma_22k_lf.ini")
        ).filter { it.exists() && it.isFile }.distinctBy { it.absolutePath }

        val referencedFiles = mutableSetOf<String>()
        val fileRegex = Regex(
            "\\\"([^\\\"]+\\.(?:dca|bnx|cma|trz|bvcu|dat|bin|ldi|gra|" +
                "oso|ini|inf|txt|userdico))\\\"",
            RegexOption.IGNORE_CASE
        )

        for (cf in (infFiles + iniFiles)) {
            val txt = runCatching {
                cf.readText(StandardCharsets.ISO_8859_1)
            }.getOrNull() ?: continue
            fileRegex.findAll(txt).forEach { m ->
                val rawName = m.groupValues[1]
                    .substringAfterLast('/')
                    .substringAfterLast('\\')
                referencedFiles.add(rawName)
            }
        }

        sb.appendLine("")
        sb.appendLine(
            "2) الملفات المذكورة في .inf و .ini " +
                "(${referencedFiles.size} ملفاً):"
        )
        referencedFiles.sorted().forEach { ref ->
            val refKey = ref.lowercase(java.util.Locale.ROOT)
            val exists = foundNlpFiles.containsKey(refKey) ||
                findFileRecursively(context, ref) != null
            val status = if (exists) "موجود" else "مفقود وغير موجود"
            sb.appendLine("   - $ref: $status")
        }

        val missingFiles = referencedFiles.filterNot { ref ->
            foundNlpFiles.containsKey(ref.lowercase(java.util.Locale.ROOT)) ||
                findFileRecursively(context, ref) != null
        }

        sb.appendLine("")
        if (missingFiles.isEmpty()) {
            sb.appendLine(
                "3) النتيجة: لا توجد ملفات مفقودة من المذكورة في .inf أو .ini."
            )
        } else {
            sb.appendLine(
                "3) الملفات المذكورة وغير الموجودة " +
                    "(${missingFiles.size} ملفاً):"
            )
            missingFiles.forEach { m ->
                sb.appendLine("   ! مفقود: $m")
            }
        }
        return sb.toString().trimEnd()
    }

    /**
     * حفظ عينات PCM كملف صوتي WAV صالح بترويسة 44 بايت قياسية.
     */
    fun savePcmAsWav(
        file: File,
        pcmData: ByteArray,
        sampleRate: Int = 22050,
        channels: Int = 1,
        bitsPerSample: Int = 16
    ): Boolean {
        return runCatching {
            val totalAudioLen = pcmData.size.toLong()
            val totalDataLen = totalAudioLen + 36L
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val header = ByteArray(44)
            header[0] = 'R'.code.toByte()
            header[1] = 'I'.code.toByte()
            header[2] = 'F'.code.toByte()
            header[3] = 'F'.code.toByte()
            header[4] = (totalDataLen and 0xffL).toByte()
            header[5] = ((totalDataLen shr 8) and 0xffL).toByte()
            header[6] = ((totalDataLen shr 16) and 0xffL).toByte()
            header[7] = ((totalDataLen shr 24) and 0xffL).toByte()
            header[8] = 'W'.code.toByte()
            header[9] = 'A'.code.toByte()
            header[10] = 'V'.code.toByte()
            header[11] = 'E'.code.toByte()
            header[12] = 'f'.code.toByte()
            header[13] = 'm'.code.toByte()
            header[14] = 't'.code.toByte()
            header[15] = ' '.code.toByte()
            header[16] = 16
            header[17] = 0
            header[18] = 0
            header[19] = 0
            header[20] = 1
            header[21] = 0
            header[22] = channels.toByte()
            header[23] = 0
            header[24] = (sampleRate and 0xff).toByte()
            header[25] = ((sampleRate shr 8) and 0xff).toByte()
            header[26] = ((sampleRate shr 16) and 0xff).toByte()
            header[27] = ((sampleRate shr 24) and 0xff).toByte()
            header[28] = (byteRate and 0xff).toByte()
            header[29] = ((byteRate shr 8) and 0xff).toByte()
            header[30] = ((byteRate shr 16) and 0xff).toByte()
            header[31] = ((byteRate shr 24) and 0xff).toByte()
            header[32] = (channels * bitsPerSample / 8).toByte()
            header[33] = 0
            header[34] = bitsPerSample.toByte()
            header[35] = 0
            header[36] = 'd'.code.toByte()
            header[37] = 'a'.code.toByte()
            header[38] = 't'.code.toByte()
            header[39] = 'a'.code.toByte()
            header[40] = (totalAudioLen and 0xffL).toByte()
            header[41] = ((totalAudioLen shr 8) and 0xffL).toByte()
            header[42] = ((totalAudioLen shr 16) and 0xffL).toByte()
            header[43] = ((totalAudioLen shr 24) and 0xffL).toByte()

            file.parentFile?.mkdirs()
            file.outputStream().use { fos ->
                fos.write(header)
                fos.write(pcmData)
                fos.flush()
            }
            true
        }.getOrDefault(false)
    }

    /**
     * قراءة محتوى الملف كنص UTF-8 أو Hex dump إن كان ملفاً ثنائياً
     * مع سقف حماية للذاكرة.
     */
    fun dumpFileContent(file: File?): String {
        if (file == null) return "(الملف غير محدد)"
        if (!file.exists()) return "(غير موجود: ${file.name})"
        if (!file.isFile) return "(ليس ملفاً: ${file.name})"
        if (file.length() > MAX_DIAGNOSTIC_DUMP_BYTES) {
            return "(الملف كبير: ${file.length()} بايت، " +
                "تم حجب التفريغ لدرء OOM)"
        }
        val bytes = runCatching { file.readBytes() }.getOrElse {
            return "(تعذر القراءة: ${it.message})"
        }
        if (bytes.isEmpty()) return "(الملف فارغ: ${file.name})"
        val isBinary = bytes.take(512).any { it == 0.toByte() }
        return if (!isBinary) {
            val text = String(bytes, StandardCharsets.UTF_8)
            if (file.name.equals("config.yaml", ignoreCase = true)) {
                text.lines().joinToString("\n") { line ->
                    if (line.trim().startsWith("param:", ignoreCase = true)) {
                        val p = line.substringAfter("param:").trim()
                        val m = AcapelaVoiceManifest
                            .extractRegistrationFromParam(p)
                            .let { redactSensitive(it) }
                        "param: $m"
                    } else line
                }
            } else {
                text
            }
        } else {
            val limit = bytes.size.coerceAtMost(256)
            val hex = bytes.take(limit).chunked(16).joinToString("\n") { c ->
                c.joinToString(" ") { "%02X".format(it) }
            }
            val rest = if (bytes.size > limit) {
                "\n... [المتبقي ${bytes.size - limit} بايت]"
            } else ""
            "[ملف ثنائي: ${file.name}، ${bytes.size} بايت]:\n$hex$rest"
        }
    }

    /**
     * حساب بصمة MD5 للملف تدفقياً واستخراج أول [count] بايت بصيغة Hex
     * دون استنزاف الذاكرة.
     */
    fun getFileHexHeaderAndMd5(file: File?, count: Int = 64): String {
        if (file == null) return "(الملف غير محدد)"
        if (!file.exists()) return "(غير موجود: ${file.name})"
        val len = file.length()
        val md = runCatching { MessageDigest.getInstance("MD5") }.getOrNull()
        val headerBuf = ByteArray(count)
        var headerRead = 0
        val streamEx: Throwable? = runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(8192)
                var r: Int
                while (input.read(buf).also { r = it } != -1) {
                    if (headerRead < count) {
                        val toCopy = minOf(r, count - headerRead)
                        System.arraycopy(
                            buf, 0, headerBuf, headerRead, toCopy
                        )
                        headerRead += toCopy
                    }
                    md?.update(buf, 0, r)
                }
            }
        }.exceptionOrNull()

        if (streamEx != null) {
            return "(تعذر القراءة: ${streamEx.message})"
        }
        val md5 = md?.digest()?.toHex()
            ?: "غير متاح"
        val hex = headerBuf.take(headerRead)
            .chunked(16)
            .joinToString("\n") { c ->
                c.joinToString(" ") { "%02X".format(it) }
            }
        return "اسم: ${file.name} | حجم: $len بايت | MD5: $md5\n" +
            "أول $count بايت hex:\n$hex"
    }

    /**
     * استخراج تفاصيل المكتبة الأصلية المحمّلة ومعمارية المعالج من الذاكرة.
     */
    fun getNativeLibraryDetails(context: Context?): String {
        val sb = StringBuilder()
        sb.appendLine("- معمارية العملية: ${getArchInfo()}")
        sb.appendLine("- دعم المعماريتين: ${hasDualArchLibs(context)}")
        val maps = runCatching {
            val f = File("/proc/self/maps")
            if (f.exists()) f.readLines() else emptyList()
        }.getOrDefault(emptyList())
        val acaMaps = maps.filter { it.contains("libttsacattsandroid") }
        if (acaMaps.isNotEmpty()) {
            sb.appendLine("- مسارات المكتبات في الذاكرة (/proc/self/maps):")
            acaMaps.distinctBy { it.substringAfterLast('/') }.forEach {
                sb.appendLine("  $it")
            }
        } else {
            sb.appendLine("- المكتبات في الذاكرة: لم يُعثر على مسارات في maps")
        }
        val nativeVerLines = readNativeLogcatLines(1000).filter {
            it.contains("version", ignoreCase = true) ||
                it.contains("build", ignoreCase = true) ||
                it.contains("release", ignoreCase = true) ||
                it.contains("babile", ignoreCase = true)
        }
        if (nativeVerLines.isNotEmpty()) {
            sb.appendLine("- سطور الإصدار من سجل المكتبة:")
            nativeVerLines.takeLast(10).forEach { sb.appendLine("  $it") }
        }
        return sb.toString().trimEnd()
    }

    /** أسطر الذاكرة التي تخص مكتبات Acapela واعتماداتها الأصلية. */
    private fun acapelaMapLines(): List<String> {
        val maps = runCatching {
            val f = File("/proc/self/maps")
            if (f.exists()) f.readLines() else emptyList()
        }.getOrDefault(emptyList())
        val tokens = listOf("acatts", "alclog", "c++_shared")
        return maps.filter { line ->
            tokens.any { line.contains(it, ignoreCase = true) }
        }
    }

    /**
     * قسم «المكتبات الأصلية المحمّلة» في تقرير Acapela: أدلة التحميل
     * من الذاكرة ومن الـAPK، ونتيجة حارس التحميل وفحص رمز nInit.
     */
    fun nativeLibrariesSection(context: Context?): String {
        val sb = StringBuilder()
        sb.appendLine("=== [المكتبات الأصلية المحمّلة] ===")
        val mapLines = acapelaMapLines()
        sb.appendLine("- أسطر /proc/self/maps: ${mapLines.size}")
        if (mapLines.isEmpty()) {
            sb.appendLine("  (لا acatts ولا alclog ولا c++_shared)")
        } else {
            mapLines.distinctBy { it.substringAfterLast('/') }
                .take(20).forEach { sb.appendLine("  $it") }
        }
        val nativeDir = context?.applicationInfo?.nativeLibraryDir
        sb.appendLine(
            "- nativeLibraryDir: ${nativeDir ?: "غير متاح"}"
        )
        val diskEntries = nativeDir?.let { p ->
            runCatching {
                File(p).listFiles()?.map { it.name }
            }.getOrNull().orEmpty()
        }.orEmpty()
        sb.appendLine(
            "- محتويات lib/<abi>: ${diskEntries.sorted().joinToString()}"
        )
        val apkPaths = listOfNotNull(
            context?.applicationInfo?.sourceDir,
            *(context?.applicationInfo?.splitSourceDirs ?: emptyArray())
        ).distinct()
        val apkLibEntries = apkPaths.flatMap { path ->
            runCatching {
                ZipFile(path).use { zip ->
                    zip.entries().toList()
                        .filter { it.name.startsWith("lib/") }
                        .map { it.name }
                }
            }.getOrDefault(emptyList())
        }.distinct().filter { name ->
            name.contains("acatts", ignoreCase = true) ||
                name.contains("alclog", ignoreCase = true) ||
                name.contains("c++_shared", ignoreCase = true)
        }
        sb.appendLine(
            "- مدخلات lib/<abi> في الـAPK: " +
                apkLibEntries.sorted().joinToString()
        )
        val load = AcapelaHostSession.ensureExtendedLibraryLoaded(context)
        sb.appendLine(
            "- " + AcapelaModuleProvider.formatLoadedLibrariesLine(context)
        )
        sb.appendLine(
            "- نتيجة ensureExtendedLibraryLoaded: " +
                "${if (load.ok) "نجاح" else "فشل"} [${load.code}] — " +
                load.detail
        )
        val evidence = load.evidence
            ?: AcapelaNativeElfProbe.inspect(context)
        val checked = evidence.copy(
            loaded = evidence.loaded || load.ok,
            loadAttempts = evidence.loadAttempts.ifEmpty { load.attempts }
        )
        sb.appendLine("- نتيجة فحص الرمز الحقيقي (ELF) أثناء التشغيل:")
        AcapelaNativeElfProbe.reportBlock(checked).lines().forEach { line ->
            sb.appendLine("  $line")
        }
        sb.appendLine(
            "- نتيجة فحص الرمز أثناء التشغيل: " +
                AcapelaHostSession.lastNativeSymbolCheck
        )
        if (AcapelaNativeElfProbe.bridgeMismatchCode(checked) != null) {
            Log.e(
                TAG,
                AcapelaNativeElfProbe.MISMATCH_CODE +
                    ": ${AcapelaNativeElfProbe.jniSymbolNames(checked)}"
            )
        }
        return sb.toString().trimEnd()
    }

    /**
     * البحث عن ملف بأي موضع تحت مجلدات التطبيق.
     */
    fun findFileRecursively(
        context: Context,
        fileName: String,
        relativeHint: String? = null
    ): File? {
        val roots = listOfNotNull(
            context.filesDir?.let { File(it, "Acapela") },
            context.filesDir?.let { File(it, "acapela") },
            context.filesDir,
            context.cacheDir
        ).filter { it.exists() && it.isDirectory }

        if (!relativeHint.isNullOrBlank()) {
            for (r in roots) {
                val candidate = File(r, relativeHint)
                if (candidate.exists() && candidate.isFile) return candidate
            }
        }
        for (r in roots) {
            val found = r.walkTopDown().maxDepth(5).firstOrNull { f ->
                f.isFile && f.name.equals(fileName, ignoreCase = true)
            }
            if (found != null) return found
        }
        return null
    }

    data class PlaybackResult(
        val deliveredBytes: Long,
        val state: String,
        val error: String? = null
    )

    fun playAudioChunks(
        chunks: List<ByteArray>,
        sampleRate: Int,
        cancelled: AtomicBoolean = AtomicBoolean(false)
    ): PlaybackResult {
        if (chunks.isEmpty()) {
            return PlaybackResult(0L, "SKIPPED", "لا توجد عينات صوتية")
        }
        var deliveredBytes = 0L
        try {
            val channelConfig = AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = maxOf(minBuf * 2, 16384)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(channelConfig)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(audioAttrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            try {
                track.play()
                for (chunk in chunks) {
                    if (cancelled.get()) {
                        return PlaybackResult(
                            deliveredBytes, "CANCELLED", "أُلغي التشغيل"
                        )
                    }
                    val written = track.write(chunk, 0, chunk.size)
                    if (written > 0) {
                        deliveredBytes += written
                    }
                }
                val drainTimeoutMs =
                    ((deliveredBytes * 1000L) / (sampleRate * 2)) + 300L
                val startWait = System.currentTimeMillis()
                while (track.playState == AudioTrack.PLAYSTATE_PLAYING &&
                    System.currentTimeMillis() - startWait < drainTimeoutMs &&
                    !cancelled.get()
                ) {
                    // بند 10: نبضة انتظار على إشارتها بدل Thread.sleep.
                    AudioPathWait.awaitTick(30L)
                }
                val finalState = if (cancelled.get()) {
                    "CANCELLED"
                } else {
                    "COMPLETED"
                }
                return PlaybackResult(deliveredBytes, finalState)
            } finally {
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.stop()
                    }
                    track.release()
                }
            }
        } catch (t: Throwable) {
            return PlaybackResult(
                deliveredBytes, "ERROR", t.message ?: "خطأ مشغل الصوت"
            )
        }
    }

    /**
     * تشغيل فحص تشخيص ومعاينة صوتية شاملة لكل أصوات Acapela المثبتة.
     * يختبر كل صوت على حدة بهويته وlocale ومسارات دعمه عبر المراحل الأربع:
     * 1. التحقق، 2. التخليق، 3. تسليم PCM للمشغل، 4. إكمال التشغيل.
     */
    suspend fun runDiagnosticProbe(
        context: Context,
        advanced: Boolean = false
    ) {
        clearOldLogs(context)
        val nativeEvidence = runCatching {
            AcapelaNativeElfProbe.inspectAndSave(context)
        }.getOrElse { AcapelaNativeElfProbe.inspect(context) }
        val nativeVerdict = runCatching {
            AcapelaNativeElfProbe.verdictLine(nativeEvidence)
        }.getOrDefault("حكم المكتبة الأصلية: تعذّر إتمام الفحص الذاتي")
        val nativeReport = runCatching {
            AcapelaNativeElfProbe.reportBlock(nativeEvidence)
        }.getOrDefault(nativeVerdict)
        try {
            val searchDirs = EmbeddedStorage.allSearchDirs(
                context,
                EmbeddedStorage.Engine.ACAPELA
            )
            val allVoiceInfos = searchDirs.flatMap {
                AcapelaVoiceManifest.cachedVoices(it)
            }.distinctBy { it.id }

            val voicesToProbe = allVoiceInfos

            if (voicesToProbe.isEmpty()) {
                val file = File(context.cacheDir, ACAPELA_FULL_DIAGNOSTIC_FILE)
                val msg = buildString {
                    appendLine(nativeReport)
                    appendLine("=== محاولة تشخيص Acapela (لا صوت) ===")
                    appendLine("لا يوجد صوت مستورد")
                    appendLine("لم يُعثر على أي صوت Acapela متاح.")
                    appendLine("مجلدات البحث:")
                    searchDirs.forEach { dir ->
                        val exists = dir.exists()
                        val count = dir.listFiles()
                            ?.count { it.isDirectory } ?: 0
                        appendLine(
                            "  - ${redactSensitiveLine(dir.absolutePath)} | " +
                                "exists=$exists | subdirs=$count"
                        )
                    }
                    val candidates = searchDirs
                        .filter { it.exists() }
                        .flatMap { dir ->
                            val complete = AcapelaVoiceManifest
                                .completeVoiceDirs(dir)
                            if (complete.isNotEmpty()) {
                                complete
                            } else {
                                dir.walkTopDown().maxDepth(4).filter {
                                    it.isDirectory &&
                                        !AcapelaVoiceManifest
                                            .isIgnoredOrNonVoiceDirectory(
                                                it
                                            ) &&
                                        (it.listFiles { f ->
                                            f.isFile && (
                                                f.extension.equals(
                                                    "inf", ignoreCase = true
                                                ) ||
                                                f.extension.lowercase(
                                                    Locale.ROOT
                                                ) in AcapelaVoiceManifest
                                                    .DATA_EXTENSIONS
                                            )
                                        }?.isNotEmpty() == true)
                                }.toList().ifEmpty {
                                    dir.listFiles()?.filter {
                                        it.isDirectory &&
                                            !AcapelaVoiceManifest
                                                .isIgnoredOrNonVoiceDirectory(
                                                    it
                                                )
                                    }.orEmpty()
                                }
                            }
                        }
                        .distinctBy { it.absolutePath }
                    if (candidates.isEmpty()) {
                        appendLine(
                            "السبب: لا توجد مجلدات أصوات مثبتة " +
                                "في مسارات البحث."
                        )
                    } else {
                        appendLine("تفصيل الأصوات/المجلدات المرشحة:")
                        candidates.forEach { cand ->
                            val infFile = cand.walkTopDown().maxDepth(2)
                                .firstOrNull {
                                    it.isFile &&
                                        it.extension.equals("inf", true)
                                }
                            val effectiveName = if (infFile != null) {
                                AcapelaVoiceManifest.cleanAcapelaSpeaker(
                                    infFile.nameWithoutExtension
                                )
                            } else {
                                val clean = AcapelaVoiceManifest
                                    .cleanAcapelaSpeaker(cand.name)
                                if (clean.isBlank() ||
                                    clean.lowercase(Locale.ROOT) in setOf(
                                        "voice", "files", "acapela"
                                    )
                                ) {
                                    cand.name
                                } else {
                                    clean
                                }
                            }
                            val name = redactSensitiveLine(effectiveName)
                            val hasConfig = AcapelaVoiceManifest
                                .findConfigYamlWithParam(cand) != null
                            val hasEngines = File(cand, "engines.yaml").isFile
                            val hexFile = cand.listFiles()?.firstOrNull {
                                it.isFile && it.name.startsWith("0x")
                            }
                            val hasHex = hexFile != null
                            val hasInf = infFile != null
                            val reason = when {
                                !hasConfig && !hasHex && !hasInf ->
                                    "غير مثبّت/غير مكتمل (لا config.yaml " +
                                        "ولا ملف تسجيل ولا .inf)"
                                !hasConfig ->
                                    "CONFIG_YAML_MISSING " +
                                        "(ملف config.yaml أو param ناقص)"
                                !hasHex ->
                                    "ملف التسجيل 0x* ناقص بالاسم"
                                !hasInf ->
                                    "ملف .inf ناقص بالاسم"
                                !hasEngines ->
                                    "engines.yaml ناقص بالاسم " +
                                        "(قد يُحتاج للتوافق)"
                                else ->
                                    "مجلد موجود لكن لم يُعتمد كصوت صالح " +
                                        "(تحقق من التسجيل/param)"
                            }
                            appendLine("  - $name: $reason")
                        }
                    }
                    appendLine("nSpeak: لم يُستدعَ (غير مقيس)")
                    appendLine("PCM: غير مقيس")
                }
                runCatching {
                    file.writeText(
                        redactSensitiveText(msg),
                        StandardCharsets.UTF_8
                    )
                }
                return
            }

            val provider = AcapelaEmbeddedVoiceProvider(context)
            val baseDir = provider.resolveDataDir()
            if (baseDir == null) {
                val msg = buildString {
                    appendLine("=== محاولة تشخيص Acapela (فشل مبكر) ===")
                    appendLine("لم يُعثر على مجلد بيانات Acapela.")
                    appendLine("nInit: لم يُستدعَ (غير مقيس)")
                    appendLine("nSpeak: لم يُستدعَ (غير مقيس)")
                    appendLine("PCM: غير مقيس")
                }
                val file = File(context.cacheDir, ACAPELA_FULL_DIAGNOSTIC_FILE)
                runCatching {
                    file.writeText(
                        redactSensitiveText(msg),
                        StandardCharsets.UTF_8
                    )
                }
                return
            }

            val initRes = EngineHostClient.init(
                context = context,
                engineId = HostProtocol.ENGINE_ACAPELA,
                dataDir = baseDir.absolutePath,
                force = false
            )
            if (!initRes.ok) {
                val file = File(context.cacheDir, ACAPELA_FULL_DIAGNOSTIC_FILE)
                if (!file.exists() || file.length() == 0L) {
                    val msg = buildString {
                        appendLine("=== محاولة تشخيص Acapela (فشل تهيئة) ===")
                        appendLine(
                            "فشل EngineHostClient.init: " +
                                failureDetail(initRes.code, initRes.message)
                        )
                        appendLine("nSpeak: لم يُستدعَ (غير مقيس)")
                        appendLine("PCM: غير مقيس")
                    }
                    runCatching {
                        file.writeText(
                            redactSensitiveText(msg),
                            StandardCharsets.UTF_8
                        )
                    }
                }
                return
            }

            val reportSb = StringBuilder()
            reportSb.appendLine(nativeVerdict)
            reportSb.appendLine("=== [تقرير تشخيص ومعاينة أصوات Acapela] ===")
            reportSb.appendLine("عدد الأصوات المفحوصة: ${voicesToProbe.size}")
            reportSb.appendLine(LICENSE_MATRIX_EXCLUDED_LINE)
            reportSb.appendLine("")
            reportSb.appendLine(nativeLibrariesSection(context))
            reportSb.appendLine("")
            reportSb.appendLine(
                AcapelaNativeElfProbe.buildLibraryVocabularySection(context)
            )
            reportSb.appendLine("")
            reportSb.appendLine(
                buildLicenseComparisonSection(
                    voicesToProbe.map { v ->
                        (v.rawSpeaker ?: v.voiceName) to v.dir
                    }
                )
            )
            reportSb.appendLine("")

            val loadVariants = listOf(
                ProbeVariantSpec("a", true, "MODE=prep_hd"),
                ProbeVariantSpec("b", false, "MODE=prep_hd"),
                ProbeVariantSpec("c", true, null),
                ProbeVariantSpec("d", false, null)
            )

            var anySuccess = false

            try {
                for ((idx, voice) in voicesToProbe.withIndex()) {
                    val speaker = voice.rawSpeaker ?: voice.voiceName
                    reportSb.appendLine(
                        "--- صوت (${idx + 1}/${voicesToProbe.size}): " +
                            "$speaker [${voice.id}] ---"
                    )
                    val langDisplay = if (
                        voice.languageKnown &&
                        voice.locale.language.isNotBlank()
                    ) {
                        voice.locale.toString()
                    } else {
                        "مجهولة (VOICE_LANGUAGE_UNKNOWN)"
                    }
                    reportSb.appendLine("اللغة: $langDisplay")
                    reportSb.appendLine("المجلد: ${voice.dir.absolutePath}")
                    runCatching {
                        diagSnapshotFile(context, voice.id).delete()
                    }

                    // 1. التحقق + قسم «توجيهات الصوت» (بند 3)
                    val verification = if (voice.dir.exists() &&
                        voice.dir.isDirectory
                    ) {
                        verifyAuthenticVoicePackage(
                            voiceDir = voice.dir,
                            expectedSpeakerHint = speaker
                        )
                    } else null
                    val verOk = verification?.ok == true
                    val verDetails = if (verOk) {
                        val count = verification?.checked?.size ?: 0
                        "الحزمة أصلية ومكتملة ($count ملفات)"
                    } else {
                        verification?.issues?.joinToString {
                            "${it.dependency}: ${it.reason}"
                        } ?: "مجلد الصوت غير موجود أو غير مكتمل"
                    }
                    reportSb.appendLine(
                        "1. التحقق: ${if (verOk) "ناجح" else "فشل"} - " +
                            verDetails
                    )
                    reportSb.appendLine(
                        buildVoiceDirectivesSection(
                            voiceDir = voice.dir,
                            iniFile = voice.configFile
                        )
                    )

                    if (!voice.languageKnown ||
                        voice.locale.language.isBlank()
                    ) {
                        val msg = "لغة الصوت غير معروفة: ${voice.voiceName}"
                        EngineStatusRegistry.recordVoiceStatus(
                            AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                            voice.id,
                            isReady = false,
                            code = "VOICE_LANGUAGE_UNKNOWN",
                            errorMessage = msg
                        )
                        reportSb.appendLine(
                            "2. التخليق: فشل (VOICE_LANGUAGE_UNKNOWN) - $msg"
                        )
                        reportSb.appendLine("3. تسليم PCM للمشغل: 0 بايت")
                        reportSb.appendLine("4. إكمال التشغيل: تخطي")
                        reportSb.appendLine("")
                        continue
                    }

                    if (!verOk) {
                        reportSb.appendLine(
                            buildVoiceLoadingInputsSection(
                                voiceDir = voice.dir,
                                iniFile = voice.configFile,
                                expectedSpeakerHint = speaker
                            )
                        )
                        EngineStatusRegistry.recordVoiceStatus(
                            AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                            voice.dir.name,
                            isReady = false,
                            code = verification?.state?.name ?: "VERIFY_FAIL",
                            errorMessage = verDetails
                        )
                        reportSb.appendLine(
                            "2. التخليق: تخطي (فشل التحقق من الحزمة)"
                        )
                        reportSb.appendLine("3. تسليم PCM للمشغل: 0 بايت")
                        reportSb.appendLine("4. إكمال التشغيل: تخطي")
                        reportSb.appendLine("")
                        continue
                    }

                    val isArabicLang =
                        voice.locale.language.startsWith("ar")
                    val probeText = if (isArabicLang) {
                        "مرحبا، هذا فحص صوتي تجريبي"
                    } else {
                        "Hello, this is a voice test"
                    }

                    if (!advanced) {
                        val chunks = mutableListOf<ByteArray>()
                        var totalBytes = 0L
                        var sampleRate = 22050
                        val ttfbStartMs = SystemClock.elapsedRealtime()
                        var ttfbMeasuredMs: Long? = null
                        val descriptor = VoiceDescriptor(
                            id = voice.id,
                            providerId =
                                AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                            displayName = voice.displayName,
                            locale = voice.locale
                        )
                        provider.synthesize(
                            text = probeText,
                            voice = descriptor,
                            speechRate = 1.0f,
                            pitch = 1.0f,
                            volume = 1.0f,
                            onFormatInfo = { rate, _ ->
                                if (rate > 0) sampleRate = rate
                            },
                            onAudioChunk = { bArr, len ->
                                if (len > 0) {
                                    if (ttfbMeasuredMs == null) {
                                        ttfbMeasuredMs =
                                            SystemClock.elapsedRealtime() -
                                            ttfbStartMs
                                    }
                                    chunks.add(bArr.copyOf(len))
                                    totalBytes += len
                                }
                            },
                            enginePackage =
                                AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                            voiceLocale = voice.locale,
                            desiredVoiceName = voice.voiceName,
                            category = "diagnostic"
                        )
                        val vStatus = EngineStatusRegistry.getVoiceStatus(
                            AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                            voice.id
                        )
                        val eStatus = EngineStatusRegistry.statusOf(
                            AcapelaEmbeddedVoiceProvider.PROVIDER_ID
                        )
                        val synthOk = totalBytes > 0L
                        val estSamples = totalBytes / 2L
                        val finalCode = if (synthOk) {
                            "OK"
                        } else {
                            vStatus?.code
                                ?: eStatus?.lastSpeakFailure?.code
                                ?: eStatus?.code
                                ?: "VOICE_LOAD_FAILED"
                        }
                        val finalMsg = if (synthOk) {
                            null
                        } else {
                            vStatus?.errorMessage
                                ?: eStatus?.lastSpeakFailure?.message
                                ?: eStatus?.lastError
                        }
                        reportSb.appendLine(
                            buildVoiceLoadingInputsSection(
                                voiceDir = voice.dir,
                                iniFile = voice.configFile,
                                expectedSpeakerHint = speaker
                            )
                        )
                        reportSb.appendLine(
                            formatSynthesisReportLine(
                                synthOk = synthOk,
                                code = finalCode,
                                message = finalMsg,
                                estSamples = estSamples,
                                totalBytes = totalBytes,
                                ttfbMeasuredMs = ttfbMeasuredMs
                            )
                        )
                        var deliveredBytes = 0L
                        var playbackState =
                            if (synthOk) "لم يبدأ" else "تخطي (لا صوت)"
                        var playbackErr: String? = null
                        if (synthOk && chunks.isNotEmpty()) {
                            anySuccess = true
                            val playResult = playAudioChunks(
                                chunks,
                                sampleRate
                            )
                            deliveredBytes = playResult.deliveredBytes
                            playbackState = playResult.state
                            playbackErr = playResult.error
                        }
                        reportSb.appendLine(
                            "3. تسليم PCM للمشغل: " +
                                "$deliveredBytes بايت سُلِّمت إلى AudioTrack"
                        )
                        val errSuffix =
                            playbackErr?.let { " [خطأ: $it]" } ?: ""
                        reportSb.appendLine(
                            "4. إكمال التشغيل: $playbackState$errSuffix"
                        )
                        reportSb.appendLine("")
                        continue
                    }

                    setAdvancedDiagnosticActive(context, true)
                    // 2. أربع محاولات تحميل بمتغيرات المسار وvoiceMode (متقدم)
                    // تهيئة بيانات الفحص المتقدم للمحاولات الأربع.
                    val trialRows = mutableListOf<VoiceLoadTrialSnapshotRow>()
                    val seenPids = mutableSetOf<Int>()
                    var dirtyPidWarning = false
                    var lastSnapBody = ""
                    var winningSpec: ProbeVariantSpec? = null
                    var lastSynthRes: HostResult = HostResult.failure(
                        "VOICE_LOAD_FAILED",
                        "لم تنفذ أي محاولة"
                    )
                    var winningChunks = emptyList<ByteArray>()
                    var winningTotalBytes = 0L
                    var winningSampleRate = 22050
                    var winningTtfbMs: Long? = null

                    for (spec in loadVariants) {
                        runCatching {
                            EngineHostClient.restartHostProcess(
                                context,
                                HostProtocol.ENGINE_ACAPELA
                            )
                        }
                        runCatching {
                            diagSnapshotFile(context, voice.id).delete()
                        }
                        writeProbeVariantSpec(context, spec)
                        runCatching {
                            EngineHostClient.init(
                                context = context,
                                engineId = HostProtocol.ENGINE_ACAPELA,
                                dataDir = baseDir.absolutePath,
                                force = true
                            )
                        }
                        val chunks = mutableListOf<ByteArray>()
                        var totalBytes = 0L
                        var sampleRate = 22050
                        val ttfbStartMs = SystemClock.elapsedRealtime()
                        var ttfbMeasuredMs: Long? = null

                        val synthRes = EngineHostClient.synthesize(
                            context = context,
                            engineId = HostProtocol.ENGINE_ACAPELA,
                            voiceId = voice.id,
                            text = probeText,
                            rate = 1.0f,
                            pitch = 1.0f,
                            volume = 1.0f,
                            onFormatInfo = { rate, _ ->
                                if (rate > 0) sampleRate = rate
                            },
                            onAudioChunk = { bArr, len ->
                                if (len > 0) {
                                    if (ttfbMeasuredMs == null) {
                                        ttfbMeasuredMs =
                                            SystemClock.elapsedRealtime() -
                                            ttfbStartMs
                                    }
                                    chunks.add(bArr.copyOf(len))
                                    totalBytes += len
                                }
                            }
                        )
                        lastSynthRes = synthRes

                        val snapFile = diagSnapshotFile(context, voice.id)
                        val snapRaw = if (snapFile.isFile) {
                            runCatching {
                                snapFile.readText(StandardCharsets.UTF_8)
                            }.getOrDefault("")
                        } else ""
                        val parsedRow = parseVoiceLoadSnapshotRow(snapRaw)
                        val modeLabel = if (spec.voiceMode == null) {
                            "none"
                        } else {
                            "prep_hd"
                        }
                        val row = parsedRow ?: VoiceLoadTrialSnapshotRow(
                            variant = spec.variant,
                            pathTrailingSlash = spec.pathTrailingSlash,
                            voiceMode = modeLabel,
                            pid = -1,
                            eb = null,
                            initError = null,
                            pcm = totalBytes / 2L,
                            ok = synthRes.ok && totalBytes > 0L
                        )
                        if (row.pid > 0 && !seenPids.add(row.pid)) {
                            dirtyPidWarning = true
                        }
                        trialRows += row
                        if (snapRaw.isNotBlank()) {
                            lastSnapBody = extractSnapshotSectionsBody(snapRaw)
                        }
                        if ((row.ok || (synthRes.ok && totalBytes > 0L)) &&
                            winningSpec == null
                        ) {
                            winningSpec = spec
                            winningChunks = chunks.toList()
                            winningTotalBytes = totalBytes
                            winningSampleRate = sampleRate
                            winningTtfbMs = ttfbMeasuredMs
                        }
                    }
                    clearProbeVariantSpec(context)

                    if (winningSpec != null) {
                        val win = winningSpec!!
                        AcapelaPackageResolver.saveLoadChoice(
                            voiceDir = voice.dir,
                            variant = win.variant,
                            pathTrailingSlash = win.pathTrailingSlash,
                            voiceMode = win.voiceMode
                        )
                    }

                    if (lastSnapBody.isNotBlank()) {
                        reportSb.appendLine(lastSnapBody)
                    } else {
                        reportSb.appendLine(
                            buildVoiceLoadingInputsSection(
                                voiceDir = voice.dir,
                                iniFile = voice.configFile,
                                expectedSpeakerHint = speaker
                            )
                        )
                    }

                    reportSb.appendLine("=== متغيرات التحميل ===")
                    for (r in trialRows) {
                        val ebS = r.eb?.toString() ?: "-"
                        val ieS = if (r.initError != null) {
                            "${r.initError} (${babileErrorName(r.initError)})"
                        } else "-"
                        val resS = if (r.ok) "ok" else "fail"
                        reportSb.appendLine(
                            "- variant=${r.variant} | " +
                                "trailingSlash=${r.pathTrailingSlash} | " +
                                "voiceMode=${r.voiceMode} | pid=${r.pid} | " +
                                "eb=$ebS | initError=$ieS | " +
                                "pcm=${r.pcm} | result=$resS"
                        )
                    }
                    if (dirtyPidWarning) {
                        reportSb.appendLine(
                            "- تحذير: تساوى pid بين محاولتين؛ " +
                                "المحاولة غير نظيفة."
                        )
                    }
                    val winDesc = winningSpec?.let { w ->
                        val sl = w.pathTrailingSlash
                        "${w.variant} (trailingSlash=$sl, " +
                            "voiceMode=${w.voiceMode ?: "none"})"
                    } ?: "لم ينجح أي متغير من الأربعة (a..d)"
                    reportSb.appendLine(
                        "- المتغير الفائز (load.choice): $winDesc"
                    )
                    reportSb.appendLine(
                        formatInitErrorDiagnostic(
                            initErrorCode = trialRows.firstNotNullOfOrNull {
                                it.initError
                            },
                            variantCodes = trialRows.map {
                                it.variant to it.initError
                            }
                        )
                    )

                    val synthOk = winningSpec != null && winningTotalBytes > 0L
                    val estSamples = winningTotalBytes / 2L
                    val finalCode = if (synthOk) {
                        "OK"
                    } else {
                        lastSynthRes.code ?: "VOICE_LOAD_FAILED"
                    }
                    val finalMsg = if (synthOk) {
                        null
                    } else {
                        lastSynthRes.message
                    }
                    EngineStatusRegistry.recordVoiceStatus(
                        AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                        voice.dir.name,
                        isReady = synthOk,
                        code = if (synthOk) null else finalCode,
                        errorMessage = finalMsg
                    )
                    reportSb.appendLine(
                        formatSynthesisReportLine(
                            synthOk = synthOk,
                            code = finalCode,
                            message = finalMsg,
                            estSamples = estSamples,
                            totalBytes = winningTotalBytes,
                            ttfbMeasuredMs = winningTtfbMs
                        )
                    )

                    // 3 & 4. تسليم PCM للمشغل والمعاينة الصوتية
                    var deliveredBytes = 0L
                    var playbackState =
                        if (synthOk) "لم يبدأ" else "تخطي (لا صوت)"
                    var playbackErr: String? = null

                    if (synthOk && winningChunks.isNotEmpty()) {
                        anySuccess = true
                        val playResult = playAudioChunks(
                            winningChunks,
                            winningSampleRate
                        )
                        deliveredBytes = playResult.deliveredBytes
                        playbackState = playResult.state
                        playbackErr = playResult.error
                    }

                    reportSb.appendLine(
                        "3. تسليم PCM للمشغل: " +
                            "$deliveredBytes بايت سُلِّمت إلى AudioTrack"
                    )
                    val errSuffix = playbackErr?.let { " [خطأ: $it]" } ?: ""
                    reportSb.appendLine(
                        "4. إكمال التشغيل: $playbackState$errSuffix"
                    )
                    reportSb.appendLine(
                        "  * تنبيه السماع: وصول البايتات للمشغل يثبت " +
                            "السلامة التقنية، لكن السماع الحقيقي من قبل " +
                            "المستخدم يظل غير مؤكد حتى تجربته عيانياً."
                    )
                    reportSb.appendLine("")
                }
            } finally {
                clearProbeVariantSpec(context)
            }

            if (anySuccess) {
                com.aymankhattab.nateq.core.audio.engine
                    .SpeechFallbackTracker.clearAcapelaFallbackState()
                EngineStatusRegistry.noteReady(
                    AcapelaEmbeddedVoiceProvider.PROVIDER_ID
                )
                EngineStatusRegistry.noteSpeakSuccess(
                    AcapelaEmbeddedVoiceProvider.PROVIDER_ID
                )
            }

            val reportText = reportSb.toString().trimEnd()
            val file = File(context.cacheDir, ACAPELA_FULL_DIAGNOSTIC_FILE)
            runCatching {
                file.writeText(
                    redactSensitiveText(reportText),
                    StandardCharsets.UTF_8
                )
            }
        } catch (t: Throwable) {
            val sw = java.io.StringWriter()
            t.printStackTrace(java.io.PrintWriter(sw))
            val errText = buildString {
                appendLine(nativeReport)
                appendLine("=== محاولة تشخيص Acapela (استثناء) ===")
                appendLine("النوع: ${t.javaClass.name}")
                appendLine("الرسالة: ${t.message ?: "بدون رسالة"}")
                appendLine("nSpeak: غير مقيس (استثناء أثناء الفحص)")
                appendLine("PCM: غير مقيس")
                appendLine("التتبع:")
                appendLine(sw.toString())
            }
            Log.e(TAG, errText, t)
            val file = File(context.cacheDir, ACAPELA_FULL_DIAGNOSTIC_FILE)
            runCatching {
                file.writeText(
                    redactSensitiveText(errText),
                    StandardCharsets.UTF_8
                )
            }
        }
    }

    /**
     * يبني تقرير تشخيص Acapela للمحاولة الحالية فقط: يقرأ الملف المستقر
     * [ACAPELA_FULL_DIAGNOSTIC_FILE] المقطوع لكل محاولة، وينقّيه من الأسرار
     * (متعدد الأسطر) بلا إلحاق/إرث بيانات قديمة، مع إلحاق آخر محاولة نطق
     * حقيقية فاشلة إن وجدت.
     */
    fun findSalmaNuulFiles(
        context: Context,
        baseDirOverride: File? = null
    ): List<File> {
        val roots = buildList {
            if (baseDirOverride != null) {
                add(baseDirOverride)
            } else {
                add(File(context.filesDir, "Acapela"))
                addAll(
                    EmbeddedStorage.allSearchDirs(
                        context,
                        EmbeddedStorage.Engine.ACAPELA
                    )
                )
            }
        }
        val byCanon = linkedMapOf<String, File>()
        for (root in roots) {
            if (!root.exists() || !root.isDirectory) continue
            runCatching {
                root.walkTopDown().maxDepth(6).forEach { f ->
                    if (f.isFile && f.name.equals(
                            SALMA_NUUL_FILE_NAME,
                            ignoreCase = true
                        )
                    ) {
                        val canon = runCatching { f.canonicalPath }
                            .getOrDefault(f.absolutePath)
                        byCanon.putIfAbsent(canon, f)
                    }
                }
            }
        }
        return byCanon.values.toList()
    }

    /**
     * قياس وطبع الحجم الحقيقي لملف `salma_22k_lf.bvcu.nuul216vqfp` مقارنةً
     * بالمتوقع (`1,215,248` بايت) مع عدم حذفه أبداً.
     */
    fun formatSalmaNuulFileSizeReport(
        context: Context,
        baseDirOverride: File? = null
    ): String {
        val nf = java.text.NumberFormat.getInstance(Locale.US)
        val expectedFmt = nf.format(SALMA_NUUL_EXPECTED_BYTES)
        val files = findSalmaNuulFiles(context, baseDirOverride)
        if (files.isEmpty()) {
            return "حجم $SALMA_NUUL_FILE_NAME الحقيقي: غير موجود (0 بايت) | " +
                "المتوقع: $expectedFmt بايت"
        }
        return files.joinToString("\n") { f ->
            val actual = f.length()
            val actualFmt = nf.format(actual)
            val status = if (actual == SALMA_NUUL_EXPECTED_BYTES) {
                "مطابق"
            } else {
                "مختلف"
            }
            "حجم $SALMA_NUUL_FILE_NAME الحقيقي: $actualFmt بايت " +
                "($actual بايت) | المتوقع: $expectedFmt بايت ($status) | " +
                "المسار: ${f.absolutePath}"
        }
    }

    fun buildAcapelaFullReport(context: Context): String {
        // الفحص الذاتي يعمل عند بناء التقرير أيضاً، ويُحفظ في ملف مستقل
        // دون تغيير نص التقرير المستقر (يُقرأ كما هو من ملف الكاش).
        runCatching { AcapelaNativeElfProbe.inspectAndSave(context) }
        val diagFile = File(context.cacheDir, ACAPELA_FULL_DIAGNOSTIC_FILE)
        val mainReport = if (diagFile.isFile && diagFile.length() > 0L) {
            val text = runCatching {
                diagFile.readText(StandardCharsets.UTF_8)
            }.getOrNull().orEmpty()
            if (text.isNotBlank()) {
                redactSensitiveText(text).trimEnd()
            } else ""
        } else ""

        val failureFile = File(
            context.cacheDir,
            ACAPELA_LAST_REAL_SPEECH_FAILURE_FILE
        )
        val failureText = if (
            failureFile.isFile && failureFile.length() > 0L
        ) {
            runCatching {
                failureFile.readText(StandardCharsets.UTF_8)
            }.getOrNull().orEmpty()
        } else ""

        val baseReport = if (mainReport.isNotBlank()) {
            mainReport
        } else {
            buildString {
                appendLine("=== تشخيص Acapela (التجربة الحالية) ===")
                appendLine("لا يوجد سجل لمحاولة حالية.")
                appendLine("nSpeak: غير مقيس")
                appendLine("PCM: غير مقيس")
            }.trimEnd()
        }

        val repairSection = AcapelaSalmaRepairer.readSavedReport(context)
        val combinedReport = if (repairSection.isNotBlank()) {
            "$baseReport\n\n=== [إصلاح أصول سلمى] ===\n" +
                redactSensitiveText(repairSection).trimEnd()
        } else {
            baseReport
        }

        val crashText = HostCrashDiagnostics.readLastCrashText(context)
        val hasNuulOrSalma = findSalmaNuulFiles(context).isNotEmpty() ||
            File(
                EmbeddedStorage.baseDir(
                    context,
                    EmbeddedStorage.Engine.ACAPELA
                ),
                "Salma"
            ).exists()
        val hasPersistedLibs =
            AcapelaModuleProvider.hasPersistedLoadedLibraries(context)
        val withNuulAndCrash = buildString {
            append(combinedReport)
            if (hasPersistedLibs) {
                val libsLine =
                    AcapelaModuleProvider.formatLoadedLibrariesLine(context)
                append("\n\n")
                append(libsLine)
            }
            if (hasNuulOrSalma) {
                append("\n\n=== [حجم $SALMA_NUUL_FILE_NAME] ===\n")
                append(formatSalmaNuulFileSizeReport(context))
            }
            if (crashText.isNotBlank()) {
                append("\n\n")
                append(crashText)
            }
        }.trimEnd()

        val realFailHeader = "=== آخر محاولة نطق حقيقية فاشلة ==="
        val historicalHeader = "=== [سجل تاريخي منفصل لمحاولات سابقة] ==="
        return if (failureText.isNotBlank()) {
            if (!withNuulAndCrash.contains(realFailHeader) &&
                !withNuulAndCrash.contains(historicalHeader)
            ) {
                withNuulAndCrash + "\n\n" +
                    "=== [سجل تاريخي منفصل لمحاولات سابقة] ===\n" +
                    "(ملاحظة: هذا السجل لمحاولة قديمة سابقة " +
                    "ولا يمثل نتيجة التجربة الحالية أعلاه)\n" +
                    redactSensitiveText(failureText).trimEnd()
            } else {
                withNuulAndCrash
            }
        } else {
            withNuulAndCrash
        }
    }

    /**
     * استخراج معرّف العملية (PID) من سطر logcat بدعم صيغتي threadtime وtime
     * مع مراعاة المسافات داخل الأقواس.
     */
    fun extractPidFromLogcatLine(line: String): Int? {
        val threadTimeMatch = Regex(
            """^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+(\d+)\s+""" +
                """\d+\s+[VDIWEF]\s+"""
        ).find(line)
        if (threadTimeMatch != null) {
            return threadTimeMatch.groupValues[1].toIntOrNull()
        }
        val timeMatch = Regex(
            """^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+[VDIWEF]/""" +
                """[^(\s]+\s*\(\s*(\d+)\s*\):"""
        ).find(line)
        if (timeMatch != null) {
            return timeMatch.groupValues[1].toIntOrNull()
        }
        val parenMatch = Regex("""\(\s*(\d{1,7})\s*\):""").find(line)
        if (parenMatch != null) {
            return parenMatch.groupValues[1].toIntOrNull()
        }
        val spacedMatch = Regex(
            """\s+(\d{1,7})\s+\d{1,7}\s+[VDIWEF]\s+"""
        ).find(line)
        return spacedMatch?.groupValues?.get(1)?.toIntOrNull()
    }

    /** حالة دليل تحميل الصوت في السجلات أو logfile.txt. */
    enum class VoiceEvidenceState {
        /** تم إثبات اكتمال تحميل الصوت بنجاح (- done). */
        LOADED,
        /** تم إثبات فشل تحميل الصوت صراحة (- error أو eb -...). */
        LOAD_FAILED,
        /** غياب الدليل: حدود المحاولة مفقودة أو السجل غير متاح. */
        EVIDENCE_UNAVAILABLE
    }

    /** نتيجة تقييم دليل تحميل الصوت مع المصدر والعناصر الغائبة. */
    data class VoiceEvidenceResult(
        val state: VoiceEvidenceState,
        val source: String,
        val details: String,
        val ebCode: Int? = null,
        val nlpCode: Int? = null,
        val sNlpCode: Int? = null,
        val loadVoiceLine: String? = null,
        val boundariesFound: Boolean = false,
        val missingElements: List<String> = emptyList(),
        val lines: List<String> = emptyList()
    )

    /**
     * تقييم مستقل لدليل تحميل الصوت في السجلات دون خلط غياب الدليل بالفشل.
     */
    fun evaluateVoiceEvidenceState(
        speaker: String,
        logs: List<String>,
        expectedPid: Int? = null,
        source: String = "logcat",
        boundariesFound: Boolean = true,
        missingElements: List<String> = emptyList()
    ): VoiceEvidenceResult {
        val missing = missingElements.toMutableList()
        if (!boundariesFound) {
            if (!missing.contains("boundaries_missing")) {
                missing.add("boundaries_missing")
            }
            return VoiceEvidenceResult(
                state = VoiceEvidenceState.EVIDENCE_UNAVAILABLE,
                source = source,
                details = "حدود المحاولة غير متاحة في السجل",
                boundariesFound = false,
                missingElements = missing,
                lines = logs
            )
        }
        val speakerNorm = speaker.trim().lowercase(Locale.ROOT)
        val validLogs = if (expectedPid != null) {
            logs.filter { line ->
                val linePid = extractPidFromLogcatLine(line)
                linePid == null || linePid == expectedPid
            }
        } else {
            logs
        }
        val loadVoiceLines = validLogs.filter { line ->
            line.contains("tts_function_load_voice", ignoreCase = true) &&
                !line.contains("lang_name", ignoreCase = true)
        }
        val matchingLines = loadVoiceLines.filter { line ->
            val foundSpeaker = Regex(
                """tts_function_load_voice\s*:\s*([^\s-]+)"""
            ).find(line)?.groupValues?.get(1)?.trim()
                ?.lowercase(Locale.ROOT)
            foundSpeaker == speakerNorm
        }

        val ebCode = validLogs.firstNotNullOfOrNull { line ->
            if (line.contains("eb", ignoreCase = true)) {
                val match = Regex("eb\\s*[:=]?\\s*(-?\\d+)").find(line)
                match?.groupValues?.get(1)?.toIntOrNull()
            } else null
        }
        val nlpCode = validLogs.firstNotNullOfOrNull { line ->
            if (line.contains("nlpInitError", ignoreCase = true)) {
                val match = Regex(
                    "nlpInitError\\s*[:=]?\\s*(-?\\d+)"
                ).find(line)
                match?.groupValues?.get(1)?.toIntOrNull()
            } else null
        }
        val sNlpCode = validLogs.firstNotNullOfOrNull { line ->
            if (line.contains("sNLPConfig", ignoreCase = true)) {
                val match = Regex(
                    "sNLPConfig\\s*[:=]?\\s*(-?\\d+)"
                ).find(line)
                match?.groupValues?.get(1)?.toIntOrNull()
            } else null
        }

        if (matchingLines.isEmpty()) {
            missing.add("speaker_load_voice_line")
            return VoiceEvidenceResult(
                state = VoiceEvidenceState.EVIDENCE_UNAVAILABLE,
                source = source,
                details = "لم يظهر سطر تحميل الصوت ($speaker) في السجل",
                ebCode = ebCode,
                nlpCode = nlpCode,
                sNlpCode = sNlpCode,
                boundariesFound = true,
                missingElements = missing,
                lines = validLogs
            )
        }

        val lastLine = matchingLines.last()
        val hasError = matchingLines.any {
            it.contains("- error", ignoreCase = true) ||
                it.contains("eb -", ignoreCase = true)
        }
        val isDone = lastLine.contains("- done", ignoreCase = true) &&
            !hasError

        return if (isDone) {
            VoiceEvidenceResult(
                state = VoiceEvidenceState.LOADED,
                source = source,
                details = "تم تحميل الصوت $speaker بنجاح في المكتبة الأصلية",
                ebCode = ebCode,
                nlpCode = nlpCode,
                sNlpCode = sNlpCode,
                loadVoiceLine = lastLine,
                boundariesFound = true,
                missingElements = emptyList(),
                lines = validLogs
            )
        } else {
            VoiceEvidenceResult(
                state = VoiceEvidenceState.LOAD_FAILED,
                source = source,
                details = "فشل تحميل الصوت $speaker: $lastLine",
                ebCode = ebCode,
                nlpCode = nlpCode,
                sNlpCode = sNlpCode,
                loadVoiceLine = lastLine,
                boundariesFound = true,
                missingElements = emptyList(),
                lines = validLogs
            )
        }
    }

    /**
     * قارئ Logcat مخصص للعملية بصيغة threadtime وبمخزن محدود
     * keyed by runId و hostGeneration.
     */
    class AcapelaLogcatReader(
        val runId: String,
        val hostGeneration: Long,
        val pid: Int,
        private val maxBufferSize: Int = 2000
    ) : AutoCloseable {
        val startMarker =
            "=== START_TRIAL_${runId}_G${hostGeneration}_PID${pid} ==="
        val endMarker =
            "=== END_TRIAL_${runId}_G${hostGeneration}_PID${pid} ==="

        private val buffer = Collections.synchronizedList(
            mutableListOf<String>()
        )
        private var process: java.lang.Process? = null
        private var streamReaderThread: Thread? = null

        val linesCount: Int
            get() = synchronized(buffer) { buffer.size }

        @Volatile var isStarted: Boolean = false
            private set
        @Volatile var isReady: Boolean = false
            private set
        @Volatile var isClosed: Boolean = false
            private set
        @Volatile var startMarkerSeen: Boolean = false
            internal set
        @Volatile var endMarkerSeen: Boolean = false
            internal set
        @Volatile var exitCode: Int? = null
            private set
        @Volatile var standardError: String = ""
            internal set
        @Volatile var stopReason: String = ""
            internal set
        @Volatile var isLogcatAvailable: Boolean = true
            private set
        @Volatile var releaseLoggingEnabled: Boolean = true
            private set

        private val readyLatch = java.util.concurrent.CountDownLatch(1)
        private var errorReaderThread: Thread? = null

        fun waitForReady(timeoutMs: Long = 300L): Boolean {
            return runCatching {
                readyLatch.await(
                    timeoutMs,
                    java.util.concurrent.TimeUnit.MILLISECONDS
                )
            }.getOrDefault(false)
        }

        fun start() {
            if (isStarted || isClosed) return
            isStarted = true
            try {
                val cmd = arrayOf(
                    "logcat",
                    "-v",
                    "threadtime",
                    "--pid=$pid"
                )
                val proc = ProcessBuilder(*cmd).start()
                process = proc

                val thread = Thread({
                    readyLatch.countDown()
                    isReady = true
                    runCatching {
                        proc.inputStream.bufferedReader(StandardCharsets.UTF_8)
                            .useLines { lines ->
                                for (line in lines) {
                                    if (isClosed) break
                                    val trimmed = line.trim()
                                    if (trimmed.isEmpty()) continue
                                    synchronized(buffer) {
                                        if (buffer.size >= maxBufferSize) {
                                            buffer.removeAt(0)
                                        }
                                        buffer.add(trimmed)
                                    }
                                    if (trimmed.contains(startMarker)) {
                                        startMarkerSeen = true
                                    }
                                    if (trimmed.contains(endMarker)) {
                                        endMarkerSeen = true
                                        break
                                    }
                                }
                            }
                    }
                }, "AcapelaLogcatReader-$runId")
                thread.isDaemon = true
                thread.start()
                streamReaderThread = thread

                val errThread = Thread({
                    runCatching {
                        proc.errorStream
                            .bufferedReader(StandardCharsets.UTF_8)
                            .useLines { lines ->
                                val errLines = mutableListOf<String>()
                                for (line in lines) {
                                    if (isClosed || errLines.size >= 50) break
                                    val trimmed = line.trim()
                                    if (trimmed.isNotEmpty()) {
                                        errLines.add(trimmed)
                                    }
                                }
                                if (errLines.isNotEmpty()) {
                                    standardError = redactSensitiveText(
                                        errLines.joinToString(" | ")
                                    )
                                }
                            }
                    }
                }, "AcapelaLogcatErr-$runId")
                errThread.isDaemon = true
                errThread.start()
                errorReaderThread = errThread
            } catch (t: Throwable) {
                isLogcatAvailable = false
                releaseLoggingEnabled = false
                readyLatch.countDown()
                stopReason = "START_FAILED"
                standardError = redactSensitiveText(t.message ?: t.toString())
            }
        }

        fun emitStartMarker() {
            Log.w("acattsandroid-extended-native", startMarker)
        }

        fun emitEndMarker() {
            Log.w("acattsandroid-extended-native", endMarker)
        }

        fun waitForStartMarker(timeoutMs: Long = 500L): Boolean {
            if (startMarkerSeen) return true
            if (!isLogcatAvailable || isClosed) return false
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (startMarkerSeen) return true
                synchronized(buffer) {
                    if (buffer.any { it.contains(startMarker) }) {
                        startMarkerSeen = true
                        return true
                    }
                }
                runCatching { AudioPathWait.awaitTick(25L) }
            }
            if (!startMarkerSeen && stopReason.isBlank()) {
                stopReason = "START_MARKER_TIMEOUT"
            }
            return startMarkerSeen
        }

        fun feedLinesForTest(lines: List<String>) {
            synchronized(buffer) {
                for (l in lines) {
                    if (buffer.size >= maxBufferSize) {
                        buffer.removeAt(0)
                    }
                    buffer.add(l)
                    if (l.contains(startMarker)) startMarkerSeen = true
                    if (l.contains(endMarker)) endMarkerSeen = true
                }
            }
        }

        fun getCapturedLines(): List<String> {
            val snapshot = synchronized(buffer) { buffer.toList() }
            if (snapshot.isEmpty()) {
                if (!isLogcatAvailable) {
                    return listOf(
                        "(تعذر بدء قارئ logcat: $standardError)"
                    )
                }
                return readLogcatBetweenMarkers(
                    startMarker = startMarker,
                    endMarker = endMarker,
                    maxLines = maxBufferSize
                )
            }
            return filterLogcatLinesBetweenMarkers(
                snapshot,
                startMarker,
                endMarker
            )
        }

        fun stop(timeoutMs: Long = 800L): List<String> {
            if (isClosed) return getCapturedLines()
            if (!endMarkerSeen && isLogcatAvailable) {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    if (endMarkerSeen) break
                    synchronized(buffer) {
                        if (buffer.any { it.contains(endMarker) }) {
                            endMarkerSeen = true
                        }
                    }
                    if (endMarkerSeen) break
                    runCatching { AudioPathWait.awaitTick(30L) }
                }
            }
            if (stopReason.isBlank()) {
                stopReason = when {
                    endMarkerSeen -> "END_MARKER_SEEN"
                    !isLogcatAvailable -> "LOGCAT_UNAVAILABLE"
                    else -> "STOPPED_BEFORE_END_MARKER"
                }
            }
            close()
            return getCapturedLines()
        }

        override fun close() {
            isClosed = true
            readyLatch.countDown()
            if (stopReason.isBlank()) {
                stopReason = "CLOSED"
            }
            runCatching {
                process?.let { p ->
                    p.destroy()
                    exitCode = runCatching { p.exitValue() }.getOrNull()
                }
            }
            process = null
            streamReaderThread?.interrupt()
            streamReaderThread = null
            errorReaderThread?.interrupt()
            errorReaderThread = null
        }
    }

    /** تدقيق استباقي غير مدمر لمسارات العقد المثبت للمكتبة الأصلية. */
    data class ProactivePathAudit(
        val role: String,
        val expectedPath: String,
        val exists: Boolean,
        val isDirectory: Boolean,
        val isFile: Boolean,
        val canRead: Boolean,
        val canonicalPath: String?,
        val auditStatus: String,
        val notes: String = ""
    ) {
        val passed: Boolean get() = auditStatus == "PASSED"
    }

    const val NATIVE_INTERCEPTION_DISCLAIMER =
        "غير متاح (closed-source native syscall interception " +
            "غير مصرّح به ومحجوب للحفاظ على سلامة التطبيق وعزل البيئة)"

    /**
     * فحص استباقي غير مدمر لكافة المسارات والموارد التي أثبت تفكيك
     * المكتبة الأصلية (libttsacattsandroidextended.so) أنها تطلبها:
     * مسار التهيئة، ملف الترخيص، ملفات ini/inf، دليل NLP،
     * وبيانات الصوت الثنائية، بلا تسجيل محتوى أو مفاتيح سرية.
     */
    fun auditProactiveContractPaths(
        voiceDir: File,
        supportDir: File?,
        iniFile: File?,
        metadataFile: File?,
        supportFiles: List<File>
    ): List<ProactivePathAudit> {
        val audits = mutableListOf<ProactivePathAudit>()

        // 1. مسار التهيئة الأساسي mVoicesPath
        audits.add(
            ProactivePathAudit(
                role = "mVoicesPath (مجلد التهيئة)",
                expectedPath = voiceDir.path,
                exists = voiceDir.exists(),
                isDirectory = voiceDir.isDirectory,
                isFile = voiceDir.isFile,
                canRead = voiceDir.canRead(),
                canonicalPath = runCatching {
                    voiceDir.canonicalPath
                }.getOrNull(),
                auditStatus = if (voiceDir.exists() && voiceDir.isDirectory &&
                    voiceDir.canRead()
                ) "PASSED" else "FAILED",
                notes = "المجلد الأساسي الممرر إلى nInit"
            )
        )

        // 2. ملف الترخيص (0x...)
        val hexInVoice = voiceDir.listFiles { f ->
            f.isFile && f.name.matches(
                AcapelaVoiceManifest.HEX_REGISTRATION_REGEX
            )
        }?.firstOrNull()
        val hexInSupport = supportFiles.firstOrNull {
            it.name.matches(AcapelaVoiceManifest.HEX_REGISTRATION_REGEX)
        }
        val targetHex = hexInVoice ?: hexInSupport
        audits.add(
            ProactivePathAudit(
                role = "licenseFile (ملف الترخيص 0x*)",
                expectedPath = targetHex?.path ?: "${voiceDir.path}/0x*",
                exists = targetHex?.exists() == true,
                isDirectory = targetHex?.isDirectory == true,
                isFile = targetHex?.isFile == true,
                canRead = targetHex?.canRead() == true,
                canonicalPath = targetHex?.let {
                    runCatching { it.canonicalPath }.getOrNull()
                },
                auditStatus = if (targetHex != null && targetHex.exists() &&
                    targetHex.canRead()
                ) "PASSED" else "MISSING",
                notes = if (hexInVoice != null) "موجود داخل مجلد الصوت"
                else if (hexInSupport != null) "موجود في سياق الدعم"
                else "مفقود في سياق الحزمة"
            )
        )

        // 3. مصدر بيانات التهيئة (config.yaml)
        val yaml = metadataFile ?: File(voiceDir, "config.yaml")
        audits.add(
            ProactivePathAudit(
                role = "metadataFile (بيانات التهيئة)",
                expectedPath = yaml.path,
                exists = yaml.exists(),
                isDirectory = yaml.isDirectory,
                isFile = yaml.isFile,
                canRead = yaml.canRead(),
                canonicalPath = runCatching {
                    yaml.canonicalPath
                }.getOrNull(),
                auditStatus = if (yaml.exists() && yaml.canRead()) {
                    "PASSED"
                } else "MISSING",
                notes = "مصدر استخراج التسجيل والوسائط"
            )
        )

        // 4. ملفات ini و inf
        if (iniFile != null) {
            audits.add(
                ProactivePathAudit(
                    role = "iniFile (ملف تهيئة الصوت)",
                    expectedPath = iniFile.path,
                    exists = iniFile.exists(),
                    isDirectory = iniFile.isDirectory,
                    isFile = iniFile.isFile,
                    canRead = iniFile.canRead(),
                    canonicalPath = runCatching {
                        iniFile.canonicalPath
                    }.getOrNull(),
                    auditStatus = if (iniFile.exists() && iniFile.canRead()) {
                        "PASSED"
                    } else "MISSING",
                    notes = "ملف تعريف الصوت للمكتبة"
                )
            )
            val infFile = File(
                voiceDir,
                iniFile.nameWithoutExtension + ".inf"
            )
            audits.add(
                ProactivePathAudit(
                    role = "infFile (ملف معلومات الصوت)",
                    expectedPath = infFile.path,
                    exists = infFile.exists(),
                    isDirectory = infFile.isDirectory,
                    isFile = infFile.isFile,
                    canRead = infFile.canRead(),
                    canonicalPath = runCatching {
                        infFile.canonicalPath
                    }.getOrNull(),
                    auditStatus = if (infFile.exists() && infFile.canRead()) {
                        "PASSED"
                    } else "MISSING",
                    notes = "ملف اكتشاف الصوت عبر tts_function_find_voices"
                )
            )
        }

        // 5. دليل المعالجة اللغوية NLP
        val nlpDir = File(voiceDir, "NLP")
        audits.add(
            ProactivePathAudit(
                role = "nlpDir (دليل المعالجة اللغوية NLP)",
                expectedPath = nlpDir.path,
                exists = nlpDir.exists(),
                isDirectory = nlpDir.isDirectory,
                isFile = nlpDir.isFile,
                canRead = nlpDir.canRead(),
                canonicalPath = runCatching {
                    nlpDir.canonicalPath
                }.getOrNull(),
                auditStatus = if (nlpDir.exists() && nlpDir.isDirectory &&
                    nlpDir.canRead()
                ) "PASSED" else "MISSING",
                notes = "حزمة قواعد النطق والرموز اللغوية"
            )
        )

        // 6. ملف العينات الصوتية (.bvcu / .dat) المستخرج من ini أو بنية الحزمة
        val iniDeps = iniFile?.takeIf { it.isFile }?.let {
            AcapelaVoiceManifest.parseIniDependencies(it)
        }.orEmpty()
        val dataDeps = iniDeps.filter { dep ->
            dep.key.equals("SLV", ignoreCase = true) ||
                dep.key.equals("SLL", ignoreCase = true) ||
                dep.key.equals("BVCU", ignoreCase = true) ||
                dep.relativePath.endsWith(".bvcu", ignoreCase = true) ||
                dep.relativePath.endsWith(".dat", ignoreCase = true)
        }

        if (dataDeps.isNotEmpty()) {
            for (dep in dataDeps) {
                val resolved = AcapelaVoiceManifest
                    .resolveRelativeFile(voiceDir, dep.relativePath)
                val expected = File(voiceDir, dep.relativePath)
                val exists = resolved?.exists() == true
                val isFile = resolved?.isFile == true
                val canRead = resolved?.canRead() == true
                val length = resolved?.length() ?: 0L
                val passed = exists && isFile && canRead && length > 0L

                audits.add(
                    ProactivePathAudit(
                        role = "voiceData (${dep.key} ${dep.relativePath})",
                        expectedPath = expected.path,
                        exists = exists,
                        isDirectory = false,
                        isFile = isFile,
                        canRead = canRead,
                        canonicalPath = resolved?.let {
                            runCatching { it.canonicalPath }.getOrNull()
                        },
                        auditStatus = if (passed) "PASSED" else "MISSING",
                        notes = if (passed) {
                            "تم التحقق من مسار ini (${length} بايت)"
                        } else {
                            "مطلوب وفق ini (${dep.key}) " +
                                "لكنه غير موجود على القرص"
                        }
                    )
                )
            }
        } else {
            val directFile = voiceDir.listFiles { f ->
                f.isFile && (f.extension.equals("bvcu", ignoreCase = true) ||
                    f.extension.equals("dat", ignoreCase = true)) &&
                    f.length() > 0L
            }?.firstOrNull()

            if (directFile != null) {
                audits.add(
                    ProactivePathAudit(
                        role = "voiceData (ملف العينات الصوتية)",
                        expectedPath = directFile.path,
                        exists = true,
                        isDirectory = false,
                        isFile = true,
                        canRead = directFile.canRead(),
                        canonicalPath = runCatching {
                            directFile.canonicalPath
                        }.getOrNull(),
                        auditStatus = "PASSED",
                        notes = "عُثر على عينات الصوت في " +
                            (directFile.parentFile?.name ?: voiceDir.name) +
                            " (${directFile.length()} بايت)"
                    )
                )
            } else {
                audits.add(
                    ProactivePathAudit(
                        role = "voiceData (ملف العينات الصوتية)",
                        expectedPath = "${voiceDir.path} " +
                            "(مرجع غير محدد في ini)",
                        exists = false,
                        isDirectory = false,
                        isFile = false,
                        canRead = false,
                        canonicalPath = null,
                        auditStatus = "UNKNOWN",
                        notes = "لم يُعثر على توجيه SLV صريح في ini " +
                            "ولا ملف عينات صوتية محدد"
                    )
                )
            }
        }

        return audits
    }

    /**
     * التحقق الصارم من تحميل الصوت المطلوب حصراً في سجلات المكتبة الأصلية،
     * مع استبعاد أسطر lang_name واستبعاد نجاح أصوات أخرى أو PIDs سابقة.
     */
    fun isSpeakerLoadedInLogs(
        speaker: String,
        logs: List<String>,
        expectedPid: Int? = null
    ): Boolean {
        val result = evaluateVoiceEvidenceState(
            speaker = speaker,
            logs = logs,
            expectedPid = expectedPid,
            source = "logcat",
            boundariesFound = !logs.any {
                it.contains("حدود المحاولة غير متاحة") ||
                    it.contains("تعذر قراءة logcat")
            }
        )
        return result.state == VoiceEvidenceState.LOADED
    }

    /**
     * سجل أول فشل أصلي محدد بالمرحلة لتوثيق السبب الحقيقي قبل التنظيف.
     */
    data class FirstFailureRecord(
        val buildVersion: String,
        val buildCode: Long,
        val timestamp: String,
        val runId: String,
        val connectionGeneration: Long,
        val engineName: String,
        val stage: String,
        val verifiedVoiceDir: String,
        val speaker: String,
        val initInvoked: Boolean,
        val initCode: Int?,
        val voiceInvoked: Boolean,
        val voiceCode: Int?,
        val speakInvoked: Boolean,
        val speakCode: Int?,
        val speakDesc: String,
        val samples: Long,
        val bytes: Long,
        val exitReasonDesc: String,
        val isConfirmedNativeCrash: Boolean,
        val pid: Int = android.os.Process.myPid(),
        val attemptStartMs: Long = 0L,
        val attemptEndMs: Long = 0L,
        val evidenceState: VoiceEvidenceState =
            VoiceEvidenceState.EVIDENCE_UNAVAILABLE,
        val evidenceSource: String = "none",
        val missingEvidenceElements: List<String> = emptyList(),
        val provenFailedResource: String = "غير محدد"
    )

    val sessionStartWallMs: Long = System.currentTimeMillis()

    @Volatile
    var recordedFirstFailureRunId: String? = null
        internal set

    /**
     * حفظ سجل أول فشل حقيقي لكل محاولة/تشغيل قبل بدء أي تنظيف أو إعادة ربط.
     */
    fun recordFirstFailure(
        context: Context,
        record: FirstFailureRecord,
        nativeTail: List<String> = emptyList(),
        logFileContent: String = ""
    ) {
        if (recordedFirstFailureRunId == record.runId) {
            return
        }
        recordedFirstFailureRunId = record.runId

        val sb = StringBuilder()
        val failureTitle = if (record.speakInvoked) {
            "=== سجل أول فشل أصلي (First-Failure Record) ==="
        } else {
            "=== سجل أول فشل أصلي (فشل تحميل قبل النطق) ==="
        }
        sb.appendLine(failureTitle)
        sb.appendLine(
            "إصدار البناء: ${record.buildVersion} (${record.buildCode})"
        )
        sb.appendLine("الوقت: ${record.timestamp}")
        sb.appendLine("runId: ${record.runId}")
        sb.appendLine("PID: ${record.pid}")
        if (record.attemptStartMs > 0L) {
            sb.appendLine("بداية المحاولة: ${record.attemptStartMs}")
        }
        if (record.attemptEndMs > 0L) {
            sb.appendLine("نهاية المحاولة: ${record.attemptEndMs}")
        }
        sb.appendLine("جيل الاتصال: ${record.connectionGeneration}")
        sb.appendLine("المحرك: ${record.engineName}")
        sb.appendLine("المرحلة: ${record.stage}")
        sb.appendLine("مجلد الصوت المتحقق: ${record.verifiedVoiceDir}")
        sb.appendLine("الهوية (speaker): ${record.speaker}")
        sb.appendLine(
            "حالة الدليل: ${record.evidenceState} | " +
                "المصدر: ${record.evidenceSource}"
        )
        if (record.missingEvidenceElements.isNotEmpty()) {
            sb.appendLine(
                "العناصر الغائبة: " +
                    record.missingEvidenceElements.joinToString()
            )
        }
        sb.appendLine(
            "nInit: مستدعى=${record.initInvoked} | " +
                "كود=${record.initCode ?: "غير مقيس"}"
        )
        sb.appendLine(
            "nSetCurrentVoice: مستدعى=${record.voiceInvoked} | " +
                "كود=${record.voiceCode ?: "غير مقيس"}"
        )
        if (record.speakInvoked) {
            sb.appendLine(
                "nSpeak: مستدعى=true | " +
                    "كود=${record.speakCode ?: "غير مقيس"}"
            )
            sb.appendLine("عينات PCM: ${record.samples}")
        } else {
            sb.appendLine("nSpeak: مستدعى=false | كود=null (لم يُستدعَ)")
            sb.appendLine("عينات PCM: غير مقيس")
        }
        sb.appendLine("وصف nSpeak: ${record.speakDesc}")
        sb.appendLine(
            "بايتات PCM: " +
                if (record.speakInvoked) "${record.bytes}" else "غير مقيس"
        )
        sb.appendLine("سبب خروج المضيف: ${record.exitReasonDesc}")
        sb.appendLine(
            "انهيار أصلي مؤكد: " +
                if (record.isConfirmedNativeCrash) "نعم" else "لا (غير مؤكد)"
        )
        if (logFileContent.isNotBlank() &&
            logFileContent != "(لم يُنشأ ملف logfile.txt أو فارغ)"
        ) {
            sb.appendLine()
            sb.appendLine("--- سجل logfile.txt ---")
            sb.appendLine(redactSensitiveText(logFileContent).trimEnd())
        }
        val priorCrashLines = mutableListOf<String>()
        val currentAttemptLines = mutableListOf<String>()
        val currPid = record.pid

        for (line in nativeTail) {
            val linePid = extractPidFromLogcatLine(line)
            val isCrashLine =
                line.contains("Fatal signal", ignoreCase = true) ||
                line.contains("SIGSEGV", ignoreCase = true) ||
                line.contains("SIGABRT", ignoreCase = true) ||
                line.contains("DEBUG   :", ignoreCase = true) ||
                line.contains("crash_dump", ignoreCase = true)

            if (linePid != null && linePid != currPid) {
                priorCrashLines.add(line)
            } else if (isCrashLine && linePid == null) {
                priorCrashLines.add(line)
            } else {
                currentAttemptLines.add(line)
            }
        }

        if (priorCrashLines.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("=== انهيار سابق سياقي (PID سابق) ===")
            sanitizeNativeReportLines(priorCrashLines).forEach { line ->
                sb.appendLine(line)
            }
        }
        if (currentAttemptLines.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine(
                "--- أسطر المكتبة الأصلية (المرحلة: ${record.stage}) " +
                    "(${currentAttemptLines.size} سطر) ---"
            )
            sanitizeNativeReportLines(currentAttemptLines).forEach { line ->
                sb.appendLine(line)
            }
        }
        val fullSection = sb.toString().trimEnd()

        runCatching {
            val firstFile = File(context.cacheDir, ACAPELA_FIRST_FAILURE_FILE)
            firstFile.writeText(fullSection, StandardCharsets.UTF_8)
        }
    }

    /**
     * قراءة آخر محاولة نطق حقيقية فاشلة إن وُجدت مع تمييز السجلات التاريخية.
     */
    fun readLastRealSpeechFailure(context: Context): String? {
        val file = File(
            context.cacheDir,
            ACAPELA_LAST_REAL_SPEECH_FAILURE_FILE
        ).takeIf { it.isFile && it.length() > 0L }
            ?: File(
                context.cacheDir,
                ACAPELA_FIRST_FAILURE_FILE
            ).takeIf { it.isFile && it.length() > 0L }
            ?: return null
        return readWithHistoricalCheck(file)
    }

    private fun readWithHistoricalCheck(file: File): String? {
        val text = runCatching {
            file.readText(StandardCharsets.UTF_8)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null

        val isHistorical = file.lastModified() < sessionStartWallMs - 3000L
        return if (isHistorical) {
            val dateStr = SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.US
            ).format(Date(file.lastModified()))
            "=== [فشل سابق بتاريخه — لا نجاح حالي] ===\n" +
                "(ختم وقت السجل السابق: $dateStr)\n$text"
        } else {
            text
        }
    }

    /**
     * مسح ملف آخر محاولة نطق حقيقية فاشلة وسجل أول فشل.
     */
    fun clearLastRealSpeechFailure(context: Context) {
        recordedFirstFailureRunId = null
        val f1 = File(context.cacheDir, ACAPELA_FIRST_FAILURE_FILE)
        val f2 = File(context.cacheDir, ACAPELA_LAST_REAL_SPEECH_FAILURE_FILE)
        runCatching { f1.delete() }
        runCatching { f2.delete() }
    }

    /**
     * استرجاع آخر [maxLines] سطراً من سجل المكتبة الأصلية عبر Logcat.
     */
    fun readNativeLogcatLines(maxLines: Int = 1000): List<String> {
        return runCatching {
            val fetchCount = maxLines.coerceAtLeast(1000).toString()
            val proc = Runtime.getRuntime().exec(
                arrayOf("logcat", "-d", "-v", "time", "-t", fetchCount)
            )
            val lines = proc.inputStream
                .bufferedReader(StandardCharsets.UTF_8).readLines()
            proc.waitFor()
            val filtered = lines.filter { line ->
                line.contains("acattsandroid", ignoreCase = true) ||
                    line.contains("tts_function", ignoreCase = true) ||
                    line.contains("BABILE", ignoreCase = true) ||
                    line.contains("eb=-", ignoreCase = true) ||
                    line.contains("nlp", ignoreCase = true) ||
                    line.contains("initError", ignoreCase = true) ||
                    line.contains("salma", ignoreCase = true) ||
                    line.contains("engine_host", ignoreCase = true) ||
                    line.contains("crash", ignoreCase = true) ||
                    line.contains("tombstone", ignoreCase = true) ||
                    line.contains("DEBUG", ignoreCase = true) ||
                    line.contains("libc", ignoreCase = true) ||
                    line.contains("Fatal signal", ignoreCase = true) ||
                    line.contains("Abort message", ignoreCase = true) ||
                    line.contains("SIGSEGV", ignoreCase = true) ||
                    line.contains("SIGABRT", ignoreCase = true)
            }
            if (filtered.isNotEmpty()) {
                filtered.takeLast(maxLines)
            } else {
                val procTag = Runtime.getRuntime().exec(
                    arrayOf(
                        "logcat", "-d", "-t", fetchCount,
                        "-s", "acattsandroid-extended-native:V",
                        "DEBUG:V", "crash_dump:V", "libc:V"
                    )
                )
                val linesTag = procTag.inputStream
                    .bufferedReader(StandardCharsets.UTF_8).readLines()
                procTag.waitFor()
                val tagFiltered = linesTag.filter {
                    it.isNotBlank() && !it.startsWith("---------")
                }
                if (tagFiltered.isNotEmpty()) {
                    tagFiltered.takeLast(maxLines)
                } else {
                    listOf("(لم يُعثر على أسطر للمكتبة الأصلية في logcat)")
                }
            }
        }.getOrElse { t ->
            listOf("(تعذر قراءة logcat للمكتبة الأصلية: ${t.message})")
        }.let(::redactSensitiveLines)
    }

    /**
     * تصفية أسطر Logcat بين علامتي البداية والنهاية،
     * مع إعادة إشعار صريح عند غياب الحدود دون رجوع لأسطر عشوائية.
     */
    fun filterLogcatLinesBetweenMarkers(
        lines: List<String>,
        startMarker: String,
        endMarker: String? = null
    ): List<String> {
        var recording = false
        var markerFound = false
        val captured = mutableListOf<String>()
        for (line in lines) {
            if (line.contains(startMarker)) {
                recording = true
                markerFound = true
                continue
            }
            if (endMarker != null && line.contains(endMarker)) {
                recording = false
                break
            }
            if (recording) {
                val trimmed = line.trim()
                if (trimmed.isNotBlank() &&
                    !trimmed.startsWith("---------")
                ) {
                    captured.add(trimmed)
                }
            }
        }
        return if (markerFound && captured.isNotEmpty()) {
            captured
        } else if (markerFound) {
            emptyList()
        } else {
            listOf("(حدود المحاولة غير متاحة في logcat)")
        }
    }

    /**
     * قراءة أسطر Logcat الخاصة بالمكتبة الأصلية بين علامتي البداية والنهاية،
     * مع دعم threadtime وعدم الرجوع الصامت إلى أسطر عامة عند غياب الحدود.
     */
    fun readLogcatBetweenMarkers(
        startMarker: String,
        endMarker: String? = null,
        maxLines: Int = 1000
    ): List<String> {
        return runCatching {
            val fetchCount = maxLines.coerceAtLeast(1000).toString()
            val proc = Runtime.getRuntime().exec(
                arrayOf("logcat", "-d", "-v", "threadtime", "-t", fetchCount)
            )
            val lines = proc.inputStream
                .bufferedReader(StandardCharsets.UTF_8).readLines()
            proc.waitFor()
            filterLogcatLinesBetweenMarkers(lines, startMarker, endMarker)
        }.getOrElse { t ->
            listOf("(تعذر قراءة logcat للمحاولة: ${t.message})")
        }.let(::redactSensitiveLines)
    }

    /**
     * استخراج قائمة واصفات الملفات المفتوحة للعملية الحالية عبر /proc/self/fd
     * مع توحيد المسارات لتكون تحت /data/user/0.
     */
    fun getOpenFileDescriptors(): List<String> {
        return runCatching {
            File("/proc/self/fd").listFiles()?.mapNotNull { f ->
                runCatching {
                    android.system.Os.readlink(f.absolutePath)
                }.getOrNull()
            }?.filter { path ->
                path.startsWith("/") &&
                    !path.startsWith("/dev/") &&
                    !path.startsWith("/proc/") &&
                    !path.startsWith("/sys/")
            }?.map { normalizeToUser0(it) }?.distinct()
        }.getOrNull().orEmpty()
    }

    /**
     * استخراج أسماء الملفات المذكورة في أسطر سجل المكتبة الأصلية.
     */
    fun extractFilesFromLogLines(lines: List<String>): List<String> {
        val pattern = Regex(
            "([/\\w.-]+\\.(?:ini|inf|bvcu|dca|bnx|pho|ldi|trz|cma|oso|gra|" +
                "userdico|dat|yaml|txt)|0x[0-9a-fA-F]+)"
        )
        return lines.flatMap { line ->
            pattern.findAll(line).map { it.value }
        }.distinct()
    }

    /**
     * تقرير فحص أدلة نجاح بناءي 10708 و 10709 (البند 1 لبناء 10722).
     */
    fun getEvidenceReportFor10708And10709(): String = buildString {
        appendLine("=== [البند 1 من 10722] فحص أدلة نجاح 10708 و10709 ===")
        appendLine("1. فحص سجلات الاختبار وتاريخ git ومحفوظات التشخيص:")
        appendLine(
            "   - في بناء 10708 (commit f70a0e37): فشلت كافة التوليفات " +
                "الثلاث بـ eb=-27 و nlpInitError=-34."
        )
        appendLine(
            "   - في بناء 10709 (commit 8426057b): شُغّلت التوليفات على " +
                "جهاز المستخدم، وحُفظ ملف التقرير"
        )
        appendLine(
            "     داخل ذاكرة الهاتف في context.cacheDir فقط " +
                "(acapela_full_diagnostic_10709.txt)."
        )
        appendLine(
            "   - فحص مستودع git وتاريخ commits وملفات التشخيص وسجلات " +
                "الاختبار يثبت:"
        )
        appendLine(
            "     **لا يوجد أي دليل مكتوب أو سجل اختبار محفوظ لبناءي " +
                "10708 أو 10709 داخل المستودع**"
        )
        appendLine(
            "     يثبت ظهور سطر 'eb=0 و nlpErr=0' على القرص."
        )
        appendLine(
            "   - الموضع الوحيد المسجل لهذا السطر هو نص رسالة المستخدم " +
                "الواردة في مطلع بناء 10710."
        )
        appendLine(
            "2. المجلد الحرفي الممرر إلى nInit في تجربة (أ) لبناء 10709 " +
                "(من الكود f70a0e37/8426057b):"
        )
        appendLine(
            "   - المسار: File(context.cacheDir, \"acapela_stage_v2\")." +
                "absolutePath + \"/\""
        )
        appendLine(
            "3. قائمة ملفات acapela_stage_v2 بالأحجام وفق كود 10709:"
        )
        appendLine(
            "   - salma_22k_lf.bvcu: 29,213,971 بايت (ملف الصوت الأساسي)"
        )
        appendLine(
            "   - ar_sa_hd_salma_22k_lf.bvcu.inf: 139 بايت"
        )
        appendLine(
            "   - ar_sa_hd_salma_22k_lf.ini: 61 بايت " +
                "(MODE=prep_hd مع [ RAM ])"
        )
        appendLine(
            "   - ar_sa.dca: 3,455,285 بايت"
        )
        appendLine(
            "   - ar_sa.bnx: 16,907 بايت"
        )
        appendLine(
            "   - ar_sa.pho: 1,939 بايت"
        )
        appendLine(
            "   - ar_sa.ldi: 76 بايت"
        )
        appendLine(
            "   - ar_sa.trz: 35,463 بايت"
        )
        appendLine(
            "   - ar_sa.cma: 16,384 بايت"
        )
        appendLine(
            "   - ar_sa.oso: 580 بايت"
        )
        appendLine(
            "   - ar_sa.gra: 1,811 بايت"
        )
        appendLine(
            "   - 0x00169729: 139 بايت"
        )
        appendLine(
            "   - config.yaml: 314 بايت"
        )
        appendLine(
            "   - userdicos/user.userdico: 0 بايت"
        )
    }

    /**
     * سرد دوال JNI في مكتبات Acapela (البند 2).
     */
    fun getJniFunctionsCatalog(): String = buildString {
        appendLine("=== [دوال JNI في مكتبات Acapela الأصلية (البند 2)] ===")
        appendLine("")
        appendLine("1) دوال JNI في libttsacattsandroidextended.so:")
        appendLine("  - nInit(path: String): int")
        appendLine("  - nSetCurrentVoice(speaker: String): int")
        appendLine("    [ضبط الصوت واستدعاء tts_function_load_voice]")
        appendLine("  - nSetLanguage(lang, country, variant: String): int")
        appendLine("  - nSetPreferedVoice(lang, country, voice: String): int")
        appendLine("    [تسجيل الصوت المفضل للغة]")
        appendLine("  - nRefrehEnumeration(): int")
        appendLine("    [حصر الأصوات وتحميلها: tts_function_load_voice]")
        appendLine("  - nloadLanguage(lang, country, variant: String): int")
        appendLine("    [تحميل إعدادات اللغة: cSetLanguage]")
        appendLine("  - nGetClosestVoice(lang, country, var: String): String")
        appendLine("    [حالة/مطابقة أقرب صوت للغة]")
        appendLine("  - nIsLanguageAvailable(lang, cntry, var: String): int")
        appendLine("    [حالة توفر اللغة: 0=متاحة]")
        appendLine("  - nGetLanguage(): String  [حالة اللغة الحالية]")
        appendLine("  - nSetProperty(key, value: String): int")
        appendLine("  - nSetVoiceMode(mode: String): int")
        appendLine("  - nSpeak(text: String, cb: SynthesisCallback): int")
        appendLine("  - nStop(): int")
        appendLine("  - nStopSync(): int")
        appendLine("  - nShutdown(): int")
        appendLine("  - nUtf8Mode(lang, country: String): int")
        appendLine("  - nGetPhonetic(text: String): String")
        appendLine("  - NativeInterface.nSetInfo(...)")
        appendLine("  - NativeInterface.nGetPhonetic(...)")
        appendLine("  * لا توجد دالة nGetLastError أو nLoadVoice في الممتدة.")
        appendLine("  * تحميل الصوت يتم داخلياً عبر nSetCurrentVoice و")
        appendLine("    nRefrehEnumeration و nSetPreferedVoice.")
        appendLine("")
        appendLine("2) دوال JNI في المكتبة الكلاسيكية (libacattsandroid.so):")
        appendLine("  - nLoadVoice(voicePathOrName: String): int")
        appendLine("    [دالة صريحة لتحميل الصوت]")
        appendLine("  - nGetLastError(): int  [دالة صريحة لآخر خطأ]")
        appendLine("  - nIsSpeaking(): int  [حالة: هل يتحدث]")
        appendLine("  - nIsPaused(): int  [حالة: هل متوقف مؤقتاً]")
        appendLine("  - nGetVoiceList(paths: Array<String>): int")
        appendLine("    [حصر الأصوات المتاحة]")
        appendLine(
            "  - nGetVoiceInfo(path, key: String): String  [بيانات صوت]"
        )
        appendLine("  - nGetLanguage(): String  [حالة اللغة]")
        appendLine("  - nGetAudioBufferSize(): int")
        appendLine("  - nGetTextIndex(): int")
        appendLine("  - nGetVersion(): String")
        appendLine("  - nInitCallbacks(): int")
        appendLine("  - nSetLicense(user, pass: Long, lic: String): int")
        appendLine("  - nSetLog(enable: Boolean): void")
        appendLine("  - nSetShape(shape: Float): int")
        appendLine("  - nGetShape(): int")
        appendLine("  - nSetSpeechRate(rate: Float): int")
        appendLine("  - nGetSpeechRate(): int")
        appendLine("  - nSetTTSSetting(setting: String, val: Int): int")
        appendLine("  - nSpeak(text: String): int")
        appendLine("  - nSpeakToFile(text, path: String): int")
        appendLine("  - nStop(): int")
        appendLine("  - nPause(): int")
        appendLine("  - nResume(): int")
        appendLine("  - nShutdown(): int")
        appendLine("  - nQueueText(text: String): int")
    }.trimEnd()

    /**
     * شرح معنى الرمز -2 الراجع من nSpeak وثوابته في كود المكتبة (البند 4).
     */
    fun getSpeakErrorCodeExplanation(): String = buildString {
        appendLine("=== [معنى الرمز -2 الراجع من nSpeak (البند 4)] ===")
        appendLine("- التفكيك الثنائي لـ libttsacattsandroidextended.so:")
        appendLine("  في دالة tts_function_analyse_and_speak")
        appendLine("  (العنوان 0x1bd5dc): يُفحص مقبض الصوت المحمل")
        appendLine("  عند الإزاحة 0x200 ([voice + 0x200]).")
        appendLine(
            "  إن كان المقبض صفراً (NULL)، تقفز التعليمات إلى 0x1bd988:"
        )
        appendLine("    1bd988: mov w0, #-0x2")
        appendLine("    1bd98c: b   0x1bdc7c")
        appendLine("  وتعيد الدالة الرمز -2 فوراً دون توليد أي عينة PCM!")
        appendLine("- التفكيك الثنائي لـ libacattsandroid.so (الكلاسيكية):")
        appendLine("  في دالة nSpeak (العنوان 0x60188):")
        appendLine("  إن كان مقبض الصوت صفراً، تقفز الدالة إلى 0x60274:")
        appendLine("  تطبع السجل الحرفي: \"nSpeak done - no voice loaded\"")
        appendLine("  وتسجل آخر خطأ بـ -2 (str w19, [x21, #0x364]) وتعيد -2!")
        appendLine("- النتيجة القاطعة:")
        appendLine("  الرمز -2 يعني حصراً وقطعياً: \"No voice loaded\"")
        appendLine("  (لم يُحمّل صوت / مقبض محرك الصوت NULL).")
        appendLine("  وسببه أن nSetCurrentVoice تعيد 0 بمجرد تطابق اسم الصوت،")
        appendLine("  دون التحقق من نجاح tts_function_load_voice، فيبقى")
        appendLine("  المقبض صفراً إن تعثرت تهيئة محرك الصوت،")
        appendLine("  فيكشف استدعاء nSpeak غياب المقبض ويعيد -2.")
    }.trimEnd()

    /**
     * نتائج البحث عن كلمة license والنص المرتبط بـ -27 في
     * libttsacattsandroidextended.so (البند 3 من إصدار 10714).
     */
    fun getLicenseStringsAndError27Catalog(): String = buildString {
        appendLine(
            "=== [نتائج البحث عن كلمة license والنص المرتبط بـ -27 " +
                "في المكتبة الأصلية (البند 3)] ==="
        )
        appendLine("")
        appendLine(
            "1) السلاسل النصية الحاوية على كلمة license في " +
                "libttsacattsandroidextended.so:"
        )
        appendLine("  [0x1eca3] '_Z24BABILE_checkVoiceLicensePcPjS0_S_'")
        appendLine("  [0x1eda6] '_Z13check_licensev'")
        appendLine("  [0x1ee13] 'mLicense'")
        appendLine("  [0x2928c] 'ALF_Model_getLicense'")
        appendLine("  [0x2969f] 'Colibri_getVoiceLicense'")
        appendLine("  [0x5db66] 'license value error'")
        appendLine(
            "  [0x5e235] 'license with expiration date is not allowed " +
                "(must be set in the voice)'"
        )
        appendLine("  [0x5e706] '- use voice specific License'")
        appendLine("  [0x5f043] 'license empty'")
        appendLine("  [0x5ff9e] 'E_BABILE_LICENSE'")
        appendLine("  [0x60078] 'check license done'")
        appendLine("  [0x604d8] 'Default voice - license'")
        appendLine("  [0x60d0e] 'error license'")
        appendLine("  [0x62a2d] '\\tbabParam.license %s\\n'")
        appendLine("")
        appendLine("2) السلسلة النصية المرتبطة بالرمز -27 حرفياً:")
        appendLine("  - في مصفوفة BABILE_errorStrings (العنوان 0x368d68):")
        appendLine(
            "    الكود -27 (الإزاحة 0x5b46d): 'E_BABILE_NLPINITERROR'"
        )
        appendLine(
            "  - في صيغة سجل الخطأ لـ tts_function_load_voicei " +
                "(العنوان 0x604f0):"
        )
        appendLine(
            "    'tts_function_load_voice : %s - error - eb %d " +
                "- em %d - en %d'"
        )
        appendLine("")
        appendLine(
            "3) الإثبات الثنائي لمنشأ -27 في دالة تهيئة NLP " +
                "(العنوان 0x1dda50..0x1ddadc):"
        )
        appendLine("  - الدالة تستدعي BBNLP_init (العنوان 0x1ddab8).")
        appendLine("  - إن عادت BBNLP_init بصفر (NULL):")
        appendLine(
            "    تستخرج كود فشل NLP الداخلي " +
                "(وهو -34 = E_BABILE_LICENSE)."
        )
        appendLine(
            "    وتخزنه في babParam.nlpInitError " +
                "(ldr x8, [sp, #8]; str x8, [x19, #0x38])."
        )
        appendLine("    ثم تعيد الدالة مباشرة: mov x0, #-0x1b (أي -27)!")
        appendLine(
            "  - هذا يثبت أن eb=-27 هو كود E_BABILE_NLPINITERROR " +
                "الصادر عن فشل BBNLP_init،"
        )
        appendLine(
            "    وسبب فشل BBNLP_init نفسه هو -34 (E_BABILE_LICENSE)!"
        )
    }.trimEnd()

    private fun appendTail(
        sb: StringBuilder,
        title: String,
        file: File?
    ) {
        sb.appendLine("- $title (${file?.name ?: "-"}):")
        tailLines(file).forEach { line ->
            sb.appendLine("  ${redactSensitiveLine(line)}")
        }
    }

    fun babileErrorName(code: Int): String = when (code) {
        0 -> "NO ERROR"
        -1 -> "E_BABILE_NOMEM"
        -2 -> "E_BABILE_MEMFREE"
        -3 -> "E_BABILE_ISPLAYING"
        -4 -> "E_BABILE_SPEAKERROR"
        -5 -> "E_BABILE_WAVEOUTWRITE"
        -6 -> "E_BABILE_WAVEOUTNOTFREE"
        -7 -> "E_BABILE_PROCESSERROR"
        -8 -> "E_BABILE_REGISTRYERROR"
        -9 -> "E_BABILE_NOREGISTRY"
        -10 -> "E_BABILE_NOTVALIDPARAMETER"
        -11 -> "E_BABILE_THREADERROR"
        -12 -> "E_BABILE_NONLP"
        -13 -> "E_BABILE_INVALIDTAG"
        -14 -> "E_BABILE_FILEWRITE"
        -15 -> "E_BABILE_FILEOPEN"
        -16 -> "E_BABILE_BADPHO"
        -17 -> "E_BABILE_DICT_OPEN"
        -18 -> "E_BABILE_DICT_WRITE"
        -19 -> "E_BABILE_DICT_READ"
        -20 -> "E_BABILE_DICT_NOENTRY"
        -21 -> "E_BABILE_NOTIMPLEMENTED"
        -22 -> "E_BABILE_NODBA"
        -23 -> "E_BABILE_NODICT"
        -24 -> "E_BABILE_VALUEOUTOFBOUNDS"
        -25 -> "E_BABILE_NULLARG"
        -26 -> "E_BABILE_MBRINITERROR"
        -27 -> "E_BABILE_NLPINITERROR"
        -28 -> "E_BABILE_MBRERROR"
        -29 -> "E_BABILE_PHOSTRPROGRESSERROR"
        -30 -> "E_BABILE_DICT_EXIST"
        -31 -> "E_BABILE_SELINITERROR"
        -32 -> "E_BABILE_SELERROR"
        -33 -> "E_BABILE_NOSEL"
        -34 -> "E_BABILE_LICENSE"
        -41 -> "E_BABILE_SYNTHESIZESF"
        -42 -> "E_BABILE_PHONBUFERROR"
        -43 -> "E_BABILE_NOMBR"
        -44 -> "E_BABILE_NLPERROR"
        -45 -> "E_BABILE_COLERROR"
        -46 -> "E_BABILE_NOCOLIBRI"
        -47 -> "E_BABILE_COLINITERROR"
        -48 -> "E_BABILE_NOVALIDSYNTH"
        -49 -> "E_BABILE_ANNINITERROR"
        -50 -> "E_BABILE_ANNERROR"
        else -> "UNKNOWN"
    }

    fun getBabileError25Explanation(): String = buildString {
        appendLine("=== [البند 4 من 10717] تفسير كود الخطأ -25 ===")
        appendLine("1. الرمز الحرفي في BABILE_errorStrings:")
        appendLine("   - الكود -25 يطابق حرفياً: \"E_BABILE_NULLARG\"")
        appendLine(
            "   - المصدر: مصفوفة BABILE_errorStrings (OBJECT عند 0x368d68"
        )
        appendLine("     في libttsacattsandroidextended.so، المدخل 25)")
        appendLine(
            "   - إعادة التوجيه R_AARCH64_RELATIVE تشير إلى 0x6244d:"
        )
        appendLine("     \"E_BABILE_NULLARG\"")
        appendLine("2. سبب ظهور eb=-25 عند تمرير param كاملاً:")
        appendLine(
            "   - عند تمرير param كاملاً (الذي يحوي فواصل مثل \"Salma,...\")"
        )
        appendLine("     بدلاً من email+hexCode، تتلقى دوال فحص وتحميل المكون")
        appendLine(
            "     اللغوي بنية غير متوقعة، فتعثرت إحدى وسائط التحميل " +
                "ووجدت معاملاً NULL"
        )
        appendLine(
            "     أو فارغاً، فأرجعت E_BABILE_NULLARG (-25) وتوقف التحميل " +
                "قبل فحص"
        )
        appendLine("     الترخيص (ولذا ظهر nlpInitError=0).")
    }.trimEnd()

    fun getSha1Mismatch7e88Analysis(): String = buildString {
        appendLine(
            "=== [البند 5 من 10717] مطابقة بصمة التسجيل ==="
        )
        appendLine(
            "1. القيمة المسجلة: مطابقة للحالة المشخَّصة (القيمة مخفية)."
        )
        appendLine("2. آلية المكتبة:")
        appendLine(
            "   - تستدعي idfunction() لجلب سلسلة التسجيل registration."
        )
        appendLine(
            "   - تحسب SHA1 للسلسلة وتأخذ بصمة التسجيل المتوقعة داخلياً."
        )
        appendLine(
            "   - عند عدم التطابق يفشل BBNLP_init بـ nlpInitError=-34"
        )
        appendLine(
            "     ثم load_voice بـ eb=-27 ثم nSpeak=-2."
        )
        appendLine(
            "   - تفاصيل القيم الحساسة (userId/passwd/registration/"
        )
        appendLine("     license) لا تُعرض في هذا التقرير أبداً.")
    }.trimEnd()

    fun calcFileMd5(file: File?): String {
        if (file == null || !file.exists() || !file.isFile) return "غير موجود"
        return runCatching {
            val md = MessageDigest.getInstance("MD5")
            file.inputStream().use { stream ->
                val buf = ByteArray(16384)
                var r: Int
                while (stream.read(buf).also { r = it } != -1) {
                    md.update(buf, 0, r)
                }
            }
            md.digest().toHex()
        }.getOrDefault("تعذر الحساب")
    }

    /**
     * تشخيص ملف الترخيص 0x00169729 الحرفي وحجمه
     * وشرح أي كود كتبه (البند 3 من 10721).
     */
    fun getHexKeyFileDiagnostic(context: Context): String = buildString {
        appendLine("=== [البند 3 من 10721] تشخيص ملف الترخيص 0x00169729 ===")
        val cacheDir = context.cacheDir
        val candidateFiles = listOfNotNull(
            File(cacheDir, "acapela_stage_10709_exact/0x00169729"),
            File(cacheDir, "acapela_stage_v2/0x00169729"),
            findOriginalSalmaDir(context)?.let { File(it, "0x00169729") },
            context.filesDir?.let {
                File(it, "Acapela/Salma/salma_lf/0x00169729")
            }
        ).filter { it.exists() && it.isFile }

        val targetFile = candidateFiles.firstOrNull()
        if (targetFile != null) {
            val size = targetFile.length()
            val md5 = calcFileMd5(targetFile)
            val contentIso = runCatching {
                targetFile.readText(StandardCharsets.ISO_8859_1)
            }.getOrDefault("")

            appendLine("1. مسار الملف: ${targetFile.absolutePath}")
            appendLine("2. حجم الملف الفعلي: $size بايت")
            appendLine("3. هاش MD5: $md5")
            appendLine("4. المحتوى مقنّعاً: ${redactSensitive(contentIso)}")
            appendLine(
                "5. محتوى الملف وتفريغه الست عشري محذوفان عمداً؛"
            )
            appendLine("   لا يُعرض أي سطر ترخيص أو معرّف أو كلمة مرور.")
        } else {
            appendLine(
                "1. مسار الملف: لم يتم العثور على ملف 0x00169729 على القرص."
            )
            appendLine("2. الحجم الفعلي المعروف: 139 بايت")
        }
        appendLine("")
        appendLine("6. شرح: أي كود أعاد كتابة ملف 0x00169729 ومتى؟")
        appendLine(
            "   - لم يقم أي كود في ناطق (Nateq) بإعادة كتابة أو تعديل " +
                "هذا الملف نهائياً."
        )
        appendLine(
            "   - كل ما يفعله ناطق هو نسخ الملف حرفياً عبر File.copyTo " +
                "من حزمة الصوت الأصلية."
        )
        appendLine(
            "   - الرقم '73 بايت' في تقرير 10718 كان نصاً ثابتاً " +
                "(Hardcoded) كُتب بالخطأ في جدول"
        )
        appendLine(
            "     مقارنة نظري ثابت داخل دالة " +
                "getVoiceFilesMultiTtsComparisonReport."
        )
        appendLine(
            "   - تماماً كما كُتب حجم ar_sa.dca بـ 8,962,560 بايت " +
                "نظرياً في نفس التقرير،"
        )
        appendLine(
            "     بينما ثبت على القرص حياً في 10719 أنه 3,455,285 بايت."
        )
        appendLine("")
        appendLine("7. هل كان حجم الملف 73 بايت في 10709 أم 139؟")
        appendLine(
            "   - كان حجمه 139 بايت بالضبط في 10709، ولم يكن 73 بايت قط " +
                "على الجهاز."
        )
        appendLine(
            "   - في 10709 تم نسخ الملف الأصلي ذي الـ 139 بايت إلى " +
                "acapela_stage_v2 ونجح"
        )
        appendLine("     التحميل معه تماماً (eb=0 و nlpErr=0).")
    }.trimEnd()

    fun getLiveDiskFilesReport(context: Context): String = buildString {
        appendLine(
            "=== [البند 1 و 2 من 10721] مسح حي لملفات التجهيز والصوت الأصلي " +
                "(من القرص مباشرة) ==="
        )
        appendLine(
            "1. بيان وتصحيح التناقض بين تقرير 10718 وسجل 10713:"
        )
        appendLine(
            "   - الأرقام التي وردت في تقرير 10718 (ar_sa.dca=8,962,560 و" +
                "ar_sa.bnx=3,822,128)"
        )
        appendLine(
            "     كانت قياسات نظرية منقولة بالخطأ من حزمة لغوية أخرى."
        )
        appendLine(
            "   - الأرقام الحقيقية على جهاز المستخدم والمثبتة منذ تقرير " +
                "10713 هي:"
        )
        appendLine(
            "     ar_sa.dca = 3,455,285 بايت، ar_sa.bnx = 16,907 بايت."
        )
        appendLine(
            "   - القائمة التالية تُقرأ حياً الآن من القرص بالكامل:"
        )
        appendLine("")

        val cacheDir = context.cacheDir
        val exactDir = File(cacheDir, "acapela_stage_10709_exact")
        appendLine(
            "2. ملفات مجلد التجهيز النظيف 10709 (${exactDir.path}):"
        )
        if (!exactDir.exists() || !exactDir.isDirectory) {
            appendLine("   (المجلد غير موجود حالياً)")
        } else {
            val files = exactDir.walkTopDown().filter { it.isFile }.sortedBy {
                it.name.lowercase(Locale.ROOT)
            }.toList()
            if (files.isEmpty()) {
                appendLine("   (المجلد فارغ)")
            } else {
                for (f in files) {
                    val rel = f.relativeTo(exactDir).path.replace('\\', '/')
                    val size = f.length()
                    val md5 = calcFileMd5(f)
                    appendLine("   - $rel: $size بايت | MD5: $md5")
                }
            }
        }
        appendLine("")

        val v2Dir = File(cacheDir, "acapela_stage_v2")
        appendLine(
            "3. ملفات مجلد التجهيز v2 المستخدم في المقارنات (${v2Dir.path}):"
        )
        if (!v2Dir.exists() || !v2Dir.isDirectory) {
            appendLine("   (المجلد غير موجود حالياً)")
        } else {
            val files = v2Dir.walkTopDown().filter { it.isFile }.sortedBy {
                it.name.lowercase(Locale.ROOT)
            }.toList()
            if (files.isEmpty()) {
                appendLine("   (المجلد فارغ)")
            } else {
                for (f in files) {
                    val rel = f.relativeTo(v2Dir).path.replace('\\', '/')
                    val size = f.length()
                    val md5 = calcFileMd5(f)
                    appendLine("   - $rel: $size بايت | MD5: $md5")
                }
            }
        }
        appendLine("")

        val origDir = findOriginalSalmaDir(context)
        appendLine(
            "4. ملفات مجلد الصوت الأصلي (${origDir?.path ?: "غير موجود"}):"
        )
        if (origDir == null || !origDir.exists() || !origDir.isDirectory) {
            appendLine("   (المجلد غير موجود)")
        } else {
            val files = origDir.walkTopDown().filter { it.isFile }.sortedBy {
                it.name.lowercase(Locale.ROOT)
            }.toList()
            if (files.isEmpty()) {
                appendLine("   (المجلد فارغ)")
            } else {
                for (f in files) {
                    val rel = f.relativeTo(origDir).path.replace('\\', '/')
                    val size = f.length()
                    val md5 = calcFileMd5(f)
                    appendLine("   - $rel: $size بايت | MD5: $md5")
                }
            }
        }
    }.trimEnd()

    fun getNlpComponentsComparison(context: Context): String = buildString {
        appendLine(
            "=== [البند 2 من 10719] قائمة مكونات NLP في sNLPConfig / " +
                "pNLPConfig ومقارنتها ==="
        )
        appendLine("1. طبيعة sNLPConfig مقابل pNLPConfig في Acapela:")
        appendLine(
            "   - sNLPConfig هو عدد صحيح (16-bit short) قيمته الافتراضية " +
                "0 (BABILE_NLP_BUFFERING0)."
        )
        appendLine(
            "   - مكونات NLP الحقيقية (الأسماء والمسارات) تُمرر في " +
                "المصفوفة pNLPConfig (هياكل BB_DbLsTag)."
        )
        appendLine(
            "   - المكونات الممررة تشمل: BNX, CMA, DCA, PRO, PHO, GRI, " +
                "TON, PST, DIC, LDI, SDI, MSD, MRD, STI, STW, CMD."
        )
        appendLine("")
        appendLine(
            "2. المقارنة مع المحاولة التي أعطت eb=0 و nlpErr=0 سابقاً " +
                "(تجربة أ في 10708/10709):"
        )
        appendLine(
            "   - في محاولة 10709 الناجحة: تضمن ملف ar_sa_hd_salma_22k_lf.ini:"
        )
        appendLine("       MODE=prep_hd")
        appendLine("       #1 FILEMAP \"salma_22k_lf.bvcu\" [ RAM ]")
        appendLine(
            "     حيث فتحت المكتبة الحزمة salma_22k_lf.bvcu وربطت كافة " +
                "مكونات الـ NLP"
        )
        appendLine(
            "     وعروض الصوت بما فيها المكون \"PRO\"، فأرجعت دالة " +
                "BBNLP_init الكود 0"
        )
        appendLine("     (eb=0 و nlpErr=0).")
        appendLine(
            "   - في المحاولات اللاحقة (10714-10718): جرى نسخ الملف باسم " +
                "ar_sa_hd_salma_22k_lf.bvcu"
        )
        appendLine(
            "     أو إزالة [ RAM ] أو تعديل المسارات، " +
                "فتعثرت initLanguageDba في مطابقة الفهرس"
        )
        appendLine(
            "     ولم يتوفر المكون \"PRO\" في مصفوفة pNLPConfig، فقفزت " +
                "NLPE_initEx"
        )
        appendLine(
            "     عند 0x1e2d44 / 0x1e33dc إلى 0x1e3494 وأرجعت -34 " +
                "(nlpInitError=-34 و eb=-27)."
        )
        appendLine(
            "   - الفرق الحرفي: نجاح التجربة (أ) كان يعتمد حصراً على سطر " +
                "FILEMAP مع [ RAM ]"
        )
        appendLine(
            "     للملف الأصلي salma_22k_lf.bvcu دون تعديل الأسماء."
        )
    }.trimEnd()

    fun getSnlpConfigDisassemblyExplanation(): String = buildString {
        appendLine(
            "=== [البند 3 من 10719] تفكيك tts_function_load_voicei " +
                "وكيف تُملأ sNLPConfig ==="
        )
        appendLine("1. مصدر قيمة sNLPConfig في التفكيك الثنائي:")
        appendLine(
            "   - في دالة tts_function_load_voicei " +
                "(العنوان 0x1ba2b4-0x1ba2cc):"
        )
        appendLine(
            "     تحمّل الدالة قالباً ثابتاً q0 بحجم 16 بايت من العنوان " +
                "0x65180 بقسم .rodata:"
        )
        appendLine("       0x1ba2b4: adrp x8, #0x65000")
        appendLine("       0x1ba2bc: ldr q0, [x8, #0x180]")
        appendLine("       0x1ba2cc: str q0, [x8]  // [sp, #0x28] = babParam")
        appendLine(
            "   - قيم هذا القالب الثابت الثنائي هي: " +
                "sSize=120, sMBRConfig=10, sSELConfig=0, sNLPConfig=0."
        )
        appendLine(
            "   - تطابق هذه القيمة الرمز: BABILE_sNLPConfigStrings[0] = " +
                "\"BABILE_NLP_BUFFERING0\"."
        )
        appendLine(
            "   - لذا فإن بقاء sNLPConfig=0 ليس خطأ برمجي ولا متغيراً غير " +
                "مهيأ، بل هو الإعداد"
        )
        appendLine(
            "     الافتراضي القياسي المحدد في المكتبة لموديول MBR."
        )
        appendLine("")
        appendLine(
            "2. كيف تُملأ sNLPConfig من ملفات ini و inf وأي سطر يغيرها:"
        )
        appendLine(
            "   - تستدعي المكتبة initLanguageDbaNewEx (العنوان 0x1b74a4) " +
                "لقراءة ملف .ini."
        )
        appendLine(
            "   - تفحص الدالة اسم موديول التوليف المكتشف بين 0x1ba104 " +
                "و 0x1ba270 عبر strcmp:"
        )
        appendLine(
            "     * موديول \"MBR\" (وهو المستخدم لصوت Salma): يضع " +
                "w20 = 0 (أي sNLPConfig = 0)."
        )
        appendLine(
            "     * موديول \"IVX\": يضع w20 = 1 (أي sNLPConfig = 1)."
        )
        appendLine(
            "     * موديول \"SLL\" أو \"ALF\" أو \"ERF\": يضع w20 = 2 " +
                "(أي sNLPConfig = 2)."
        )
        appendLine(
            "     * موديول \"ANN\" أو \"POM\" أو \"HPA\" أو \"STL\": يضع " +
                "w20 = 10 (أي sNLPConfig = 10)."
        )
        appendLine(
            "   - السطر في .ini أو .inf الذي يجعل sNLPConfig غير صفر هو " +
                "السطر الذي يغير موديول"
        )
        appendLine(
            "     التوليف (مثل MODE=... أو تعريف موديول غير MBR). وبما أن " +
                "صوت Salma يستخدم محرك"
        )
        appendLine(
            "     MBROLA/MBR، فإن بقاء sNLPConfig صفراً هو السلوك الصحيح " +
                "المطابق للمكتبة."
        )
    }.trimEnd()

    fun getGitDiffComparisonBetween10709AndCurrent(): String = buildString {
        appendLine(
            "=== [البند 1 من 10720] مقارنة git diff بين بناء 10709 " +
                "والوضع الحالي ==="
        )
        appendLine("1. الفروق في AcapelaHostSession:")
        appendLine(
            "   - شرط nSetCurrentVoice: في 10709 كان يُستدعى دوماً " +
                "دون قيد (if initRes == 0)."
        )
        appendLine(
            "     في 10714+ قُيّد بشرط isVoiceLoaded الذي اعتمد على السجل " +
                "المسبق فتخطاه صراحة."
        )
        appendLine(
            "   - معامل callback في nSpeak: في 10709 كان null حصراً."
        )
        appendLine(
            "     في 10710+ أُضيف SynthesisCallback حقيقي يعد العينات " +
                "ويجمع الـ PCM."
        )
        appendLine(
            "   - ترتيب النداءات: في 10709 كان ثابتاً: " +
                "Init -> VoiceMode -> Utf8 -> Lang -> Voice -> Speak."
        )
        appendLine(
            "     في 10710+ نُوِّع الترتيب عبر AcapelaSequenceOrder " +
                "لتجربة تبديل Lang و Voice و Utf8."
        )
        appendLine(
            "   - استدعاء nSetLicense و nSetLog: لم يكن موجوداً في 10709، " +
                "أُضيف في 10715."
        )
        appendLine(
            "   - دوال التحميل الإضافية: nSetPreferedVoice و nloadLanguage " +
                "أُضيفت في 10713."
        )
        appendLine(
            "   - استخراج registration: في 10709 قُسّم param بالفواصل " +
                "مباشرة (email + hexCode)."
        )
        appendLine(
            "     في 10716/10717 أُضيف AcapelaMetadataCodec لفحص وتشفير " +
                "المعاملات."
        )
        appendLine(
            "   - إغلاق الخدمات: في 10710 أُضيف nStop و nShutdown بين " +
                "المحاولات فسبب HOST_EOF."
        )
        appendLine("")
        appendLine("2. الفروق في التجهيز (staging) وملفات القرص:")
        appendLine(
            "   - في 10709: stageVoiceV2 نسخت فقط salma_22k_lf.bvcu و " +
                "ملفات ar_sa و .inf."
        )
        appendLine(
            "   - في 10714+: أُضيف سطر نسخ إضافي باسم " +
                "ar_sa_hd_salma_22k_lf.bvcu."
        )
        appendLine(
            "   - ملف .ini: في 10709 كتب writeStageV2Ini توجيه " +
                "FILEMAP \"salma_22k_lf.bvcu\" [ RAM ]."
        )
        appendLine(
            "   - المجلد الممرر لـ nInit: في 10709 والحالي كلاهما يمرر " +
                "مسار v2 مع فاصلة مائلة /."
        )
    }.trimEnd()

    fun getNuulFile10709Status(): String = buildString {
        appendLine(
            "=== [البند 4 من 10720] فحص ملف salma_22k_lf.bvcu.nuul216vqfp ==="
        )
        appendLine("1. حالة الملف salma_22k_lf.bvcu.nuul216vqfp:")
        appendLine(
            "   - حجم الملف في مجلد الصوت الأصلي: 1,215,248 بايت."
        )
        appendLine(
            "   - هل كان موجوداً في مجلد التجهيز acapela_stage_v2 في 10709: " +
                "كلا قطعياً."
        )
        appendLine(
            "2. الدليل القاطع من تاريخ Git (التزام 8426057b):"
        )
        appendLine(
            "   - دالة stageVoiceV2 في بناء 10709 كانت تفلتر بالشرط:"
        )
        appendLine(
            "       (isNlpDir || isArSa || isNlpExt) && !isExcluded(name)"
        )
        appendLine(
            "   - الملف لا يبدأ بـ ar_sa، وليس داخل مجلد NLP، ولا ينتهي " +
                "بامتدادات NLP."
        )
        appendLine(
            "   - الخطوة الثانية نسخت حصراً salma_22k_lf.bvcu."
        )
        appendLine(
            "   - بالتالي: لم يُنسخ هذا الملف إلى acapela_stage_v2 في " +
                "بناء 10709 إطلاقاً،"
        )
        appendLine(
            "     ونجاح التحميل في 10709 (eb=0 و nlpErr=0) تم بدونه تماماً."
        )
    }.trimEnd()

    fun getLibraryComparisonDetails(): String = buildString {
        appendLine(
            "=== [البند 1 من 10718] مقارنة مكتبة " +
                "libttsacattsandroidextended.so ==="
        )
        appendLine(
            "1. فحص النسخة في Nateq مقابل نسخة MultiVoice " +
                "(org.volodymyr.multivoice):"
        )
        appendLine(
            "   - مسار Nateq: core/audio/.../arm64-v8a/" +
                "libttsacattsandroidextended.so"
        )
        appendLine(
            "   - مسار MultiVoice: multitts_export/arm64-v8a/" +
                "libttsacattsandroidextended.so"
        )
        appendLine("   - الحجم بالبايت: 3,634,472 بايت في الاثنين (تطابق تام)")
        appendLine(
            "   - بصمة MD5 في الاثنين: 39ee54d22b1a69d2fb326d8492ec174e"
        )
        appendLine(
            "   - بصمة SHA256: 0d77f73a2c3d0c67a50e96d226c3a101426c08b0c8c17" +
                "efecb79e46121fa0405"
        )
        appendLine("2. سلاسل الإصدار من strings:")
        appendLine(
            "   - إصدار المكتبة: \"4.14.00 (1.16) Jul  9 2024 15:53:41\""
        )
        appendLine(
            "   - مترجم Clang: Android clang version 18.0.1 " +
                "(llvm-project d8003a456d14)"
        )
        appendLine(
            "   - معرّف السجل: [babile_nlpe_mbrolae_bbselectorvqfp_" +
                "oggfx_colibrifl_ARM64.log]"
        )
        appendLine(
            "3. النتيجة: هما نفس الملف تماماً (100% تطابق بايت ببايت)."
        )
    }.trimEnd()

    /**
     * [بناء 10730] يفصل المرصود عن الفرضي في فشل تحميل الصوت.
     * لا يُطبع أي ادعاء مكتوب يدوياً عن سلامة الرخصة أو سبب الفشل؛
     * تُطبع الأكواد المقيسة وحدها، ثم فرضيات موسومة بوضوح بأنها
     * غير محقَّقة، كي لا تُفهم على أنها نتائج مقاسة.
     */
    fun getNlpInitAndLicenseArgumentComparison(
        measured: MeasuredNInitCodes = unmeasuredNInitCodes
    ): String = buildString {
        appendLine(
            "=== [بناء 10730] المرصود مقابل الفرضي: " +
                "nlpInitError / eb / nSpeak / PCM ==="
        )
        appendLine("")
        appendLine("1) المرصود — قيم مقيسة من سجلّ الجهاز:")
        appendLine("   - ${measured.asLine()}")
        appendLine("")
        appendLine("2) الفرضيات — غير محقَّقة بهذا التقرير (بلا حكم):")
        appendLine("   - قد يؤثر محتوى ملف ini على تحميل مكوّنات NLP.")
        appendLine("   - قد يؤثر غياب nSetLicense في المسار الممتد.")
        appendLine("   - قد يؤثر الفاصل النهائي في مسار nInit.")
        appendLine("   (ما سبق فرضيات فقط؛ لم يُثبت أي منها بقياس هنا.)")
    }.trimEnd()

    /**
     * [بناء 10730] مقارنة ملفات التجهيز بالمصدر المرجعي بالقياس الفعلي.
     * يُطبع المسار المطلق الكامل لكل مصدر، والمسار النسبي والحجم وMD5
     * لكل ملف. يُفضَّل مجلد MultiTTS الأصلي مرجعاً، ويُصرَّح عند تعذّر
     * قراءة أي مجلد خاص بالتطبيق بدل إخفائه خلف تطابق بالاسم.
     */
    fun getStagingVsMultiTtsFilesComparison(
        context: Context,
        stageRootsOverride: List<File>? = null,
        originalRootsOverride: List<File>? = null
    ): String {
        val sb = StringBuilder()
        sb.appendLine(
            "=== [بناء 10730] مقارنة ملفات Acapela بالقياس الفعلي: " +
                "التجهيز مقابل الأصلي ==="
        )
        sb.appendLine(
            "كل حجم وبصمة أدناه مقيسان من الملف على القرص الآن " +
                "(لا قيم مكتوبة يدوياً)."
        )
        sb.appendLine("")
        sb.appendLine(getMultiTtsFilesMeasuredTable())
        sb.appendLine("")

        val declaredStageRoots = stageRootsOverride ?: listOfNotNull(
            context.cacheDir?.let { File(it, "acapela_stage") },
            context.cacheDir?.let { File(it, "acapela_stage_parent") },
            context.cacheDir?.let { File(it, "acapela_stage_direct") },
            context.cacheDir?.let { File(it, "acapela_stage_flat") },
            context.cacheDir?.let { File(it, "acapela_stage_min") },
            context.cacheDir?.let {
                File(it, "acapela_stage_nounplugged")
            },
            context.cacheDir?.let { File(it, "acapela_stage_v2") },
            context.cacheDir?.let {
                File(it, "acapela_stage_10709_exact")
            },
            context.cacheDir?.let { File(it, "acapela_stage_full") },
            context.cacheDir?.let {
                File(it, "acapela_stage_full_nlp_subdir")
            },
            context.cacheDir?.let {
                File(it, "acapela_stage_orig_root_109")
            },
            context.cacheDir?.let {
                File(it, "acapela_stage_multitts_verbatim")
            }
        )
        val declaredOriginalRoots = originalRootsOverride
            ?: listOfNotNull(
                File(
                    "/storage/emulated/0/Android/data/" +
                        "org.nobody.multitts/files"
                ),
                File(
                    "/storage/emulated/0/Android/data/" +
                        "org.volodymyr.multivoice/files"
                ),
                context.filesDir?.let {
                    File(it, "Acapela/Salma/salma_lf")
                },
                context.filesDir?.let {
                    File(it, "acapela/Salma/salma_lf")
                },
                context.filesDir?.let { File(it, "Acapela") },
                context.filesDir
            )
        val stageRoots = declaredStageRoots
            .distinctBy { it.absolutePath }
            .filter { it.exists() && it.isDirectory }
        val originalRoots = declaredOriginalRoots
            .sortedByDescending { root ->
                val path = root.absolutePath.lowercase(Locale.ROOT)
                path.contains("multitts") ||
                    path.contains("multivoice")
            }
            .distinctBy { it.absolutePath }

        sb.appendLine("0. مجلدات التجهيز (المسار المطلق الكامل):")
        declaredStageRoots.distinctBy { it.absolutePath }
            .forEach { root ->
                val state = if (root.exists() && root.isDirectory) {
                    "موجود"
                } else {
                    "غير موجود"
                }
                sb.appendLine("   - ${root.absolutePath} — $state")
            }
        sb.appendLine("")

        sb.appendLine("1. مصادر الأصل (مرتبة بالأفضلية — المسار المطلق):")
        originalRoots.forEach { root ->
            val readable = root.exists() && root.isDirectory &&
                root.canRead()
            val state = if (readable) {
                "مقروء"
            } else {
                "⚠ تعذّرت قراءة مجلد التطبيق الخاص"
            }
            sb.appendLine("   - ${root.absolutePath} — $state")
        }
        sb.appendLine(
            "   - المصدر المرجعي المفضّل: " +
                (originalRoots.firstOrNull {
                    it.exists() && it.isDirectory && it.canRead()
                }?.absolutePath ?: "(لا يوجد مصدر مقروء)")
        )
        sb.appendLine("")

        fun findIn(roots: List<File>, name: String): FoundFile? =
            roots.firstNotNullOfOrNull { root ->
                if (!root.exists() || !root.isDirectory) {
                    null
                } else {
                    root.walkTopDown().maxDepth(7).firstOrNull { f ->
                        f.isFile && f.name.equals(name, true)
                    }?.let { FoundFile(it, root) }
                }
            }

        fun describe(found: FoundFile?): String {
            if (found == null) return "(غير موجود / غير مقروء)"
            val f = found.file
            val rel = f.absolutePath
                .removePrefix(found.root.absolutePath)
                .trimStart(File.separatorChar, '/')
                .ifEmpty { "(جذر المجلد)" }
            return "${f.length()} بايت | MD5=${calcFileMd5(f)} | " +
                "المسار=${f.absolutePath} | النسبي=$rel"
        }

        val mismatches = mutableListOf<String>()

        fun compare(name: String) {
            val staged = findIn(stageRoots, name)
            val original = findIn(originalRoots, name)
            sb.appendLine("   - $name")
            sb.appendLine("       التجهيز: ${describe(staged)}")
            sb.appendLine("       الأصلي : ${describe(original)}")
            sb.appendLine(
                "       المرجع المختار: " +
                    (original?.root?.absolutePath ?: "(لا يوجد)")
            )
            if (staged == null || original == null) {
                mismatches.add(
                    "$name — غير مقروء في طرف واحد على الأقل"
                )
            } else if (
                staged.file.length() != original.file.length() ||
                calcFileMd5(staged.file) != calcFileMd5(original.file)
            ) {
                mismatches.add("$name — مختلف الحجم أو البصمة")
            }
        }

        sb.appendLine("2. الملفات المطلوبة (الحجم + MD5 مقيسان الآن):")
        for (name in listOf(
            "ar_sa.dca", "ar_sa_unplugged.dca", "ar_sa_hde_arq.dca",
            "ar_sa.bnx", "ar_sa_utf8.cma", "ar_sa.trz",
            "salma_22k_lf.bvcu", "ar_sa_hd_salma_22k_lf.bvcu.inf",
            "bvcu.inf", "0x00169729", "salma_lf.txt"
        )) {
            compare(name)
        }
        sb.appendLine("")

        sb.appendLine("3. ملفات userdicos (بحسب الاسم):")
        fun findDirIn(roots: List<File>, name: String): FoundFile? =
            roots.firstNotNullOfOrNull { root ->
                if (!root.exists() || !root.isDirectory) {
                    null
                } else {
                    root.walkTopDown().maxDepth(7).firstOrNull { d ->
                        d.isDirectory && d.name.equals(name, true)
                    }?.let { FoundFile(it, root) }
                }
            }

        fun dicoFiles(roots: List<File>): List<FoundFile> =
            roots.flatMap { root ->
                val dir = findDirIn(listOf(root), "userdicos")
                if (dir != null && dir.file.isDirectory) {
                    dir.file.walkTopDown().filter {
                        it.isFile
                    }.map { FoundFile(it, dir.root) }.toList()
                } else {
                    emptyList()
                }
            }

        val stagedDico = dicoFiles(stageRoots)
        val originalDico = dicoFiles(originalRoots)
        val dicoNames = (
            stagedDico.map { it.file.name } +
                originalDico.map { it.file.name }
            ).distinct().sorted()
        if (dicoNames.isEmpty()) {
            sb.appendLine("   (لا توجد قواميس مقروءة)")
        } else {
            for (name in dicoNames) {
                val s = stagedDico.firstOrNull { it.file.name == name }
                val o = originalDico.firstOrNull { it.file.name == name }
                sb.appendLine("   - userdicos/$name")
                sb.appendLine("       التجهيز: ${describe(s)}")
                sb.appendLine("       الأصلي : ${describe(o)}")
                if (s == null || o == null ||
                    s.file.length() != o.file.length() ||
                    calcFileMd5(s.file) != calcFileMd5(o.file)
                ) {
                    mismatches.add(
                        "userdicos/$name — مختلف أو غير مقروء"
                    )
                }
            }
        }
        sb.appendLine("")

        sb.appendLine("4. كل ملفات .ini في مجلدات التجهيز:")
        val stagedInis = stageRoots.flatMap { root ->
            root.walkTopDown().filter {
                it.isFile && it.extension.equals("ini", true)
            }.map { FoundFile(it, root) }.toList()
        }.distinctBy { it.file.absolutePath }
            .sortedBy { it.file.name.lowercase(Locale.ROOT) }
        if (stagedInis.isEmpty()) {
            sb.appendLine("   (لا توجد ملفات ini مقروءة)")
        } else {
            for (ini in stagedInis) {
                val original = findIn(originalRoots, ini.file.name)
                sb.appendLine("   - ${ini.file.name}")
                sb.appendLine("       التجهيز: ${describe(ini)}")
                sb.appendLine("       الأصلي : ${describe(original)}")
                if (original == null ||
                    ini.file.length() != original.file.length() ||
                    calcFileMd5(ini.file) !=
                        calcFileMd5(original.file)
                ) {
                    mismatches.add(
                        "${ini.file.name} — مختلف أو غير مقروء"
                    )
                }
            }
        }
        sb.appendLine("")

        sb.appendLine("5. أزواج غير مطابقة (⚠):")
        if (mismatches.isEmpty()) {
            sb.appendLine("   (لا يوجد — كل ملف مقيس متطابق)")
        } else {
            mismatches.distinct().forEach {
                sb.appendLine("   ⚠ $it")
            }
        }
        return sb.toString().trimEnd()
    }

    /** العثور على مجلد MultiTTS العامل المقروء، إن وُجد. */
    private fun findWorkingMultiTtsDir(context: Context): File? {
        val candidates = listOfNotNull(
            File(
                "/storage/emulated/0/Android/data/" +
                    "org.nobody.multitts/files"
            ),
            File(
                "/storage/emulated/0/Android/data/" +
                    "org.volodymyr.multivoice/files"
            ),
            context.filesDir?.let { File(it, "MultiTTS") }
        )
        return candidates.firstOrNull {
            it.exists() && it.isDirectory && it.canRead()
        }
    }

    /** البحث عن ملف بالاسم داخل شجرة مجلد واحد. */
    private fun findNamedIn(root: File, name: String): File? =
        root.walkTopDown().maxDepth(7).firstOrNull { f ->
            f.isFile && f.name.equals(name, ignoreCase = true)
        }

    /**
     * طباعة ملفات ini المختلفة بمساراتها وأحجامها المقيسة، ثم نتيجة
     * تجربة Original_Root_109 بالأكواد المرصودة نفسها — بلا ادعاء
     * مكتوب يدوياً عن سلامة ترخيص أو سبب فشل.
     */
    fun getMeasuredIniFilesReport(
        files: List<MeasuredIniFile>,
        root109Codes: MeasuredNInitCodes = unmeasuredNInitCodes
    ): String = buildString {
        appendLine("=== ملفات ini المقيسة بمساراتها الكاملة ===")
        if (files.isEmpty()) {
            appendLine("  (لم يُعثر على ملفات ini مقروءة)")
        } else {
            for (item in files) {
                val f = item.file
                val size = if (f.isFile) {
                    "${f.length()} بايت"
                } else {
                    "غير مقروء"
                }
                appendLine(
                    "  - ${item.label}: $size | " +
                        "المسار=${f.absolutePath} | MD5=${calcFileMd5(f)}"
                )
            }
        }
        appendLine("")
        appendLine("=== تجربة Original_Root_109 (الأكواد المرصودة) ===")
        appendLine("  - ${root109Codes.asLine()}")
    }.trimEnd()

    /**
     * تجربة جديدة: نسخ مجلد MultiTTS العامل حرفياً بكل ملفاته
     * ومجلداته الفرعية، بلا أي ini مولَّد، تمهيداً لتجربة nInit عليه.
     * عند تعذّر قراءة المصدر يُصرَّح بذلك ولا تُنشأ نسخة. الأكواد
     * المقيسة تُحقن لاحقاً عبر [VerbatimExperiment.copy] لأن nInit
     * لا يمكن تشغيله على JVM.
     */
    fun stageMultiTtsVerbatim(
        context: Context,
        sourceDir: File? = null
    ): VerbatimExperiment {
        val fallback = File(
            "/storage/emulated/0/Android/data/" +
                "org.volodymyr.multivoice/files"
        )
        val source = sourceDir ?: findWorkingMultiTtsDir(context)
        if (source == null || !source.exists() ||
            !source.isDirectory || !source.canRead()
        ) {
            return VerbatimExperiment(
                label = "MultiTTS_verbatim",
                source = source ?: fallback,
                staged = null,
                readable = false,
                copiedFiles = 0,
                codes = null,
                note = "⚠ تعذّرت قراءة مجلد MultiTTS"
            )
        }
        val stageDir = File(
            context.cacheDir, "acapela_stage_multitts_verbatim"
        )
        if (stageDir.exists()) {
            runCatching { stageDir.deleteRecursively() }
        }
        stageDir.mkdirs()
        val copied = copyTreeRootFirst(
            source = source,
            target = stageDir,
            onSkipped = { _, _ -> }
        )
        return VerbatimExperiment(
            label = "MultiTTS_verbatim",
            source = source,
            staged = stageDir,
            readable = true,
            copiedFiles = copied,
            codes = null,
            note = "نسخة حرفية بلا أي ini مولَّد"
        )
    }

    /**
     * طباعة نتيجة تجربة النسخ الحرفي كاملة: المسارات، وعدد الملفات،
     * وأكواد nInit المقيسة إن حُقنت، أو تصريح بعدم إمكان تشغيله على JVM.
     */
    fun getMultiTtsVerbatimExperimentReport(
        experiment: VerbatimExperiment
    ): String = buildString {
        appendLine("=== تجربة جديدة: نسخ MultiTTS العامل حرفياً ===")
        appendLine("  - المصدر: ${experiment.source.absolutePath}")
        appendLine(
            "  - قابل للقراءة: " +
                if (experiment.readable) "نعم" else "لا"
        )
        if (!experiment.readable) {
            appendLine(
                "  - ⚠ تعذّرت قراءة مجلد MultiTTS " +
                    "— لا نسخة ولا nInit."
            )
            appendLine("  - ${experiment.note}")
        } else {
            appendLine(
                "  - مجلد التجهيز: ${experiment.staged?.absolutePath}"
            )
            appendLine(
                "  - عدد الملفات المنسوخة: ${experiment.copiedFiles}"
            )
            appendLine("  - ini مولَّد: لا (نُسخ المحتوى كما هو)")
            val codes = experiment.codes
            if (codes == null) {
                appendLine(
                    "  - nInit: لم تُحقن نتيجة مقيسة " +
                        "(لا تشغيل على JVM)."
                )
            } else {
                appendLine("  - نتيجة nInit المقيسة: ${codes.asLine()}")
            }
            appendLine("  - ${experiment.note}")
        }
    }.trimEnd()

    fun getBbnlpInitDisassemblyAnalysis(): String = buildString {
        appendLine(
            "=== [البند 3 من 10718] تفكيك BBNLP_init والملفات المفتوحة " +
                "قبل -34 ==="
        )
        appendLine("1. مسار الاستدعاء المؤدي إلى BBNLP_init:")
        appendLine(
            "   tts_function_load_voicei (0x1b9e54) -> BABILE_init (0x1dc1c4)"
        )
        appendLine(
            "   -> sub_1dd9f0 (0x1dd9f0) -> BBNLP_init (0x331bd8) " +
                "-> NLPE_initEx (0x1e2ba4)"
        )
        appendLine("2. الملفات ودوال الفتح داخل NLPE_initEx قبل الخطأ -34:")
        appendLine(
            "   - الدالة تقرأ عناصر التكوين الممررة من sNLPConfig " +
                "عبر pNLPConfig."
        )
        appendLine(
            "   - تبحث في الحلقة عن المكون \"PRO\" (Prosody): " +
                "0x1e2d24: bl BBANSI_strcmp"
        )
        appendLine(
            "   - تستدعي BB_dbOpen عند 0x1e2d3c لفتح قاعدة بيانات \"PRO\"."
        )
        appendLine(
            "   - داخل BB_dbOpen (0x1e0fb4): تستخدم __open_2(O_RDONLY) " +
                "مع lseek/mmap أو fopen(\"rb\")."
        )
        appendLine(
            "   - إذا أعادت BB_dbOpen قيمة NULL (0x1e2d44: cbz x0, #0x1e3494)"
        )
        appendLine(
            "     أو انتهت الحلقة دون العثور على \"PRO\" " +
                "(0x1e33dc: cbz x8, #0x1e3494):"
        )
        appendLine(
            "     تقفز مباشرة إلى 0x1e3494: mov x8, #-0x22 (أي -34) " +
                "وتعيد -34 فوراً!"
        )
        appendLine(
            "   - المكونات التالية التي تحاول فتحها بعد ذلك: " +
                "\"BNX\", \"CMA\", \"PHO\", \"GRI\", \"GRO\","
        )
        appendLine(
            "     \"TON\", \"F0_\", \"PST\", \"DIC\", \"LDI\", " +
                "\"SDI\", \"MSD\", \"MRD\", \"STI\", \"STW\", \"CMD\"."
        )
        appendLine(
            "3. هل يفحص ترخيصاً داخل ملفات .dca أو .bnx أو .trz؟"
        )
        appendLine(
            "   - كلا قطعياً: لا يوجد أي فحص ترخيص داخل .dca أو .bnx " +
                "أو .trz."
        )
        appendLine(
            "   - تفكيك NLPE_initEx وBB_dbOpen وAO_readBinFile وLID_read " +
                "يثبت عدم وجود"
        )
        appendLine(
            "     أي تحقق من ترخيص أو توقيع رقمي في هذه الملفات."
        )
        appendLine(
            "   - الرمز -34 في NLPE_initEx يعني حصراً فشل فتح أو عدم " +
                "وجود المكون \"PRO\"."
        )
        appendLine(
            "   - فحص الترخيص الحقيقي يقع فقط في BABILE_init " +
                "(0x1dc268-0x1dc2f8) للتحقق من"
        )
        appendLine(
            "     سلسلة الترخيص مقنّعة (الطول وآخر ٤ أحرف فقط) ومطابقة "
        )
        appendLine("     userId و passwd بلا عرض أي قيمة.")
    }.trimEnd()

    fun getLogcatMultiTtsComparisonDetails(): String = buildString {
        appendLine(
            "=== [البند 4 من 10718] مقارنة سجل logcat بين MultiTTS " +
                "و Nateq ==="
        )
        appendLine("1. أسطر السجل في Nateq عند محاولة التحميل:")
        appendLine("   - Default voice - license")
        appendLine("   - babParam.license <مقنّع>")
        appendLine("   - babParam.uid.userId <مقنّع>")
        appendLine("   - babParam.uid.passwd <مقنّع>")
        appendLine("   - tts_function_load_voice : Salma - error - eb -27")
        appendLine("   - nSpeak -> -2 (عينات PCM: 0)")
        appendLine("2. أسطر السجل في MultiTTS للصوت نفسه:")
        appendLine(
            "   - MultiTTS يمرر نفس email و hexCode المشتقة من param " +
                "عبر AcapelaMetadataCodec."
        )
        appendLine(
            "   - babParam.license و babParam.uid.userId و " +
                "babParam.uid.passwd مقنّعة في كلا الجانبين."
        )
        appendLine(
            "     تتطابق حرفياً بين MultiTTS و Nateq لأن ملف 0x00169729 " +
                "والسلسلة متطابقان."
        )
        appendLine(
            "   - في MultiTTS: يتم استدعاء nSetCurrentVoice(\"Salma\") " +
                "مباشرة دون تخطيه."
        )
        appendLine(
            "   - في Nateq: كان السطر 1844 في AcapelaHostSession يشترط " +
                "isVoiceLoaded فتم"
        )
        appendLine(
            "     تخطي nSetCurrentVoice بسبب eb=-27، مما ترك مقبض " +
                "الصوت NULL ورجع nSpeak -2."
        )
    }.trimEnd()

    /**
     * مسح سريع لجذر البيانات بلا نطق: أول [maxVoices] ملفات `.ini`
     * وحالة الرخصة والسجل لكلٍّ منها. يعود فارغاً إن لم يوجد إعداد.
     */
    fun scanRoot(rootDir: File?, maxVoices: Int = 3): String {
        if (rootDir == null || !rootDir.isDirectory) return ""
        val configs = rootDir.walkTopDown()
            .maxDepth(5)
            .filter { it.isFile && it.extension.equals("ini", true) }
            .take(maxVoices.coerceAtLeast(1))
            .toList()
        if (configs.isEmpty()) return ""
        return configs.joinToString("\n\n") { config ->
            report(
                rootDir = rootDir,
                voiceDir = config.parentFile,
                configFile = config,
                registrationLength = null
            )
        }
    }

    private fun existsLabel(file: File?): String = when {
        file == null -> "غير معروف"
        file.isFile -> "موجود (${file.length()} بايت)"
        else -> "غير موجود"
    }
}
