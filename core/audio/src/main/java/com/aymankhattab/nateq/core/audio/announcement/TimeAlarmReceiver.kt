package com.aymankhattab.nateq.core.audio.announcement

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.aymankhattab.nateq.core.data.SettingsRepository
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * مستقبل إعلان الوقت التلقائي المستقل — يُوقَظ عبر [AlarmManager] عند رأس
 * الفاصل (بدون الاعتماد على عملية الخدمة حية أو مؤقت داخل RAM)، فينطق الوقت
 * ثم يعيد جدولة الفاصل التالي بنفسه.
 *
 * لماذا مستقبل مستقل؟
 * - جدولة مؤقتات الـ RAM داخل الخدمة الأمامية تموت عند قتل النظام للعملية
 *   أو تجمّدها في Doze؛ المنبه المسجَّل في مرحلة النظام يوقظها موثوقاً.
 * - يستخدم [TimeAnnouncementManager] المشترك (نفس كائن الودجت) فلا يتضاعف
 *   المحرك أو تتعارض حالتان؛ والإذن المعلن في الـ manifest هو
 *   SCHEDULE_EXACT_ALARM مع بديل منبّه مرن (setAndAllowWhileIdle) يعمل بلا إذن
 *   ويُطلق في Doze العميق قرب الوقت المستهدف بفاصل لا يقل عن 15 دقيقة.
 *
 * **بند 15:** لا يُستخدم setAlarmClock إطلاقاً في مسار إعلان الوقت (كان يضع
 * أيقونة منبّه دائمة في شريط الحالة ويوقظ الجهاز بلا داعٍ)؛ «الدقة القصوى»
 * تعني setExactAndAllowWhileIdle حصراً، والمسار المرن setAndAllowWhileIdle.
 */
class TimeAlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "NATEQ_ALARM"

        const val ACTION_TICK =
            "com.aymankhattab.nateq.action.TIME_ANNOUNCE_TICK"

        /** سقفُ إبقاء بثّ goAsync حياً بانتظار اكتمال النطق (10 ثوانٍ). */
        private const val ALARM_ASYNC_WINDOW_MS = 10_000L

        /** requestCode ثابت ليكون PendingIntent واحداً
         * (أي استدعاء لاحق يستبدله). */
        private const val REQUEST_CODE = 3701

        /**
         * أدنى فاصل لمسار المنبه المرن ([AlarmManager.setAndAllowWhileIdle]):
         * النظام يقيّد الإيقاظ المتكرر من Doze بما لا يقل عن 15 دقيقة، فنرفع
         * الهدف الأقرب من ذلك صراحةً بدل انتظار قصٍّ خفي من النظام.
         */
        internal const val FLEXIBLE_MIN_INTERVAL_MS = 15 * 60 * 1000L

        /**
         * جداولة الفاصل التالي عبر AlarmManager (بلا setAlarmClock إطلاقاً).
         * تُلغى أي جدولة قديمة أولاً — ومنها منبّه الساعة الذي كانت تسجّله
         * النسخ السابقة في «الدقة القصوى» — فتختفي أيقونته من شريط الحالة.
         * @param triggerAtMillis نقطة الزمن المطلقة لإطلاق المنبه
         * (حسب الوقت الحقيقي)
         */
        @JvmStatic
        fun scheduleNext(context: Context, triggerAtMillis: Long) {
            try {
                val alarmManager =
                    context.getSystemService(Context.ALARM_SERVICE)
                    as? AlarmManager ?: return
                val pendingIntent = buildPendingIntent(context)
                // إلغاء أي منبه معلّق (بنفس PendingIntent) قبل الجدولة الجديدة:
                // يزيل منبّه الساعة القديم وأيقونته فوراً بعد التحديث.
                cancelLegacyAlarmClockIfNeeded(context)
                alarmManager.cancel(pendingIntent)

                val maxPrecision = runCatching {
                    SettingsRepository.create(context)
                        .isTimeAlarmMaxPrecisionEnabled()
                }.getOrDefault(false)
                // فحص الإذن مسبقاً (أندرويد 12+): يمنع SecurityException على
                // الأجهزة الحقيقية ويجعل القرار صريحاً لا مبنياً على استثناء.
                val exactAllowed =
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                        alarmManager.canScheduleExactAlarms()
                if (maxPrecision && exactAllowed &&
                    tryScheduleExact(
                        alarmManager, triggerAtMillis, pendingIntent
                    )
                ) {
                    // «الدقة القصوى»: منبه دقيق يستيقظ من Doze بلا أيقونة
                    // منبّه في شريط الحالة.
                    return
                }
                // بدون إذن المنبهات الدقيقة على أندرويد 12+ (أو بعد رفض
                // المسار الدقيق أعلاه) نستخدم منبهاً مرناً يوقظ من Doze
                // العميق بلا أي إذن، بفاصل لا يقل عن 15 دقيقة — فيبقى إعلان
                // الوقت يعمل دائماً ويتجاوز الدقة متى منح المستخدم الإذن.
                if (maxPrecision || !exactAllowed) {
                    scheduleFlexible(
                        alarmManager, triggerAtMillis, pendingIntent
                    )
                } else {
                    // الإذن ممنوح (أو نسخة أقدم من 12): منبه دقيق من Doze.
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAtMillis,
                        pendingIntent
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "schedule next failed", t)
            }
        }

        /** جدولة دقيقة واحدة؛ يعيد false عند رفض إذن المنبهات الدقيقة. */
        private fun tryScheduleExact(
            alarmManager: AlarmManager,
            triggerAtMillis: Long,
            pendingIntent: PendingIntent
        ): Boolean = try {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent
            )
            true
        } catch (t: SecurityException) {
            Log.w(TAG, "exact alarm denied; using flexible alarm", t)
            false
        }

        /** منبّه مرن يوقظ من Doze بلا إذن، بفاصل لا يقل عن 15 دقيقة. */
        private fun scheduleFlexible(
            alarmManager: AlarmManager,
            triggerAtMillis: Long,
            pendingIntent: PendingIntent
        ) {
            val earliest =
                System.currentTimeMillis() + FLEXIBLE_MIN_INTERVAL_MS
            val target = maxOf(triggerAtMillis, earliest)
            if (target > triggerAtMillis) {
                Log.i(
                    TAG,
                    "flexible alarm pushed to the 15-minute minimum"
                )
            }
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                target,
                pendingIntent
            )
        }

        /**
         * **بند 15:** إلغاء منبّه الساعة القديم ([AlarmManager.setAlarmClock])
         * مرة واحدة بعد التحديث، حتى لو لم يُعَد جدولة الوقت بعد (إعلان
         * معطّل مثلاً) — فتزول أيقونة المنبّه الدائمة من شريط الحالة بدل أن
         * تبقى حتى أول جدولة. العلم في الإعدادات يمنع تكرار الإلغاء.
         */
        @JvmStatic
        fun cancelLegacyAlarmClockIfNeeded(context: Context) {
            try {
                val settings = SettingsRepository.create(context)
                if (settings.isTimeAlarmClockMigrationDone()) return
                val alarmManager =
                    context.getSystemService(Context.ALARM_SERVICE)
                    as? AlarmManager
                alarmManager?.cancel(buildPendingIntent(context))
                settings.setTimeAlarmClockMigrationDone(true)
            } catch (t: Throwable) {
                Log.w(TAG, "legacy alarm clock cancel failed", t)
            }
        }

        /** إلغاء أي منبه معلّق لإعلان الوقت. */
        @JvmStatic
        fun cancel(context: Context) {
            try {
                val alarmManager =
                    context.getSystemService(Context.ALARM_SERVICE)
                    as? AlarmManager ?: return
                alarmManager.cancel(buildPendingIntent(context))
            } catch (t: Throwable) {
                Log.w(TAG, "cancel failed", t)
            }
        }

        private fun buildPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, TimeAlarmReceiver::class.java)
                .setAction(ACTION_TICK)
                .setPackage(context.packageName)
            return PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
            )
        }

        /** مدة نافذة WakeLock العابرة (10 ثوانٍ). */
        internal const val SHORT_WAKE_LOCK_MS = 10_000L

        /** نافذة WakeLock جزئية مؤقتة (6 ثوانٍ = نافذة البث): تُحرَّر تلقائياً
         *  بوتوقيتها (acquire(timeout)) فالتسريب المقيّد مقصود — بلا حاجة لـ
         *  release يدوي، ولا يستنزف البطارية (منبه كل 15-60 دقيقة لثوانٍ). */
        internal fun acquireShortWakeLock(
            context: Context,
            timeoutMs: Long = SHORT_WAKE_LOCK_MS
        ): PowerManager.WakeLock? {
            return try {
                val pm = context.getSystemService(PowerManager::class.java)
                    ?: return null
                val safeTimeout = timeoutMs.coerceIn(1L, SHORT_WAKE_LOCK_MS)
                com.aymankhattab.nateq.core.audio.accessibility
                    .BatteryDiagnosticsTracker.recordWakeLockAcquired(
                        "$TAG:speech",
                        safeTimeout
                    )
                pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "$TAG:speech"
                ).apply {
                    setReferenceCounted(false)
                    acquire(safeTimeout)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "wake lock acquire failed", t)
                null
            }
        }

        /**
         * دورة إبقاء بثّ goAsync حياً بانتظار النطق (مفصولة للاختبار):
         * - [startContext] تجهيز الخدمة الأمامية العابرة قبل النطق.
         * - [addCompletionListener]/[removeCompletionListener] ربط خطاف
         *   اكتمال النطق بالمدار المشترك وإزالته في النهاية.
         * - [tick] تشغيل مدار إعلان الوقت (يرسّب الفاصل التالي أيضاً).
         * - [finishPending] يُستدعى مرة واحدة بالضبط: عند اكتمال النطق أو
         *   انقضاء نافذة [windowMillis] أو أي خروجٍ غير متوقع.
         */
        internal suspend fun runTickFlow(
            startContext: () -> Unit,
            addCompletionListener: (() -> Unit) -> Unit,
            removeCompletionListener: (() -> Unit) -> Unit,
            tick: () -> Unit,
            finishPending: () -> Unit,
            windowMillis: Long = ALARM_ASYNC_WINDOW_MS
        ) {
            val completionDeferred = CompletableDeferred<Unit>()
            val finished = AtomicBoolean(false)
            val finishOnce: () -> Unit = {
                if (finished.compareAndSet(false, true)) {
                    completionDeferred.complete(Unit)
                    finishPending()
                }
            }
            runCatching { startContext() }
            val listener = finishOnce
            addCompletionListener(listener)
            try {
                tick()
                withTimeoutOrNull(windowMillis) {
                    completionDeferred.await()
                }
            } finally {
                runCatching { removeCompletionListener(listener) }
                finishOnce()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_TICK) return
        // تطابق صارم مع بثّنا (حزمة + صف) وليس حزمة تحمل اسمنا فقط: أي بثّ موجه
        // لمكوّن آخر داخل حزمتنا (أداة/مستقبل آخر) لا يُشغّل نطق الوقت خطأً.
        val cn = intent.component
        if (cn?.packageName != context.packageName) return
        if (cn.className != TimeAlarmReceiver::class.java.name) return

        // Doze: بثّ المنبه يوقظ المعالج لنافذة قصيرة فقط. goAsync يُبقي شعاع
        // البثّ حياً لإنهاء جدولة الـ tick، وWakeLock جزئي مؤقت (6 ثوانٍ)
        // يغطي نافذة النطق في الخلفية (ربط المحرك وتهيئة الصوت): كان إعلان
        // كامل معرضاً للضياع لو عاد المعالج للنوم قبل اكتمال التهيئة.
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val appScope = (appContext as? AnnouncementAppContext)?.appScope
            ?: CoroutineScope(Dispatchers.Default)
        appScope.launch {
            val wakeLock = acquireShortWakeLock(appContext)
            // حارس إنهاء وحيد على مستوى onReceive: فُقدانُ خطافِ الاكتمال أو
            // فشل ربطه أو انقضاء سقف الأمان يُنهي البث هنا مرة واحدة أيضاً
            // (تشغيل التكرار ممنوع — finishٌ مكررٌ يرمي تحذيراً بلا لزوم).
            val finishedBroadcast = AtomicBoolean(false)
            fun finishOnce() {
                if (finishedBroadcast.compareAndSet(false, true)) {
                    pendingResult.finish()
                }
            }
            try {
                runTickFlow(
                    startContext = {
                        // شبكة أمان بند 16.2: تبدأ خدمة أمامية عابرة قبل
                        // النطق من سياق المنبه الخلفي وإن لم تكن خدمة
                        // الإعلانات قائمة، فتغطي نافذة النطق بأمان صوت
                        // الخلفية (أندرويد 15+/سامسونج) ثم توقف نفسها.
                        AnnouncementSchedulerService.startForSpeech(appContext)
                    },
                    addCompletionListener = { listener ->
                        // تحصين بند [4]: لا نُنهي البث فور إطلاق النطق
                        // اللاتزامني — بل نُبقي goAsync حياً حتى اكتمال النطق
                        // الفعلي لآخر جملة (أو مهلة الأمان في runTickFlow)
                        // فيُكمل المحركُ التهيئةَ والنطقَ رغم إيقاظ Doze.
                        AnnouncementSpeaker.getInstance(appContext)
                            .addCompletionListener(listener)
                    },
                    removeCompletionListener = { listener ->
                        AnnouncementSpeaker.getInstance(appContext)
                            .removeCompletionListener(listener)
                    },
                    tick = {
                        // المدار المشترك (نفس كائن الودجت/الأداة)
                        // ينطق ويرسب الفاصل التالي.
                        TimeAnnouncementManager.shared(appContext).onAlarmTick()
                    },
                    finishPending = ::finishOnce,
                    windowMillis = ALARM_ASYNC_WINDOW_MS
                )
            } catch (t: Throwable) {
                Log.e(TAG, "alarm tick failed", t)
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
                finishOnce()
            }
        }
    }
}