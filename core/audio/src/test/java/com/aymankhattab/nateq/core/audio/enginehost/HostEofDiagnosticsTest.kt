package com.aymankhattab.nateq.core.audio.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * حارس بند ٩: ملخّص HOST_EOF يحمل رمز الخروج وآخر ٢٠ سطر stderr فقط،
 * ويُنقَّى من النص المنطوق وقيم الترخيص قبل كتابته في السجلّ.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HostEofDiagnosticsTest {

    @Test
    fun hostEofBrief_logsExitCodeAndOnlyLastTwentySanitizedLines() {
        val exitInfo = HostCrashDiagnostics.HostExitInfo(
            found = true,
            pid = 4242,
            reasonCode = 5,
            reasonString = "REASON_CRASH_NATIVE",
            statusCode = 11,
            statusString = "11 (SIGSEGV)"
        )
        val stderr = (1..30).joinToString("\n") { "native line $it" } +
            "\ntext='نص سري منطوق' babParam.license=abcdef123456"

        val brief = HostCrashDiagnostics.hostEofBrief(exitInfo, stderr)

        assertTrue(brief.contains("HOST_EOF"))
        assertTrue(brief.contains("رمز الخروج=11"))
        assertTrue(brief.contains("SIGSEGV"))
        assertTrue(brief.contains("native line 12"))
        assertFalse(brief.contains("native line 11 "))
        assertTrue(brief.contains("stderr[20]"))

        assertFalse(brief.contains("نص سري منطوق"))
        assertFalse(brief.contains("abcdef123456"))
        assertTrue(brief.contains("text=<"))
    }

    @Test
    fun collectStderr_tailIsTwentyLinesNotHundred() {
        assertEquals(20, HostCrashDiagnostics.STDERR_TAIL_LINES)
    }
}
