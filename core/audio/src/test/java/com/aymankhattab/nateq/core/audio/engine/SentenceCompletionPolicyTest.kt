package com.aymankhattab.nateq.core.audio.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * حارس عقد بند 11: كشف امتداد النص وتكراره ونافذة التجميع.
 * يفشل إن عاد الدمج إلى نطق النص كاملاً مرة أخرى (تكرار الجملة)، أو إن
 * اعتُبر نصٌّ مختلف امتداداً (فقدان كلمات)، أو إن اتّسعت نافذة التجميع.
 */
class SentenceCompletionPolicyTest {

    @Test
    fun extension_detectsPrefixGrowthIgnoringWhitespace() {
        assertTrue(
            SentenceCompletionPolicy.isExtension(
                "مرحبا بالعالم",
                "مرحبا بالعالم  الجميل"
            )
        )
        assertTrue(
            SentenceCompletionPolicy.isExtension(
                "Hello world",
                "Hello world and more"
            )
        )
    }

    @Test
    fun extension_isFalseForUnrelatedOrShorterText() {
        assertFalse(
            SentenceCompletionPolicy.isExtension(
                "مرحبا بالعالم",
                "شيء آخر تماماً"
            )
        )
        assertFalse(
            SentenceCompletionPolicy.isExtension(
                "Hello world and more",
                "Hello world"
            )
        )
        assertFalse(SentenceCompletionPolicy.isExtension("", "أي نص"))
    }

    @Test
    fun extensionRemainder_returnsOnlyTheNewPart() {
        assertEquals(
            "الجميل",
            SentenceCompletionPolicy.extensionRemainder(
                "مرحبا بالعالم",
                "مرحبا بالعالم الجميل"
            )
        )
        assertEquals(
            "and more",
            SentenceCompletionPolicy.extensionRemainder(
                "Hello world",
                "Hello world and more"
            )
        )
        assertEquals(
            "نص مختلف",
            SentenceCompletionPolicy.extensionRemainder(
                "الجملة الأولى",
                "نص مختلف"
            )
        )
    }

    @Test
    fun duplicate_detectsSameTextWithDifferentSpacing() {
        assertTrue(
            SentenceCompletionPolicy.isDuplicate(
                "مرحبا   بالعالم",
                " مرحبا بالعالم "
            )
        )
        assertFalse(
            SentenceCompletionPolicy.isDuplicate(
                "الجملة الأولى",
                "الجملة الثانية"
            )
        )
        assertFalse(
            SentenceCompletionPolicy.isDuplicate("", "")
        )
    }

    @Test
    fun withinDebounce_acceptsOnlyWindowAndRejectsNegative() {
        assertTrue(SentenceCompletionPolicy.withinDebounce(0L))
        assertTrue(
            SentenceCompletionPolicy.withinDebounce(
                SentenceCompletionPolicy.DEBOUNCE_MS
            )
        )
        assertFalse(
            SentenceCompletionPolicy.withinDebounce(
                SentenceCompletionPolicy.DEBOUNCE_MS + 1L
            )
        )
        assertFalse(SentenceCompletionPolicy.withinDebounce(-1L))
    }

    @Test
    fun debounceWindow_staysAt300ms() {
        assertEquals(300L, SentenceCompletionPolicy.DEBOUNCE_MS)
    }
}
