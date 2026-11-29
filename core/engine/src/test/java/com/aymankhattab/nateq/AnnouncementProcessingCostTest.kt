package com.aymankhattab.nateq

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.engine.TextProcessor
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * مِقياس زمن معالجة إعلان واحد، يُشغَّل بالاختبار نفسه قبل وبعد تحسين
 * المسارات الساخنة. النص يمثل إعلاناً حقيقياً غنياً بالأرقام والتواريخ
 * والرموز مع مقطع لاتيني، فيمرّ بالمسار الثقيل لا السريع فقط.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AnnouncementProcessingCostTest {

    private lateinit var processor: TextProcessor

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        processor = TextProcessor(context)
    }

    @Test
    fun measureOneAnnouncementProcessingTime() {
        val text = "وصلت الرسالة من أحمد الساعة 09:45 بتاريخ 2026-11-30 " +
            "المبلغ 1,234.50 ريال، رابط https://example.com/a/123 " +
            "والطلب رقم 1.6.191 جاهز Order ABC-42."
        // تسخين once حتى لا يُحتسب تحميل القاموس الأول داخل القياس.
        processor.process(text, "ar", applyDictionary = false)

        val rounds = 5
        val iterations = 60
        val samples = LongArray(rounds)
        for (round in 0 until rounds) {
            val start = System.nanoTime()
            repeat(iterations) {
                processor.process(text, "ar", applyDictionary = false)
            }
            samples[round] = System.nanoTime() - start
        }
        samples.sort()
        val medianNs = samples[rounds / 2]
        val perCallMs = medianNs / iterations / 1_000_000.0
        val marker = "ANNOUNCEMENT_PROCESS_COST totalMs=" +
            "${medianNs / 1_000_000.0} perCallMs=$perCallMs " +
            "iterations=$iterations rounds=$rounds"
        println(marker)
        Log.i("ANNOUNCEMENT_COST", marker)
        assertTrue(perCallMs >= 0.0)
    }
}
