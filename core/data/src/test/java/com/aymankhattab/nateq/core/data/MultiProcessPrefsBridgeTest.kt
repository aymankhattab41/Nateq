package com.aymankhattab.nateq.core.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * اختبار جسر القراءة عبر العمليات: يكتب عبر SharedPreferences الفعلية ثم
 * يقرأ ملف القرص عبر [MultiProcessPrefsBridge] ويطابق القيم (بما فيها
 * مجموعات النصوص string-set) ويغطي حارس تغيّر التوقيت.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class MultiProcessPrefsBridgeTest {

    private val context: Context =
        ApplicationProvider.getApplicationContext()

    @Test
    fun parse_readsRealPrefsFileValues() {
        writeSamplePrefs()

        val bridge = MultiProcessPrefsBridge(context)
        val parsed = bridge.parse("bridge_test_settings")

        assertEquals(true, parsed["a_bool"])
        assertEquals(42, parsed["an_int"])
        assertEquals("hello", parsed["a_string"])
        assertEquals(1.5f, parsed["a_float"])
        assertEquals(1_234_567_890L, parsed["a_long"])
        @Suppress("UNCHECKED_CAST")
        val set = parsed["a_set"] as? Set<String>
        assertEquals(setOf("x", "y"), set)
    }

    @Test
    fun lastModified_tracksFileChanges() {
        val bridge = MultiProcessPrefsBridge(context)
        val before = bridge.lastModified("bridge_touch_test")
        writeTouchPrefs()
        // الكتابة الفعلية ترفع زمن التعديل فوق الصفر (ملفٌ جديد).
        assertTrue(bridge.lastModified("bridge_touch_test") > before)
        // بعد القراءة لا يتغير التوقيت ما لم يُكتب الملف من جديد.
        val seenStamp = bridge.lastModified("bridge_touch_test") to
            bridge.length("bridge_touch_test")
        assertFalse(
            bridge.isChanged(
                "bridge_touch_test",
                seenStamp.first, seenStamp.second
            )
        )
    }

    @Test
    fun isChanged_detectsSizeChangeWithinSameSecond() {
        val name = "bridge_length_test"
        val file = java.io.File(
            context.applicationInfo.dataDir,
            "shared_prefs/$name.xml"
        )
        file.parentFile?.mkdirs()
        file.writeText("short")
        val bridge = MultiProcessPrefsBridge(context)
        val beforeLast = bridge.lastModified(name)
        val beforeLen = bridge.length(name)
        file.writeText("longer content")
        assertTrue(
            "الطول المتغير يكشف التغيير حتى مع mtime متطابق",
            bridge.isChanged(name, beforeLast, beforeLen)
        )
    }

    @Test
    fun parse_readsRawStringSetTag() {
        // **بند 5.2:** AOSP يكتب مجموعات النصوص بوسم <string-set> لا <set>
        // (إزاحةً من SharedPreferences الفعلية على الجهاز) — كان الجسر
        // يهضم <set> فقط ويُسقط <string-set> صامتاً فتُفقد قوائم البطارية
        // وفحوصات الجهاز في عملية :tts. نكتب الملف يدوياً بالوسم الفعلي
        // الذي ينتجه النظام ونتأكد من قراءته.
        val name = "bridge_stringset_test"
        val file = java.io.File(
            context.applicationInfo.dataDir,
            "shared_prefs/$name.xml"
        )
        file.parentFile?.mkdirs()
        file.writeText(
            "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n" +
                "<map>\n" +
                "    <string-set name=\"battery_announcement_levels\">\n" +
                "        <string>20</string>\n" +
                "        <string>50</string>\n" +
                "    </string-set>\n" +
                "    <string-set name=\"device_health_items\">\n" +
                "        <string>battery</string>\n" +
                "        <string>storage</string>\n" +
                "    </string-set>\n" +
                "    <int name=\"an_int\" value=\"42\" />\n" +
                "</map>"
        )
        try {
            val bridge = MultiProcessPrefsBridge(context)
            val parsed = bridge.parse(name)
            @Suppress("UNCHECKED_CAST")
            val levels = parsed["battery_announcement_levels"] as? Set<String>
            assertEquals(setOf("20", "50"), levels)
            @Suppress("UNCHECKED_CAST")
            val items = parsed["device_health_items"] as? Set<String>
            assertEquals(setOf("battery", "storage"), items)
            assertEquals(42, parsed["an_int"])
        } finally {
            file.delete()
        }
    }

    @Test
    fun parse_corruptScalarValues_parsedAsNull() {
        // **بند 5.2:** قيمةٌ عدديّة فاسدة (تالفة/غير numeric) في ملف XML
        // كانت تُمرَّر كنصٍّ خام فيُكسر نوع المفتاح في SharedPreferences؛
        // الآن parseScalar يُرجع null فيُتخطّاها استيراد الإعدادات ولا
        // تُحفظ.
        val name = "bridge_corrupt_test"
        val file = java.io.File(
            context.applicationInfo.dataDir,
            "shared_prefs/$name.xml"
        )
        file.parentFile?.mkdirs()
        file.writeText(
            "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n" +
                "<map>\n" +
                "    <int name=\"bad_int\" value=\"not-a-number\" />\n" +
                "    <long name=\"bad_long\" value=\"12e9x\" />\n" +
                "    <float name=\"bad_float\" value=\"1..5\" />\n" +
                "    <boolean name=\"bad_bool\" />\n" +
                "    <int name=\"good_int\" value=\"42\" />\n" +
                "</map>"
        )
        try {
            val bridge = MultiProcessPrefsBridge(context)
            val parsed = bridge.parse(name)
            assertNull("int فاسد لا يُحفظ", parsed["bad_int"])
            assertNull("long فاسد لا يُحفظ", parsed["bad_long"])
            assertNull("float فاسد لا يُحفظ", parsed["bad_float"])
            assertNull("boolean فاسد لا يُحفظ", parsed["bad_bool"])
            assertEquals(42, parsed["good_int"])
        } finally {
            file.delete()
        }
    }

    @Test
    fun parse_readsBackupOnlyWhenPrimaryXmlIsCorrupt() {
        // بند 5.3: `.bak` كان يُقرأ عند غياب الملف الرئيسي (حالة طبيعية)
        // فتُعاد إعدادات عتيقة صامتةً. الآن يُقرأ عند تلف XML فقط.
        val name = "bridge_bak_recovery_test"
        val file = java.io.File(
            context.applicationInfo.dataDir,
            "shared_prefs/$name.xml"
        )
        val bak = java.io.File(
            context.applicationInfo.dataDir,
            "shared_prefs/$name.xml.bak"
        )
        file.parentFile?.mkdirs()
        val healthy = "<map><int name=\"origin\" value=\"7\" /></map>"
        val backup = "<map><int name=\"origin\" value=\"9\" /></map>"
        try {
            bak.writeText(backup)
            file.writeText(healthy)
            val bridge = MultiProcessPrefsBridge(context)
            assertEquals(7, bridge.parse(name)["origin"])
            file.writeText("not xml at all")
            assertEquals(9, bridge.parse(name)["origin"])
        } finally {
            file.delete()
            bak.delete()
        }
    }

    @Test
    fun parse_missingPrimaryIgnoresStaleBackup() {
        val name = "bridge_missing_primary_test"
        val bak = java.io.File(
            context.applicationInfo.dataDir,
            "shared_prefs/$name.xml.bak"
        )
        bak.parentFile?.mkdirs()
        try {
            bak.writeText(
                "<map><int name=\"stale\" value=\"1\" /></map>"
            )
            val parsed = MultiProcessPrefsBridge(context)
                .parse(name)
            assertTrue("غياب الملف ليس تلفاً", parsed.isEmpty())
        } finally {
            bak.delete()
        }
    }

    @Test
    fun parse_backupIsReadOnlyOnCorruptXml_andUnderSharedLock() {
        // حارس بند `.bak`: الغياب حالة طبيعية فلا يُقرأ الاحتياطي، والتلف
        // وحده يسمح بقراءته — وتلك القراءة يجب أن تتم تحت القفل المشترك.
        val name = "bridge_bak_lock_guard_test"
        val file = java.io.File(
            context.applicationInfo.dataDir,
            "shared_prefs/$name.xml"
        )
        val bak = java.io.File(
            context.applicationInfo.dataDir,
            "shared_prefs/$name.xml.bak"
        )
        file.parentFile?.mkdirs()
        val bridge = MultiProcessPrefsBridge(context)
        val reads = java.util.concurrent.atomic.AtomicInteger(0)
        val held = java.util.concurrent.atomic.AtomicBoolean(false)
        bridge.backupReadObserverForTesting = { lockHeld ->
            reads.incrementAndGet()
            held.set(lockHeld)
        }
        try {
            bak.writeText(
                "<map><int name=\"origin\" value=\"9\" /></map>"
            )
            // الملف الأساسي غائب: لا قراءة `.bak` إطلاقاً.
            assertTrue(bridge.parse(name).isEmpty())
            assertEquals(0, reads.get())

            // ملف سليم: `.bak` موجود لكن لا يُقرأ أيضاً.
            file.writeText("<map><int name=\"origin\" value=\"7\" /></map>")
            assertEquals(7, bridge.parse(name)["origin"])
            assertEquals(0, reads.get())

            // XML تالف: تُقرأ النسخة الاحتياطية تحت القفل المشترك.
            file.writeText("not xml at all")
            assertEquals(9, bridge.parse(name)["origin"])
            assertEquals(1, reads.get())
            assertTrue(
                "قراءة `.bak` يجب أن تكون تحت القفل المشترك",
                held.get()
            )
        } finally {
            bridge.backupReadObserverForTesting = null
            file.delete()
            bak.delete()
        }
    }

    private fun writeSamplePrefs() {
        context.getSharedPreferences("bridge_test_settings", 0).edit()
            .putBoolean("a_bool", true)
            .putInt("an_int", 42)
            .putString("a_string", "hello")
            .putFloat("a_float", 1.5f)
            .putLong("a_long", 1_234_567_890L)
            .putStringSet("a_set", setOf("x", "y"))
            .commit()
    }

    private fun writeTouchPrefs() {
        context.getSharedPreferences("bridge_touch_test", 0).edit()
            .putInt("v", 7)
            .commit()
    }
}