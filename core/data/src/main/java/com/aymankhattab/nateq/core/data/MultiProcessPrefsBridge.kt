package com.aymankhattab.nateq.core.data

import android.content.Context
import android.util.Xml
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import org.xmlpull.v1.XmlPullParser

/**
 * جسر ملف الإعدادات المشترك بين العمليتين (main و :tts).
 *
 * SharedPreferences يحتفظ بكاش في الذاكرة لكل عملية، ولا توجد "إعادة فتح"
 * داخل نفس العملية، ولا يُعتمد MODE_MULTI_PROCESS المكروه (API 23+). لذا
 * تُعالَج حداثة بيانات العملية الأخرى بقراءة ملف القرص الفعلي صراحةً عبر
 * هذا الجسر — منطق الهضم (الاختيار/الترحيل) يبقى في [SettingsRepository].
 *
 * البناء بقاعدة بيانات التطبيق (File) يجعل الجسر قابلاً للاختبار دون
 * Robolectric بالنسبة لقراءة/هضم الملف، مع تبسيط مخزن الإعدادات العملاق.
 */
class MultiProcessPrefsBridge(private val appDataDir: File) {

    /**
     * خطاف اختباري: يُبلَّغ عند قراءة `.bak` بحالة القفل المشترك وقتها.
     * يستقبل `true` فقط حين يكون قفل الملف قد حصل بنجاح.
     */
    @androidx.annotation.VisibleForTesting
    @Volatile
    var backupReadObserverForTesting: ((Boolean) -> Unit)? = null

    @Volatile
    private var sharedLockHeldForTesting = false

    /** بناء من سياق التطبيق (dataDir). */
    constructor(context: Context) :
        this(File(context.applicationInfo.dataDir))

    /** مسار ملف تفضيلات مسجَّل بالاسم (تحت مجلد shared_prefs). */
    fun fileFor(name: String): File =
        File(appDataDir, "shared_prefs/$name.xml")

    /** آخر زمن تعديل لملفٍ مسجَّل — حارس كشف الكتابة من العملية الأخرى. */
    fun lastModified(name: String): Long =
        runCatching { fileFor(name).lastModified() }.getOrDefault(0L)

    /** حجم ملفٍ مسجَّل بالبايت — حارسٌ مكمّل لكشف التغيير: الزمنُ وحده
     *  (بدقة ثانيةٍ على بعض الأنظمة) لا يلتقط كتابتين متتاليتين في نفس
     *  الثانية، والطول يلتقط التغيّر حتى لو تطابق التوقيتان. */
    fun length(name: String): Long =
        runCatching { fileFor(name).length() }.getOrDefault(0L)

    /** هل تغيّر الملف عن حالةٍ محفوظةٍ سابقة؟ يُقارن الزمنَ والطولَ معاً:
     *  أيُّ تغيُّرٍ في أحدهما يعني كتابةً من العملية الأخرى — حتى لو وقعت
     *  كتابتان في نفس الثانية وبقي الزمن مطابقاً. */
    fun isChanged(
        name: String,
        previous: Long,
        previousLength: Long
    ): Boolean =
        lastModified(name) != previous || length(name) != previousLength

    /**
     * يقرأ ملف تفضيلات XML بتنسيق SharedPreferences ويعيد خريطته القيمية.
     * صيغة الملف موثقة داخل AOSP (SharedPreferencesImpl.fromXml) وثابتة
     * لسنوات — المخزن الوحيد لهذا المشروع: map من int/boolean/float/string
     * و string-set/string.
     */
    fun parse(name: String): Map<String, Any?> {
        val file = fileFor(name)
        // قفل ملف مشترك بين العملية الرئيسية و:tts: القراءة يحمي من
        // هضم ملفٍ كُتب جزئياً (SharedPreferences.apply يكتب عبر إعادة
        // تسمية، لكن النسخ الاحتياطي والكتابات اليدوية لا تضمن ذلك).
        // إن لم يدعم النظام القفل نقرأ بلا قفل ولا نُسقط الإعدادات.
        val lockFile = File(file.parentFile, "${file.name}.lock")
        val channel = runCatching {
            lockFile.parentFile?.mkdirs()
            RandomAccessFile(lockFile, "rw").channel
        }.getOrNull()
        val lock = channel?.let { runCatching { it.lock() }.getOrNull() }
        sharedLockHeldForTesting = lock != null
        return try {
            parseWithFallback(file)
        } finally {
            runCatching { lock?.release() }
            runCatching { channel?.close() }
            sharedLockHeldForTesting = false
        }
    }

