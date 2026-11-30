package com.aymankhattab.nateq.core.audio.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * عميل TextToSpeech مشترك لكل محرك.
 *
 * شاشات الهاتف والمكالمة والهاتف السريع والكيبورد كانت كل واحدة تنشئ
 * مثيلاً جديداً عند كل دخول، فيُعاد ربط خدمة TTS وتحميل المحرك عشرات
 * المرات في الجلسة الواحدة. المثيل يُنشأ هنا مرة واحدة لكل حزمة محرك
 * ويُعاد استخدامه، مع عدّاد مراجع يضمن عدم إغلاقه وهو لا يزال مستخدماً.
 * لا يُغيّر هذا أولوية المحرك: كل عميل يضبط لغته وصوته بعد [acquire]
 * كما كان يفعل من قبل.
 *
 * هوية المثيل هي **المحرك وحده**: إدخال اللغة أو الغرض في المفتاح يُنتج
 * أكثر من عميل للمحرك نفسه ويكسر عقد «عميل واحد لكل محرك ولغة». اللغة
 * تُضبط من المستدعي بعد الاستحواذ، تماماً كما في المسار الأصلي.
 */
object SharedTtsClient {

    private const val DEFAULT_ENGINE_KEY = "<system-default>"

    private class Entry(val key: String) {
        lateinit var tts: TextToSpeech
        var refs: Int = 0
        var initStatus: Int? = null
        var retired: Boolean = false
        val listeners: MutableList<TextToSpeech.OnInitListener> =
            mutableListOf()
    }

    private val entries = HashMap<String, Entry>()
    private val liveInstances = IdentityHashMap<TextToSpeech, Entry>()
    private val lock = Any()
    private val createdSinceBoot = AtomicInteger(0)
    private val reusedSinceBoot = AtomicInteger(0)
    private val acquiredSinceBoot = AtomicInteger(0)

    /** عدد المثائل الحية الآن — يُستخدم في اختبارات دورة الحياة. */
    internal val activeInstanceCount: Int
        get() = synchronized(lock) { liveInstances.size }

    /** عدد مثيلات TTS التي أُنشئت فعلياً منذ إقلاع العملية. */
    val createdSinceBootCount: Int get() = createdSinceBoot.get()

    /** عدد مرات إعادة استخدام مثيل قائم بدل إنشاء مثيل جديد. */
    val reuseCount: Int get() = reusedSinceBoot.get()

    /** إجمالي طلبات الاستحواذ منذ الإقلاع. */
    val acquireCountSinceBoot: Int get() = acquiredSinceBoot.get()

    /** ملخّص أرقام فقط بلا أسماء محركات ولا نصوص منطوقة. */
    fun diagnosticSummary(): String =
        "SharedTtsClient active=$activeInstanceCount " +
            "created=$createdSinceBootCount " +
            "reused=$reuseCount " +
            "acquired=$acquireCountSinceBoot"

    /**
     * يعيد مثيلاً حياً للمحرك [engine] (null = محرك النظام) ويُسجّل
     * [onInit] فيه. إن كان المثيل مهيّأً سلفاً يُبلَّغ المستمع على الخيط
     * الرئيسي في الدورة التالية، فيبقى سلوك التهيئة مطابقاً للأصل.
     */
    fun acquire(
        context: Context,
        engine: String? = null,
        onInit: TextToSpeech.OnInitListener? = null
    ): TextToSpeech {
        var immediateStatus: Int? = null
        val entry = synchronized(lock) {
            val key = keyOf(engine)
            val found = entries[key] ?: Entry(key).also {
                entries[key] = it
            }
            if (found.refs == 0) {
                val bridge = TextToSpeech.OnInitListener { status ->
                    onInitialized(found, status)
                }
                @Suppress("DEPRECATION")
                found.tts = try {
                    if (engine == null) {
                        TextToSpeech(context.applicationContext, bridge)
                    } else {
                        TextToSpeech(
                            context.applicationContext, bridge, engine
                        )
                    }
                } catch (t: Throwable) {
                    entries.remove(key)
                    throw t
                }
                liveInstances[found.tts] = found
                createdSinceBoot.incrementAndGet()
            } else {
                reusedSinceBoot.incrementAndGet()
            }
            acquiredSinceBoot.incrementAndGet()
            found.refs++
            if (onInit != null) {
                val status = found.initStatus
                if (status == null) {
                    found.listeners += onInit
                } else {
                    immediateStatus = status
                }
            }
            found
        }
        immediateStatus?.let { status ->
            Handler(Looper.getMainLooper()).post {
                onInit?.onInit(status)
            }
        }
        return entry.tts
    }

    /**
     * يُخرج مثيل المحرك من التخزين المؤقت بلا إغلاقه: مراجعه الحالية
     * تبقى صالحة حتى يُحرَّر آخرها. يُستخدم فقط عند إعادة الربط بعد
     * فشل/مهلة، إذ لا يُصلح إعادة استخدام المثيل المعلّق ربطه.
     */
    fun invalidate(engine: String?) {
        synchronized(lock) {
            entries.remove(keyOf(engine))?.retired = true
        }
    }

    /** تحرير مرجع واحد؛ لا يُغلق المثيل إلا عند آخر مرجع. */
    fun release(tts: TextToSpeech?) {
        if (tts == null) return
        val finished = synchronized(lock) {
            val entry = liveInstances[tts] ?: return
            if (entry.refs <= 0) return@synchronized null
            entry.refs--
            if (entry.refs > 0) return@synchronized null
            liveInstances.remove(tts)
            if (!entry.retired && entries[entry.key] === entry) {
                entries.remove(entry.key)
            }
            entry.listeners.clear()
            entry
        } ?: return
        runCatching { finished.tts.shutdown() }
    }

    private fun keyOf(engine: String?): String =
        engine?.takeIf { it.isNotBlank() } ?: DEFAULT_ENGINE_KEY

    private fun onInitialized(entry: Entry, status: Int) {
        val pending = synchronized(lock) {
            entry.initStatus = status
            entry.listeners.toList().also { entry.listeners.clear() }
        }
        for (listener in pending) {
            runCatching { listener.onInit(status) }
        }
    }
}
