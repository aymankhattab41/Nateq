package com.aymankhattab.nateq.core.audio.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech

/**
 * عميل TextToSpeech مشترك لكل محرك.
 *
 * شاشات الهاتف والمكالمة والهاتف السريع والكيبورد كانت كل واحدة تنشئ
 * مثيلاً جديداً عند كل دخول، فيُعاد ربط خدمة TTS وتحميل المحرك عشرات
 * المرات في الجلسة الواحدة. المثيل يُنشأ هنا مرة واحدة لكل حزمة محرك
 * ويُعاد استخدامه، مع عدّاد مراجع يضمن عدم إغلاقه وهو لا يزال مستخدماً.
 * لا يُغيّر هذا أولوية المحرك: كل عميل يضبط لغته وصوته بعد [acquire]
 * كما كان يفعل من قبل.
 */
object SharedTtsClient {

    private const val DEFAULT_ENGINE_KEY = "<system-default>"

    private class Entry {
        lateinit var tts: TextToSpeech
        var created: Boolean = false
        var refs: Int = 0
        var initStatus: Int? = null
        val listeners: MutableList<TextToSpeech.OnInitListener> =
            mutableListOf()
    }

    private val entries = HashMap<String, Entry>()
    private val lock = Any()

    /** عدد المثائل الحية — يُستخدم في اختبارات دورة الحياة فقط. */
    internal val activeInstanceCount: Int
        get() = synchronized(lock) { entries.size }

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
            val key = engine?.takeIf { it.isNotBlank() }
                ?: DEFAULT_ENGINE_KEY
            val found = entries[key] ?: Entry().also { entries[key] = it }
            if (!found.created) {
                found.created = true
                val bridge = TextToSpeech.OnInitListener { status ->
                    onInitialized(key, status)
                }
                @Suppress("DEPRECATION")
                found.tts = if (engine == null) {
                    TextToSpeech(context.applicationContext, bridge)
                } else {
                    TextToSpeech(
                        context.applicationContext, bridge, engine
                    )
                }
            }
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

    /** تحرير مرجع واحد؛ لا يُغلق المثيل إلا عند آخر مرجع. */
    fun release(tts: TextToSpeech?) {
        if (tts == null) return
        synchronized(lock) {
            val key = entries.entries
                .firstOrNull { it.value.tts === tts }?.key ?: return
            val entry = entries[key] ?: return
            entry.refs--
            if (entry.refs > 0) return
            entries.remove(key)
            entry.listeners.clear()
            runCatching { entry.tts.shutdown() }
        }
    }

    private fun onInitialized(key: String, status: Int) {
        val pending = synchronized(lock) {
            val entry = entries[key] ?: return
            entry.initStatus = status
            entry.listeners.toList().also { entry.listeners.clear() }
        }
        for (listener in pending) {
            runCatching { listener.onInit(status) }
        }
    }
}
