package com.aymankhattab.nateq.core.audio.engine

import com.aymankhattab.nateq.util.TextLogFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * حارس الخصوصية: نص الإعلان/الجملة لا يُكتب في السجل، بل بصمة لا تُعيد
 * بناءه. يُشغَّل على مسار التخطيط الحقيقي لا على دالة وصف معزولة.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AnnouncementLogPrivacyTest {

    @Before
    fun setUp() {
        ShadowLog.clear()
    }

    @Test
    fun plannedAnnouncementTextNeverAppearsInLogs() {
        val secret = "رسالة خاصة سرية رقم 987654321"
        val items = SpeechPlanner.plan(rawText = secret)
        assertTrue("التخطيط يجب أن يُنتج مقطعاً", items.isNotEmpty())

        val leaked = ShadowLog.getLogs().filter { entry ->
            val message = entry.msg.orEmpty()
            message.contains(secret) || message.contains("987654321")
        }
        assertTrue(
            "سجلات التخطيط احتوت على النص المنطوق: $leaked",
            leaked.isEmpty()
        )
        val routingLogs = ShadowLog.getLogs().filter {
            it.msg.orEmpty().contains("[SpeechRouting]")
        }
        assertTrue(
            "يجب وجود سجل توجيه واحد على الأقل",
            routingLogs.isNotEmpty()
        )
        assertTrue(
            "سجل التوجيه يجب أن يحمل بصمة لا نصاً",
            routingLogs.any { it.msg.orEmpty().contains("len=") }
        )
    }

    @Test
    fun fingerprintDescribesTextWithoutLeakingIt() {
        val text = "كلمة سرية"
        val described = TextLogFingerprint.describe(text)
        assertFalse(described.contains(text))
        assertTrue(described.startsWith("len=${text.length} "))
        assertTrue(described.contains("bytes="))
        assertTrue(described.contains("sha="))
        assertEquals(
            described,
            TextLogFingerprint.describe(text)
        )
    }
}
