package com.aymankhattab.nateq.core.audio.enginehost

import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.aymankhattab.nateq.core.audio.engine.AudioPathWait
import com.aymankhattab.nateq.core.audio.engine.SynthesisBudget
import com.aymankhattab.nateq.core.audio.engine.VoiceReadinessCoordinator
import com.aymankhattab.nateq.core.audio.providers.AcapelaModuleProvider
import com.aymankhattab.nateq.core.audio.providers.EngineStatusRegistry
import com.aymankhattab.nateq.core.audio.providers.MicrosoftStagesLog
import com.aymankhattab.nateq.core.audio.providers.NativeLibLoadResult
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineProvider
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineSessionFactory
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleProvider
import java.io.File
import java.io.FileOutputStream
import java.io.PrintStream
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking

/**
 * ع٢٩-5: مضيف المحركات الأصلية في عملية `:engine_host`.
 *
 * وحدها؛ فأي انهيار JNI يقتل هذه العملية فقط. الواجهة AIDL غير
 * مُصدَّرة ولا تصل لتطبيق خارجي أبداً.
 *
 * سلامة الأنبوب: كتّاب الـPCM لا يتقاطعون (محادثةٌ واحدة في كل
 * وقت — ردّ اتصال المحرّك أثناء speak)،
 * والإطار الأخير (الحالة) يُكتب قبل إغلاق الأنبوب دائماً فيقرأه
 * العميل قبل EOF بترتيبٍ مضمون.
 *
 * علامة الانهيار: تُكتب قبل كل تهيئة أصلية وتُمحى بعد رجوعها؛
 * فإن ماتت العملية أثناء التهيئة تبقى العلامة فترفض الدالة
 * التالية بـ`CRASHED_LAST_RUN` حتى يُطلب الإعادة بـforce.
 */
class EmbeddedEngineHostService : Service() {

    companion object {
        private const val TAG = "EngineHost"

        /** المحركات المعروفة — أي معرّف آخر يُرفض برمز معنون. */
        private val KNOWN_ENGINES = setOf(
            HostProtocol.ENGINE_VOCALIZER,
            HostProtocol.ENGINE_MICROSOFT,
            HostProtocol.ENGINE_ACAPELA
        )

        @Volatile
        private var installedUncaughtWrapper: HostCrashHandler? = null
    }

    private class HostCrashHandler(
        private val previous: Thread.UncaughtExceptionHandler?
    ) : Thread.UncaughtExceptionHandler {
        @Volatile
        var serviceRef: WeakReference<EmbeddedEngineHostService>? = null

        override fun uncaughtException(t: Thread, e: Throwable) {
            val svc = serviceRef?.get()
            if (svc != null) {
                HostCrashDiagnostics.writeHostJavaCrashReport(
                    context = svc,
                    thread = t,
                    throwable = e,
                    activeEngineId = svc.currentActiveEngineId
                )
            }
            previous?.uncaughtException(t, e)
        }
    }

    @Volatile
    internal var currentActiveEngineId: String? = null

    private val sessions = ConcurrentHashMap<String, HostEngineSession>()
    private val activeCancels = ConcurrentHashMap<Long, Runnable>()
    private val nextRequestId = AtomicLong(1L)

    /**
     * طابور النطق: طلب واحد ناطقاً في كل وقت (محرّك واحد لا يتحمّل
     * نطقين)، وميزانية كل طلب تبدأ بعد دخوله لا بعد انتظاره.
     */
    private val speakGate = Semaphore(1)

    /** معرّف الطلب الناطق فعلاً (لتمييز إلغاءه عن إلغاء منتظر). */
    private val speakingRequestId = AtomicLong(-1L)
    /** هل الطلب الناطق حالياً خلفية/تدفئة (volume<=0)؟ */
    private val speakingIsBackground = AtomicBoolean(false)
    /** عدد الطلبات الحقيقية المنتظرة؛ يسبقها إيقاف التدفئة الجارية. */
    private val pendingRealRequests = AtomicInteger(0)