    /**
     * يقرأ الملف الرئيسي؛ `.bak` يُقرأ فقط عند تلف XML (لا عند غياب
     * الملف). الغياب حالة طبيعية في أول تشغيل ولا يعني تلفاً، وإسقاط
     * ملفٍ سليم لصالح نسخة قديمة كان يُعيد إعدادات عتيقة صامتةً.
     */
    private fun parseWithFallback(file: File): Map<String, Any?> {
        if (!file.exists() || !file.isFile) return emptyMap()
        if (!looksLikePrefsXml(file)) {
            return parseBackupOrEmpty(file)
        }
        val primary = runCatching {
            FileInputStream(file).use { parseFrom(it) }
        }
        if (primary.isSuccess) return primary.getOrNull() ?: emptyMap()
        return parseBackupOrEmpty(file)
    }

    /** هل الملف يحمل جذر `<map>` الذي تكتبه SharedPreferences؟ */
    private fun looksLikePrefsXml(file: File): Boolean = runCatching {
        file.useLines { lines -> lines.any { it.contains("<map") } }
    }.getOrDefault(false)

    private fun parseBackupOrEmpty(file: File): Map<String, Any?> {
        val bak = File(file.parentFile, "${file.name}.bak")
        if (!bak.exists() || !bak.isFile) return emptyMap()
        backupReadObserverForTesting?.invoke(sharedLockHeldForTesting)
        return runCatching {
            FileInputStream(bak).use { parseFrom(it) }
        }.getOrDefault(emptyMap())
    }

    /** يقرأ خريطة التفضيلات من تدفق XML مفتوح — داخل [use] ليُغلق التدفق
     *  حتماً عند الخروج (نجاحاً أو فشلاً) فلا تتسرب واصفات الملفات مع كل
     *  `reload()` في خدمة :tts (تراكمها كان يبلغ «Too many open files»). */
    private fun parseFrom(input: FileInputStream): Map<String, Any?> {
        val parser = Xml.newPullParser()
        parser.setInput(input, "utf-8")
        var type = parser.eventType
        val map = LinkedHashMap<String, Any?>()
        // حالة عنصر <set>/<string-set> النشط (مجموعة نصوص): الاسم وجمع القيم
        // حتى وسم الإغلاق المقابل. AOSP يكتب مجموعات النصوص بوسم
        // <string-set> لا <set> — كان الجسر يُسقطها صامتاً فتُفقد قوائم
        // البطارية وفحوصات الجهاز في عملية :tts (بند 5.2).
        var setKey: String? = null
        var setValues: java.util.HashSet<String>? = null
        while (type != XmlPullParser.END_DOCUMENT) {
            if (type == XmlPullParser.START_TAG) {
                val tag = parser.name
                val key = parser.getAttributeValue(null, "name")
                when (tag) {
                    // الجذر فقط: بلا قيم مباشرة.
                    "map" -> {}
                    // عنصر مجموعة نصوص: قيمُه وسم <string> متتالٍ بلا name.
                    "set", "string-set" -> {
                        setKey = key
                        setValues = java.util.HashSet()
                    }
                    // وسم نصي: إن كنا داخل مجموعة يلتحق بها، وإلا قيمة مستقلة.
                    "string" -> if (setValues != null) {
                        setValues.add(parser.nextText())
                    } else if (key != null) {
                        map[key] = parser.nextText()
                    }
                    else -> if (key != null) {
                        val raw = parser.getAttributeValue(null, "value")
                        map[key] = parseScalar(tag, raw)
                    }
                }
            } else if (type == XmlPullParser.END_TAG &&
                (parser.name == "set" || parser.name == "string-set") &&
                setKey != null && setValues != null
            ) {
                map[setKey] = setValues
                setKey = null
                setValues = null
            }
            type = parser.next()
        }
        return map
    }

    /** يحوّل قيمة نصية لوسم عددي/منطقي؛ أي فشل يُرجع null ليُتخطّى
     *  الدخلُ غير الصالح في استيراد الإعدادات ولا يُحفظ كنصٍّ خامٍ
     *  مكسّر النوع (بند 5.2). */
    private fun parseScalar(tag: String, value: String?): Any? = try {
        when (tag) {
            "int" -> value?.toInt()
            "long" -> value?.toLong()
            "float" -> value?.toFloat()
            "boolean" -> value?.toBoolean()
            "string" -> value
            else -> value
        }
    } catch (_: Throwable) {
        null
    }
}