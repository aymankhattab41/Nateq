package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.google.android.play.core.splitinstall.model.SplitInstallErrorCode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class NeuralEngineModuleTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        NeuralEngineProvider.setTestStatusOverride(null)
        NeuralEngineProvider.resetCache()
        NeuralEngineStorage.baseDir(context).deleteRecursively()
        NeuralEngineStorage.stagingDir(context).deleteRecursively()
        NeuralEngineWarmState.noteWarmVoiceClosed()
    }

    @After
    fun tearDown() {
        NeuralEngineProvider.setTestStatusOverride(null)
        NeuralEngineProvider.resetCache()
        NeuralEngineStorage.baseDir(context).deleteRecursively()
        NeuralEngineStorage.stagingDir(context).deleteRecursively()
        NeuralEngineWarmState.noteWarmVoiceClosed()
    }

    @Test
    fun status_returnsNotInstalled_whenModuleAbsent() {
        val status = NeuralEngineProvider.status(context)
        assertTrue(status is NeuralEngineStatus.NotInstalled)
        assertFalse(NeuralEngineProvider.isAvailable(context))
        assertNull(NeuralEngineProvider.createSession(context))
    }

    @Test
    fun microsoftProvider_notConfigured_whenModuleNotInstalled() {
        val voiceDir = File(context.filesDir, "MsVoicePresent")
        voiceDir.mkdirs()
        File(voiceDir, "am_v5_decoder.bin").writeBytes(byteArrayOf(1, 2, 3))
        val provider = MicrosoftEmbeddedVoiceProvider(context, voiceDir)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            assertFalse(provider.isConfigured())
        }
        val status = EngineStatusRegistry.statusOf(
            context,
            MicrosoftEmbeddedVoiceProvider.PROVIDER_ID
        )
        assertEquals(EngineStatusRegistry.State.NOT_INSTALLED, status.state)
        assertEquals(
            "الصوت العصبي غير مثبت، اضغط للتنزيل",
            status.lastError
        )
    }

    @Test
    fun installApkToStorage_activatesLocalModuleAvailability() {
        val abi = NeuralEngineStorage.processAbi()
        val fakeApk = File(context.cacheDir, "fake-neural-$abi.apk")
        ZipOutputStream(FileOutputStream(fakeApk)).use { zip ->
            val libs = listOf(
                "libMicrosoft.CognitiveServices.Speech.core.so",
                "libMicrosoft.CognitiveServices.Speech.extension." +
                    "onnxruntime.so",
                "libMicrosoft.CognitiveServices.Speech.extension." +
                    "embedded.tts.runtime.so"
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

        NeuralEngineInstaller.installApkToStorage(context, fakeApk, abi)
        fakeApk.delete()

        val status = NeuralEngineProvider.status(context)
        assertTrue(status is NeuralEngineStatus.Available)
        assertTrue(NeuralEngineProvider.isAvailable(context))
        assertTrue(NeuralEngineStorage.moduleApk(context).exists())
    }

    @Test
    fun shouldFallbackToGitHub_handlesSideloadAndPlayErrors() {
        assertTrue(
            NeuralEngineInstaller.shouldFallbackToGitHub(
                isPlayStoreInstalled = false,
                errorCode = SplitInstallErrorCode.NETWORK_ERROR
            )
        )
        assertTrue(
            NeuralEngineInstaller.shouldFallbackToGitHub(
                isPlayStoreInstalled = true,
                errorCode = SplitInstallErrorCode.API_NOT_AVAILABLE
            )
        )
        assertTrue(
            NeuralEngineInstaller.shouldFallbackToGitHub(
                isPlayStoreInstalled = true,
                errorCode = SplitInstallErrorCode.APP_NOT_OWNED
            )
        )
        assertFalse(
            NeuralEngineInstaller.shouldFallbackToGitHub(
                isPlayStoreInstalled = true,
                errorCode = SplitInstallErrorCode.INSUFFICIENT_STORAGE
            )
        )
    }

    @Test
    fun pickModuleAsset_selectsMatchingAbiAndSha256() {
        val sha64 = "a".repeat(64)
        val sha32 = "b".repeat(64)
        val bodyLine64 = "`$sha64`  neural-engine-arm64-v8a.apk"
        val bodyLine32 = "`$sha32`  neural-engine-armeabi-v7a.apk"
        val json = """
            {
              "tag_name": "v1.6.209",
              "body": "$bodyLine64\n$bodyLine32",
              "assets": [
                {
                  "name": "neural-engine-arm64-v8a.apk",
                  "state": "starter",
                  "size": 1000,
                  "browser_download_url": "https://example.com/bad.apk"
                },
                {
                  "name": "neural-engine-arm64-v8a.apk",
                  "state": "uploaded",
                  "size": 25000000,
                  "browser_download_url": "https://example.com/arm64.apk"
                },
                {
                  "name": "neural-engine-armeabi-v7a.apk",
                  "state": "uploaded",
                  "size": 18000000,
                  "browser_download_url": "https://example.com/arm32.apk"
                }
              ]
            }
        """.trimIndent()

        val arm64 = NeuralEngineInstaller.pickModuleAsset(json, "arm64-v8a")
        assertNotNull(arm64)
        assertEquals("neural-engine-arm64-v8a.apk", arm64?.name)
        assertEquals("https://example.com/arm64.apk", arm64?.downloadUrl)
        assertEquals(sha64, arm64?.expectedSha256)

        val arm32 = NeuralEngineInstaller.pickModuleAsset(json, "armeabi-v7a")
        assertNotNull(arm32)
        assertEquals("neural-engine-armeabi-v7a.apk", arm32?.name)
        assertEquals(sha32, arm32?.expectedSha256)
    }

    @Test
    fun vocalizerAndAcapela_remainFunctionalWithoutNeuralModule() {
        assertTrue(
            NeuralEngineProvider.status(context)
                is NeuralEngineStatus.NotInstalled
        )
        val voc = EmbeddedProviders.vocalizer(context)
        val aca = EmbeddedProviders.acapela(context)
        assertEquals(
            VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
            voc.providerId
        )
        assertEquals(
            AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
            aca.providerId
        )
        assertFalse(voc.isConfigured())
        assertFalse(aca.isConfigured())
    }
}
