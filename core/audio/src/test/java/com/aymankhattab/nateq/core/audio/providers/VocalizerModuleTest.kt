package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.enginehost.EmbeddedEngineHostService
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.enginehost.IEmbeddedEngineHost
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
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
class VocalizerModuleTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        VocalizerModuleProvider.setTestStatusOverride(null)
        VocalizerModuleProvider.resetCache()
        VocalizerModuleRecovery.resetForTest(context)
        VocalizerModuleStorage.uninstallLocalModule(context)
        EmbeddedStorage.baseDir(
            context,
            EmbeddedStorage.Engine.VOCALIZER
        ).deleteRecursively()
        EmbeddedStorage.bumpVersion()
    }

    @After
    fun tearDown() {
        VocalizerModuleProvider.setTestStatusOverride(null)
        VocalizerModuleProvider.resetCache()
        VocalizerModuleRecovery.resetForTest(context)
        VocalizerModuleStorage.uninstallLocalModule(context)
        EmbeddedStorage.baseDir(
            context,
            EmbeddedStorage.Engine.VOCALIZER
        ).deleteRecursively()
        EmbeddedStorage.bumpVersion()
    }

    private fun buildFakeVocalizerModuleApk(abi: String): File {
        val fakeApk = File(context.cacheDir, "fake-vocalizer-$abi.apk")
        ZipOutputStream(FileOutputStream(fakeApk)).use { zip ->
            zip.putNextEntry(ZipEntry("lib/$abi/libNuanceVocalizer.so"))
            zip.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("assets/vocalizer/clm.xmf"))
            zip.write("CLM-XMF-DATA".toByteArray())
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("assets/vocalizer/lid.xmf"))
            zip.write("LID-XMF-DATA".toByteArray())
            zip.closeEntry()
        }
        return fakeApk
    }

    private fun createDummyVocalizerVoiceFiles(): File {
        val dir = EmbeddedStorage.baseDir(
            context,
            EmbeddedStorage.Engine.VOCALIZER
        ).apply { mkdirs() }
        File(
            dir,
            "ve_pipeline_arz_maged_22_embedded-compact_1-0-0.hdr"
        ).writeBytes(ByteArray(512))
        val dat = File(dir, "maged_22_compact.dat")
        dat.writeBytes(ByteArray(128))
        return dat
    }

    @Test
    fun status_returnsNotInstalled_whenModuleAbsent() {
        val status = VocalizerModuleProvider.status(context)
        assertTrue(status is VocalizerModuleStatus.NotInstalled)
        assertFalse(VocalizerModuleProvider.isAvailable(context))
        assertNull(VocalizerModuleProvider.nativeLibFile(context))
        assertNull(
            VocalizerModuleProvider.assetFile(
                context,
                VocalizerModuleStorage.CLM_ASSET_PATH
            )
        )
    }

    @Test
    fun vocalizerProvider_notConfigured_whenModuleNotInstalled() {
        val voiceDir = File(context.filesDir, "VocVoiceOnly").apply { mkdirs() }
        File(voiceDir, "test.hdr").writeBytes(byteArrayOf(1, 2, 3))
        val provider = VocalizerEmbeddedVoiceProvider(context, voiceDir)
        assertFalse(provider.isConfigured())

        val status = EngineStatusRegistry.statusOf(
            context,
            VocalizerEmbeddedVoiceProvider.PROVIDER_ID
        )
        assertEquals(EngineStatusRegistry.State.NOT_INSTALLED, status.state)
        assertEquals("MODULE_NOT_INSTALLED", status.code)
        assertEquals("محرك Vocalizer غير مثبت، اضغط للتنزيل", status.lastError)
    }

    @Test
    fun installApkToStorage_extractsSoAndClmXmf_andActivatesModule() {
        val abi = VocalizerModuleStorage.processAbi()
        val fakeApk = buildFakeVocalizerModuleApk(abi)
        VocalizerModuleInstaller.installApkToStorage(context, fakeApk, abi)
        fakeApk.delete()

        val status = VocalizerModuleProvider.status(context)
        assertTrue(status is VocalizerModuleStatus.Available)
        assertTrue(VocalizerModuleProvider.isAvailable(context))
        assertNotNull(VocalizerModuleProvider.nativeLibFile(context))
        assertNotNull(
            VocalizerModuleProvider.assetFile(
                context,
                "vocalizer/clm.xmf"
            )
        )
        assertNotNull(
            VocalizerModuleProvider.assetFile(
                context,
                "vocalizer/lid.xmf"
            )
        )
        assertTrue(VocalizerModuleRecovery.wasPreviouslyInstalled(context))
    }

    @Test
    fun pickModuleAsset_prefersProcessAbi_orFallsBackToUniversal() {
        val releaseJson = """
            {
              "tag_name": "v1.6.210",
              "body": "",
              "assets": [
                {
                  "name": "nateq-arm64-v8a.apk",
                  "state": "uploaded",
                  "size": 30000000,
                  "browser_download_url": "https://example.com/nateq.apk"
                },
                {
                  "name": "vocalizer-engine-arm64-v8a.apk",
                  "state": "uploaded",
                  "size": 12000000,
                  "browser_download_url": "https://example.com/voc-64.apk",
                  "digest": "sha256:abc123"
                },
                {
                  "name": "vocalizer-engine.apk",
                  "state": "uploaded",
                  "size": 18000000,
                  "browser_download_url": "https://example.com/voc-uni.apk"
                }
              ]
            }
        """.trimIndent()

        val arm64 = VocalizerModuleInstaller.pickModuleAsset(
            releaseJson,
            "arm64-v8a"
        )
        assertEquals("vocalizer-engine-arm64-v8a.apk", arm64?.name)
        assertEquals("abc123", arm64?.expectedSha256)

        val arm32 = VocalizerModuleInstaller.pickModuleAsset(
            releaseJson,
            "armeabi-v7a"
        )
        assertEquals("vocalizer-engine.apk", arm32?.name)
    }

    @Test
    fun recovery_autoReinstallsOnce_andNotifiesArabic_whenModuleRemoved() {
        val abi = VocalizerModuleStorage.processAbi()
        val fakeApk = buildFakeVocalizerModuleApk(abi)
        VocalizerModuleInstaller.installApkToStorage(context, fakeApk, abi)
        fakeApk.delete()

        assertTrue(VocalizerModuleProvider.isAvailable(context))
        VocalizerModuleRecovery.uninstallModuleOnly(context)
        assertFalse(VocalizerModuleProvider.isAvailable(context))

        val notices = mutableListOf<String>()
        val listener = VocalizerModuleRecovery.RecoveryListener { msg ->
            notices.add(msg)
        }
        VocalizerModuleRecovery.addListener(listener)
        try {
            var installInvocations = 0
            val firstAttempt = VocalizerModuleRecovery
                .checkAndTriggerAutoReinstallIfNeeded(
                    context = context,
                    startInstaller = { installInvocations++ },
                    showToast = false
                )
            assertTrue(firstAttempt)
            assertEquals(1, installInvocations)
            assertTrue(
                notices.contains(
                    VocalizerModuleRecovery.MSG_AUTO_REINSTALL_STARTED
                )
            )

            // المحاولة الثانية لا تُكرر تلقائياً قبل نجاح التثبيت.
            val secondAttempt = VocalizerModuleRecovery
                .checkAndTriggerAutoReinstallIfNeeded(
                    context = context,
                    startInstaller = { installInvocations++ },
                    showToast = false
                )
            assertFalse(secondAttempt)
            assertEquals(1, installInvocations)
        } finally {
            VocalizerModuleRecovery.removeListener(listener)
        }
    }

    @Test
    fun uninstallModuleOnly_preservesUserImportedVoicesInVocalizerEx2() {
        val abi = VocalizerModuleStorage.processAbi()
        val fakeApk = buildFakeVocalizerModuleApk(abi)
        VocalizerModuleInstaller.installApkToStorage(context, fakeApk, abi)
        fakeApk.delete()

        val userVoiceDat = createDummyVocalizerVoiceFiles()
        assertTrue(userVoiceDat.exists())

        VocalizerModuleRecovery.uninstallModuleOnly(context)

        assertFalse(VocalizerModuleProvider.isAvailable(context))
        assertNull(VocalizerModuleProvider.nativeLibFile(context))
        assertTrue(userVoiceDat.exists())
        assertEquals(128L, userVoiceDat.length())
    }

    @Test
    fun embeddedHostService_returnsModuleNotInstalled_whenVocalizerAbsent() {
        AcapelaModuleProvider.setTestStatusOverride(
            AcapelaModuleStatus.Available
        )
        val controller = Robolectric.buildService(
            EmbeddedEngineHostService::class.java
        ).create()
        try {
            val binder = IEmbeddedEngineHost.Stub.asInterface(
                controller.get().onBind(null)
            )
            val raw = binder.init(
                HostProtocol.ENGINE_VOCALIZER,
                "/dummy",
                false
            )
            val res = HostProtocol.decodeResult(raw)
            assertEquals("MODULE_NOT_INSTALLED", res.code)
        } finally {
            AcapelaModuleProvider.setTestStatusOverride(null)
            AcapelaModuleProvider.resetCache()
            controller.destroy()
        }
    }

    @Test
    fun acapelaAndSystemEngines_workNormallyWithoutVocalizerModule() {
        assertFalse(VocalizerModuleProvider.isAvailable(context))
        val intent = Intent("android.intent.action.TTS_SERVICE")
        val info = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = "com.google.android.tts"
                name = "GoogleTtsService"
            }
        }
        shadowOf(context.packageManager).addResolveInfoForIntent(intent, info)

        EnginePicker.invalidateCache()
        val engines = EnginePicker.installedEngines(context).map {
            it.packageName
        }
        assertTrue(engines.contains("com.google.android.tts"))
        assertFalse(
            engines.contains(VocalizerEmbeddedVoiceProvider.PROVIDER_ID)
        )

        AcapelaModuleProvider.setTestStatusOverride(
            AcapelaModuleStatus.Available
        )
        val controller = Robolectric.buildService(
            EmbeddedEngineHostService::class.java
        ).create()
        try {
            val sessionForMethod = EmbeddedEngineHostService::class.java
                .getDeclaredMethod("sessionFor", String::class.java)
            sessionForMethod.isAccessible = true
            val acaSession = sessionForMethod.invoke(
                controller.get(),
                HostProtocol.ENGINE_ACAPELA
            )
            assertNotNull(acaSession)
            assertNull(
                sessionForMethod.invoke(
                    controller.get(),
                    HostProtocol.ENGINE_VOCALIZER
                )
            )
        } finally {
            AcapelaModuleProvider.setTestStatusOverride(null)
            AcapelaModuleProvider.resetCache()
            controller.destroy()
        }
        EnginePicker.invalidateCache()
    }
}
