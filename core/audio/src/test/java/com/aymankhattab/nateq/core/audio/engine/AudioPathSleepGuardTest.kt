package com.aymankhattab.nateq.core.audio.engine

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * حارس بند 10: يمنع منعاً صريحاً أي نومٍ حاصر (`Thread.sleep` أو
 * `SystemClock.sleep`) في مصادر مسار الصوت — خدمة النطق، مضيف المحركات،
 * مقدّمو الأصوات، الإعلانات، ومعاينة الأصوات. كل انتظارٍ هناك يجب أن يكون
 * على حدثٍ بسقف [AudioPathWait.MAX_WAIT_MS].
 */
class AudioPathSleepGuardTest {

    private val forbidden = listOf(
        "Thread.sleep(",
        "SystemClock.sleep("
    )

    /** ملفات مسار الصوت التي يلزم أن يوجد بعضها فعلاً قبل الحكم. */
    private val requiredSources = listOf(
        "core/audio/src/main/java/com/aymankhattab/nateq/core/audio/" +
            "engine/NateqTtsService.kt",
        "core/audio/src/main/java/com/aymankhattab/nateq/core/audio/" +
            "enginehost/EmbeddedEngineHostService.kt",
        "core/audio/src/main/java/com/aymankhattab/nateq/core/audio/" +
            "providers/SystemVoiceProvider.kt",
        "core/audio/src/main/java/com/aymankhattab/nateq/core/audio/" +
            "announcement/AnnouncementSpeaker.kt"
    )

    @Test
    fun audioPathSources_containNoBlockingSleep() {
        val root = projectRoot()
        val sources = audioPathSources(root)
        val missing = requiredSources.filterNot {
            File(root, it).isFile
        }
        assertTrue(
            "لم تُعثر على مصادر مسار الصوت المتوقعة: $missing",
            missing.isEmpty()
        )

        val violations = mutableListOf<String>()
        for (file in sources) {
            scan(file, violations)
        }
        assertTrue(
            "نومٌ حاصر في مسار الصوت ممنوع (بند 10):\n" +
                violations.joinToString("\n"),
            violations.isEmpty()
        )
    }

    @Test
    fun audioPathSources_useAudioPathWaitInstead() {
        val root = projectRoot()
        val files = requiredSources.map { File(root, it) }
        val withWait = files.count { file ->
            file.isFile && "AudioPathWait" in file.readText(Charsets.UTF_8)
        }
        assertTrue(
            "أصناف مسار الصوت يجب أن تستعمل AudioPathWait",
            withWait >= 1
        )
    }

    private fun scan(file: File, violations: MutableList<String>) {
        file.readLines(Charsets.UTF_8).forEachIndexed { index, line ->
            val trimmed = line.trim()
            val isComment = trimmed.startsWith("//") ||
                trimmed.startsWith("*") ||
                trimmed.startsWith("/*")
            if (isComment) return@forEachIndexed
            val found = forbidden.firstOrNull { it in line }
            if (found != null) {
                violations += "${file.name}:${index + 1} -> $found"
            }
        }
    }

    private fun audioPathSources(root: File): List<File> {
        val audioDir = File(root, "core/audio/src/main/java")
        val audioFiles = if (audioDir.isDirectory) {
            audioDir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()
        } else {
            emptyList()
        }
        val preview = File(
            root,
            "feature/settings/src/main/java/com/aymankhattab/nateq/" +
                "settings/VoicePreviewHelper.kt"
        )
        return if (preview.isFile) audioFiles + preview else audioFiles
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
