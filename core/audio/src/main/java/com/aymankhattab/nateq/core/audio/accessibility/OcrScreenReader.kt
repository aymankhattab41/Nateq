package com.aymankhattab.nateq.core.audio.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Display
import androidx.annotation.RequiresApi
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * قراءة العنصر المركّز بالتصوير والتعرّف الضوئي (OCR):
 * - يعتمد على واجهة [OcrModuleProvider] دون تضمين Tesseract أو Leptonica
 *   في الحزمة الأساسية.
 * - لا يُطلق أي تنزيل في الخلفية عند غياب الوحدة أو بيانات اللغة؛ يعلن
 *   الرسالة الواضحة فقط.
 * - عملية واحدة قيد التنفيذ أو الأحدث وإلغاء الأقدم وتحرير Bitmap فوراً.
 */
object OcrScreenReader {

    private const val TAG = "NATEQ_A11Y"
    private const val THREAD_NAME = "NATEQ_OCR"

    private val lock = Any()
    private var workerThread: HandlerThread? = null
    private val inFlightRequestId = AtomicLong(0L)

    fun readFocusedElement(service: AccessibilityService) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            announce(service, UNSUPPORTED)
            return
        }

        val appCtx = service.applicationContext ?: service
        if (!OcrModuleProvider.isReady(appCtx)) {
            announce(service, OcrModuleProvider.SERVICE_NOT_READY)
            return
        }

        val focusBounds = AccessibilityBridge.focusSnapshot()
            ?.boundsInScreen
            ?.takeUnless { it.isEmpty }

        val requestId = inFlightRequestId.incrementAndGet()
        captureScreenshot(service, focusBounds, requestId)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun captureScreenshot(
        service: AccessibilityService,
        bounds: Rect?,
        requestId: Long
    ) {
        runCatching {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(
                        result: AccessibilityService.ScreenshotResult
                    ) {
                        if (requestId != inFlightRequestId.get()) {
                            runCatching { result.hardwareBuffer.close() }
                            return
                        }

                        val bitmap = decode(result)
                        if (bitmap == null) {
                            announce(service, CAPTURE_FAILED)
                            return
                        }

                        if (requestId != inFlightRequestId.get()) {
                            bitmap.recycle()
                            return
                        }

                        handler().post {
                            if (requestId == inFlightRequestId.get()) {
                                process(service, bitmap, bounds, requestId)
                            } else {
                                bitmap.recycle()
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "screenshot error code=$errorCode")
                        announce(service, CAPTURE_FAILED)
                    }
                }
            )
        }.onFailure {
            Log.w(TAG, "takeScreenshot failed", it)
            announce(service, CAPTURE_FAILED)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun decode(
        result: AccessibilityService.ScreenshotResult
    ): Bitmap? {
        return try {
            val buffer = result.hardwareBuffer
            val wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
            val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
            buffer.close()
            copy
        } catch (t: Throwable) {
            Log.w(TAG, "screenshot decode failed", t)
            null
        }
    }

    private fun process(
        service: AccessibilityService,
        source: Bitmap,
        bounds: Rect?,
        requestId: Long
    ) {
        var image = source
        try {
            if (requestId != inFlightRequestId.get()) return

            val cropped = crop(source, bounds)
            if (cropped !== source) {
                source.recycle()
                image = cropped
            }

            if (requestId != inFlightRequestId.get()) return

            val appCtx = service.applicationContext ?: service
            if (!OcrModuleProvider.isReady(appCtx)) {
                announce(service, OcrModuleProvider.SERVICE_NOT_READY)
                return
            }

            val dataDir = OcrModuleStorage.tessdataRoot(appCtx)
            recognize(service, appCtx, image, dataDir, requestId)
        } finally {
            if (!image.isRecycled) {
                image.recycle()
            }
        }
    }

    private fun recognize(
        service: AccessibilityService,
        appCtx: Context,
        bitmap: Bitmap,
        dataDir: File,
        requestId: Long
    ) {
        val recognizer = OcrModuleProvider.createRecognizer(appCtx)
        if (recognizer == null) {
            announce(service, ENGINE_FAILED)
            return
        }
        try {
            val raw = recognizer.recognizeText(
                bitmap = bitmap,
                dataDir = dataDir,
                language = OcrModuleStorage.TESS_LANG_ARG
            )
            if (raw == null) {
                announce(service, ENGINE_FAILED)
                return
            }
            val text = raw.trim()
            if (requestId == inFlightRequestId.get()) {
                announce(service, if (text.isEmpty()) NO_TEXT else text)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "OCR failed", t)
            announce(service, READ_FAILED)
        }
    }

    private fun crop(source: Bitmap, bounds: Rect?): Bitmap {
        if (bounds == null) return source
        val left = bounds.left.coerceIn(0, source.width)
        val top = bounds.top.coerceIn(0, source.height)
        val right = bounds.right.coerceIn(left, source.width)
        val bottom = bounds.bottom.coerceIn(top, source.height)
        if (right - left <= 0 || bottom - top <= 0) return source
        return Bitmap.createBitmap(
            source,
            left,
            top,
            right - left,
            bottom - top
        )
    }

    private fun handler(): Handler {
        synchronized(lock) {
            var thread = workerThread
            if (thread == null || !thread.isAlive) {
                thread = HandlerThread(THREAD_NAME)
                thread.start()
                workerThread = thread
            }
            return Handler(thread.looper)
        }
    }

    /**
     * إغلاق خيط المعالجة الخلفية وإلغاء أي مهام معلقة عند تدمير الخدمة.
     */
    fun shutdown() {
        synchronized(lock) {
            inFlightRequestId.incrementAndGet()
            workerThread?.quitSafely()
            workerThread = null
        }
    }

    private fun announce(context: Context, text: String) {
        A11ySpeechCoordinator.speakAnnouncement(
            context = context.applicationContext,
            text = text,
            isInterruptAllowed = true
        )
    }

    private const val UNSUPPORTED = "قراءة الصور تتطلب أندرويد 11 أو أحدث"
    private const val CAPTURE_FAILED = "تعذّر التقاط الشاشة"
    private const val NO_TEXT = "لا يوجد نصّ في العنصر"
    private const val ENGINE_FAILED = "تعذّر تهيئة محرّك قراءة الصور"
    private const val READ_FAILED = "تعذّر قراءة الصورة"
}
