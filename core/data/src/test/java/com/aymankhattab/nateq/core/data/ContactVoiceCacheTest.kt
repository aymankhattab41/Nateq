package com.aymankhattab.nateq.core.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** حارس كاش جهات الاتصال: أي تغيّر في النص الخام يُبطله فوراً. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ContactVoiceCacheTest {

    private lateinit var context: Context
    private lateinit var settings: SettingsRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("nateq_settings", Context.MODE_PRIVATE)
            .edit().clear().commit()
        settings = SettingsRepository(context)
    }

    @Test
    fun externalRawChangeInvalidatesCachedContactMap() {
        settings.setContactVoicesRaw(
            VoiceProfileCodec.encode(
                mapOf("+100" to VoiceProfile(displayName = "قبل"))
            )
        )
        val store = ContactVoiceStore.create(context)
        assertEquals("قبل", store.get("+100")?.displayName)

        // تغيير من العملية الأخرى أو من واجهة أخرى بلا استدعاء put هنا.
        settings.setContactVoicesRaw(
            VoiceProfileCodec.encode(
                mapOf("+100" to VoiceProfile(displayName = "بعد"))
            )
        )
        assertEquals(
            "الكاش القديم يجب أن يُستبدل عند تغيّر النص الخام",
            "بعد",
            store.get("+100")?.displayName
        )
    }

    @Test
    fun unchangedRawKeepsSameCachedListInstance() {
        settings.setContactVoicesRaw(
            VoiceProfileCodec.encode(
                mapOf("+200" to VoiceProfile(displayName = "ثابت"))
            )
        )
        val store = ContactVoiceStore.create(context)
        val first = store.loadRecords()
        val second = store.loadRecords()
        assertSame(
            "القراءة المتكررة للنسخة نفسها لا تُعيد فك الترميز",
            first,
            second
        )
        store.invalidate()
        val afterInvalidation = store.loadRecords()
        assertEquals(1, afterInvalidation.size)
    }
}
