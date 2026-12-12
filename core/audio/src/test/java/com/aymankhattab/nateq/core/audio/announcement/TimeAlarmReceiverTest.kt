package com.aymankhattab.nateq.core.audio.announcement

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.data.SettingsRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/** اختبار جدولة منبه إعلان الوقت (بندا 13.3 و15): بالإذن الدقيق يجدول
 *  [AlarmManager.setExactAndAllowWhileIdle] على أندرويد 12+، وبدونه يتراجع
 *  تلقائياً وبأمان إلى [AlarmManager.setAndAllowWhileIdle] (نافذة إرشادية —
 *  يطلق قرب الهدف ويوقظ من Doze بلا أي إذن) **بفاصل لا يقل عن 15 دقيقة**
 *  فيبقى الإعلان يعمل على أندرويد 17 حتى إذن رُفض افتراضياً؛ وعلى ما قبل 12
 *  يعمل الدقيق بلا إذن. **ولا يُسجَّل setAlarmClock في أي مسار** (بند 15)
 *  فلا تظهر أيقونة منبّه دائمة في شريط الحالة. كل المسارات بنفس الـ
 *  PendingIntent الواحد غير القابل للتعديل. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TimeAlarmReceiverTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext<Context>()

    private val triggerAtMillis = 1_700_000_000_000L

    private fun alarmManager(): AlarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun shadowAlarmManager(): ShadowAlarmManager {
        val shadow = Shadows.shadowOf(alarmManager())
        // افتراضياً الإذن ممنوح؛ الاختبارات الناقصة تُبطله صراحةً.
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        // تسجيل المنبهات فقط دون إطلاقٍ تلقائي على المحاكي الزمني.
        ShadowAlarmManager.setAutoSchedule(false)
        return shadow
    }

    @After
    fun resetPreferences() {
        runCatching {
            SettingsRepository.create(context)
                .setTimeAlarmMaxPrecisionEnabled(false)
            SettingsRepository.create(context)
                .setTimeAlarmClockMigrationDone(false)
        }
    }

    @Test
    fun `max precision schedules an exact doze alarm and no alarm clock`() {
        val shadow = shadowAlarmManager()
        SettingsRepository.create(context)
            .setTimeAlarmMaxPrecisionEnabled(true)

        TimeAlarmReceiver.scheduleNext(context, triggerAtMillis)

        // بند 15: «الدقة القصوى» صارت setExactAndAllowWhileIdle فقط —
        // لا setAlarmClock فلا أيقونة منبّه في شريط الحالة.
        val alarms = shadow.getScheduledAlarms()
        assertEquals("منبهٌ واحدٌ مجدول", 1, alarms.size)
        val alarm = alarms[0]
        assertEquals(triggerAtMillis, alarm.getTriggerAtMs())
        assertEquals(
            "دقيق: بلا نافذة تسامح (WINDOW_EXACT=0)",
            0L, alarm.getWindowLengthMs()
        )
        assertTrue(alarm.isAllowWhileIdle())
        assertNull(
            "ممنوع setAlarmClock في مسار إعلان الوقت (بند 15)",
            alarm.getAlarmClockInfo()
        )
    }

    @Test
    fun `max precision without exact grant never schedules an alarm clock`() {
        val shadow = shadowAlarmManager()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        SettingsRepository.create(context)
            .setTimeAlarmMaxPrecisionEnabled(true)
        val notBefore = System.currentTimeMillis() +
            TimeAlarmReceiver.FLEXIBLE_MIN_INTERVAL_MS

        TimeAlarmReceiver.scheduleNext(context, triggerAtMillis)

        // رفض الإذن يهبط إلى المنبه المرن بلا أيقونة منبّه، وبفاصل أدنى
        // 15 دقيقة (النظام يقيّد الإيقاظ المتكرر من Doze بهذا الحد).
        val alarms = shadow.getScheduledAlarms()
        assertEquals("منبهٌ واحدٌ مجدول", 1, alarms.size)
        val alarm = alarms[0]
        assertEquals(-1L, alarm.getWindowLengthMs())
        assertTrue(alarm.isAllowWhileIdle())
        assertNull(alarm.getAlarmClockInfo())
        assertTrue(
            "الطول الأدنى للمسار المرن 15 دقيقة",
            alarm.getTriggerAtMs() >= notBefore
        )
    }

    @Test
    fun `flexible path enforces the 15 minute minimum`() {
        val shadow = shadowAlarmManager()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val inFiveMinutes =
            System.currentTimeMillis() + 5 * 60 * 1000L

        TimeAlarmReceiver.scheduleNext(context, inFiveMinutes)

        val alarms = shadow.getScheduledAlarms()
        assertEquals(1, alarms.size)
        val alarm = alarms[0]
        assertEquals(-1L, alarm.getWindowLengthMs())
        assertTrue(alarm.isAllowWhileIdle())
        assertTrue(
            "الطلب الأقرب من 15 دقيقة يُرفع إلى الحد الأدنى",
            alarm.getTriggerAtMs() >= inFiveMinutes + 10 * 60 * 1000L
        )
    }

    @Test
    fun `max precision off keeps the precise doze alarm when granted`() {
        val shadow = shadowAlarmManager()
        SettingsRepository.create(context)
            .setTimeAlarmMaxPrecisionEnabled(false)

        TimeAlarmReceiver.scheduleNext(context, triggerAtMillis)

        val alarms = shadow.getScheduledAlarms()
        assertEquals("منبهٌ واحدٌ مجدول", 1, alarms.size)
        assertEquals(
            "بدون الدقة القصوى يبقى الدقيق (setExactAndAllowWhileIdle)",
            AlarmManager.RTC_WAKEUP, alarms[0].getType()
        )
        assertEquals(0L, alarms[0].getWindowLengthMs())
        assertTrue(alarms[0].isAllowWhileIdle())
    }

    @Test
    // الحقل operation مهجّر بلا getter بديل في واجهة ScheduledAlarm، لذا
    // الوصول المباشر مقصود (انظر assertSingleImmutablePendingIntent).
    @Suppress("DEPRECATION")
    fun `exact permission granted schedules a precise doze alarm`() {
        val shadow = shadowAlarmManager()

        TimeAlarmReceiver.scheduleNext(context, triggerAtMillis)

        val alarms = shadow.getScheduledAlarms()
        assertEquals("منبهٌ واحدٌ مجدول", 1, alarms.size)
        val alarm = alarms[0]
        assertEquals(AlarmManager.RTC_WAKEUP, alarm.getType())
        assertEquals(triggerAtMillis, alarm.getTriggerAtMs())
        assertEquals(
            "دقيق: بلا نافذة تسامح (WINDOW_EXACT=0)",
            0L, alarm.getWindowLengthMs()
        )
        assertTrue(
            "يوقظ من Doze العميق",
            alarm.isAllowWhileIdle()
        )
        assertSingleImmutablePendingIntent(alarm.operation)
    }

    @Test
    // الحقل operation مهجّر بلا getter بديل في واجهة ScheduledAlarm، لذا
    // الوصول المباشر مقصود (انظر assertSingleImmutablePendingIntent).
    @Suppress("DEPRECATION")
    fun `missing exact permission falls back to a flexible doze alarm`() {
        val shadow = shadowAlarmManager()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val notBefore = System.currentTimeMillis() +
            TimeAlarmReceiver.FLEXIBLE_MIN_INTERVAL_MS

        TimeAlarmReceiver.scheduleNext(context, triggerAtMillis)

        // تراجع آمن: لا SecurityException ولا فقدان جدولة — يبقى الإعلان
        // يعمل منبهاً مرناً بفاصل 15 دقيقة على الأقل ويقترب من اللحظة الهدف.
        val alarms = shadow.getScheduledAlarms()
        assertEquals("منبهٌ واحدٌ مجدول", 1, alarms.size)
        val alarm = alarms[0]
        assertEquals(AlarmManager.RTC_WAKEUP, alarm.getType())
        assertTrue(alarm.getTriggerAtMs() >= notBefore)
        assertEquals(
            "مرن: نافذة إرشادية (WINDOW_HEURISTIC=-1)",
            -1L, alarm.getWindowLengthMs()
        )
        assertTrue(alarm.isAllowWhileIdle())
        assertNull(alarm.getAlarmClockInfo())
        assertSingleImmutablePendingIntent(alarm.operation)
    }

    @Test
    @Config(sdk = [29])
    fun `pre android12 schedules precise without any permission`() {
        val shadow = shadowAlarmManager()

        TimeAlarmReceiver.scheduleNext(context, triggerAtMillis)

        val alarms = shadow.getScheduledAlarms()
        assertEquals(1, alarms.size)
        val alarm = alarms[0]
        assertEquals(triggerAtMillis, alarm.getTriggerAtMs())
        assertEquals(
            "دقيق رغم غياب نظام الإذن قبل 12",
            0L, alarm.getWindowLengthMs()
        )
        assertTrue(alarm.isAllowWhileIdle())
    }

    @Test
    fun `cancel removes the pending alarm`() {
        val shadow = shadowAlarmManager()

        TimeAlarmReceiver.scheduleNext(context, triggerAtMillis)
        assertEquals(1, shadow.getScheduledAlarms().size)

        TimeAlarmReceiver.cancel(context)
        assertEquals(0, shadow.getScheduledAlarms().size)
    }

    @Test
    fun `first schedule after update replaces a legacy alarm clock`() {
        val shadow = shadowAlarmManager()
        // محاكاة منبّه ساعة سجّلته النسخة السابقة في «الدقة القصوى».
        scheduleLegacyAlarmClock(triggerAtMillis)
        assertEquals(1, shadow.getScheduledAlarms().size)
        assertTrue(shadow.getScheduledAlarms()[0].getAlarmClockInfo() != null)

        TimeAlarmReceiver.scheduleNext(context, triggerAtMillis)

        // الجدولة الجديدة تُلغي القديم: منبه واحد دقيق بلا أيقونة منبّه.
        val alarms = shadow.getScheduledAlarms()
        assertEquals("منبهٌ واحدٌ بعد الاستبدال", 1, alarms.size)
        assertNull(alarms[0].getAlarmClockInfo())
        assertFalse(
            "لا يبقى منبّه ساعة قديم",
            shadow.getScheduledAlarms().any { it.getAlarmClockInfo() != null }
        )
    }

    @Test
    fun `legacy alarm clock migration cancels only once`() {
        val shadow = shadowAlarmManager()
        val settings = SettingsRepository.create(context)
        scheduleLegacyAlarmClock(triggerAtMillis)

        TimeAlarmReceiver.cancelLegacyAlarmClockIfNeeded(context)

        assertEquals("الإلغاء الأول يزيل منبّه الساعة", 0,
            shadow.getScheduledAlarms().size)
        assertTrue(settings.isTimeAlarmClockMigrationDone())

        // بعد إتمام الترحيل لا يُلغى أي منبه جديد بنفس الطريقة.
        scheduleLegacyAlarmClock(triggerAtMillis)
        TimeAlarmReceiver.cancelLegacyAlarmClockIfNeeded(context)
        assertEquals("الترحيل لا يتكرر", 1, shadow.getScheduledAlarms().size)
    }

    @Test
    fun `wake lock window covers the full async broadcast window`() {
        // const val في الكيان في Kotlin يُجمَّع كثابت static على
        // الـ outer class مباشرةً (لا عبر Companion instance).
        val clazz = TimeAlarmReceiver::class.java
        val lockField = clazz.getDeclaredField("SHORT_WAKE_LOCK_MS")
        lockField.isAccessible = true
        val windowField = clazz.getDeclaredField("ALARM_ASYNC_WINDOW_MS")
        windowField.isAccessible = true

        // بند [4]: القفل يجب أن يغطي نافذة goAsync كاملةً (لتناسق بين
        // النطق والصحوة) — كان 5 ثوانٍ فقط دون نافذة البث 10 فينام
        // المعالج والنطق ناقص قبل اكتمال التهيئة.
        assertEquals(
            "WakeLock يغطي نافذة البث كاملة (بند [4])",
            (lockField.get(null) as Number).toLong(),
            (windowField.get(null) as Number).toLong()
        )
    }

    /** يعيد بناء نفس PendingIntent الذي يستخدمه المستقبل (نفس requestCode
     *  3701 ونفس الإجراء) لمحاكاة منبّه ساعة سجّلته نسخة سابقة. */
    private fun tickPendingIntent(): PendingIntent {
        val intent = Intent(context, TimeAlarmReceiver::class.java)
            .setAction(TimeAlarmReceiver.ACTION_TICK)
            .setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            3701,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
            PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleLegacyAlarmClock(trigger: Long) {
        alarmManager().setAlarmClock(
            AlarmManager.AlarmClockInfo(trigger, null),
            tickPendingIntent()
        )
    }

    /** يتحقق أن الـ PendingIntent غير قابل للتعديل (FLAG_IMMUTABLE — أمان
     *  بث المنبه على أندرويد 12+) وأن نيته هي tick إعلان الوقت نفسه.
     *  يُمرَّر operation (حقل ScheduledAlarm المهجّر بلا getter بديل). */
    private fun assertSingleImmutablePendingIntent(operation: PendingIntent?) {
        assertTrue(
            "PendingIntent غير قابل للتعديل",
            operation!!.isImmutable
        )
        assertEquals(
            TimeAlarmReceiver.ACTION_TICK,
            Shadows.shadowOf(operation).savedIntent?.action
        )
    }
}