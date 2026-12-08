package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.enginehost.EmbeddedEngineHostService
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.enginehost.IEmbeddedEngineHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AcapelaModuleTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AcapelaModuleProvider.setTestStatusOverride(null)
        AcapelaModuleProvider.resetCache()
        AcapelaModuleStorage.uninstallLocalModule(context)
        EmbeddedStorage.baseDir(
            context,
            EmbeddedStorage.Engine.ACAPELA
        ).deleteRecursively()
        EmbeddedStorage.bumpVersion()
    }

    @After
    fun tearDown() {
        AcapelaModuleProvider.setTestStatusOverride(null)
        AcapelaModuleProvider.resetCache()
        AcapelaModuleStorage.uninstallLocalModule(context)
        EmbeddedStorage.baseDir(
            context,
            EmbeddedStorage.Engine.ACAPELA
        ).deleteRecursively()
        EmbeddedStorage.bumpVersion()
    }

    private fun buildFakeCodecBytes(): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            out.writeInt(1297498435)
            out.writeInt(1)
            out.write(ByteArray(16) { 0x11 })
        }
        return baos.toByteArray()
    }

    private fun buildFakeAcapelaModuleApk(abi: String): File {
        val fakeApk = File(context.cacheDir, "fake-acapela-$abi.apk")
        ZipOutputStream(FileOutputStream(fakeApk)).use { zip ->
            val libs = listOf(
                AcapelaModuleStorage.LIB_CLASSIC,
                AcapelaModuleStorage.LIB_EXTENDED,
                AcapelaModuleStorage.LIB_LOG,
                AcapelaModuleStorage.LIB_CXX
            )
            for (lib in libs) {
                zip.putNextEntry(ZipEntry("lib/$abi/$lib"))
                zip.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("assets/acapela/runtime.dat"))
            zip.write(ByteArray(64))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("assets/acapela/package-codec.dat"))
            zip.write(buildFakeCodecBytes())
            zip.closeEntry()
        }
        return fakeApk
    }

    @Test
    fun status_returnsNotInstalled_whenModuleAbsent() {
        val status = AcapelaModuleProvider.status(context)
        assertTrue(status is AcapelaModuleStatus.NotInstalled)
        assertFalse(AcapelaModuleProvider.isAvailable(context))
        assertNull(
            AcapelaModuleProvider.nativeLibFile(
                context,
                AcapelaModuleStorage.LIB_EXTENDED
            )
        )
        assertNull(
            AcapelaModuleProvider.assetFile(
                context,
                AcapelaModuleStorage.RUNTIME_ASSET_PATH
            )
        )
    }

    @Test
    fun unavailableReasonAr_explainsMissingModuleOrUnimportedVoice() {
        val bothMissing = AcapelaModuleProvider.unavailableReasonAr(context)
        assertTrue(bothMissing.contains("الوحدة غير منزّلة"))
        assertTrue(bothMissing.contains("حزمة الصوت غير مستوردة"))

        val voiceDir = File(context.filesDir, "VocCheckOnly").apply {
            mkdirs()
        }
        val provider = AcapelaEmbeddedVoiceProvider(context, voiceDir)
        assertFalse(provider.isConfigured())

        val status = EngineStatusRegistry.statusOf(
            context,
            AcapelaEmbeddedVoiceProvider.PROVIDER_ID
        )
        assertEquals(EngineStatusRegistry.State.NOT_INSTALLED, status.state)
        assertEquals("MODULE_NOT_INSTALLED", status.code)
        assertEquals(bothMissing, status.lastError)
    }

    @Test
    fun installApkToStorage_extractsLibsAndLicenseAssets_andActivates() {
        val abi = AcapelaModuleStorage.processAbi()
        val fakeApk = buildFakeAcapelaModuleApk(abi)
        AcapelaModuleInstaller.installApkToStorage(context, fakeApk, abi)
        fakeApk.delete()

        val status = AcapelaModuleProvider.status(context)
        assertTrue(status is AcapelaModuleStatus.Available)
        assertTrue(AcapelaModuleProvider.isAvailable(context))
        assertNotNull(
            AcapelaModuleProvider.nativeLibFile(
                context,
                AcapelaModuleStorage.LIB_CLASSIC
            )
        )
        assertNotNull(
            AcapelaModuleProvider.nativeLibFile(
                context,
                AcapelaModuleStorage.LIB_EXTENDED
            )
        )
        assertNotNull(
            AcapelaModuleProvider.assetFile(
                context,
                AcapelaModuleStorage.RUNTIME_ASSET_PATH
            )
        )
        val codecFile = AcapelaModuleProvider.assetFile(
            context,
            AcapelaModuleStorage.CODEC_ASSET_PATH
        )
        assertNotNull(codecFile)

        // التحقق من قراءة package-codec.dat من مجلد أصول الوحدة مباشرة.
        val codec = AcapelaMetadataCodec.fromAssets(context)
        val resolved = AcapelaMetadataCodec.resolveAcapelaParam(
            rawParam = "salma,u@example.com,0123456789abcdef",
            customCodec = codec
        )
        assertFalse(resolved.isEncrypted)
    }

    @Test
    fun pickModuleAsset_prefersProcessAbi_orFallsBackToUniversal() {
        val releaseJson = """
            {
              "tag_name": "v1.6.212",
              "body": "",
              "assets": [
                {
                  "name": "nateq-arm64-v8a.apk",
                  "state": "uploaded",
                  "size": 14000000,
                  "browser_download_url": "https://example.com/nateq.apk"
                },
                {
                  "name": "acapela-engine-arm64-v8a.apk",
                  "state": "uploaded",
                  "size": 8000000,
                  "browser_download_url": "https://example.com/aca-64.apk",
                  "digest": "sha256:def456"
                },
                {
                  "name": "acapela-engine.apk",
                  "state": "uploaded",
                  "size": 17000000,
                  "browser_download_url": "https://example.com/aca-uni.apk"
                }
              ]
            }
        """.trimIndent()

        val arm64 = AcapelaModuleInstaller.pickModuleAsset(
            releaseJson,
            "arm64-v8a"
        )
        assertEquals("acapela-engine-arm64-v8a.apk", arm64?.name)
        assertEquals("def456", arm64?.expectedSha256)

        val arm32 = AcapelaModuleInstaller.pickModuleAsset(
            releaseJson,
            "armeabi-v7a"
        )
        assertEquals("acapela-engine.apk", arm32?.name)
    }

    @Test
    fun embeddedHostService_returnsModuleNotInstalled_whenAcapelaAbsent() {
        val controller = Robolectric.buildService(
            EmbeddedEngineHostService::class.java
        ).create()
        try {
            val binder = IEmbeddedEngineHost.Stub.asInterface(
                controller.get().onBind(null)
            )
            val raw = binder.init(HostProtocol.ENGINE_ACAPELA, "/dummy", false)
            val res = HostProtocol.decodeResult(raw)
            assertEquals("MODULE_NOT_INSTALLED", res.code)
            assertTrue(res.message.orEmpty().contains("Acapela"))
        } finally {
            controller.destroy()
        }
    }
}