    /** قفلُ عدّاد الطلبات الحقيقية وإشارةُ خلوّه (بند 10): تُفتح الإشارة
     *  لحظة هبوط العدّاد إلى صفر فيستيقظ المنتظرون فوراً بدل نومٍ متكرر. */
    private val realRequestsLock = Any()
    private var realRequestsIdle = CountDownLatch(0)

    /** يُسجّل طلباً حقيقياً جديداً ويُعيد إغلاق إشارة الخلوّ. */
    private fun realRequestQueued() {
        synchronized(realRequestsLock) {
            if (pendingRealRequests.get() == 0) {
                realRequestsIdle = CountDownLatch(1)
            }
            pendingRealRequests.incrementAndGet()
        }
    }

    /** يُنهي طلباً حقيقياً ويفتح إشارة الخلوّ عند هبوط العدّاد إلى صفر. */
    private fun realRequestFinished() {
        synchronized(realRequestsLock) {
            if (pendingRealRequests.decrementAndGet() <= 0) {
                pendingRealRequests.set(0)
                realRequestsIdle.countDown()
            }
        }
    }

    /** ينتظر خلوّ الطلبات الحقيقية على حدثها بسقف [AudioPathWait.cap]. */
    private fun awaitRealRequestsIdle(): Boolean {
        val latch = synchronized(realRequestsLock) { realRequestsIdle }
        return AudioPathWait.awaitSignal(latch)
    }

    private lateinit var executor: ExecutorService
    private lateinit var watchdog: ScheduledExecutorService

