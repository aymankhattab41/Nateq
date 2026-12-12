package com.aymankhattab.nateq

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * إعادة جدولة الفحص الدوري للسلامة بعد إقلاع الجهاز أو تحديث التطبيق
 * (بند 16) — منبهات [android.app.AlarmManager] لا تصمد بعد الإقلاع أو
 * استبدال الحزمة، فتبقى السلسلة اليومية حية دون انتظار فتح التطبيق.
 *
 * الفحص الكامل نفسه لا يبدأ هنا: أول تشغيل بعد التحديث يكتشف تغيّر
 * versionCode المخزّن فينفّذه في الخلفية.
 */
class IntegrityBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        try {
            IntegrityCheckScheduler.ensureScheduled(context.applicationContext)
        } catch (t: Throwable) {
            Log.w(TAG, "تعذر إعادة جدولة الفحص الدوري بعد الإقلاع", t)
        }
    }

    private companion object {
        const val TAG = "NateqIntegrity"
    }
}
