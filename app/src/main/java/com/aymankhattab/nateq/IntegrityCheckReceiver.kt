package com.aymankhattab.nateq

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.aymankhattab.nateq.core.audio.announcement.AnnouncementAppContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * مستقبل الفحص الدوري لسلامة التطبيق (بند 16).
 *
 * يُوقَظ عبر [IntegrityCheckScheduler] مرة كل 24 ساعة، فينفّذ الفحص الكامل
 * (التوقيع + الجذر + Hooks + Play Integrity) في الخلفية ويحفظ نتيجته
 * المشفّرة، ثم يعيد جدولة الفحص التالي. غير مُصدَّر للخارج: لا يستقبل إلا
 * نية PendingIntent الخاصة بالتطبيق.
 */
class IntegrityCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != IntegrityCheckScheduler.ACTION_CHECK) return
        // تطابق صارم مع بثّنا (حزمة + صف) لا مجرد اسم الحزمة.
        val component = intent.component
        if (component?.packageName != context.packageName) return
        if (component.className != IntegrityCheckReceiver::class.java.name) {
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val scope = (appContext as? AnnouncementAppContext)?.appScope
            ?: CoroutineScope(Dispatchers.IO)
        scope.launch {
            val wakeLock = acquireShortWakeLock(appContext)
            try {
                AppIntegrity.runFullCheck(appContext)
            } catch (t: Throwable) {
                Log.e(TAG, "فشل الفحص الدوري للسلامة", t)
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
                // الفحص التالي بعد 24 ساعة من هذه الدورة — يبقى السلسلة حية
                // حتى لو لم يفتح المستخدم التطبيق.
                IntegrityCheckScheduler.scheduleNext(appContext)
                pendingResult.finish()
            }
        }
    }

    /** قفل استيقاظ جزئي قصير يغطي نافذة الفحص (شبكة Play Integrity). */
    private fun acquireShortWakeLock(context: Context): PowerManager.WakeLock? {
        return try {
            val powerManager = context.getSystemService(
                PowerManager::class.java
            ) ?: return null
            powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "$TAG:check"
            ).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_MS)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "تعذر الحصول على قفل استيقاظ للفحص", t)
            null
        }
    }

    private companion object {
        const val TAG = "NateqIntegrity"
        const val WAKE_LOCK_MS = 10_000L
    }
}
