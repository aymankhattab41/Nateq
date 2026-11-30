package com.aymankhattab.nateq.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import java.lang.ref.WeakReference

/**
 * مانع تكرار رسائل Toast وضابط معدل ظهورها (ع٣٢-1):
 * - يمنع الرسائل المتطابقة خلال نافذة زمنية (ثانيتين).
 * - يلغي Toast السابق قيد العرض قبل إظهار جديد.
 * - يضمن عدم ظهور أكثر من Toast في الثانية.
 * - الرسالة المختلفة المرفوضة بالمعدل تُؤجَّل لا تُسقَط.
 * - آمن للاستدعاء من أي خيط (Main أو خلفية).
 */
object ToastDebouncer {

    private const val DEDUPE_WINDOW_MS = 2000L
    private const val MIN_INTERVAL_MS = 1000L

    /** آخر رسالة مؤجّلة: نصّها وسياقها ومدة عرضها. */
    private data class PendingToast(
        val context: Context,
        val text: String,
        val duration: Int
    )

    private var activeToastRef: WeakReference<Toast>? = null
    private var lastMessage: String? = null
    private var lastMessageTimeMs: Long = 0L
    private var lastShowTimeMs: Long = 0L
    private var pending: PendingToast? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val pendingShowRunnable = Runnable { flushPending() }

    /** يعرض [text] مع منع التكرار وضبط المعدل. */
    fun show(
        context: Context,
        text: CharSequence,
        duration: Int = Toast.LENGTH_SHORT
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val appCtx = context.applicationContext
            mainHandler.post { show(appCtx, text, duration) }
            return
        }

        val msgStr = text.toString().trim()
        if (msgStr.isEmpty()) return

        val now = SystemClock.uptimeMillis()

        // معلّقة مستحقة تُعرض قبل الرسالة الجديدة
        if (pending != null && !isRateLimited(now)) {
            flushPending()
        }

        // 1. إسقاط المتطابقة خلال ثانيتين
        if (lastMessage != null &&
            msgStr == lastMessage &&
            (now - lastMessageTimeMs) < DEDUPE_WINDOW_MS
        ) {
            return
        }

        // 2. ضبط المعدل: Toast واحد في الثانية
        if (isRateLimited(now)) {
            // لا إسقاط صامت: نحتفظ بالأحدث
            pending = PendingToast(
                context.applicationContext,
                msgStr,
                duration
            )
            schedulePending(now)
            return
        }

        showNow(context, text, duration, now)
    }

    /** يعرض رسالة من الموارد [resId]. */
    fun show(
        context: Context,
        resId: Int,
        duration: Int = Toast.LENGTH_SHORT
    ) {
        val text = runCatching {
            context.getString(resId)
        }.getOrNull() ?: return
        show(context, text, duration)
    }

    /** تصفير الحالة (للاختبارات فقط). */
    fun resetForTesting() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { resetForTesting() }
            return
        }
        mainHandler.removeCallbacks(pendingShowRunnable)
        pending = null
        activeToastRef?.get()?.cancel()
        activeToastRef = null
        lastMessage = null
        lastMessageTimeMs = 0L
        lastShowTimeMs = 0L
    }

    private fun isRateLimited(now: Long): Boolean =
        lastShowTimeMs > 0L && (now - lastShowTimeMs) < MIN_INTERVAL_MS

    /** طابور واحد: الأحدث يحل محل السابق. */
    private fun schedulePending(now: Long) {
        if (lastShowTimeMs == 0L) {
            flushPending()
            return
        }
        val delay = MIN_INTERVAL_MS - (now - lastShowTimeMs)
        mainHandler.removeCallbacks(pendingShowRunnable)
        mainHandler.postDelayed(
            pendingShowRunnable,
            delay.coerceAtLeast(0L)
        )
    }

    /**
     * يعرض المعلّقة عند انقضاء المعدل ثم يمسح الطابور.
     */
    private fun flushPending() {
        mainHandler.removeCallbacks(pendingShowRunnable)
        val next = pending ?: return
        val now = SystemClock.uptimeMillis()
        if (isRateLimited(now)) {
            pending = next
            schedulePending(now)
            return
        }
        pending = null
        showNow(next.context, next.text, next.duration, now)
    }

    private fun showNow(
        context: Context,
        text: CharSequence,
        duration: Int,
        now: Long
    ) {
        activeToastRef?.get()?.cancel()
        activeToastRef = null

        val toast = Toast.makeText(
            context.applicationContext,
            text,
            duration
        )
        activeToastRef = WeakReference(toast)
        lastMessage = text.toString().trim()
        lastMessageTimeMs = now
        lastShowTimeMs = now
        toast.show()
    }
}
