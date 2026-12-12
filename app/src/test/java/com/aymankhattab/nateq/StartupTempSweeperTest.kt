package com.aymankhattab.nateq

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.data.StartupTempSweeper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * اختبارات منظف الملفات المؤقتة اليتيمة عند الإقلاع (بند 19.2) عبر
 * Robolectric.
 *
 * **تطبيقٌ محايد بدل NateqApplication:** تطبيقُ المشروع يشغّل هو نفسه
 * `StartupTempSweeper(...).sweep()` على خيط IO في `onCreate`؛ فقد يسبق
 * تنظيفُه الخلفيّ التنظيفَ الذي يستدعيه الاختبار فيحذف الملفَ أولاً ويعيد
 * عدّادُ الاختبار صفراً (تذبذبٌ حقيقي ظهر على sdk=24). عزلُ التطبيق يجعل
 * العدّاد حتمياً ويقيس المنظف نفسه لا تسابقَ نسختين منه.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 30, 35, 37], application = Application::class)
class StartupTempSweeperTest {

    private val context
        get() = ApplicationProvider
            .getApplicationContext<android.content.Context>()

    @Before
    @After
    fun cleanDirs() {
        context.cacheDir.listFiles()?.forEach { it.delete() }
        listOfNotNull(
            context.getExternalFilesDir(null),
            context.filesDir
        ).forEach { base ->
            File(base, "downloads").listFiles()?.forEach { it.delete() }
        }
    }

    @Test
    fun orphanWavFilesInCache_areDeleted() {
        val cache = context.cacheDir
        val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
        val wavA = File(cache, "nateq_tts_1.wav")
            .apply { writeBytes(ByteArray(64)) }
        setFileTimestamp(wavA, cutoff - 60 * 60 * 1000L)
        val wavB = File(cache, "nateq_tts_2.wav")
            .apply { writeBytes(ByteArray(64)) }
        setFileTimestamp(wavB, cutoff - 3 * 60 * 60 * 1000L)
        val kept = File(cache, "settings.dat")
            .apply { writeBytes(ByteArray(16)) }

        val deleted = StartupTempSweeper(context).sweep()

        assertTrue(deleted >= 2)
        assertFalse("الملف اليتيم A حُذف", wavA.exists())
        assertFalse("الملف اليتيم B حُذف", wavB.exists())
        assertTrue("الملف غير الـ wav بقي", kept.exists())
    }

    @Test
    fun freshWavInCache_isKept() {
        // ملف واف أحدث من حدّ العمر (30 دقيقة) قد يكون جلسة TTS تولّدها
        // الآن خدمة :tts في عملية منفصلة — كان يُحذف لحظياً فتنقطع بداية
        // الصوت (بند الصمت عند الإقلاع).
        val cache = context.cacheDir
        val fresh = File(cache, "nateq_tts_now.wav")
            .apply { writeBytes(ByteArray(64)) }
        assertTrue("المقدمة تجعل الملف حديثاً", fresh.lastModified() > 0)

        val deleted = StartupTempSweeper(context).sweep()

        assertEquals(0, deleted)
        assertTrue("الملف الحديث بقي", fresh.exists())
    }

    @Test
    fun emptyCache_sweepsNothing() {
        val deleted = StartupTempSweeper(context).sweep()
        assertEquals(0, deleted)
    }

    private fun getDownloadsDir(): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "downloads").apply { mkdirs() }
    }

    @Test
    fun activeApkInDownloads_isNeverDeleted() {
        val downloads = getDownloadsDir()
        val apk = File(downloads, "nateq.apk")
            .apply { writeBytes(ByteArray(10_000)) }

        StartupTempSweeper(context).sweep()

        assertTrue("ملف الـ APK الحالي بقي", apk.exists())
    }

    private fun setFileTimestamp(file: File, time: Long) {
        val target = java.nio.file.attribute.FileTime.fromMillis(time)
        repeat(30) {
            runCatching {
                java.nio.file.Files.setLastModifiedTime(file.toPath(), target)
            }
            file.setLastModified(time)
            val actual = file.lastModified()
            if (kotlin.math.abs(actual - time) < 1000L) return
            Thread.sleep(15)
        }
    }

    @Test
    fun staleOldNamedApkInDownloads_isSwept() {
        // بند د.3.9: ملف APK قديم باسمٍ آخر فيُكنس عند القدم — لا يُعامل
        // معاملة النشط (nateq.apk).
        val downloads = getDownloadsDir()
        val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
        val stale = File(downloads, "stale_old.apk").apply {
            writeBytes(ByteArray(10_000))
        }
        setFileTimestamp(stale, cutoff - 60 * 60 * 1000L)
        assertTrue("الملف أُنشئ بنجاح", stale.exists())

        val deleted = StartupTempSweeper(context).sweep()

        assertTrue(
            "deleted=$deleted exists=${stale.exists()} " +
                "mtime=${stale.lastModified()} " +
                "now=${System.currentTimeMillis()} cutoff=$cutoff",
            deleted >= 1
        )
        assertFalse("الملف القديم اليتيم كُنس", stale.exists())
    }

    @Test
    fun partialAndEmptyDownloads_areNotDeleted() {
        val downloads = getDownloadsDir()
        val empty = File(downloads, "empty.bin")
            .apply { writeBytes(ByteArray(0)) }
        val partial = File(downloads, "update.tmp")
            .apply { writeBytes(ByteArray(100)) }

        StartupTempSweeper(context).sweep()

        assertTrue("الملف الفارغ (تنزيل قيد البدء) بقي", empty.exists())
        assertTrue("الملف الجزئي بقي", partial.exists())
    }
}
