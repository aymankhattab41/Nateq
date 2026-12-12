package com.aymankhattab.nateq

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * جدولة الفحص الدوري لسلامة التطبيق (بند 16).
 *
 * الفحص الكامل لا يعمل في كل إقلاع: يُنفَّذ مرة بعد كل تثبيت/تحديث ثم مرة
 * كل [INTERVAL_MS] (24 ساعة) في الخلفية عبر [AlarmManager]. المنبه من نوع
 * [AlarmManager.RTC] (لا يوقظ الجهاز) مع `setAndAllowWhileIdle` فلا يستهلك
 * بطارية في النوم العميق، والفحص غير حساس للوقت.
 *
 * يُعاد ضبطه بعد كل فحص (في [IntegrityCheckReceiver]) وبعد الإقلاع/التحديث
 * (في [IntegrityBootReceiver])، ويُضمن وجوده عند فتح التطبيق عبر
 * [ensureScheduled] دون تراكم منبهات.
 *
 * **لماذا لا يُكتفى بوجود PendingIntent؟** وجود النية المعلّقة لا يُثبت وجود
 * منبه مجدول: إلغاء منبه أو استبدال الحزمة قد يترك النية بلا منبه، فيظن
 * الفحص أنه مجدول أبداً. لذلك يُشتقّ موعد الإطلاق من **وقت آخر فحص مخزّن**
 * (وقت + 24 ساعة) فتكون الجدولة وصفاً لحالة الحقيقة لا لحالة النية.
 */
object IntegrityCheckScheduler {

    /** الفاصل الدوري: مرة كل 24 ساعة. */
    const val INTERVAL_MS = 24L * 60L * 60L * 1000L

    /** إجراء بث الفحص الدوري — مطابق للفلتر في AndroidManifest. */
    const val ACTION_CHECK =
        "com.aymankhattab.nateq.action.INTEGRITY_CHECK"

    /**
     * أدنى تأجيل حين يكون موعد الفحص مستحقاً أو مجهولاً: يمنع حلقة إطلاق
     * متلاحقة إن تعذّر تسجيل نتيجة فحص جديدة.
     */
    private const val MIN_RETRY_MS = 60L * 1000L

    private const val TAG = "NateqIntegrity"
    private const val REQUEST_CODE = 3721

    /**
     * يضبط المنبه القادم على [triggerAtMillis] (افتراضياً بعد 24 ساعة).
     * الإلغاء أولاً يمنع تراكم منبهات بنفس النية.
     */
    fun scheduleNext(
        context: Context,
        triggerAtMillis: Long = System.currentTimeMillis() + INTERVAL_MS
    ) {
        try {
            val alarmManager = context.getSystemService(
                Context.ALARM_SERVICE
            ) as? AlarmManager ?: return
            val pendingIntent = buildPendingIntent(context)
            alarmManager.cancel(pendingIntent)
            // RTC (لا يوقظ الجهاز) + allow-while-idle: يُنفَّذ عند أول نافذة
            // استيقاظ بعد الهدف إن كان الجهاز نائماً.
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC, triggerAtMillis, pendingIntent
            )
        } catch (t: Throwable) {
            Log.w(TAG, "تعذر جدولة الفحص الدوري للسلامة", t)
        }
    }

    /**
     * يضمن منبهاً واحداً في الموعد المشتق من آخر فحص مخزّن — استدعاؤه
     * مراراً لا يكرّر المنبه ولا يمدّد الفاصل.
     */
    fun ensureScheduled(context: Context) {
        val now = System.currentTimeMillis()
        val lastCheckedAt = AppIntegrity.lastFullCheckAtMillis(context)
        val trigger = when {
            // لا فحص سابق: أول دورة كاملة بعد 24 ساعة.
            lastCheckedAt == null -> now + INTERVAL_MS
            // موعد مستحق أو متأخر: أقرب فرصة ممكنة بسقف أدنى صريح.
            lastCheckedAt + INTERVAL_MS <= now -> now + MIN_RETRY_MS
            else -> lastCheckedAt + INTERVAL_MS
        }
        scheduleNext(context, trigger)
    }

    /** إلغاء المنبه الدوري (للاختبارات أو عند الحاجة). */
    fun cancel(context: Context) {
        try {
            val alarmManager = context.getSystemService(
                Context.ALARM_SERVICE
            ) as? AlarmManager ?: return
            alarmManager.cancel(buildPendingIntent(context))
        } catch (t: Throwable) {
            Log.w(TAG, "تعذر إلغاء منبه الفحص الدوري", t)
        }
    }

    private fun buildPendingIntent(context: Context): PendingIntent {
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            buildIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildIntent(context: Context): Intent {
        return Intent(context, IntegrityCheckReceiver::class.java)
            .setAction(ACTION_CHECK)
            .setPackage(context.packageName)
    }
}
