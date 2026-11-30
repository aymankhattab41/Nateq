package com.aymankhattab.nateq.core.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SettingsAuthorityIpcTest {

    private lateinit var context: Context
    private lateinit var repo: SettingsRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SettingsRepository.resetInstanceForTesting()
        context.getSharedPreferences("nateq_settings", Context.MODE_PRIVATE)
            .edit().clear().commit()
        // تسجيل السياق قبل البذر حتى يُحفظ الأساس في ملفه المستقل
        SettingsAuthority.getAuthoritativePrefs(context)
        SettingsAuthority.resetRevisionStateForTesting()
        repo = SettingsRepository(context)
    }

    @After
    fun tearDown() {
        repo.unregister()
        SettingsRepository.resetInstanceForTesting()
    }

    @Test
    fun transactionToBundle_explicitNullsRepresentedAsRemovals() {
        val tx = SettingsTransaction(
            clearFirst = false,
            removals = listOf("old_key"),
            puts = mapOf(
                "app_language" to null,
                "preferred_engine" to "vocalizer",
                "speech_rate" to 1.2f,
                "announcement_speech_language" to null
            )
        )

        val bundle = SettingsAuthority.transactionToBundle(tx)
        val parsedTx = SettingsAuthority.bundleToTransaction(bundle)

        // كل المفاتيح المسندة لقيم null يجب أن تُنقل ضمن removals
        assertTrue(parsedTx.removals.contains("old_key"))
        assertTrue(parsedTx.removals.contains("app_language"))
        assertTrue(parsedTx.removals.contains("announcement_speech_language"))

        // المفاتيح غير الـ null تُنقل ضمن puts
        assertEquals("vocalizer", parsedTx.puts["preferred_engine"])
        assertEquals(1.2f, parsedTx.puts["speech_rate"])
        assertFalse(parsedTx.puts.containsKey("app_language"))
    }

    @Test
    fun nullableSetters_clearValuesCorrectly() {
        // تعيين قيم أولاً
        repo.setAppLanguage("ar")
        repo.setAnnouncementSpeechLanguage("en")
        repo.setEmergencyVoice("salma")
        repo.setLanguageForCategory("caller", "ar")

        assertEquals("ar", repo.getAppLanguage())
        assertEquals("en", repo.getAnnouncementSpeechLanguage())
        assertEquals("salma", repo.getEmergencyVoice())
        assertEquals("ar", repo.getLanguageForCategory("caller"))

        // تعيين null للإزالة
        repo.setAppLanguage(null)
        repo.setAnnouncementSpeechLanguage(null)
        repo.setEmergencyVoice(null)
        repo.setLanguageForCategory("caller", null)

        assertNull(repo.getAppLanguage())
        assertNull(repo.getAnnouncementSpeechLanguage())
        assertNull(repo.getEmergencyVoice())
        assertNull(repo.getLanguageForCategory("caller"))
    }

    @Test
    fun snapshotEditor_preservesOperationOrderAndClear() {
        val prefs = repo.prefs
        // تعديل متسلسل: إضافة ثم مسح ثم إضافة
        prefs.edit()
            .putString("k1", "v1")
            .putString("k2", "v2")
            .commit()

        assertEquals("v1", prefs.getString("k1", null))
        assertEquals("v2", prefs.getString("k2", null))

        // إزالة عبر putString(null)
        prefs.edit()
            .putString("k1", null)
            .putString("k3", "v3")
            .commit()

        assertNull(prefs.getString("k1", null))
        assertEquals("v2", prefs.getString("k2", null))
        assertEquals("v3", prefs.getString("k3", null))

        // clear() مع put بعده
        prefs.edit()
            .clear()
            .putString("k_new", "v_new")
            .commit()

        assertNull(prefs.getString("k2", null))
        assertNull(prefs.getString("k3", null))
        assertEquals("v_new", prefs.getString("k_new", null))
    }

    @Test
    fun lateArrivingResult_doesNotOverwriteNewerSnapshot() {
        val prefs = repo.prefs as? SnapshotPrefs
        if (prefs == null) return

        // استبدال لقطة بمراجعة 5
        prefs.replaceSnapshot(mapOf("key" to "rev5_val"), newRevision = 5L)
        assertEquals("rev5_val", prefs.getString("key", null))
        assertEquals(5L, prefs.getRevision())

        // محاولة استبدال بلقطة قديمة بمراجعة 3 (نتيجة متأخرة)
        prefs.replaceSnapshot(mapOf("key" to "rev3_val"), newRevision = 3L)

        // يجب أن ترفض اللقطة القديمة وتبقى قيمة المراجعة 5
        assertEquals("rev5_val", prefs.getString("key", null))
        assertEquals(5L, prefs.getRevision())
    }

    @Test
    fun partialChanges_coverOnlyKeysChangedAfterRevision() {
        val since = SettingsAuthority.getSnapshot(context).first
        repo.prefs.edit().putString("partial_key", "قيمة").apply()

        val (revision, changes, cleared) =
            SettingsAuthority.bundleToChanges(
                SettingsAuthority.getChangesBundle(since)
            )

        assertTrue(revision > since)
        assertEquals("قيمة", changes["partial_key"])
        assertFalse(cleared)
        assertFalse(changes.containsKey("app_language"))

        repo.prefs.edit().remove("partial_key").apply()
        val (nextRevision, removals, _) =
            SettingsAuthority.bundleToChanges(
                SettingsAuthority.getChangesBundle(revision)
            )
        assertTrue(nextRevision > revision)
        assertTrue(removals.containsKey("partial_key"))
        assertNull(removals["partial_key"])
    }

    @Test
    fun ipcFailure_retriesOnceAndLogsKeyName() {
        var calls = 0
        val failingProvider = object : ContentProvider() {
            override fun onCreate(): Boolean = true

            override fun call(
                method: String,
                arg: String?,
                extras: Bundle?
            ): Bundle? {
                calls++
                throw IllegalStateException("ipc down")
            }

            override fun query(
                uri: Uri,
                projection: Array<String>?,
                selection: String?,
                selectionArgs: Array<String>?,
                sortOrder: String?
            ): Cursor? = null

            override fun getType(uri: Uri): String? = null

            override fun insert(
                uri: Uri,
                values: ContentValues?
            ): Uri? = null

            override fun delete(
                uri: Uri,
                selection: String?,
                selectionArgs: Array<String>?
            ): Int = 0

            override fun update(
                uri: Uri,
                values: ContentValues?,
                selection: String?,
                selectionArgs: Array<String>?
            ): Int = 0
        }
        ShadowContentResolver.registerProviderInternal(
            SettingsChangeProvider.AUTHORITY, failingProvider
        )
        SettingsAuthority.forceIpcForTesting = true
        ShadowLog.clear()
        try {
            val result = SettingsAuthority.commitTransaction(
                context,
                SettingsTransaction(puts = mapOf("retry_key" to "v"))
            )

            assertEquals(2, calls)
            assertTrue(result.success)
            assertTrue(
                ShadowLog.getLogs().any { item ->
                    item.type == Log.WARN &&
                        item.msg.contains("retry_key")
                }
            )
        } finally {
            SettingsAuthority.forceIpcForTesting = false
            ShadowContentResolver.reset()
        }
    }

    private fun nextRevisionForTest(value: String): Long =
        SettingsAuthority.recordLocalChanges(
            SettingsTransaction(puts = mapOf("revision_probe" to value))
        )

    private fun storedRevisionAnchor(): Long =
        context.getSharedPreferences(
            "nateq_revision_anchor",
            Context.MODE_PRIVATE
        ).getLong("revision_base", 0L)

    @Test
    fun revisionDoesNotRegressAcrossSimulatedProcessRestart() {
        // إعادة تشغيل العملية تُصفّر العدّاد في الذاكرة؛ البذر من الساعة
        // أو من الأساس المحفوظ يجب أن يمنع نكس المراجعة إلى الوراء.
        val before = nextRevisionForTest("old")
        assertTrue(
            "الأساس يجب أن يُحفظ قبل المحاكاة",
            storedRevisionAnchor() >= before
        )

        // ننتظر تقدّم الساعة صراحةً لأن حذف الأساس يجعل البذر من الساعة.
        while (System.currentTimeMillis() <= before) {
            Thread.sleep(1)
        }
        SettingsAuthority.resetRevisionStateForTesting()

        val after = nextRevisionForTest("new")
        assertTrue("after=$after before=$before", after > before)
    }

    @Test
    fun revisionSeedingAfterRestart_keepsMonotonic_andNewSnapshotAccepted() {
        // بند مراجعة الإعدادات: بعد إعادة تشغيل العملية يُبذر العدّاد من
        // max(المحفوظ، زمن النظام) عبر nateq_revision_anchor، فلا تُرفض
        // لقطة جديدة لأن مراجعتها لا تزال أكبر من آخر مراجعة محفوظة.
        val first = nextRevisionForTest("before_restart")
        try {
            assertTrue(
                "الأساس يجب أن يُحفظ قبل المحاكاة",
                storedRevisionAnchor() >= first
            )

            SettingsAuthority.resetRevisionStateForTesting()
            // أساسٌ من جلسة سابقة متقدّم على ساعة النظام (ساعة راجعة).
            val futureAnchor = System.currentTimeMillis() + 60_000L
            context.getSharedPreferences(
                "nateq_revision_anchor",
                Context.MODE_PRIVATE
            ).edit().putLong("revision_base", futureAnchor).commit()

            val after = nextRevisionForTest("after_restart")
            assertTrue(
                "after=$after anchor=$futureAnchor",
                after > futureAnchor
            )
            assertTrue("after=$after first=$first", after > first)

            // بوابة reload تقبل اللقطة إن كانت مراجعتها أكبر من المحفوظة.
            val bundle = SettingsAuthority.getChangesBundle(first)
            val (rev, changes, _) = SettingsAuthority.bundleToChanges(bundle)
            assertTrue("rev=$rev first=$first", rev > first)
            assertTrue("لقطة جديدة لا تُرفض", changes.isNotEmpty())
        } finally {
            SettingsAuthority.clearChangeRecordsForTesting()
        }
    }

    @Test
    fun revisionSurvivesSettingsReset() {
        // مسح الإعدادات يمسح nateq_settings كاملاً، لكن أساس المراجعة
        // في ملف مستقل فيجب أن يبقى والمراجعة أن تظل متزايدة رتيبياً.
        val first = nextRevisionForTest("v1")
        assertEquals(
            "قبل=$first",
            first,
            SettingsAuthority.getSnapshot(context).first
        )

        repo.resetAllToDefault()

        assertTrue(
            "أساس المراجعة يجب أن ينجو من مسح الإعدادات",
            storedRevisionAnchor() >= first
        )
        val after = nextRevisionForTest("v2")
        assertTrue("after=$after first=$first", after > first)
    }
}
