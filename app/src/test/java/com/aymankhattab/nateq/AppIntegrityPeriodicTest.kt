package com.aymankhattab.nateq

import android.app.AlarmManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * حراس بند 16 — فحص سلامة التطبيق عند الإقلاع:
 * - التخزين المشفّر للنتيجة ووقتها وإعادة استخدامها داخل 24 ساعة.
 * - إعادة الفحص عند تغيّر إصدار الحزمة أو انقضاء المدة أو رجوع الساعة.
 * - عدم إعادة الفحص الكامل (Play Integrity) داخل النافذة.
 * - جدولة منبه دوري واحد بعد 24 ساعة لا يوقظ الجهاز، يُعاد ضبطه بعد
 *   الإقلاع/التحديث.
 * - الإقلاع يفحص التوقيع المحلي فقط بلا تأجيل ثلاث ثوانٍ ولا شبكة.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AppIntegrityPeriodicTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext<Context>()

    private val appVersionCode: Long
        get() = context.packageManager.getPackageInfo(
            context.packageName, 0
        ).longVersionCode

    @Before
    fun resetState() {
        AppIntegrity.resetForTesting()
        IntegrityResultStore(context).clear()
        IntegrityCheckScheduler.cancel(context)
    }

    private fun stored(
        checkedAtMillis: Long = System.currentTimeMillis(),
        versionCode: Long = appVersionCode,
        playIntegrity: String =
            AppIntegrity.PlayIntegrityDiagnostic
                .TOKEN_RECEIVED_UNVERIFIED.name
    ) = IntegrityResultStore.Stored(
        checkedAtMillis = checkedAtMillis,
        versionCode = versionCode,
        signaturePassed = true,
        nonDebuggablePassed = true,
        rootDetected = false,
        hookEvidence = "NONE",
        playIntegrity = playIntegrity,
        isOverallSafe = true
    )

    @Test
    fun `store round trip keeps result and timestamp`() {
        val store = IntegrityResultStore(context)
        val value = stored(checkedAtMillis = 1_700_000_000_000L)
        assertTrue(store.write(value))
        assertEquals(value, store.read())

        store.clear()
        assertNull(store.read())
    }

    @Test
    fun `first launch without stored result needs full check`() {
        assertTrue(AppIntegrity.shouldRunFullCheck(context))
    }

    @Test
    fun `fresh stored result is reused across restarts`() {
        assertTrue(IntegrityResultStore(context).write(stored()))
        // تصفير الذاكرة يحاكي إقلاعاً جديداً: القرار من المخزن وحده.
        AppIntegrity.resetForTesting()

        assertFalse(AppIntegrity.shouldRunFullCheck(context))
    }

    @Test
    fun `expired result after 24 hours needs full check`() {
        val expired = System.currentTimeMillis() -
            AppIntegrity.FULL_CHECK_INTERVAL_MS - 1L
        assertTrue(
            IntegrityResultStore(context).write(
                stored(checkedAtMillis = expired)
            )
        )
        AppIntegrity.resetForTesting()

        assertTrue(AppIntegrity.shouldRunFullCheck(context))
    }

    @Test
    fun `clock rollback invalidates stored result`() {
        val future = System.currentTimeMillis() + 60_000L
        assertTrue(
            IntegrityResultStore(context).write(
                stored(checkedAtMillis = future)
            )
        )
        AppIntegrity.resetForTesting()

        assertTrue(
            "وقت مخزّن في المستقبل لا يُقبل كنتيجة حديثة",
            AppIntegrity.shouldRunFullCheck(context)
        )
    }

    @Test
    fun `version change after app update needs full check`() {
        assertTrue(
            IntegrityResultStore(context).write(
                stored(versionCode = appVersionCode - 1L)
            )
        )
        AppIntegrity.resetForTesting()

        assertTrue(AppIntegrity.shouldRunFullCheck(context))
    }

    @Test
    fun `full check reuses fresh recorded play integrity result`() =
        runBlocking {
            val record = stored()
            assertTrue(IntegrityResultStore(context).write(record))
            AppIntegrity.resetForTesting()

            val result = AppIntegrity.runFullCheck(context)

            // لو أُعيد الحساب لتغيّر الوقت ولتغيّرت حالة Play Integrity
            // (المكتبة غير موجودة في بيئة الاختبار).
            assertEquals(
                AppIntegrity.PlayIntegrityDiagnostic
                    .TOKEN_RECEIVED_UNVERIFIED,
                result.playIntegrity
            )
            assertEquals(
                record.checkedAtMillis,
                IntegrityResultStore(context).read()?.checkedAtMillis
            )
        }

    @Test
    fun `forced full check recomputes and refreshes the timestamp`() =
        runBlocking {
            val record = stored(checkedAtMillis = 1_700_000_000_000L)
            assertTrue(IntegrityResultStore(context).write(record))
            AppIntegrity.resetForTesting()

            val result = AppIntegrity.runFullCheck(context, force = true)

            assertNotEquals(
                "الفحص الإجباري لا يعيد استخدام نتيجة قديمة",
                AppIntegrity.PlayIntegrityDiagnostic
                    .TOKEN_RECEIVED_UNVERIFIED,
                result.playIntegrity
            )
            val refreshed = IntegrityResultStore(context).read()
            assertNotNull(refreshed)
            assertNotEquals(
                record.checkedAtMillis,
                refreshed!!.checkedAtMillis
            )
        }

    @Test
    fun `hook evidence text round trips through the store`() {
        assertEquals(
            AppIntegrity.HookEvidence.None,
            AppIntegrity.parseHookEvidence("NONE")
        )
        assertEquals(
            AppIntegrity.HookEvidence.None,
            AppIntegrity.parseHookEvidence(null)
        )
        assertEquals(
            AppIntegrity.HookEvidence.Confirmed(
                "CONFIRMED_HOOK_MODULE", "libfrida-gadget.so"
            ),
            AppIntegrity.parseHookEvidence(
                "CONFIRMED(CONFIRMED_HOOK_MODULE:libfrida-gadget.so)"
            )
        )
        assertEquals(
            AppIntegrity.HookEvidence.Suspicion(
                "SUSPICIOUS_MODULE_NAME", "libcustom.so"
            ),
            AppIntegrity.parseHookEvidence(
                "SUSPICION(SUSPICIOUS_MODULE_NAME:libcustom.so)"
            )
        )
        assertEquals(
            AppIntegrity.HookEvidence.None,
            AppIntegrity.parseHookEvidence("garbage")
        )
    }

    @Test
    fun `scheduler keeps one non wakeup alarm every 24 hours`() {
        val shadow = Shadows.shadowOf(
            context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        )
        ShadowAlarmManager.setAutoSchedule(false)
        val before = System.currentTimeMillis()

        IntegrityCheckScheduler.ensureScheduled(context)
        IntegrityCheckScheduler.ensureScheduled(context)

        val alarms = shadow.getScheduledAlarms()
        assertEquals("منبه دوري واحد لا يتكرر", 1, alarms.size)
        val alarm = alarms[0]
        assertEquals(AlarmManager.RTC, alarm.getType())
        assertTrue("يُسمح بالإطلاق في وضع الخمول", alarm.isAllowWhileIdle())
        val trigger = alarm.getTriggerAtMs()
        assertTrue(trigger >= before + IntegrityCheckScheduler.INTERVAL_MS)
        assertTrue(
            trigger <= System.currentTimeMillis() +
                IntegrityCheckScheduler.INTERVAL_MS + 5_000L
        )
        assertNull(
            "الفحص غير حساس للوقت: لا منبّه ساعة ولا أيقونة",
            alarm.getAlarmClockInfo()
        )
    }

    @Test
    fun `scheduler realigns from stored check even after cancel`() {
        // العيب الذي يُحرس: وجود PendingIntent لا يُثبت وجود منبه. الإلغاء
        // يترك النية معلّقة؛ كانت الجدولة تظنّ المنبه قائماً فلا تعيد ضبطه
        // أبداً بعد إلغاء/استبدال الحزمة.
        val shadow = Shadows.shadowOf(
            context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        )
        ShadowAlarmManager.setAutoSchedule(false)
        val checkedAt = System.currentTimeMillis() - 2L * 60L * 60L * 1000L
        assertTrue(
            IntegrityResultStore(context).write(
                stored(checkedAtMillis = checkedAt)
            )
        )
        AppIntegrity.resetForTesting()
        IntegrityCheckScheduler.cancel(context)

        IntegrityCheckScheduler.ensureScheduled(context)
        IntegrityCheckScheduler.ensureScheduled(context)

        val alarms = shadow.getScheduledAlarms()
        assertEquals("الجدولة لا تعتمد على النية المعلّقة", 1, alarms.size)
        assertEquals(
            "الموعد مشتق من آخر فحص مخزّن لا من وقت الفتح",
            checkedAt + IntegrityCheckScheduler.INTERVAL_MS,
            alarms[0].getTriggerAtMs()
        )
    }

    @Test
    fun `startup path is local only without the three second delay`() {
        val applicationSource = readSource(
            "src/main/java/com/aymankhattab/nateq/NateqApplication.kt",
            "app/src/main/java/com/aymankhattab/nateq/NateqApplication.kt"
        )
        assertFalse(
            "بند 16: حُذف تأجيل ثلاث ثوانٍ من مسار الإقلاع",
            applicationSource.contains("delay(3000")
        )
        assertTrue(
            applicationSource.contains("verifyStartupLocal")
        )
        assertTrue(
            "الفحص الدوري يُجدول عند الإقلاع",
            applicationSource.contains("IntegrityCheckScheduler")
        )

        val integritySource = readSource(
            "src/main/java/com/aymankhattab/nateq/AppIntegrity.kt",
            "app/src/main/java/com/aymankhattab/nateq/AppIntegrity.kt"
        )
        val start = integritySource.indexOf(
            "suspend fun verifyStartupLocal"
        )
        val end = integritySource.indexOf("fun shouldRunFullCheck")
        assertTrue("دالة فحص الإقلاع موجودة", start in 0 until end)
        val body = integritySource.substring(start, end)
        assertTrue(
            "فحص الإقلاع يتحقق من التوقيع المحلي",
            body.contains("checkSignature")
        )
        assertFalse(
            "Play Integrity مؤجّل إلى الفحص الدوري",
            body.contains("checkPlayIntegrityDiagnostic")
        )
        assertFalse(
            "فحص الجذر مؤجّل إلى الفحص الدوري",
            body.contains("isRooted")
        )
        assertFalse(
            "فحص Hooks مؤجّل إلى الفحص الدوري",
            body.contains("detectHooks")
        )
    }

    @Test
    fun `receivers are registered for the periodic check`() {
        val manifest = readSource(
            "src/main/AndroidManifest.xml",
            "app/src/main/AndroidManifest.xml"
        )
        assertTrue(
            manifest.contains(".IntegrityCheckReceiver")
        )
        assertTrue(
            manifest.contains(".IntegrityBootReceiver")
        )
        assertTrue(
            manifest.contains(IntegrityCheckScheduler.ACTION_CHECK)
        )
        assertTrue(
            manifest.contains("android.intent.action.BOOT_COMPLETED")
        )
    }

    private fun readSource(vararg candidates: String): String {
        val file = candidates.map { File(it) }
            .firstOrNull { it.exists() }
            ?: error("لم يُعثر على الملف في: ${candidates.joinToString()}")
        return file.readText()
    }
}
