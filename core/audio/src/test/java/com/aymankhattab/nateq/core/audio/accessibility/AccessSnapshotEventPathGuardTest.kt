package com.aymankhattab.nateq.core.audio.accessibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * حارس البند 12: مسار الحدث لا يقرأ الإعدادات.
 *
 * يفشل إن ظهر أي استدعاء [com.aymankhattab.nateq.core.data.SettingsRepository]
 * أو استعلام ContentProvider داخل جسم [NateqAccessibilityService
 * .onAccessibilityEvent]. الكسر الذي يحرسه: عودة قراءة SharedPreferences
 * لكل حدث واجهة.
 */
class AccessSnapshotEventPathGuardTest {

    private val sourcePath =
        "core/audio/src/main/java/com/aymankhattab/nateq/core/audio/" +
            "accessibility/NateqAccessibilityService.kt"

    @Test
    fun onAccessibilityEvent_containsNoSettingsOrProviderRead() {
        val text = sourceFile().readText(Charsets.UTF_8)
        val body = functionBody(text, "override fun onAccessibilityEvent(")
        assertTrue("لم يُعثر على جسم onAccessibilityEvent", body.isNotEmpty())
        assertTrue(
            "قراءة إعدادات داخل onAccessibilityEvent ممنوعة (البند 12):\n" +
                "SettingsRepository",
            "SettingsRepository" !in body
        )
        assertTrue(
            "استعلام ContentProvider داخل onAccessibilityEvent ممنوع:\n" +
                "contentResolver",
            "contentResolver" !in body
        )
        assertTrue(
            "onAccessibilityEvent يجب أن يقرأ من لقطة الذاكرة",
            "AccessSnapshotStore.current" in body
        )
        assertTrue(
            "لا تحميل متأخر للقطة داخل مسار الحدث (currentOrLoad):\n" +
                "اللقطة تُبنى في onServiceConnected فقط",
            "AccessSnapshotStore.currentOrLoad" !in body
        )
    }

    @Test
    fun chatLiveReader_containsNoSettingsRead() {
        val path = "core/audio/src/main/java/com/aymankhattab/nateq/core/" +
            "audio/accessibility/ChatLiveReader.kt"
        val file = File(projectRoot(), path)
        assertTrue("ملف المصدر مفقود: ${file.absolutePath}", file.isFile)
        val text = file.readText(Charsets.UTF_8)
        assertTrue(
            "ChatLiveReader يُستدعى من مسار الحدث ولا يقرأ الإعدادات",
            "SettingsRepository" !in text
        )
        assertTrue(
            "ChatLiveReader يجب أن يأخذ اللقطة صراحةً",
            "snapshot: AccessSnapshot" in text
        )
    }

    @Test
    fun snapshotLoadsOnServiceConnectedAndOnPreferenceChange() {
        val text = sourceFile().readText(Charsets.UTF_8)
        val connected = functionBody(text, "override fun onServiceConnected(")
        assertTrue(
            "اللقطة تُبنى مرة واحدة عند الاتصال",
            "AccessSnapshotStore.load(this)" in connected
        )
        val observer = text.substringAfter(
            "private fun registerBindingsObserver("
        ).substringBefore("private fun applyAccessibilityButton(")
        assertTrue(
            "اللقطة تُحدَّث عند تغيّر التفضيلات فقط",
            "AccessSnapshotStore.load(" in observer
        )
    }

    private fun functionBody(text: String, signature: String): String {
        val start = text.indexOf(signature)
        if (start < 0) return ""
        val end = text.indexOf("\n    override fun ", start + 1)
            .let { if (it < 0) text.length else it }
        return text.substring(start, end)
    }

    private fun sourceFile(): File {
        val root = projectRoot()
        val file = File(root, sourcePath)
        assertTrue("ملف المصدر مفقود: ${file.absolutePath}", file.isFile)
        return file
    }

    private fun projectRoot(): File {
        val start = File(System.getProperty("user.dir") ?: ".")
            .absoluteFile
        var dir: File? = start
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        return start
    }
}
