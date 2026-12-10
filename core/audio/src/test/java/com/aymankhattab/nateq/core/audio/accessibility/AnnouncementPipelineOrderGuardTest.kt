package com.aymankhattab.nateq.core.audio.accessibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * حارس البند 13: ترتيب مسار الإعلان وفصل التجهيز عن حسم الصوت.
 *
 * الكسر الذي يحرسه: عودةُ حسم الصوت (سبع طبقات) قبل تجهيز النص، أو نطقِ
 * النص غير المجهَّز عبر [A11ySpeechCoordinator.speakPrepared]، أو خروج
 * قرارات المتحدث من ذاكرة المراجعة إلى قراءةٍ لكل إعلان.
 */
class AnnouncementPipelineOrderGuardTest {

    @Test
    fun chatLiveReader_preparesTextBeforeResolvingVoice() {
        val text = readSource("accessibility/ChatLiveReader.kt")
        val prepareIndex = text.indexOf("A11ySpeechCoordinator.prepareArrival(")
        val resolveIndex = text.indexOf("A11yVoiceResolver.resolve(")
        assertTrue("ChatLiveReader يجب أن يجهّز النص", prepareIndex >= 0)
        assertTrue("ChatLiveReader يجب أن يحسم الصوت", resolveIndex >= 0)
        assertTrue(
            "تجهيز النص يجب أن يسبق حسم الصوت في مسار الرسائل الحية",
            prepareIndex < resolveIndex
        )
        assertTrue(
            "النطق بعد التجهيز يجب أن يستخدم speakPrepared",
            text.contains("A11ySpeechCoordinator.speakPrepared(")
        )
    }

    @Test
    fun keyShortcutRouter_preparesTextBeforeResolvingVoice() {
        val text = readSource("accessibility/KeyShortcutRouter.kt")
        val body = bodyOf(text, "private fun announce(")
        assertTrue("لم يُعثر على جسم announce", body.isNotEmpty())
        val prepareIndex = body.indexOf("A11ySpeechCoordinator.prepareArrival(")
        val resolveIndex = body.indexOf("A11yVoiceResolver.resolve(")
        assertTrue(prepareIndex >= 0)
        assertTrue(resolveIndex >= 0)
        assertTrue(
            "تجهيز نص الاختصار يجب أن يسبق حسم الصوت",
            prepareIndex < resolveIndex
        )
        assertTrue(body.contains("A11ySpeechCoordinator.speakPrepared("))
    }

    @Test
    fun coordinator_marksArrivalBeforeHeavyPreparationAndSpeaksPrepared() {
        val text = readSource("accessibility/A11ySpeechCoordinator.kt")
        val prepare = bodyOf(text, "fun prepareArrival(")
        assertTrue("لم يُعثر على prepareArrival", prepare.isNotEmpty())
        val markIndex =
            prepare.indexOf("AnnouncementLatencyTracker.markArrival()")
        val entryIndex = prepare.indexOf("SpeechEntryPoints.prepare(")
        assertTrue("يجب تسجيل وصول الإعلان", markIndex >= 0)
        assertTrue("يجب تجهيز النص", entryIndex >= 0)
        assertTrue(
            "تسجيل الوصول يسبق التجهيز الثقيل",
            markIndex < entryIndex
        )
        assertTrue(
            "النص المجهَّز يُنطق بلا إعادة تجهيز",
            bodyOf(text, "fun speakPrepared(").contains("isPrepared = true")
        )
    }

    @Test
    fun announcementSpeaker_usesRevisionCachesAndFirstSampleHook() {
        val text = readSource("announcement/AnnouncementSpeaker.kt")
        assertTrue(
            "المتحدث يجب أن يسجّل مراقب إبطال قرارات الصوت",
            "VoiceDecisionRevision.ensureObserver(" in text
        )
        assertTrue(
            "قرار صوت/محرك الفئة يُخزَّن بالمراجعة",
            "categoryVoiceCache.getOrCompute(" in text
        )
        assertTrue(
            "إعدادات الإيموجي تُخزَّن بالمراجعة",
            "emojiConfigCache.getOrCompute(" in text
        )
        assertTrue(
            "معامل التركيز الصوتي يُخزَّن بالمراجعة",
            "speechBoostCache.getOrCompute(" in text
        )
        assertTrue(
            "أول عيّنة تُسجَّل من onStart",
            "AnnouncementLatencyTracker.noteFirstSample()" in text
        )
    }

    @Test
    fun a11yVoiceResolver_survivesTwentyAnnouncementsWithOneComputation() {
        // الحارس الحقيقي للعدّ في A11yVoiceResolverTest؛ هنا نمنع حذف
        // عدّاد الحساب الذي يقيس الإصابة في الذاكرة.
        val text = readSource("accessibility/A11yVoiceResolver.kt")
        assertTrue(
            "عدّاد الحساب أداة إثبات الكاش",
            "resolveComputeCount.incrementAndGet()" in text
        )
        assertTrue(
            "حسم الصوت يجب أن يمر بالخريطة المخزَّنة",
            "cache.getOrCompute(key)" in text
        )
    }

    private fun readSource(relative: String): String {
        val file = File(
            projectRoot(),
            "core/audio/src/main/java/com/aymankhattab/nateq/core/" +
                "audio/$relative"
        )
        assertTrue("ملف المصدر مفقود: ${file.absolutePath}", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    private fun bodyOf(text: String, signature: String): String {
        val start = text.indexOf(signature)
        if (start < 0) return ""
        val end = text.indexOf("\n    fun ", start + 1)
            .let { if (it < 0) text.length else it }
        val privateEnd = text.indexOf("\n    private fun ", start + 1)
            .let { if (it < 0) text.length else it }
        val next = minOf(end, privateEnd)
        return text.substring(start, next)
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
