package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.KeyStore
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * اختبارات التحقق من توقيع حزم الوحدات الديناميكية (split APK) في
 * [DynamicModuleInstaller.verifyModuleApkSignature] عبر المسارين:
 * وجود classes.dex وغيابه (مثل vocalizer_engine وacapela_engine)،
 * وتحت مسارَيْ SDK < 28 و SDK >= 28.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 37])
class DynamicModuleInstallerSignatureTest {

    private lateinit var context: Context
    private lateinit var workDir: File
    private lateinit var keystoreFile: File
    private lateinit var otherKeystoreFile: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        workDir = kotlin.io.path.createTempDirectory("dmi_sig_test").toFile()
        keystoreFile = File(workDir, "release.p12")
        otherKeystoreFile = File(workDir, "other.p12")
        val certBytes = generateSelfSignedCert(keystoreFile, "key1")
        generateSelfSignedCert(otherKeystoreFile, "key2")
        installLocalSigner(certBytes)
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    @Test
    fun verifyModuleApkSignature_splitWithDex_matchingSigner_returnsTrue() {
        val apk = createZipApk(
            "neural-split.apk",
            mapOf(
                "AndroidManifest.xml" to "manifest".toByteArray(),
                "classes.dex" to byteArrayOf(0x64, 0x65, 0x78, 0x0A)
            )
        )
        signApk(apk, keystoreFile, "key1")

        assertTrue(installer().verifyModuleApkSignature(context, apk))
    }

    @Test
    fun verifyModuleApkSignature_splitWithoutDex_matchingSigner_returnsTrue() {
        val apk = createZipApk(
            "vocalizer-split.apk",
            mapOf(
                "AndroidManifest.xml" to "manifest".toByteArray(),
                "lib/arm64-v8a/libNuanceVocalizer.so" to byteArrayOf(1, 2, 3, 4)
            )
        )
        signApk(apk, keystoreFile, "key1")

        assertTrue(installer().verifyModuleApkSignature(context, apk))
    }

    @Test
    fun verifyModuleApkSignature_mismatchedSigner_returnsFalse() {
        val apk = createZipApk(
            "wrong-signer.apk",
            mapOf("classes.dex" to byteArrayOf(1, 2, 3, 4))
        )
        signApk(apk, otherKeystoreFile, "key2")

        assertFalse(installer().verifyModuleApkSignature(context, apk))
    }

    @Test
    fun verifyModuleApkSignature_unsignedOrMissing_returnsFalse() {
        val unsigned = createZipApk(
            "unsigned.apk",
            mapOf("classes.dex" to byteArrayOf(1, 2, 3, 4))
        )
        assertFalse(installer().verifyModuleApkSignature(context, unsigned))
        assertFalse(
            installer().verifyModuleApkSignature(
                context,
                File(workDir, "missing.apk")
            )
        )
    }

    private fun installer() = DynamicModuleInstaller(
        spec = DynamicModuleSpec(
            splitModuleName = "neural_engine",
            splitAltName = "neural-engine",
            storageDirName = "neural_engine",
            stagingDirName = "neural_engine_tmp",
            backupDirName = "neural_engine_bak",
            apkPrefix = "neural-engine-",
            apkUniversal = "neural-engine.apk",
            requiredLibs = emptyList(),
            displayTitleAr = "الصوت العصبي",
            confirmRequestCode = 1001
        ),
        isAvailable = { false },
        onResetCache = {}
    )

    private fun installLocalSigner(certBytes: ByteArray) {
        val info = PackageInfo().apply {
            packageName = context.packageName
            @Suppress("DEPRECATION")
            signatures = arrayOf(Signature(certBytes))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val sInfo = SigningInfo()
                shadowOf(sInfo).setSignatures(arrayOf(Signature(certBytes)))
                signingInfo = sInfo
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    private fun createZipApk(
        name: String,
        entries: Map<String, ByteArray>
    ): File {
        val file = File(workDir, name)
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            for ((path, data) in entries) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun generateSelfSignedCert(target: File, alias: String): ByteArray {
        val binDir = File(System.getProperty("java.home"), "bin")
        val exe = if (File(binDir, "keytool.exe").exists()) {
            "keytool.exe"
        } else {
            "keytool"
        }
        val keytool = File(binDir, exe).absolutePath
        runTool(
            keytool,
            "-genkeypair",
            "-keystore", target.absolutePath,
            "-storetype", "PKCS12",
            "-storepass", "changeit",
            "-keypass", "changeit",
            "-alias", alias,
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "365",
            "-dname", "CN=NateqTest,O=Test,C=EG"
        )
        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(target).use { ks.load(it, "changeit".toCharArray()) }
        return ks.getCertificate(alias).encoded
    }

    private fun signApk(apk: File, keystore: File, alias: String) {
        val binDir = File(System.getProperty("java.home"), "bin")
        val exe = if (File(binDir, "jarsigner.exe").exists()) {
            "jarsigner.exe"
        } else {
            "jarsigner"
        }
        val jarsigner = File(binDir, exe).absolutePath
        runTool(
            jarsigner,
            "-keystore", keystore.absolutePath,
            "-storetype", "PKCS12",
            "-storepass", "changeit",
            "-keypass", "changeit",
            apk.absolutePath,
            alias
        )
    }

    private fun runTool(vararg cmd: String) {
        val proc = ProcessBuilder(*cmd)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        require(code == 0) { "فشل الأداة ${cmd.first()} ($code): $out" }
    }
}
