package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.enginehost.AcapelaHostSession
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
        AcapelaHostSession.resetHostProcessPoisonForTest()
    }

    @After
    fun tearDown() {
        AcapelaHostSession.resetHostProcessPoisonForTest()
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
    fun repairSalmaAssets_replacesBrokenIni_andResolvesSalmaPackage() {
        runBlocking {
            val assetsRoot = appAssetsRoot()
            val sandboxBase = Files.createTempDirectory("salma_repair_test")
                .toFile()
            val tok = "khvC6eORZN2c9j6NRp3MaqNjFU361ecmi1+Tb2GUObs="
            val tokenDir = File(sandboxBase, "voice/acapela/$tok")
            val salmaDir = File(tokenDir, "salma22k_hq").apply { mkdirs() }
            val salmaLf = File(salmaDir, "salma_lf").apply { mkdirs() }

            val customBvcu = File(
                salmaLf,
                AcapelaSalmaRepairer.SALMA_BVCU_NAME
            )
            val bvcuBytes = "PRESERVE_BVCU_BINARY".toByteArray()
            customBvcu.writeBytes(bvcuBytes)

            File(salmaDir, AcapelaSalmaRepairer.BROKEN_INI_NAME)
                .writeBytes(ByteArray(61) { 0x41 })

            val infAsset = "acapela/repair/salma/payload/voice/" +
                "ar_sa_hd_salma_22k_lf.bvcu.inf"
            File(assetsRoot, infAsset).copyTo(
                File(salmaDir, "ar_sa_hd_salma_22k_lf.bvcu.inf"),
                overwrite = true
            )

            File(tokenDir, "0x00169729").writeText("CORRUPT")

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
            assertEquals(1, res.intactCount)
            assertEquals(22, res.copiedCount)
            assertEquals(0, res.failedCount)
            assertEquals(1, res.deletedBrokenIniPaths.size)
            assertTrue(restarted)

            val ini = File(salmaDir, AcapelaSalmaRepairer.BROKEN_INI_NAME)
            assertTrue(ini.isFile)
            assertEquals(1047L, ini.length())
            assertTrue(customBvcu.readBytes().contentEquals(bvcuBytes))
            assertTrue(File(tokenDir, "userdicos/ara-sau.userdico").isFile)
            assertTrue(File(salmaDir, "NLP/user.userdico").isFile)
            assertTrue(
                res.reportLines.any {
                    it == "أصلحت ar_sa_hd_salma_22k_lf.bvcu.ini (1047 بايت)"
                }
            )
            assertTrue(
                res.reportLines.any {
                    it == "سليم: ar_sa_hd_salma_22k_lf.bvcu.inf (489 بايت)"
                }
            )
            assertEquals(
                "إصلاح الأصول: نُسخ 22، سليم 1، فشل 0",
                res.summaryLine
            )

            val fullReport = AcapelaVoiceDiagnostics.buildAcapelaFullReport(
                context
            )
            assertTrue(fullReport.contains("=== [إصلاح أصول سلمى] ==="))
            assertTrue(
                fullReport.contains("إصلاح الأصول: نُسخ 22، سليم 1، فشل 0")
            )

            val cleared = EngineStatusRegistry.statusOf(
                AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            )
            assertEquals(null, cleared)

            val secondRun = AcapelaSalmaRepairer.repairSalmaAssets(
                context = context,
                acapelaBaseDirOverride = sandboxBase,
                assetOpener = { rel -> openAsset(assetsRoot, rel) },
                hostRestart = { false }
            )
            assertEquals(23, secondRun.intactCount)
            assertEquals(0, secondRun.copiedCount)
            assertEquals(0, secondRun.failedCount)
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
            val voiceDir = File(root, "salma22k_hq").apply { mkdirs() }
            val infAsset = "acapela/repair/salma/payload/voice/" +
                "ar_sa_hd_salma_22k_lf.bvcu.inf"
            File(assetsRoot, infAsset).copyTo(
                File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.inf"),
                overwrite = true
            )
            File(root, "config.yaml").writeText(
                File(
                    assetsRoot,
                    "acapela/repair/salma/payload/root/config.yaml"
                ).readText(Charsets.UTF_8)
            )
            val yamlCopy = File(voiceDir, "config.yaml")
            File(root, "config.yaml").copyTo(yamlCopy, overwrite = true)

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
