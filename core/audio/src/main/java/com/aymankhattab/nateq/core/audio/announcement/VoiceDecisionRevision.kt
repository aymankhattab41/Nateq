package com.aymankhattab.nateq.core.audio.announcement

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import androidx.annotation.VisibleForTesting
import com.aymankhattab.nateq.core.data.SettingsChangeProvider
import java.util.concurrent.atomic.AtomicLong

/**
 * البند 13: عدّاد مراجعة قرارات الصوت.
 *
 * كل قرارٍ يُحسم من الإعدادات (صوت الفئة، المحرك، الإيموجي، التركيز الصوتي،
 * صوت التطبيق/جهة الاتصال) يُخزَّن في ذاكرةٍ مؤقتة تحمل رقمَ المراجعة الذي
 * حُسب عنده. ويتغيّر الرقم عند كل كتابة إعدادات (عبر [SettingsChangeProvider])
 * أو عند [invalidate] صريح — فلا يُبطَل أي مدخل عند الإعلان نفسه.
 *
 * **لماذا الكتابة لا كل مفتاح بعينه؟** لأن المزوّد يُخطر بالسلطان وحده بلا
 * أسماء مفاتيح، وكل كتابة إعداداتٍ نادرةٌ مقارنةً بالإعلانات؛ فإبطالُ الخريطة
 * كلها عند كتابةٍ واحدة يبقى أرخص من قراءة الإعدادات في كل إعلان.
 */
object VoiceDecisionRevision {

    private val counter = AtomicLong(0L)

    @Volatile
    private var observerRegistered = false

    @Volatile
    private var observer: ContentObserver? = null

    /** يسجّل مراقبًا واحدًا لسلطان الإعدادات لهذه العملية (يُستدعى من
     *  المنشئ؛ النداءات التالية بلا أثر). */
    fun ensureObserver(context: Context) {
        if (observerRegistered) return
        synchronized(this) {
            if (observerRegistered) return
            val appContext = context.applicationContext
            val contentObserver = object : ContentObserver(
                Handler(Looper.getMainLooper())
            ) {
                override fun onChange(selfChange: Boolean) {
                    bump()
                }
            }
            val registered = runCatching {
                appContext.contentResolver.registerContentObserver(
                    SettingsChangeProvider.uri(),
                    true,
                    contentObserver
                )
            }.isSuccess
            if (registered) {
                observer = contentObserver
                observerRegistered = true
            }
        }
    }

    /** رقم المراجعة الحالي — تقارنه الخريطة المخزَّنة قبل إعادة الاستخدام. */
    fun current(): Long = counter.get()

    /** يُبطل كل المدخلات المخزَّنة (كتابة إعدادات أو طلب صريح). */
    fun bump(): Long = counter.incrementAndGet()

    /** يُبطل المدخلات فورًا؛ اسمٌ صريح للاستدعاءات الدلالية. */
    fun invalidate() {
        bump()
    }

    @VisibleForTesting
    fun resetForTesting() {
        synchronized(this) {
            observer = null
            observerRegistered = false
            counter.set(0L)
        }
    }
}

/**
 * البند 13: خريطة مفاتيح محدودة (LRU) مرتبطة بعدّاد مراجعة.
 *
 * عند تغيّر المراجعة تُفرَّغ الخريطة كلها مرة واحدة (أرخص من فحص كل مدخل)،
 * فلا يبقى في الذاكرة قرارٌ محسوب من إعداداتٍ قديمة.
 */
internal class RevisionCache<K : Any, V : Any>(
    private val maxEntries: Int,
    private val revisionProvider: () -> Long =
        { VoiceDecisionRevision.current() }
) {

    private data class Entry<V>(val revision: Long, val value: V)

    private val lock = Any()

    private val entries = object :
        LinkedHashMap<K, Entry<V>>(maxEntries.coerceAtLeast(1), 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<K, Entry<V>>?
        ): Boolean = size > maxEntries
    }

    private var activeRevision: Long = Long.MIN_VALUE

    fun getOrCompute(key: K, compute: () -> V): V {
        val revision = revisionProvider()
        synchronized(lock) {
            if (activeRevision != revision) {
                entries.clear()
                activeRevision = revision
            }
            entries[key]?.let { return it.value }
        }
        val value = compute()
        synchronized(lock) {
            entries[key] = Entry(revision, value)
        }
        return value
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            activeRevision = Long.MIN_VALUE
        }
    }
}
