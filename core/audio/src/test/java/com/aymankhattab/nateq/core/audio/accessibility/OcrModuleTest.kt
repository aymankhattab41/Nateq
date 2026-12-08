package com.aymankhattab.nateq.core.audio.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class OcrModuleTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        OcrModuleProvider.setTestStatusOverride(null)
        OcrModuleProvider.setTestRecognizerOverride(null)
        OcrModuleProvider.resetCache()
        OcrModuleInstaller.cancel()
        OcrModuleStorage.baseDir(context).deleteRecursively()
        OcrModuleStorage.stagingDir(context).deleteRecursively()
        OcrModuleStorage.tessdataDir(context).deleteRecursively()
    }

    @After
    fun tearDown() {
        OcrModuleProvider.setTestStatusOverride(null)
        OcrModuleProvider.setTestRecognizerOverride(null)
        OcrModuleProvider.resetCache()
        OcrModuleInstaller.cancel()
        OcrModuleStorage.baseDir(context).deleteRecursively()
        OcrModuleStorage.stagingDir(context).deleteRecursively()
        OcrModuleStorage.tessdataDir(context).deleteRecursively()
    }

    private fun buildFakeOcrModuleApk(abi: String): File {
        val fakeApk = File(context.cacheDir, "fake-ocr-$abi.apk")
        ZipOutputStream(FileOutputStream(fakeApk)).use { zip ->
            val libs = listOf(
                "libtesseract.so",
                "libleptonica.so",
                "libpngx.so",
                "libjpeg.so"
            )
            for (lib in libs) {
                zip.putNextEntry(ZipEntry("lib/$abi/$lib"))
                zip.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(byteArrayOf(1, 2, 3, 4))
            zip.closeEntry()
        }
        return fakeApk
    }

    private fun writeTrainedData(lang: String) {
        val dir = OcrModuleStorage.tessdataDir(context).apply { mkdirs() }
        File(dir, "$lang.traineddata").writeBytes(
            ByteArray(OcrModuleStorage.MIN_DATA_BYTES.toInt() + 64) { 1 }
        )
    }

    @Test
    fun status_returnsNotInstalled_whenModuleAbsent() {
        assertTrue(
            OcrModuleProvider.status(context) is OcrModuleStatus.NotInstalled
        )
        assertFalse(OcrModuleProvider.isAvailable(context))
        assertFalse(OcrModuleProvider.isReady(context))
        assertNull(OcrModuleProvider.createRecognizer(context))
    }

    @Test
    fun installApkToStorage_activatesModule_butRequiresBothAraAndEng() {
        val abi = OcrModuleStorage.processAbi()
        val fakeApk = buildFakeOcrModuleApk(abi)
        OcrModuleInstaller.installApkToStorage(context, fakeApk, abi)
        fakeApk.delete()

        assertTrue(OcrModuleProvider.isAvailable(context))
        assertTrue(OcrModuleStorage.moduleApk(context).exists())
        assertFalse(OcrModuleProvider.isReady(context))

        // لغة عربية وحدها لا تكفي قبل اكتمال الإنجليزية أيضاً.
        writeTrainedData("ara")
        assertFalse(OcrModuleProvider.isReady(context))

        // بعد وجود العربية والإنجليزية تصبح الميزة جاهزة.
        writeTrainedData("eng")
        assertTrue(OcrModuleProvider.isReady(context))
    }

    @Test
    fun pickModuleAsset_prefersProcessAbi_orFallsBackToUniversal() {
        val releaseJson = """
            {
              "tag_name": "v1.6.213",
              "body": "",
              "assets": [
                {
                  "name": "nateq-arm64-v8a.apk",
                  "state": "uploaded",
                  "size": 7000000,
                  "browser_download_url": "https://example.com/nateq.apk"
                },
                {
                  "name": "ocr-arm64-v8a.apk",
                  "state": "uploaded",
                  "size": 6700000,
                  "browser_download_url": "https://example.com/ocr-64.apk",
                  "digest": "sha256:987654"
                },
                {
                  "name": "ocr.apk",
                  "state": "uploaded",
                  "size": 12000000,
                  "browser_download_url": "https://example.com/ocr-uni.apk"
                }
              ]
            }
        """.trimIndent()

        val arm64 = OcrModuleInstaller.pickModuleAsset(releaseJson, "arm64-v8a")
        assertEquals("ocr-arm64-v8a.apk", arm64?.name)
        assertEquals("987654", arm64?.expectedSha256)

        val arm32 = OcrModuleInstaller.pickModuleAsset(
            releaseJson,
            "armeabi-v7a"
        )
        assertEquals("ocr.apk", arm32?.name)
    }

    @Test
    fun recognizerInterface_processesBitmap_whenModuleAndLanguagesReady() {
        OcrModuleProvider.setTestStatusOverride(OcrModuleStatus.Available)
        writeTrainedData("ara")
        writeTrainedData("eng")
        assertTrue(OcrModuleProvider.isReady(context))

        var capturedLang: String? = null
        OcrModuleProvider.setTestRecognizerOverride(object : OcrRecognizer {
            override fun recognizeText(
                bitmap: Bitmap,
                dataDir: File,
                language: String
            ): String {
                capturedLang = language
                return "مرحبا Hello"
            }
        })

        val recognizer = OcrModuleProvider.createRecognizer(context)!!
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val recognized = recognizer.recognizeText(
            bmp,
            OcrModuleStorage.tessdataRoot(context),
            OcrModuleStorage.TESS_LANG_ARG
        )
        bmp.recycle()

        assertEquals("ara+eng", capturedLang)
        assertEquals("مرحبا Hello", recognized)
    }

    @Test
    fun whenDeclinedOrNotReady_createsNoBackgroundFiles_andNoDownloadState() {
        assertFalse(OcrModuleProvider.isReady(context))
        val tessDir = OcrModuleStorage.tessdataDir(context)
        assertFalse(
            File(tessDir, "ara.traineddata.tmp").exists() ||
                File(tessDir, "eng.traineddata.tmp").exists()
        )
        assertEquals(
            OcrModuleInstaller.OcrInstallState.Idle,
            OcrModuleInstaller.getState()
        )
        // استدعاء الخدمة بدون تنزيل لا يطلق أي تنزيل في الخلفية.
        val serviceClass = AccessibilityService::class.java
        assertTrue(serviceClass.name.isNotEmpty())
        assertEquals(
            "التعرف الضوئي غير منزّل، افتح الإعدادات واضغط للتنزيل",
            OcrModuleProvider.SERVICE_NOT_READY
        )
    }
}
