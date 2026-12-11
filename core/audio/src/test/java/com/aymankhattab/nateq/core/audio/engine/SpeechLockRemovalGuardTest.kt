package com.aymankhattab.nateq.core.audio.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * حارس بند 14: لا يعود قفلُ النطق بين العمليتين (ContentProvider) إلى
 * مسار الكلام، ولا نبضةُ قلبٍ دورية، والتنسيق صار عبر AudioFocus فقط.
 *
 * يفشل إن ظهرت أيٌّ من العلامات القديمة في مصادر الصوت/البيانات، أو إن
 * غاب طلبا التركيز الحاكمان (الإعلان MAY_DUCK والقراءة GAIN).
 */
class SpeechLockRemovalGuardTest {

    private val forbiddenTokens = listOf(
        "SpeechLock",
        "speakingUri",
        "SPEAKING_PATH",
        "publishSpeaking",
        "\"/speaking\""
    )

    @Test
    fun audioAndDataSources_containNoCrossProcessSpeechLock() {
        val root = projectRoot()
        val violations = mutableListOf<String>()
        for (dir in listOf("core/audio/src/main", "core/data/src/main")) {
            val base = File(root, dir)
            assertTrue("مجلد مفقود: $dir", base.isDirectory)
            base.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file -> scan(file, violations) }
        }
        assertTrue(
            "قفلُ النطق عبر ContentProvider أُزيل ولا يعود (بند 14):\n" +
                violations.joinToString("\n"),
            violations.isEmpty()
        )
    }

    @Test
    fun announcementRequestsTransientDuckAndReaderRequestsGain() {
        val root = projectRoot()
        val announcement = File(
            root,
            "core/audio/src/main/java/com/aymankhattab/nateq/core/audio/" +
                "announcement/AnnouncementSpeaker.kt"
        )
        val service = File(
            root,
            "core/audio/src/main/java/com/aymankhattab/nateq/core/audio/" +
                "engine/NateqTtsService.kt"
        )
        assertTrue("ملف الإعلانات مفقود", announcement.isFile)
        assertTrue("ملف خدمة النطق مفقود", service.isFile)

        val announcementText = announcement.readText(Charsets.UTF_8)
        assertTrue(
            "الإعلان يطلب AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK",
            "AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK" in announcementText
        )
        assertTrue(
            "الإعلان ينتظر نافذة استقرار بعد المنح",
            "FOCUS_STABILITY_WINDOW_MS" in announcementText
        )

        val serviceText = service.readText(Charsets.UTF_8)
        assertTrue(
            "القراءة تطلب AUDIOFOCUS_GAIN",
            "AudioManager.AUDIOFOCUS_GAIN" in serviceText
        )
        assertTrue(
            "القراءة تعيد الطلب بعد فقدانٍ عابر",
            "scheduleReaderFocusReacquire" in serviceText
        )
        assertTrue(
            "القراءة تتخلى عن التركيز عند انتهاء عملها",
            "abandonReaderAudioFocus" in serviceText
        )
    }

    @Test
    fun speechPathHasNoPeriodicPulse() {
        val root = projectRoot()
        val service = File(
            root,
            "core/audio/src/main/java/com/aymankhattab/nateq/core/audio/" +
                "engine/NateqTtsService.kt"
        )
        val text = service.readText(Charsets.UTF_8)
        assertEquals(
            "لا نبضةَ قلبٍ دورية في مسار التخليق",
            0,
            Regex("SpeechLock\\.heartbeat").findAll(text).count()
        )
    }

    private fun scan(file: File, violations: MutableList<String>) {
        file.readLines(Charsets.UTF_8).forEachIndexed { index, line ->
            val found = forbiddenTokens.firstOrNull { it in line }
            if (found != null) {
                violations += "${file.name}:${index + 1} -> $found"
            }
        }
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
