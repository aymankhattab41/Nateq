package com.aymankhattab.nateq.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.EmbeddedStorage
import com.aymankhattab.nateq.core.audio.providers.EngineStatusRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * حارس اختبار تقرير تشخيص المحركات المدمجة:
 * يثبت عدم كتابة "جاهز" عند فشل أصوات Acapela المدمجة كلها أو بعضها.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class EmbeddedEnginesDiagnosticsReportTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun buildReport_whenAcapelaVoiceFails_doesNotReportReady() =
        kotlinx.coroutines.runBlocking {
            val baseDir = EmbeddedStorage.baseDir(
                context,
                EmbeddedStorage.Engine.ACAPELA
            )
            baseDir.mkdirs()
            val voiceDir = File(baseDir, "Salma").apply { mkdirs() }
            File(voiceDir, "Salma.inf").writeText("[Voice]\nSpeaker=Salma\n")
            File(voiceDir, "config.yaml").writeText(
                "param: Salma,a@b.com,123456\n"
            )

            EngineStatusRegistry.noteReady(
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            )
            EngineStatusRegistry.recordVoiceStatus(
                engineId = AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                voiceId = "Salma",
                isReady = false,
                code = "MULTIPLE_CANDIDATES",
                errorMessage = "تعدد ملفات الترخيص السداسية"
            )

            val report = buildEmbeddedEnginesDiagnosticsSection(context)

            val acapelaSection = report.substringAfter("محرك: Acapela")
            assertTrue(report.contains("محرك: Acapela"))
            val acapelaId = AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            assertFalse(
                "لا يجوز كتابة جاهز للمحرك عند فشل الصوت",
                acapelaSection.contains("الحالة: جاهز")
            )
            assertTrue(
                "يجب أن يذكر التقرير عدد الأصوات الفاشلة والسبب",
                acapelaSection.contains(
                    "فشل 1 من 1 أصوات: تعدد ملفات الترخيص السداسية"
                )
            )
            assertFalse(
                "لا يجوز كتابة آخر خطأ: لا يوجد عند وقوع الفشل",
                acapelaSection.contains("آخر خطأ: لا يوجد")
            )
        }
}