    private val binder = object : IEmbeddedEngineHost.Stub() {

        override fun init(
            engineId: String?,
            dataDir: String?,
            force: Boolean
        ): String {
            val rawId = engineId ?: return HostProtocol.error(
                "BAD_ENGINE",
                "معرف محرك فارغ"
            )
            val id = HostProtocol.normalizeEngineId(rawId)
            if (id !in KNOWN_ENGINES) {
                return HostProtocol.error("UNKNOWN_ENGINE", id)
            }
            val dir = dataDir ?: ""
            if (!force && HostProtocol.hasMarker(filesDir, id)) {
                val rawDetail = HostProtocol.readMarker(filesDir, id)
                val lastStage = if (id == HostProtocol.ENGINE_MICROSOFT) {
                    MicrosoftStagesLog.readLastStageName(
                        this@EmbeddedEngineHostService
                    )
                } else {
                    ""
                }
                val detail = if (lastStage.isNotBlank() &&
                    !rawDetail.contains("lastStage=$lastStage")
                ) {
                    "$rawDetail | lastStage=$lastStage"
                } else {
                    rawDetail
                }
                Log.e(TAG, "$id انهار في آخر تشغيل: $detail")
                val status = EngineStatusRegistry.EngineStatus(
                    engineId = id,
                    state = EngineStatusRegistry.State.CRASHED_LAST_RUN,
                    code = "CRASHED_LAST_RUN",
                    lastError = detail,
                    updatedAt = System.currentTimeMillis()
                )
                EngineStatusRegistry.writeStatusFile(filesDir, status)
                return HostProtocol.error("CRASHED_LAST_RUN", detail)
            }
            val prevActive = currentActiveEngineId
            currentActiveEngineId = id
            val res = try {
                HostProtocol.writeMarker(
                    filesDir,
                    id,
                    buildInitMarkerDetail(id, dir, "sessionFor")
                )
                if (id == HostProtocol.ENGINE_MICROSOFT &&
                    sessions[id] == null &&
                    NeuralEngineProvider.isAvailable(
                        this@EmbeddedEngineHostService
                    )
                ) {
                    val loadRes =
                        NeuralEngineProvider.prepareNativeLibsForHostInit(
                            this@EmbeddedEngineHostService
                        )
                    if (loadRes is NativeLibLoadResult.Failed) {
                        val msg = "${loadRes.libName}: ${loadRes.rawError}"
                        HostResult.failure("NATIVE_LIB_LOAD_FAILED", msg)
                    } else {
                        initSessionAfterLibs(id, dir)
                    }
                } else {
                    initSessionAfterLibs(id, dir)
                }
            } catch (t: Throwable) {
                HostCrashDiagnostics.writeHostJavaCrashReport(
                    context = this@EmbeddedEngineHostService,
                    thread = Thread.currentThread(),
                    throwable = t,
                    activeEngineId = id
                )
                if (id == HostProtocol.ENGINE_MICROSOFT) {
                    MicrosoftStagesLog.recordStage(
                        this@EmbeddedEngineHostService,
                        "init INIT_THREW: ${t.javaClass.name}: ${t.message}"
                    )
                }
                HostResult.failure(
                    "INIT_THREW",
                    "${t.javaClass.name}: ${t.message ?: ""}"
                )
            } finally {
                currentActiveEngineId = prevActive
                HostProtocol.clearMarker(filesDir, id)
            }
            if (!res.ok) {
                Log.e(
                    TAG,
                    "$id init refused [${res.code}]: ${res.message}"
                )
            }
            val status = if (res.ok) {
                EngineStatusRegistry.EngineStatus(
                    engineId = id,
                    state = EngineStatusRegistry.State.READY,
                    code = null,
                    lastError = null,
                    updatedAt = System.currentTimeMillis()
                )
            } else {
                val st = EngineStatusRegistry.stateForCode(
                    res.code ?: "UNKNOWN"
                )
                EngineStatusRegistry.EngineStatus(
                    engineId = id,
                    state = st,
                    code = res.code,
                    lastError = res.message,
                    updatedAt = System.currentTimeMillis()
                )
            }
            EngineStatusRegistry.writeStatusFile(filesDir, status)
            return encode(res)
        }

        private fun buildInitMarkerDetail(
            engineId: String,
            dir: String,
            phase: String
        ): String {
            val base = "init phase=$phase dir=$dir"
            if (engineId != HostProtocol.ENGINE_MICROSOFT) return base
            val lastStage = MicrosoftStagesLog.readLastStageName(
                this@EmbeddedEngineHostService
            )
            return if (lastStage.isNotBlank()) {
                "$base lastStage=$lastStage"
            } else {
                base
            }
        }

        private fun initSessionAfterLibs(id: String, dir: String): HostResult {
            val session = sessionFor(id)
                ?: return unavailableHostResult(id)
            if (id == HostProtocol.ENGINE_MICROSOFT) {
                logPreInitClassProvenance(
                    context = this@EmbeddedEngineHostService,
                    session = session
                )
            }
            HostProtocol.writeMarker(
                filesDir,
                id,
                buildInitMarkerDetail(id, dir, "session.init")
            )
            return session.init(dir)
        }

        private fun logPreInitClassProvenance(
            context: Context,
            session: HostEngineSession
        ) {
            val cls = session.javaClass
            val sessionSrc = cls.protectionDomain?.codeSource?.location
                ?.toString() ?: "unknown"
            val sessionLoader = cls.classLoader?.toString() ?: "null"
            val sessionCtors = formatDeclaredConstructors(cls)
            MicrosoftStagesLog.recordStage(
                context,
                "preInit provenance class=${cls.name} " +
                    "codeSource=$sessionSrc classLoader=$sessionLoader " +
                    "ctors=[$sessionCtors]"
            )

            val declaredList = cls.declaredClasses
            MicrosoftStagesLog.recordStage(
                context,
                "preInit declaredClasses count=${declaredList.size}"
            )
            var anyDeclaredOutsideModule = false
            for (declared in declaredList) {
                val dSrc = declared.protectionDomain?.codeSource?.location
                    ?.toString() ?: "unknown"
                val dLoader = declared.classLoader?.toString() ?: "null"
                val dCtors = formatDeclaredConstructors(declared)
                if (dSrc.contains("base.apk")) {
                    anyDeclaredOutsideModule = true
                }
                MicrosoftStagesLog.recordStage(
                    context,
                    "preInit declaredClass=${declared.name} " +
                        "codeSource=$dSrc classLoader=$dLoader ctors=[$dCtors]"
                )
            }

            val factorySrc = NeuralEngineSessionFactory::class.java
                .protectionDomain?.codeSource?.location?.toString()
                ?: "unknown"
            val hostResultSrc = HostResult::class.java
                .protectionDomain?.codeSource?.location?.toString()
                ?: "unknown"
            val sessionFromModuleApk = sessionSrc.contains("module.apk") &&
                !sessionSrc.contains("base.apk")
            val boundaryFromBaseApk = factorySrc.contains("base.apk") &&
                hostResultSrc.contains("base.apk")
            val inBaseLoader = runCatching {
                Class.forName(
                    "com.aymankhattab.nateq.neural.MicrosoftHostSession",
                    false,
                    EmbeddedEngineHostService::class.java.classLoader
                )
                true
            }.getOrDefault(false)
            MicrosoftStagesLog.recordStage(
                context,
                "preInit boundarySources " +
                    "NeuralEngineSessionFactory=$factorySrc " +
                    "HostResult=$hostResultSrc " +
                    "sessionFromModuleApk=$sessionFromModuleApk " +
                    "boundaryFromBaseApk=$boundaryFromBaseApk " +
                    "anyDeclaredInBaseApk=$anyDeclaredOutsideModule " +
                    "inBaseClassLoader=$inBaseLoader"
            )
        }

        private fun formatDeclaredConstructors(cls: Class<*>): String {
            return runCatching {
                cls.declaredConstructors.joinToString("; ") { ctor ->
                    val params = ctor.parameterTypes.joinToString(",") { p ->
                        p.name
                    }
                    "${ctor.name}($params)"
                }
            }.getOrDefault("err")
        }

        private fun unavailableHostResult(id: String): HostResult = when {
            id == HostProtocol.ENGINE_MICROSOFT &&
                !NeuralEngineProvider.isAvailable(
                    this@EmbeddedEngineHostService
                ) -> HostResult.failure(
                "MODULE_NOT_INSTALLED",
                "الصوت العصبي غير مثبت، اضغط للتنزيل"
            )
            id == HostProtocol.ENGINE_VOCALIZER &&
                !VocalizerModuleProvider.isAvailable(
                    this@EmbeddedEngineHostService
                ) -> HostResult.failure(
                "MODULE_NOT_INSTALLED",
                "محرك Vocalizer غير مثبت، اضغط للتنزيل"
            )
            id == HostProtocol.ENGINE_ACAPELA &&
                !AcapelaModuleProvider.isAvailable(
                    this@EmbeddedEngineHostService
                ) -> HostResult.failure(
                "MODULE_NOT_INSTALLED",
                AcapelaModuleProvider.unavailableReasonAr(
                    this@EmbeddedEngineHostService
                )
            )
            else -> HostResult.failure("UNKNOWN_ENGINE", id)
        }

        override fun listVoices(
            engineId: String?,
            langTag: String?
        ): String {
            val rawId = engineId ?: return HostProtocol.error(
                "BAD_ENGINE",
                "معرف محرك فارغ"
            )
            val id = HostProtocol.normalizeEngineId(rawId)
            if (id !in KNOWN_ENGINES) {
                return HostProtocol.error("UNKNOWN_ENGINE", id)
            }
            val voices = when (id) {
                HostProtocol.ENGINE_VOCALIZER -> {
                    val session = sessions[id] as? VocalizerHostSession
                    session?.listVoices() ?: emptyList()
                }
                HostProtocol.ENGINE_ACAPELA -> {
                    val session = sessions[id] as? AcapelaHostSession
                    session?.listVoices() ?: emptyList()
                }
                else -> emptyList()
            }
            return HostProtocol.encodeVoices(voices)
        }

        override fun synthesize(
            engineId: String?,
            voiceId: String?,
            text: String?,
            rate: Float,
            pitch: Float,
            volume: Float,
            out: ParcelFileDescriptor?
        ): String = synthesizeWithLanguage(
            engineId = engineId,
            voiceId = voiceId,
            text = text,
            rate = rate,
            pitch = pitch,
            volume = volume,
            languageTag = null,
            out = out
        )

        override fun synthesizeWithLanguage(
            engineId: String?,
            voiceId: String?,
            text: String?,
            rate: Float,
            pitch: Float,
            volume: Float,
            languageTag: String?,
            out: ParcelFileDescriptor?
        ): String {
            val rawId = engineId ?: return HostProtocol.error(
                "BAD_ENGINE",
                "معرف محرك فارغ"
            )
            val id = HostProtocol.normalizeEngineId(rawId)
            val pipe = out ?: return HostProtocol.error(
                "BAD_PIPE",
                "لم يُمرَّر أنبوب صوت"
            )
            val content = text ?: ""
            if (content.isEmpty()) {
                runCatching { pipe.close() }
                return HostProtocol.error("EMPTY_TEXT", "نصّ فارغ")
            }
            val session = sessions[id]
                ?: run {
                    runCatching { pipe.close() }
                    return HostProtocol.error(
                        "NOT_INITIALIZED",
                        "المحرك $id غير مهيّأ"
                    )
                }
            val request = SpeakRequest(
                voiceId = voiceId ?: "",
                text = content,
                rate = rate,
                pitch = pitch,
                volume = volume,
                languageTag = languageTag
            )
            val requestId = nextRequestId.getAndIncrement()
            val cancelled = AtomicBoolean(false)
            val speakDone = AtomicBoolean(false)
            val timedOut = AtomicBoolean(false)
            val sink = PcmSink(pipe)
            activeCancels[requestId] = Runnable {
                cancelled.set(true)
                // إلغاء طلب في الطابور لا يوقف جاريه: لا يُستدعى
                // stop() إلا إذا كان هذا الطلب هو الناطق فعلاً.
                if (speakingRequestId.get() == requestId) {
                    runCatching { session.stop() }
                }
            }
            val budgetMs = SynthesisBudget.inactivityBudgetMs(content.length)
            val isBackgroundRequest = volume <= 0f
            if (!isBackgroundRequest) {
                realRequestQueued()
                // بند 22: أوقف تدفئة/معاينة جارية فور وصول طلب حقيقي.
                if (speakingIsBackground.get()) {
                    val speaking = speakingRequestId.get()
                    if (speaking > 0L) {
                        val action = activeCancels[speaking]
                        if (action != null) {
                            runCatching { executor.execute(action) }
                        }
                    }
                }
            }
            try {
                executor.execute {
                    var guard: ScheduledFuture<*>? = null
                    var gateHeld = false
                    currentActiveEngineId = id
                    try {
                    // بند 22: طلبات حقيقية لها أولوية على التدفئة/المعاينة،
                    // مع الحفاظ على قيد محرك واحد نشط في كل وقت.
                    if (isBackgroundRequest) {
                        while (true) {
                            if (cancelled.get()) break
                            if (pendingRealRequests.get() > 0) {
                                // بند 10: انتظار حدث خلوّ الطلبات الحقيقية
                                // بسقف AudioPathWait.MAX_WAIT_MS، لا نوم 20ms.
                                if (!awaitRealRequestsIdle() &&
                                    pendingRealRequests.get() > 0
                                ) {
                                    Log.w(TAG,
                                        AudioPathWait.timeoutMessage(
                                            id,
                                            "المحرك مشغول بطلبات حقيقية"
                                        ))
                                    break
                                }
                                continue
                            }
                            if (speakGate.tryAcquire(
                                    AudioPathWait.TICK_MS,
                                    TimeUnit.MILLISECONDS
                                )
                            ) {
                                gateHeld = true
                                break
                            }
                        }
                    } else {
                        if (speakingIsBackground.get()) {
                            val speaking = speakingRequestId.get()
                            if (speaking > 0L) {
                                activeCancels[speaking]?.run()
                            }
                        }
                        speakGate.acquire()
                        gateHeld = true
                    }
                    if (cancelled.get() || !gateHeld) {
                        val code =
                            if (cancelled.get()) "CANCELLED" else "CANCELLED"
                        val skipped = HostResult.failure(
                            "CANCELLED",
                            "أُلغي الطلب قبل بدئه"
                        )
                        sink.end(
                            HostProtocol.STATUS_ERROR,
                            "CANCELLED",
                            skipped.message ?: ""
                        )
                        return@execute
                    }
                    // انتظار الطابور ليس خمولاً للمحرك: نبضةٌ فورية
                    // تُعلم الطرفين ببدء الميزانية من هنا لا من البناء.
                    runCatching { sink.ping() }
                    if (cancelled.get()) {
                        val skipped = HostResult.failure(
                            "CANCELLED",
                            "أُلغي الطلب قبل بدئه"
                        )
                        sink.end(
                            HostProtocol.STATUS_ERROR,
                            "CANCELLED",
                            skipped.message ?: ""
                        )
                        return@execute
                    }
                    speakingRequestId.set(requestId)
                    speakingIsBackground.set(isBackgroundRequest)
                    // حارس الخمول لا الزمن الكلّي: ما دامت الشرائح
                    // تتوالى (تقدّمٌ حديث) لا يُقطع الطلب مهما طال؛
                    // وإن انقطع لمدّة الميزانية فهو خمولٌ حقيقي.
                    guard = watchdog.scheduleWithFixedDelay(
                        {
                            if (speakDone.get()) {
                                return@scheduleWithFixedDelay
                            }
                            val now = SystemClock.uptimeMillis()
                            if (sink.nativeWindowOpen(now)) {
                                // نداء أصليّ متزامن (تحميل صوت Acapela
                                // أو توليده) لا يبثّ إطاراتٍ في أثنائه،
                                // فالنبضة تُبقي حارسَي المضيف والعميل
                                // على علم بأن العمل جارٍ فيُكمل النطق.
                                runCatching { sink.ping() }
                                return@scheduleWithFixedDelay
                            }
                            if (HostWatchdog.expired(
                                    now,
                                    sink.lastProgressAtMs(),
                                    budgetMs
                                )
                            ) {
                                timedOut.set(true)
                                runCatching { session.stop() }
                            }
                        },
                        HostWatchdog.DEFAULT_POLL_MS,
                        HostWatchdog.DEFAULT_POLL_MS,
                        TimeUnit.MILLISECONDS
                    )
                    // خيط التنفيذ: يعمل على خيط خلفي من مسبح executor
                    // التابع للمضيف (وليس خيط الواجهة Main).
                    // الحجب بـ runBlocking مقصود لانتظار دالة
                    // session.speak المعلقة قبل إغلاق sink.
                    var res = try {
                        runBlocking {
                            session.speak(request, sink, cancelled)
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "$id speak انهار: ${t.message}", t)
                        HostResult.failure(
                            "ENGINE_ERROR",
                            t.message ?: "خطأ غير متوقّع"
                        )
                    }
                    speakDone.set(true)
                    if (timedOut.get() && res.ok) {
                        res = HostResult.failure(
                            "GENERATION_TIMEOUT",
                            "خمول نطق $id " +
                                "${budgetMs}ms بلا تقدّم"
                        )
                    }
                    sink.end(
                        if (res.ok) {
                            HostProtocol.STATUS_OK
                        } else {
                            HostProtocol.STATUS_ERROR
                        },
                        res.code ?: "",
                        res.message ?: ""
                    )
                } catch (t: InterruptedException) {
                    Thread.currentThread().interrupt()
                    Log.w(TAG, "توقف خيط النطق لـ$id: ${t.message}")
                } catch (t: Throwable) {
                    Log.e(TAG, "$id synthesize فشل: ${t.message}", t)
                    val fail = HostResult.failure(
                        "ENGINE_ERROR",
                        t.message ?: "خطأ غير متوقّع"
                    )
                    sink.end(
                        HostProtocol.STATUS_ERROR,
                        fail.code ?: "",
                        fail.message ?: ""
                    )
                } finally {
                    guard?.cancel(false)
                    if (requestId == speakingRequestId.get()) {
                        speakingRequestId.set(-1L)
                        speakingIsBackground.set(false)
                    }
                    if (gateHeld) speakGate.release()
                    if (!isBackgroundRequest) {
                        realRequestFinished()
                    }
                    activeCancels.remove(requestId)
                    sink.close()
                }
            }
            } catch (t: Throwable) {
                if (!isBackgroundRequest) {
                    realRequestFinished()
                }
                activeCancels.remove(requestId)
                runCatching {
                    sink.end(
                        HostProtocol.STATUS_ERROR,
                        "ENGINE_ERROR",
                        t.message ?: "تعذّر جدولة النطق"
                    )
                }
                sink.close()
                return HostProtocol.error(
                    "ENGINE_ERROR",
                    t.message ?: "تعذّر جدولة النطق"
                )
            }
            return HostProtocol.ok(requestId.toString())
        }

        override fun cancel(requestId: Long) {
            val action = activeCancels[requestId] ?: return
            // لا نُوقف المحرّك على خيط Binder: قد يحجزه النطق
            // الحالي (قفل speak) فيتعطّل بقية الواجهة.
            runCatching { executor.execute(action) }
        }

        override fun shutdown(engineId: String?): String {
            if (engineId == HostProtocol.SHUTDOWN_KILL_PROCESS) {
                for (session in sessions.values) {
                    runCatching { session.shutdown() }
                }
                sessions.clear()
                HostWarmStatusRegistry.clearAll(
                    this@EmbeddedEngineHostService
                )
                stopSelf()
                // بند 10: جدولة القتل بعد مهلة قصيرة تسمح بصرف ردّ Binder،
                // بلا نومٍ في خيط (كان Thread.sleep(60L) داخل خيط جديد).
                android.os.Handler(
                    android.os.Looper.getMainLooper()
                ).postDelayed({
                    android.os.Process.killProcess(
                        android.os.Process.myPid()
                    )
                }, 60L)
                return HostProtocol.ok()
            }
            val rawId = engineId ?: return HostProtocol.error(
                "BAD_ENGINE",
                "معرف محرك فارغ"
            )
            val id = HostProtocol.normalizeEngineId(rawId)
            sessions.remove(id)?.let { session ->
                runCatching { session.shutdown() }
            }
            HostWarmStatusRegistry.clearWarmStatus(
                this@EmbeddedEngineHostService,
                id
            )
            Log.i(TAG, "أُغلق محرك $id")
            HostLog.i(id, "أُغلق محرك $id")
            return HostProtocol.ok()
        }

        override fun getLog(engineId: String?, maxLines: Int): String {
            val rawId = engineId ?: return ""
            val id = HostProtocol.normalizeEngineId(rawId)
            val lines = if (maxLines <= 0) {
                HostLog.BUFFER_CAPACITY
            } else {
                maxLines
            }
            return HostLog.getLog(id, lines)
        }

        override fun getWarmStatus(engineId: String?): String {
            val rawId = engineId ?: return HostProtocol.error(
                "BAD_ENGINE",
                "معرف فارغ"
            )
            val id = HostProtocol.normalizeEngineId(rawId)
            val status = HostWarmStatusRegistry.readWarmStatus(
                this@EmbeddedEngineHostService,
                id
            )
            return if (status != null && status.pcmSuccess) {
                HostProtocol.ok(HostWarmStatusRegistry.toJson(status))
            } else {
                HostProtocol.error("NOT_WARM", "المحرك غير دافئ")
            }
        }
    }

