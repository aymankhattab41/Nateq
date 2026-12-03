package com.aymankhattab.nateq.core.audio.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** بند 1.6.188: تنظيف نسخ ملفات الترخيص التي تُنشأ أثناء تجربة المرشحات. */
class AcapelaAltHexTrialCleanupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun hexFile(dir: File, name: String, text: String): File =
        File(dir, name).apply { writeText(text) }

    private fun hexNames(dir: File): List<String> =
        dir.listFiles { f -> f.name.startsWith("0x") }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    @Test
    fun firstFailsSecondWins_leavesExactlyOneHexFile() {
        val voiceDir = tempFolder.newFolder("voice")
        val candidates = tempFolder.newFolder("candidates")
        val first = hexFile(candidates, "0xFIRST", "first-alt")
        val winner = hexFile(candidates, "0xWINNER", "winner-alt")

        val added = mutableListOf<AcapelaAltHexTrialCleanup.AddedFile>()
        assertTrue(
            AcapelaAltHexTrialCleanup.copyCandidate(
                voiceDir, first, added
            )
        )
        // المرشح الأول فشل: تُزال نسخته قبل بدء الثاني.
        AcapelaAltHexTrialCleanup.restoreAll(added)
        added.clear()
        assertFalse(File(voiceDir, "0xFIRST").exists())

        assertTrue(
            AcapelaAltHexTrialCleanup.copyCandidate(
                voiceDir, winner, added
            )
        )
        AcapelaAltHexTrialCleanup.keepWinner(winner.name, added)

        assertEquals(listOf("0xWINNER"), hexNames(voiceDir))
        assertEquals(
            "winner-alt", File(voiceDir, "0xWINNER").readText()
        )
    }

    @Test
    fun allCandidatesFail_restoresOriginalAndDeletesEveryCopy() {
        val voiceDir = tempFolder.newFolder("voice")
        val candidates = tempFolder.newFolder("candidates")
        hexFile(voiceDir, "0xORIGINAL", "original-content")
        val first = hexFile(candidates, "0xFIRST", "first")
        val second = hexFile(candidates, "0xSECOND", "second")
        val before = hexNames(voiceDir)

        val added = mutableListOf<AcapelaAltHexTrialCleanup.AddedFile>()
        AcapelaAltHexTrialCleanup.copyCandidate(voiceDir, first, added)
        AcapelaAltHexTrialCleanup.copyCandidate(voiceDir, second, added)
        AcapelaAltHexTrialCleanup.restoreAll(added)

        assertEquals(before, hexNames(voiceDir))
        assertEquals(
            "original-content",
            File(voiceDir, "0xORIGINAL").readText()
        )
        assertFalse(File(voiceDir, "0xFIRST").exists())
        assertFalse(File(voiceDir, "0xSECOND").exists())
    }

    @Test
    fun winnerAmongSeveralCopies_removesAllOtherCopies() {
        val voiceDir = tempFolder.newFolder("voice")
        val candidates = tempFolder.newFolder("candidates")
        val first = hexFile(candidates, "0xFIRST", "first")
        val winner = hexFile(candidates, "0xWINNER", "winner")
        val third = hexFile(candidates, "0xTHIRD", "third")

        val added = mutableListOf<AcapelaAltHexTrialCleanup.AddedFile>()
        AcapelaAltHexTrialCleanup.copyCandidate(voiceDir, first, added)
        AcapelaAltHexTrialCleanup.copyCandidate(voiceDir, winner, added)
        AcapelaAltHexTrialCleanup.copyCandidate(voiceDir, third, added)
        AcapelaAltHexTrialCleanup.keepWinner(winner.name, added)

        assertEquals(listOf("0xWINNER"), hexNames(voiceDir))
        assertEquals("winner", File(voiceDir, "0xWINNER").readText())
    }

    @Test
    fun preExistingFile_isNeverCopiedOverOrDeleted() {
        val voiceDir = tempFolder.newFolder("voice")
        val candidates = tempFolder.newFolder("candidates")
        val existing = hexFile(voiceDir, "0xSAME", "original-content")
        val candidate = hexFile(candidates, "0xSAME", "candidate-content")

        val added = mutableListOf<AcapelaAltHexTrialCleanup.AddedFile>()
        assertFalse(
            AcapelaAltHexTrialCleanup.copyCandidate(
                voiceDir, candidate, added
            )
        )
        assertTrue(added.isEmpty())
        AcapelaAltHexTrialCleanup.keepWinner(candidate.name, added)
        AcapelaAltHexTrialCleanup.restoreAll(added)

        assertEquals("original-content", existing.readText())
        assertEquals(listOf("0xSAME"), hexNames(voiceDir))
    }

    @Test
    fun detectInitErrorAndLoadVoiceEb_parsesInitError34AndLoadErrorEb() {
        val lines = listOf(
            "babParam.initError -34",
            "tts_function_load_voice failed error - eb -25"
        )
        val (initErr, hasLoadEb) =
            AcapelaHostSession.detectInitErrorAndLoadVoiceEb(
                lines = lines,
                ebCode = null
            )
        assertEquals(-34, initErr)
        assertTrue(hasLoadEb)

        val clean = AcapelaHostSession.detectInitErrorAndLoadVoiceEb(
            lines = listOf("check license done", "voice loaded ok"),
            ebCode = null
        )
        assertEquals(null, clean.first)
        assertFalse(clean.second)
    }

    @Test
    fun evaluateHexTrialCandidateAcceptance_rejectsInit34AndLoadEb() {
        assertFalse(
            AcapelaHostSession.evaluateHexTrialCandidateAcceptance(
                initCode = 0,
                voiceCode = 0,
                speakInvoked = true,
                speakCode = 0,
                initErrorCode = -34,
                hasLoadVoiceErrorEb = false
            )
        )
        assertFalse(
            AcapelaHostSession.evaluateHexTrialCandidateAcceptance(
                initCode = 0,
                voiceCode = 0,
                speakInvoked = true,
                speakCode = 0,
                initErrorCode = null,
                hasLoadVoiceErrorEb = true
            )
        )
        assertTrue(
            AcapelaHostSession.evaluateHexTrialCandidateAcceptance(
                initCode = 0,
                voiceCode = 0,
                speakInvoked = true,
                speakCode = 0,
                initErrorCode = 0,
                hasLoadVoiceErrorEb = false
            )
        )
    }

    @Test
    fun buildLicenseMatrixVariants_ordersThreeCandidatesThenNone() {
        val dir = tempFolder.newFolder("matrix_voice")
        val f3 = File(dir, "0x0065b589").apply { writeBytes(ByteArray(8)) }
        val f1 = File(dir, "0x00425df5").apply { writeBytes(ByteArray(8)) }
        val f2 = File(dir, "0x004481f9").apply { writeBytes(ByteArray(8)) }

        val variants = AcapelaHostSession.buildLicenseMatrixVariants(
            voiceDir = dir,
            baseContainer = dir,
            sortedCandidates = listOf(f3, f1, f2)
        )
        assertEquals(
            listOf("0x00425df5", "0x004481f9", "0x0065b589", "none"),
            variants.map { it.variantName }
        )
        assertFalse(variants[0].isNone)
        assertTrue(variants[3].isNone)
    }

    @Test
    fun isLicenseMatrixVariantAccepted_requiresNonNegEbAndNon34InitErr() {
        assertFalse(
            AcapelaHostSession.isLicenseMatrixVariantAccepted(
                initCode = 0,
                voiceCode = 0,
                ebErrorCode = -25,
                initErrorCode = 0,
                hasLoadVoiceErrorEb = false
            )
        )
        assertFalse(
            AcapelaHostSession.isLicenseMatrixVariantAccepted(
                initCode = 0,
                voiceCode = 0,
                ebErrorCode = 0,
                initErrorCode = -34,
                hasLoadVoiceErrorEb = false
            )
        )
        assertTrue(
            AcapelaHostSession.isLicenseMatrixVariantAccepted(
                initCode = 0,
                voiceCode = 0,
                ebErrorCode = 0,
                initErrorCode = 0,
                hasLoadVoiceErrorEb = false
            )
        )
    }
}
