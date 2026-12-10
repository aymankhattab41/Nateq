package com.aymankhattab.nateq.core.audio.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.aymankhattab.nateq.core.audio.announcement.AnnouncementSpeaker
import com.aymankhattab.nateq.core.audio.engine.SpeechEntryPoints
import com.aymankhattab.nateq.core.data.SettingsRepository
import java.util.concurrent.atomic.AtomicReference

/**
 * موجّه اختصارات المفاتيح القابل للتهيئة (ع٢٩-13، ع٤١-ب1).
 * - يقرأ جدول الربط من الإعدادات عند كل حدث (ShortcutBindingTable).
 * - يستهلك المفتاح فقط عند تحقّق إيماءةٍ مربوطة (النمط المعتمد في ب1).
 * - استمرارُ المفتاحين معاً يتولّاه مؤقّت الطوارئ في الخدمة التي تنادي
 *   executeGesture(BOTH_HOLD).
 * - أثناء الإيقاف المؤقت لا يُستهلك ولا يُنفَّذ غير BOTH_HOLD (الاستئناف)،
 *   لأنّ isActive تعود false والمؤقّت يبقى يعمل.
 */
class KeyShortcutRouter(
    private val service: AccessibilityService,
    private val settings: SettingsRepository,
    private val stateStore: A11yStateStore?
) {

    private val bindingsRef = AtomicReference(
        ShortcutBindingTable.decode(settings.getA11yShortcutBindings())
    )

    private val detector = ShortcutGestureDetector(
        isGestureBound = { bindingsRef.get().isBound(it) }
    )

    /** جدول الربط الحالي (نسخةٌ للقراءة). */
    fun bindings(): ShortcutBindingTable = bindingsRef.get()

    /** إعادة تحميل جدول الربط بعد تغييره من الإعدادات. */
    fun reloadBindings() {
        bindingsRef.set(
            ShortcutBindingTable.decode(settings.getA11yShortcutBindings())
        )
    }

    /** حفظ جدول ربطٍ جديد في الإعدادات وتطبيقه فوراً. */
    fun setBindings(table: ShortcutBindingTable) {
        bindingsRef.set(table)
        settings.setA11yShortcutBindings(table.encode())
    }

    private val timeoutHandler = Handler(Looper.getMainLooper())
    private var pendingTimeoutRunnable: Runnable? = null

    private fun cancelPendingTimeout() {
        pendingTimeoutRunnable?.let { timeoutHandler.removeCallbacks(it) }
        pendingTimeoutRunnable = null
    }

    /** إعادة ضبط كاشف الإيماءات وإلغاء أي مهام مؤجلة (البند 10 و12). */
    fun reset() {
        cancelPendingTimeout()
        detector.reset()
    }

    /** @return هل تم استهلاك الحدث؟ */
    fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        val key = volumeKeyOf(event.keyCode) ?: return false

        val isCanceled = event.isCanceled ||
            (event.flags and KeyEvent.FLAG_CANCELED != 0) ||
            (event.flags and KeyEvent.FLAG_CANCELED_LONG_PRESS != 0)
        if (isCanceled) {
            cancelPendingTimeout()
            detector.onKeyCancel(key)
            return true
        }

        val isConnected = stateStore?.isConnected() == true ||
            AccessibilityBridge.isConnected() ||
            com.aymankhattab.nateq.util.AccessibilityUtils
                .isNateqAccessibilityServiceEnabled(
                    service.applicationContext
                )
        // البند 12: مسار المفاتيح ساخن — الميزة تُقرأ من اللقطة لا الإعدادات.
        val isFeatureEnabled = AccessSnapshotStore.current
            ?.isFeatureEnabled(FeatureFlags.FEATURE_KEY_SHORTCUTS)
            ?: false
        if (!isConnected || !isFeatureEnabled) {
            reset()
            return false
        }

        val isPaused = stateStore?.isPaused() == true

        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                val detection = detector.onKeyDown(
                    key = key,
                    eventTimeMs = event.eventTime,
                    isLongPress = event.isLongPress,
                    repeatCount = event.repeatCount
                )
                if (detection.gesture != null) {
                    cancelPendingTimeout()
                    if (!isPaused ||
                        bindingsRef.get().actionFor(detection.gesture) ==
                        ShortcutAction.TOGGLE_PAUSE
                    ) {
                        executeGesture(detection.gesture)
                    }
                } else if (detector.hasPending()) {
                    cancelPendingTimeout()
                    val run = Runnable {
                        val timeoutDetection = detector.onTimeout(
                            currentTimeMs = SystemClock.uptimeMillis(),
                            key = key
                        )
                        timeoutDetection.gesture?.let { g ->
                            if (!isPaused ||
                                bindingsRef.get().actionFor(g) ==
                                ShortcutAction.TOGGLE_PAUSE
                            ) {
                                executeGesture(g)
                            }
                        }
                    }
                    pendingTimeoutRunnable = run
                    timeoutHandler.postDelayed(
                        run,
                        detector.doublePressWindowMs
                    )
                }
                if (isPaused) {
                    val gesture = detection.gesture
                    if (gesture != null) {
                        bindingsRef.get().actionFor(gesture) ==
                            ShortcutAction.TOGGLE_PAUSE
                    } else if (detector.hasPending()) {
                        // كاشف الإيماءات يرتقب إمكانية ثلاثية أو مهلة
                        true
                    } else {
                        false
                    }
                } else {
                    detection.consume
                }
            }
            KeyEvent.ACTION_UP -> {
                val detection = detector.onKeyUp(key, event.eventTime)
                if (detection.gesture != null) {
                    cancelPendingTimeout()
                    if (!isPaused ||
                        bindingsRef.get().actionFor(detection.gesture) ==
                        ShortcutAction.TOGGLE_PAUSE
                    ) {
                        executeGesture(detection.gesture)
                    }
                }
                if (isPaused) {
                    val gesture = detection.gesture
                    if (gesture != null) {
                        bindingsRef.get().actionFor(gesture) ==
                            ShortcutAction.TOGGLE_PAUSE
                    } else {
                        false
                    }
                } else {
                    detection.consume
                }
            }
            else -> false
        }
    }

    /** تنفيذ الفعل المربوط بإيماءةٍ (يُستدعى من اختصار المفاتيح والطوارئ). */
    fun executeGesture(gesture: ShortcutGesture) {
        executeAction(bindingsRef.get().actionFor(gesture))
    }

    /** تنفيذ فعلٍ مباشرةً. */
    fun executeAction(action: ShortcutAction) {
        val context = service.applicationContext
        when (action) {
            ShortcutAction.READ_SCREEN -> readScreenNow(context)
            ShortcutAction.READ_CLIPBOARD -> readClipboard(context)
            ShortcutAction.REPEAT_LAST ->
                RepeatSpellController.repeatLast(context)
            ShortcutAction.SPELL_LAST ->
                RepeatSpellController.spellLast(context)
            ShortcutAction.WHERE_AM_I ->
                WhereAmIController.announceCurrentLocation(context)
            ShortcutAction.TOGGLE_PAUSE -> togglePause(context)
            ShortcutAction.TOGGLE_CONTINUOUS -> toggleContinuous(context)
            ShortcutAction.OCR_FOCUS -> readImage(context)
            ShortcutAction.READ_FULL_URL -> readFullLinks(context)
            ShortcutAction.REPEAT_PREVIOUS ->
                RepeatSpellController.repeatPrevious(context)
            ShortcutAction.SPEECH_HISTORY ->
                RepeatSpellController.announceHistory(context)
            ShortcutAction.SHOW_QUICK_MENU -> A11yQuickMenu.toggle(service) {
                executeAction(it)
            }
            ShortcutAction.EXPAND_READ_MORE -> expandReadMoreExplicit(context)
            ShortcutAction.NEXT_ENGINE -> switchToNextEngine(context)
            ShortcutAction.PREVIOUS_ENGINE -> switchToPreviousEngine(context)
            ShortcutAction.NONE ->
                Log.i(TAG, "no action bound for gesture")
        }
    }

    /** يبدّل محرك نطق النظام إلى المحرك التالي. */
    private fun switchToNextEngine(context: Context) {
        NextEngineSwitcher.triggerSwitch(context, isNext = true)
    }

    /** يبدّل محرك نطق النظام إلى المحرك السابق. */
    private fun switchToPreviousEngine(context: Context) {
        NextEngineSwitcher.triggerSwitch(context, isNext = false)
    }

    /** ع٤٣-1: تنفيذ صريح لإيماءة «قراءة المزيد» وتوسيع الرسالة المفوكسة. */
    private fun expandReadMoreExplicit(context: Context) {
        if (!isFeatureActive(
                FeatureFlags.FEATURE_READ_MORE_EXPAND,
                context
            )
        ) {
            announce(context, "ميزة قراءة المزيد غير مفعّلة")
            return
        }
        val svc = service as? NateqAccessibilityService
        if (svc == null) {
            announce(context, "خدمة إمكانية الوصول غير متصلة")
            return
        }
        svc.launchExpandReadMoreExplicit { result ->
            if (result != null) {
                announce(context, result)
            } else {
                announce(context, "لا يوجد نص مقتطع لتوسيعه")
            }
        }
    }

    /** ع٤١-ب6: يبدّل القراءة المستمرة (مشروطة بمفتاح ميزتها). */
    private fun toggleContinuous(context: Context) {
        val reading = ContinuousReader.isReading()
        if (!reading && !isFeatureActive(
                FeatureFlags.FEATURE_CONTINUOUS_READING, context
            )
        ) {
            announce(context, "القراءة المستمرة غير مفعّلة")
            return
        }
        ContinuousReader.toggle(continuousSource())
    }

    /** ع٤١-ب12: يقرأ العنصر المركّز بالتصوير (مشروط بمفتاح ميزته). */
    private fun readImage(context: Context) {
        if (!isFeatureActive(FeatureFlags.FEATURE_OCR_READING, context)) {
            announce(context, "قراءة الصور غير مفعّلة")
            return
        }
        OcrScreenReader.readFocusedElement(service)
    }

    private fun isFeatureActive(feature: String, context: Context): Boolean {
        // البند 12: اللقطة أولاً — لا قراءة إعدادات في مسار المفاتيح.
        val snapshot = AccessSnapshotStore.current
        return if (snapshot != null) {
            FeatureFlags.isActive(
                feature,
                context = context,
                snapshot = snapshot,
                stateStore = stateStore
            )
        } else {
            FeatureFlags.isActive(
                feature,
                context = context,
                settings = settings,
                stateStore = stateStore
            )
        }
    }

    private fun announce(
        context: Context,
        text: String,
        source: SpeechEntryPoints.Source =
            SpeechEntryPoints.Source.KEY_SHORTCUT
    ) {
        // البند 13: التجهيزُ عند الضغط أولًا، ثم حسم الصوت — لا ينتظر
        // معالجةُ النص استعلامَ جهات الاتصال وسبع طبقات حسم.
        val prepared = A11ySpeechCoordinator.prepareArrival(
            context = context,
            text = text,
            source = source,
            isInterruptAllowed = true
        ) ?: return
        // ع٤١-ب11، ع٤٥: التبديل التلقائي حسب التطبيق الأمامي وصوت جهة الاتصال.
        // البند 12: من اللقطة إن وُجدت، فلا قراءة إعدادات في مسار المفاتيح.
        val snapshot = AccessSnapshotStore.current
        val voice = if (snapshot != null) {
            A11yVoiceResolver.resolve(
                context = context,
                snapshot = snapshot,
                packageName = AccessibilityBridge.resolveForegroundPackage(),
                senderName = AccessibilityBridge.currentSenderHint()
            )
        } else {
            A11yVoiceResolver.resolve(
                context = context,
                settings = settings,
                packageName = AccessibilityBridge.resolveForegroundPackage(),
                senderName = AccessibilityBridge.currentSenderHint()
            )
        }
        A11ySpeechCoordinator.speakPrepared(
            context = context,
            prepared = prepared,
            voiceId = voice?.voiceId,
            engineOverride = voice?.engine,
            speechRate = voice?.speechRate,
            pitch = voice?.pitch,
            volume = voice?.volume
        )
    }

    private fun continuousSource(): ContinuousReader.Source =
        object : ContinuousReader.Source {
            override fun readTexts(): List<String> =
                AccessibilityBridge.readScreenTexts()

            override fun scrollForward(): Boolean =
                AccessibilityBridge.scrollForward()

            override fun currentPackage(): String? =
                AccessibilityBridge.foregroundPackage()

            override fun announce(text: String) {
                this@KeyShortcutRouter.announce(
                    service.applicationContext,
                    text
                )
            }

            override fun isSpeaking(): Boolean =
                AnnouncementSpeaker.getInstance(
                    service.applicationContext
                ).isSpeaking()
        }

    private fun readScreenNow(context: Context) {
        if (!isFeatureActive(
                FeatureFlags.FEATURE_READ_SCREEN_NOW,
                context
            )
        ) {
            announce(context, "ميزة قراءة الشاشة غير مفعّلة")
            return
        }
        val texts = AccessibilityBridge.readScreenTexts()
            .filter { it.isNotBlank() }
        val focus = AccessibilityBridge.focusSnapshot()
            ?.readableText()
            ?.takeIf { it.isNotBlank() }
        val message = when {
            texts.isNotEmpty() -> texts.joinToString(". ")
            focus != null -> focus
            else -> "لا يوجد نصّ على الشاشة"
        }
        announce(context, message)
    }

    /** ع٤١-ب7: ينطق الروابط كاملةً من الشاشة (إيماءة «اقرأ الرابط
     *  كاملاً») — بديلُ الطلب عن النطق المختصر؛ مشروطٌ بمفتاح الميزة. */
    private fun readFullLinks(context: Context) {
        if (!isFeatureActive(FeatureFlags.FEATURE_URL_SHORTENING, context)) {
            announce(context, "اختصار الروابط غير مفعّل")
            return
        }
        val texts = buildList {
            AccessibilityBridge.focusSnapshot()?.readableText()
                ?.let { add(it) }
            addAll(AccessibilityBridge.readScreenTexts())
        }
        val urls = texts
            .flatMap { UrlShortenerSpoken.findUrlsForSpeech(it) }
            .distinct()
        val message = if (urls.isEmpty()) {
            "لا يوجد رابط على الشاشة"
        } else {
            urls.joinToString(". ") {
                UrlShortenerSpoken.sanitizeUrlsForSpeech(it, keepFullUrl = true)
            }
        }
        announce(context, message, source = SpeechEntryPoints.Source.FULL_URL)
    }

    private fun readClipboard(context: Context) {
        if (!isFeatureActive(
                FeatureFlags.FEATURE_CLIPBOARD_READING,
                context
            )
        ) {
            announce(context, "ميزة قراءة الحافظة غير مفعّلة")
            return
        }
        val manager = context.getSystemService(
            Context.CLIPBOARD_SERVICE
        ) as? ClipboardManager
        val clip = manager?.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(context).toString()
        } else {
            null
        }
        val message = text?.takeIf { it.isNotBlank() } ?: "الحافظة فارغة"
        announce(context, message)
    }

    private fun togglePause(context: Context) {
        val store = stateStore ?: return
        val newPaused = !store.isPaused()
        store.setPaused(newPaused)
        A11ySpeechCoordinator.speakAnnouncement(
            context = context,
            text = if (newPaused) "الخدمة موقوفة" else "الخدمة تعمل",
            isInterruptAllowed = true,
            source = SpeechEntryPoints.Source.KEY_SHORTCUT
        )
    }

    private fun volumeKeyOf(keyCode: Int): VolumeKey? = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> VolumeKey.UP
        KeyEvent.KEYCODE_VOLUME_DOWN -> VolumeKey.DOWN
        else -> null
    }

    companion object {
        private const val TAG = "NATEQ_TTS"

        /** إجراء اختبار إيماءةٍ يُرسَل من شاشة الإعدادات (ع٤١-ب1.6). */
        const val ACTION_TEST_SHORTCUT =
            "com.aymankhattab.nateq.action.TEST_SHORTCUT"

        /** مفتاح الإيماءة المطلوب اختبارها في بثّ الاختبار. */
        const val EXTRA_GESTURE = "gesture"
    }
}
