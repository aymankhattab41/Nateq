package com.aymankhattab.nateq

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.engine.TextProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * حارس تخصيص المسار الساخن: خطوات المعالجة تُبنى مرة واحدة لكل صيغة،
 * ولا يُعاد تخصيصها ولا تخصيص أنماطها مع كل جملة منطوقة.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class HotPathAllocationTest {

    private lateinit var processor: TextProcessor

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        processor = TextProcessor(context)
    }

    @Test
    fun processingSeveralAnnouncementsDoesNotRebuildStepLists() {
        val lazyField = TextProcessor::class.java
            .getDeclaredField("cachedHeavySteps\$delegate")
        lazyField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val lazy = lazyField.get(processor) as Lazy<List<Any>>

        val steps = lazy.value
        val size = steps.size
        val text = "وصلت الرسالة الساعة 09:45 بالمبلغ 1,234.50 ريال"
        repeat(10) {
            processor.process(text, "ar", applyDictionary = false)
        }

        assertSame(
            "قائمة الخطوات الثقيلة يجب أن تبقى الكائن نفسه",
            steps,
            lazy.value
        )
        assertEquals(
            "عدد الخطوات لا يتضخم مع التكرار",
            size,
            lazy.value.size
        )
    }
}
