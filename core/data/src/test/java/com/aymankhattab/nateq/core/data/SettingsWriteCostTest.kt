package com.aymankhattab.nateq.core.data

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** عدّاد خفيف لعمليات القرص المتزامنة أثناء كتابة إعداد واحد. */
object SettingsWriteCounters {
    var commits: Int = 0
        private set
    var applies: Int = 0
        private set
    var fullSnapshotReads: Int = 0
        private set
    var diskWaitNs: Long = 0L
        private set

    fun reset() {
        commits = 0
        applies = 0
        fullSnapshotReads = 0
        diskWaitNs = 0L
    }

    fun noteCommit(ns: Long) {
        commits++
        diskWaitNs += ns
    }

    fun noteApply(ns: Long) {
        applies++
        diskWaitNs += ns
    }

    fun noteFullSnapshot() {
        fullSnapshotReads++
    }
}

class CountingPrefs(
    private val delegate: SharedPreferences
) : SharedPreferences by delegate {

    override fun getAll(): MutableMap<String, *> {
        SettingsWriteCounters.noteFullSnapshot()
        return delegate.all
    }

    override fun edit(): SharedPreferences.Editor =
        CountingEditor(delegate.edit())
}

class CountingEditor(
    private val delegate: SharedPreferences.Editor
) : SharedPreferences.Editor by delegate {

    override fun commit(): Boolean {
        val start = System.nanoTime()
        val ok = delegate.commit()
        SettingsWriteCounters.noteCommit(System.nanoTime() - start)
        return ok
    }

    override fun apply() {
        val start = System.nanoTime()
        delegate.apply()
        SettingsWriteCounters.noteApply(System.nanoTime() - start)
    }
}

class CountingApplication : Application() {
    override fun getSharedPreferences(
        name: String?,
        mode: Int
    ): SharedPreferences = CountingPrefs(
        super.getSharedPreferences(name, mode)
    )
}

/**
 * قياس زمن كتابة إعداد واحد وعدد عمليات القرص لكل كتابة.
 *
 * يُشغَّل قبل وبعد إصلاح مسار الكتابة؛ الأرقام تُطبع في system-out
 * لتُقارَن من تقرير Gradle، ويحرس الاختبار ألا تعود الكتابة المتزامنة.
 *
 * تنبيه: ظلّ Robolectric لـ`apply()` يستدعي `QueuedWork.waitToFinish()`
 * فوراً، فيُحتسب زمن تفريغ القرص داخل الاستدعاء — بخلاف الجهاز الذي
 * يعيد `apply()` فوراً. لذلك يُفصل `diskWaitMs` عن `otherMs`، والمعيار
 * الحاسم هو عدد `commit` وعمليات المسح الكامل لا الزمن المطلق هنا.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = CountingApplication::class)
class SettingsWriteCostTest {

    @Test
    fun oneSettingsWrite_measuresTimeAndDiskOperations() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = SettingsRepository.create(context)

        // تسخين: الترحيل والتهيئة لا يُحتسبان في قياس الكتابة الواحدة.
        repo.setKeyboardHapticEnabled(false)
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()

        SettingsWriteCounters.reset()
        val startNs = System.nanoTime()
        repo.setKeyboardHapticEnabled(true)
        // زمن الاستدعاء المتزامن وحده — ما يحمله خيط الواجهة فعلاً.
        val syncMs = (System.nanoTime() - startNs) / 1_000_000.0
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val fmt = { ms: Double ->
            String.format(java.util.Locale.US, "%.3f", ms)
        }

        val diskWaitMs = SettingsWriteCounters.diskWaitNs / 1_000_000.0
        println(
            "SETTINGS_WRITE_COST syncMs=${fmt(syncMs)}" +
                " diskWaitMs=${fmt(diskWaitMs)}" +
                " otherMs=${fmt(syncMs - diskWaitMs)}" +
                " elapsedMs=${fmt(elapsedMs)}" +
                " commitCalls=${SettingsWriteCounters.commits}" +
                " applyCalls=${SettingsWriteCounters.applies}" +
                " fullSnapshotReads=" +
                "${SettingsWriteCounters.fullSnapshotReads}"
        )

        assertTrue(
            "الكتابة على الخيط الرئيسي يجب ألا تفتح قرصاً متزامناً",
            SettingsWriteCounters.commits == 0
        )
    }
}
