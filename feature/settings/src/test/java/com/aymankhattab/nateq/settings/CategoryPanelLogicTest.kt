package com.aymankhattab.nateq.settings

import com.aymankhattab.nateq.core.data.SettingsRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** اختبارات لوحة فئات الأصوات بعد إعادة التصميم (منطق نقي بلا أندرويد):
 *  محتوى سبnner الفئات العلوي وترتيبه، خريطة فئة المتصل الفرعية حسب اللغة،
 *  وقاعدة «المحرك المخصص» للفئات. */
class CategoryPanelLogicTest {

    @Test
    fun categoryEntries_haveExpectedOrderAndKeys() {
        assertEquals(
            listOf(
                SettingsRepository.VOICE_CATEGORY_TIME,
                SettingsRepository.VOICE_CATEGORY_BATTERY,
                SettingsRepository.VOICE_CATEGORY_NUMBERS,
                SettingsRepository.VOICE_CATEGORY_DIALOGUE,
                SettingsRepository.VOICE_CATEGORY_NARRATION,
                SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS,
                SettingsRepository.VOICE_CATEGORY_EMOJI,
                SettingsRepository.ANNOUNCE_CATEGORY_CALLER
            ),
            CategoryPanelEntry.entries.map { it.categoryKey }
        )
    }

    @Test
    fun callerEntry_isTheOnlyCallerLabeled() {
        val callerByName = CategoryPanelEntry.entries
            .firstOrNull { it.isCaller }
        assertEquals(CategoryPanelEntry.CALLER, callerByName)
        val nonCaller = CategoryPanelEntry.entries
            .filter { it != CategoryPanelEntry.CALLER }
        assertTrue(nonCaller.isNotEmpty())
        assertTrue(nonCaller.none { it.isCaller })
    }

    @Test
    fun callerSubCategory_mapsArabicAndEnglish() {
        assertEquals(
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR,
            callerSubCategory("ar")
        )
        assertEquals(
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN,
            callerSubCategory("en")
        )
        // امتدادات BCP-47 تُحسب على لغتها بعيداً عن الحروف الكبيرة.
        assertEquals(
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN,
            callerSubCategory("en-US")
        )
        assertEquals(
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR,
            callerSubCategory("ar_EG")
        )
    }

    @Test
    fun activeCategoriesHaveDedicatedEngine() {
        listOf(
            SettingsRepository.VOICE_CATEGORY_TIME,
            SettingsRepository.VOICE_CATEGORY_BATTERY,
            SettingsRepository.VOICE_CATEGORY_NUMBERS,
            SettingsRepository.VOICE_CATEGORY_DIALOGUE,
            SettingsRepository.VOICE_CATEGORY_NARRATION,
            SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS,
            SettingsRepository.VOICE_CATEGORY_EMOJI,
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER,
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR,
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN
        ).forEach { key ->
            assertTrue(categoryHasDedicatedEngine(key))
        }
    }

    // ===== بند ٧: لا بديل إلا بغيابٍ ثابت من جرد المحرك الكامل =====

    @Test
    fun savedVoiceInFullInventory_isNotReplacedByLanguageFilteredList() {
        // الصوت موجود في جرد المحرك لكنه خارج لغة اللوحة الحالية.
        val decision = analyzeSavedVoiceAbsence(
            savedName = "Leila",
            fullEngineNames = listOf("Leila", "Salma", "Mehdi"),
            availableNames = listOf("Salma", "Mehdi")
        )

        assertFalse(decision.replacementAllowed)
        assertEquals(3, decision.engineListSize)
        assertEquals(2, decision.availableListSize)
        assertTrue(
            decision.matchKeys.any { it.startsWith("exact:") }
        )
        assertTrue(decision.summary.contains("مفاتيح المطابقة"))
        assertTrue(decision.summary.contains("exact:Leila"))
    }

    @Test
    fun savedVoiceTrulyAbsentFromInventory_replacementAllowed() {
        val decision = analyzeSavedVoiceAbsence(
            savedName = "GhostVoice",
            fullEngineNames = listOf("Salma", "Mehdi"),
            availableNames = emptyList()
        )

        assertTrue(decision.replacementAllowed)
        assertEquals(2, decision.engineListSize)
        assertTrue(decision.matchKeys.isEmpty())
        assertTrue(decision.summary.contains("البديل مسموح=true"))
    }

    @Test
    fun inventoryNotLoaded_neverAuthorizesReplacement() {
        val decision = analyzeSavedVoiceAbsence(
            savedName = "Leila",
            fullEngineNames = null,
            availableNames = listOf("Salma")
        )

        assertFalse(decision.replacementAllowed)
        assertEquals(-1, decision.engineListSize)
        assertTrue(decision.summary.contains("جرد المحرك=غير محمّل"))
    }

    @Test
    fun canonicalAliasInInventory_alsoBlocksReplacement() {
        // الاسم المحفوظ «Laila» والجرد يعيد «Leila» (تهجئة بديلة).
        val decision = analyzeSavedVoiceAbsence(
            savedName = "Laila",
            fullEngineNames = listOf("Leila", "Salma"),
            availableNames = listOf("Salma")
        )

        assertFalse(decision.replacementAllowed)
        assertTrue(
            decision.matchKeys.any {
                it.startsWith("canonical:") || it.startsWith("family:")
            }
        )
    }

    @Test
    fun emptyInventory_andTarikHighVsHighQuality_blockFalseWarning() {
        val emptyInv = analyzeSavedVoiceAbsence(
            savedName = "Tarik High",
            fullEngineNames = emptyList(),
            availableNames = emptyList()
        )
        assertFalse(
            "القائمة الفارغة قبل تحميل المحرك لا تثبت غياب الصوت",
            emptyInv.replacementAllowed
        )

        val matched = analyzeSavedVoiceAbsence(
            savedName = "Tarik High",
            fullEngineNames = listOf("Tarik (High Quality)", "Laila"),
            availableNames = emptyList()
        )
        assertFalse(
            "تطابق Tarik High مع Tarik (High Quality) يمنع التحذير الكاذب",
            matched.replacementAllowed
        )
        assertTrue(matched.matchKeys.isNotEmpty())
    }
}