package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.enginehost.AcapelaHostSession
import com.aymankhattab.nateq.core.audio.enginehost.HostLog
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.enginehost.PcmSink
import com.aymankhattab.nateq.core.audio.enginehost.SpeakRequest
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AcapelaSalmaRepairerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        EngineStatusRegistry.clear()
        AcapelaPackageResolver.invalidateCache()
        AcapelaHostSession.resetHostProcessPoisonForTest()
    }

    @After
    fun tearDown() {
        AcapelaHostSession.resetHostProcessPoisonForTest()
        AcapelaPackageResolver.invalidateCache()
        EngineStatusRegistry.clear()
        File(context.cacheDir, AcapelaSalmaRepairer.REPAIR_REPORT_FILE).delete()
    }

    private fun appAssetsRoot(): File {
        val manifest = AcapelaSalmaRepairer.REPAIR_MANIFEST_ASSET
        val candidates = listOf(
            File("app/src/main/assets"),
            File("../app/src/main/assets"),
            File("../../app/src/main/assets")
        )
        return candidates.first { File(it, manifest).isFile }
    }

    private fun openAsset(root: File, relPath: String): InputStream =
        File(root, relPath).inputStream()

    @Test
    fun bundledAssets_containOnlySmallFilesAndManifestMatchesHashes() {
        val assetsRoot = appAssetsRoot()
        val repairDir = File(assetsRoot, "acapela/repair/salma")
        val manifestFile = File(
            assetsRoot,
            AcapelaSalmaRepairer.REPAIR_MANIFEST_ASSET
        )
        val manifest = AcapelaSalmaRepairer.parseManifest(
            manifestFile.readText(Charsets.UTF_8)
        )
        assertEquals(23, manifest.entries.size)
        assertEquals(1047L, manifest.referenceIniSize)
        assertEquals(6, manifest.skippedLargeFiles.size)

        repairDir.walkTopDown().filter { it.isFile }.forEach { f ->
            assertTrue(
                "ملف ${f.name} يتجاوز سقف 256KB (${f.length()})",
                f.length() <= AcapelaSalmaRepairer.MAX_BUNDLED_FILE_BYTES
            )
            assertFalse(
                "ممنوع شحن .bvcu داخل الحزمة: ${f.name}",
                f.name.endsWith(".bvcu", ignoreCase = true)
            )
        }

        manifest.entries.forEach { entry ->
            val disk = File(assetsRoot, entry.assetPath)
            assertTrue("أصل مفقود: ${entry.assetPath}", disk.isFile)
            assertEquals(entry.size, disk.length())
            assertEquals(
                entry.sha256,
                AcapelaSalmaRepairer.sha256Hex(disk)
            )
        }
    }

    @Test
    fun repairSalmaAssets_targetsLiteralSalmaDir_andWritesVerifiedLic() {
        runBlocking {
            val assetsRoot = appAssetsRoot()
            val sandboxBase = Files.createTempDirectory("Acapela")
                .toFile()
            val tok = "khvC6eORZN2c9j6NRp3MaqNjFU361ecmi1+Tb2GUObs="
            val nestedToken = File(sandboxBase, "voice/acapela/$tok")
            val nestedSalma = File(nestedToken, "salma22k_hq").apply {
                mkdirs()
            }
            val nestedLf = File(nestedSalma, "salma_lf").apply { mkdirs() }

            val bvcuBytes = "PRESERVE_BVCU_BINARY".toByteArray()
            File(nestedLf, AcapelaSalmaRepairer.SALMA_BVCU_NAME)
                .writeBytes(bvcuBytes)

            File(nestedSalma, AcapelaSalmaRepairer.BROKEN_INI_NAME)
                .writeBytes(ByteArray(61) { 0x41 })

            val targetSalmaDir = File(sandboxBase, "Salma").apply {
                mkdirs()
            }
            val infAsset = "acapela/repair/salma/payload/voice/" +
                "ar_sa_hd_salma_22k_lf.bvcu.inf"
            File(assetsRoot, infAsset).copyTo(
                File(targetSalmaDir, "ar_sa_hd_salma_22k_lf.bvcu.inf"),
                overwrite = true
            )

            EngineStatusRegistry.noteFailure(
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                "CRASHED_LAST_RUN",
                "انهار في آخر تشغيل"
            )

            var restarted = false
            val res = AcapelaSalmaRepairer.repairSalmaAssets(
                context = context,
                acapelaBaseDirOverride = sandboxBase,
                assetOpener = { rel -> openAsset(assetsRoot, rel) },
                hostRestart = {
                    restarted = true
                    true
                }
            )

            assertTrue(res.foundSalma)
            assertEquals("Salma", res.salmaVoiceDir?.name)
            assertFalse(nestedSalma.exists())
            assertEquals(1, res.intactCount)
            assertEquals(22, res.copiedCount)
            assertEquals(0, res.failedCount)
            assertEquals(1, res.deletedBrokenIniPaths.size)
            assertTrue(restarted)

            val relocatedBvcu = File(
                targetSalmaDir,
                "salma_lf/${AcapelaSalmaRepairer.SALMA_BVCU_NAME}"
            )
            assertTrue(relocatedBvcu.isFile)
            assertTrue(relocatedBvcu.readBytes().contentEquals(bvcuBytes))

            val repairedIni = File(
                targetSalmaDir,
                AcapelaSalmaRepairer.BROKEN_INI_NAME
            )
            assertTrue(repairedIni.isFile)
            assertEquals(1047L, repairedIni.length())
            assertTrue(File(targetSalmaDir, "0x00169729").isFile)
            assertTrue(File(targetSalmaDir, "config.yaml").isFile)
            assertTrue(File(sandboxBase, "userdicos/ara-sau.userdico").isFile)
            assertTrue(File(targetSalmaDir, "NLP/user.userdico").isFile)
            assertTrue(
                res.reportLines.any {
                    it == "أصلحت ar_sa_hd_salma_22k_lf.bvcu.ini (1047 بايت)"
                }
            )
            assertTrue(res.summaryLine.startsWith("إصلاح الأصول: نُسخ 22"))

            val hexFile = File(targetSalmaDir, "0x00169729")
            val licOutcome = AcapelaVoiceImporter
                .ensureEngineLicenseFileWithReport(
                    voiceDir = targetSalmaDir,
                    iniFile = repairedIni,
                    licenseFile = hexFile,
                    voiceLabel = "Salma",
                    overwriteExisting = true
                )
            val expectedLic = File(
                targetSalmaDir,
                "ar_sa_hd_salma_22k_lf.bvcu.lic"
            )
            assertTrue(licOutcome.writeOk)
            assertTrue(licOutcome.existsAfter)
            assertTrue(expectedLic.isFile)
            assertEquals(139L, expectedLic.length())
            assertEquals(8, licOutcome.fp8.length)
            val hostLogText = HostLog.getLog(HostProtocol.ENGINE_ACAPELA, 50)
            assertTrue(
                hostLogText.contains("[EngineLicense]") &&
                    hostLogText.contains("ar_sa_hd_salma_22k_lf.bvcu.lic") &&
                    hostLogText.contains("exists=true") &&
                    hostLogText.contains("size=139")
            )

            val resolved = AcapelaPackageResolver.resolvePackage(
                voiceDir = targetSalmaDir,
                expectedSpeakerHint = "Salma"
            )
            assertEquals(
                AcapelaPackageResolver.ResolutionStatus.SUCCESS,
                resolved.status
            )
            assertEquals(1047L, resolved.authenticIni?.length())

            val fullReport = AcapelaVoiceDiagnostics.buildAcapelaFullReport(
                context
            )
            assertTrue(fullReport.contains("=== [إصلاح أصول سلمى] ==="))
            assertTrue(fullReport.contains("إصلاح الأصول: نُسخ 22"))

            val cleared = EngineStatusRegistry.statusOf(
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            )
            assertEquals(null, cleared)
        }
    }

    @Test
    fun deduplicateSalmaTrees_keepsBvcuTreeAndDeletesDuplicatesOnly() {
        val acapelaRoot = Files.createTempDirectory("salma_dedup_test")
            .toFile()
        val dupTree = File(acapelaRoot, "dup_broken/salma22k_hq").apply {
            mkdirs()
        }
        File(dupTree, AcapelaSalmaRepairer.BROKEN_INI_NAME)
            .writeBytes(ByteArray(61))

        val validTree = File(acapelaRoot, "valid_tok/salma22k_hq").apply {
            mkdirs()
        }
        val validLf = File(validTree, "salma_lf").apply { mkdirs() }
        File(validLf, AcapelaSalmaRepairer.SALMA_BVCU_NAME)
            .writeBytes(ByteArray(1024))
        File(validTree, AcapelaSalmaRepairer.BROKEN_INI_NAME)
            .writeBytes(ByteArray(1047))

        val leilaTree = File(acapelaRoot, "leila22k_hq").apply { mkdirs() }
        val leilaBvcu = File(leilaTree, "leila_22k_lf.bvcu").apply {
            writeBytes(ByteArray(512))
        }

        val deleted = AcapelaSalmaRepairer.deduplicateSalmaTrees(acapelaRoot)
        assertEquals(1, deleted.size)
        assertFalse(dupTree.exists())
        assertTrue(validTree.exists())
        assertTrue(leilaBvcu.isFile)
    }

    @Test
    fun hostSession_readsInfSpeaker_andBlocksRetryWhenPoisoned() {
        runBlocking {
            val assetsRoot = appAssetsRoot()
            val root = Files.createTempDirectory("salma_host_test").toFile()
            val voiceDir = File(root, "Salma").apply { mkdirs() }
            val infAsset = "acapela/repair/salma/payload/voice/" +
                "ar_sa_hd_salma_22k_lf.bvcu.inf"
            File(assetsRoot, infAsset).copyTo(
                File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.inf"),
                overwrite = true
            )
            val yamlAsset = "acapela/repair/salma/payload/root/config.yaml"
            File(assetsRoot, yamlAsset).copyTo(
                File(voiceDir, "config.yaml"),
                overwrite = true
            )

            assertEquals(
                "Salma",
                AcapelaHostSession.readInfSpeakerLine(voiceDir)
            )

            val reg = AcapelaVoiceManifest.resolveRegistration(
                dir = voiceDir,
                context = context
            )
            assertTrue(reg.isNotEmpty())
            assertTrue(reg.lowercase(Locale.ROOT).contains("510d684315b6d1b7"))

            AcapelaHostSession.markHostProcessPoisoned("nSetCurrentVoice=-1")
            assertTrue(AcapelaHostSession.hostProcessPoisonedByVoiceFailure)

            val session = AcapelaHostSession(context)
            session.init(root.absolutePath)
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                val res = session.speak(
                    SpeakRequest(
                        voiceId = "Salma",
                        text = "مرحبا",
                        rate = 1.0f,
                        pitch = 1.0f,
                        volume = 1.0f,
                        languageTag = "ar-SA"
                    ),
                    PcmSink(pipe[1]),
                    AtomicBoolean(false)
                )
                assertFalse(res.ok)
            } finally {
                runCatching { pipe[0].close() }
                runCatching { pipe[1].close() }
            }
        }
    }
}