    override fun onCreate() {
        installUncaughtExceptionHandler()
        super.onCreate()
        runCatching {
            val stderrFile = File(cacheDir, "engine_host_stderr.log")
            if (stderrFile.length() > 500_000L) {
                stderrFile.delete()
            }
            val fd = Os.open(
                stderrFile.absolutePath,
                OsConstants.O_WRONLY or
                    OsConstants.O_CREAT or
                    OsConstants.O_APPEND,
                420
            )
            Os.dup2(fd, 2)
            Os.close(fd)
            val fos = FileOutputStream(stderrFile, true)
            System.setErr(PrintStream(fos, true))
        }
        // قبل أي استخدام للمحرك: عطّل fdsan في هذه العملية.
        // libNuanceVocalizer.so يغلق واصفاً مملوكاً لـFILE* بـclose خام
        // (vplatform_file_Close)، وهو ما يُجهض العملية عند تفعيل fdsan
        // (targetSdk 29+). SmartVoice ينجو لأنه يستهدف API 28.
        NativeFdsanGuard.ensureDisabled()
        executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "engine-host-synth")
        }
        watchdog = Executors.newScheduledThreadPool(1) { runnable ->
            Thread(runnable, "engine-host-watchdog")
        }
    }

    private fun installUncaughtExceptionHandler() {
        val existingWrapper = installedUncaughtWrapper
        if (existingWrapper != null &&
            Thread.getDefaultUncaughtExceptionHandler() === existingWrapper
        ) {
            existingWrapper.serviceRef = WeakReference(this)
            return
        }
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        val unwrappedPrev = if (prev is HostCrashHandler) null else prev
        val wrapper = HostCrashHandler(unwrappedPrev).apply {
            serviceRef = WeakReference(this@EmbeddedEngineHostService)
        }
        installedUncaughtWrapper = wrapper
        Thread.setDefaultUncaughtExceptionHandler(wrapper)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    /**
     * `TRIM_MEMORY_RUNNING_LOW` أُهمل في API 34، لكنه ما يزال العتبة
     * الوحيدة المعبّرة عن «الذاكرة منخفضة والتطبيق يعمل» على النطاق
     * المدعوم (minSdk 24..37)، والبدائل الجديدة تغيّر متى يُخفَّض الحمل.
     * فإبقاؤه مقصود وكتم التحذير هنا لا إهمال. والشرط الثاني زائد لأن
     * `TRIM_MEMORY_BACKGROUND` أعلى من `TRIM_MEMORY_RUNNING_LOW`.
     */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            sessions[HostProtocol.ENGINE_MICROSOFT]?.trimResources()
            (sessions[HostProtocol.ENGINE_VOCALIZER] as? VocalizerHostSession)
                ?.trimResources()
            VoiceReadinessCoordinator.onTrimMemory(level)
            HostWarmStatusRegistry.clearAll(this)
        }
    }

    override fun onDestroy() {
        for (session in sessions.values) {
            runCatching { session.shutdown() }
        }
        sessions.clear()
        HostWarmStatusRegistry.clearAll(this)
        runCatching { executor.shutdownNow() }
        runCatching { watchdog.shutdownNow() }
        super.onDestroy()
    }

    /** جلسة المحرك (تُنشأ عند أول استعمال). */
    private fun sessionFor(id: String): HostEngineSession? {
        val normId = HostProtocol.normalizeEngineId(id)
        sessions[normId]?.let { return it }
        val created = when (normId) {
            HostProtocol.ENGINE_VOCALIZER ->
                if (VocalizerModuleProvider.isAvailable(this)) {
                    VocalizerHostSession(this)
                } else {
                    return null
                }
            HostProtocol.ENGINE_MICROSOFT ->
                NeuralEngineProvider.createSession(this) ?: return null
            HostProtocol.ENGINE_ACAPELA ->
                if (AcapelaModuleProvider.isAvailable(this)) {
                    AcapelaHostSession(this)
                } else {
                    return null
                }
            else -> return null
        }
        return sessions.putIfAbsent(normId, created) ?: created
    }

    private fun encode(res: HostResult): String {
        if (!res.ok) {
            return HostProtocol.error(
                res.code ?: "UNKNOWN",
                res.message
            )
        }
        return res.payload?.let { HostProtocol.ok(it) }
            ?: HostProtocol.ok()
    }
}
