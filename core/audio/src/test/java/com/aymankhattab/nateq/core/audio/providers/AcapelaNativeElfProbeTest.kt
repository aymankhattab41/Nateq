package com.aymankhattab.nateq.core.audio.providers

import com.aymankhattab.nateq.core.audio.enginehost.AcapelaHostSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * حارس قارئ ELF64 وحكم الجسر الأصلي: يستخرج الرموز من ملف مُصنَّع
 * بجدول المقاطع ومن ملف بلا جدول مقاطع، ويمنع استدعاء nInit عند
 * اختبار مكتبة تصدّر الكلاس الصغير فقط.
 */
class AcapelaNativeElfProbeTest {

    @After
    fun tearDown() {
        AcapelaHostSession.installLibraryLoaderForTests(null)
        AcapelaHostSession.installNativeEvidenceForTests(null)
        AcapelaHostSession.installNativeDirForTests(null)
    }

    @Test
    fun parse_withDynsymSection_extractsNamesAlignAndFingerprint() {
        val extended = PREFIX + "AcattsandroidService_nInit"
        val extendedSuffix = extended + SUFFIX
        val small = PREFIX + "acattsandroid_nInitCallbacks"
        val bytes = elf64(listOf(extended, extendedSuffix, small), true)

        val facts = AcapelaNativeElfProbe.parse(bytes, "synthetic.so")
        val evidence = AcapelaNativeElfProbe.BridgeEvidence(
            libraryFound = true,
            libraryPath = "synthetic.so",
            elf = facts
        )
        val names = AcapelaNativeElfProbe.jniSymbolNames(evidence)

        assertEquals(183, facts.machine)
        assertEquals(4, facts.symbolCount)
        assertTrue(names.contains(extended))
        assertTrue(names.contains(extendedSuffix))
        assertTrue(names.contains(small))
        assertTrue(AcapelaNativeElfProbe.hasExtendedNInit(evidence))
        assertTrue(
            AcapelaNativeElfProbe.smallClassSymbols(evidence).contains(small)
        )
        assertTrue(
            AcapelaNativeElfProbe.servedClass(evidence)
                .contains("الممتد")
        )
        assertTrue(facts.loadAlignments.contains(16_384L))
        assertEquals(bytes.size.toLong(), facts.fileSize)
        assertEquals(24, facts.sha256Prefix.length)
        val text = AcapelaNativeElfProbe.reportBlock(evidence)
        assertTrue(text.contains("AcattsandroidService.nInit"))
        assertTrue(text.contains("acattsandroid.nInitCallbacks"))
        assertTrue(text.contains("e_machine: 183"))
        assertTrue(text.contains("16384"))
        assertFalse(text.contains("ترخيص"))
    }

    @Test
    fun parse_withoutSectionHeaders_usesPtDynamicAndDtHash() {
        val extended = PREFIX + "AcattsandroidService_nInit"
        val small = PREFIX + "acattsandroid_nSetLicense"
        val bytes = elf64(listOf(extended, small), false)

        val facts = AcapelaNativeElfProbe.parse(bytes, "stripped.so")
        val evidence = AcapelaNativeElfProbe.BridgeEvidence(
            libraryFound = true,
            libraryPath = "stripped.so",
            elf = facts
        )

        assertEquals(3, facts.symbolCount)
        assertTrue(
            AcapelaNativeElfProbe.jniSymbolNames(evidence)
                .contains(extended)
        )
        assertTrue(AcapelaNativeElfProbe.hasExtendedNInit(evidence))
        assertEquals(null, AcapelaNativeElfProbe.bridgeMismatchCode(evidence))
    }

    @Test
    fun inspect_missingLibrary_reportsAbsenceInVerdict() {
        val dir = Files.createTempDirectory("acapela_elf_missing").toFile()
        try {
            val missingApk = File(dir, "missing.apk").absolutePath

            val evidence = AcapelaNativeElfProbe.inspect(
                dir.absolutePath, listOf(missingApk)
            )

            assertFalse(evidence.libraryFound)
            assertEquals(null, evidence.elf)
            val verdict = AcapelaNativeElfProbe.verdictLine(evidence)
            assertTrue(verdict.contains("غائبة"))
            assertTrue(verdict.contains("لا تصدّر nInit"))
            assertTrue(
                AcapelaNativeElfProbe.reportBlock(evidence)
                    .contains("المكتبة غير موجودة")
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bridgeMismatch_smallClassOnly_returnsCodeAndExports() {
        val small = PREFIX + "acattsandroid_nInitCallbacks"
        val facts = AcapelaNativeElfProbe.parse(
            elf64(listOf(small), true), "small.so"
        )
        val evidence = AcapelaNativeElfProbe.BridgeEvidence(
            libraryFound = true,
            libraryPath = "small.so",
            elf = facts
        )

        assertEquals(
            AcapelaNativeElfProbe.MISMATCH_CODE,
            AcapelaNativeElfProbe.bridgeMismatchCode(evidence)
        )
        val text = AcapelaNativeElfProbe.reportBlock(evidence)
        assertTrue(text.contains(AcapelaNativeElfProbe.MISMATCH_CODE))
        assertTrue(text.contains("acattsandroid.nInitCallbacks"))
        assertTrue(text.contains("لا يُستدعى nInit"))
    }

    @Test
    fun hostSession_smallBridgeOnly_returnsMismatchAndNeverCallsInit() {
        val small = PREFIX + "acattsandroid_nInitCallbacks"
        val facts = AcapelaNativeElfProbe.parse(
            elf64(listOf(small), true), "small.so"
        )
        val evidence = AcapelaNativeElfProbe.BridgeEvidence(
            libraryFound = true,
            libraryPath = "small.so",
            elf = facts
        )
        AcapelaHostSession.installLibraryLoaderForTests { }
        AcapelaHostSession.installNativeEvidenceForTests(evidence)

        val result = AcapelaHostSession.ensureExtendedLibraryLoaded()
        val mapped = AcapelaHostSession.nativeInitFailure(
            UnsatisfiedLinkError("nInit غير موجود")
        )

        assertFalse(result.ok)
        assertEquals(AcapelaNativeElfProbe.MISMATCH_CODE, result.code)
        assertTrue(result.detail.contains("acattsandroid"))
        assertFalse(AcapelaHostSession.isExtendedLibraryLoadedForTests())
        assertEquals(AcapelaNativeElfProbe.MISMATCH_CODE, mapped?.first)
    }

    @Test
    fun loadChain_firstAndAbsoluteFailures_areBothReported() {
        val dir = Files.createTempDirectory("acapela_elf_chain").toFile()
        try {
            File(dir, AcapelaNativeElfProbe.LIBRARY_FILE)
                .writeBytes(byteArrayOf(1, 2, 3, 4))
            AcapelaHostSession.installLibraryLoaderForTests {
                throw UnsatisfiedLinkError("فشل الاسم")
            }
            AcapelaHostSession.installAbsoluteLibraryLoaderForTests {
                throw UnsatisfiedLinkError("فشل المسار")
            }
            AcapelaHostSession.installNativeDirForTests(dir.absolutePath)

            val result = AcapelaHostSession.ensureExtendedLibraryLoaded()

            assertFalse(result.ok)
            assertEquals(2, result.attempts.size)
            assertTrue(result.detail.contains("فشل الاسم"))
            assertTrue(result.detail.contains("فشل المسار"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun verdict_loadedTrue_neverClaimsLoadFailureAndPrintsAttempts() {
        val facts = AcapelaNativeElfProbe.parse(
            elf64(listOf(PREFIX + "AcattsandroidService_nInit"), true),
            "loaded.so"
        )
        val evidence = AcapelaNativeElfProbe.BridgeEvidence(
            libraryFound = true,
            libraryPath = "loaded.so",
            elf = facts,
            loadAttempts = listOf(
                "System.loadLibrary: java.lang.UnsatisfiedLinkError — ما زال"
            ),
            loaded = true
        )

        val verdict = AcapelaNativeElfProbe.verdictLine(evidence)
        val block = AcapelaNativeElfProbe.reportBlock(evidence)

        assertTrue(verdict.contains("محمّلة"))
        assertFalse(verdict.contains("فشل تحميل المكتبة"))
        assertFalse(block.contains("فشل تحميل المكتبة أو التحقق من رمزها"))
        assertTrue(
            block.contains(
                "System.loadLibrary: java.lang.UnsatisfiedLinkError"
            )
        )
    }

    @Test
    fun inspectAndSave_usesRealLoadResult_notBareElfScan() {
        val facts = AcapelaNativeElfProbe.parse(
            elf64(listOf(PREFIX + "AcattsandroidService_nInit"), true),
            "real.so"
        )
        AcapelaHostSession.installLibraryLoaderForTests { }
        AcapelaHostSession.installNativeEvidenceForTests(
            AcapelaNativeElfProbe.BridgeEvidence(
                libraryFound = true,
                libraryPath = "real.so",
                elf = facts
            )
        )

        val evidence = AcapelaNativeElfProbe.inspectAndSave(null)

        assertTrue(evidence.loaded)
        assertTrue(
            AcapelaNativeElfProbe.verdictLine(evidence)
                .contains("محمّلة")
        )
        assertFalse(
            AcapelaNativeElfProbe.verdictLine(evidence)
                .contains("فشل تحميل المكتبة")
        )
    }

    @Test
    fun inspectAndSave_failureAttemptsCarryExceptionTypeAndMessage() {
        val facts = AcapelaNativeElfProbe.parse(
            elf64(listOf(PREFIX + "AcattsandroidService_nInit"), true),
            "failed.so"
        )
        AcapelaHostSession.installLibraryLoaderForTests {
            throw UnsatisfiedLinkError("رمز nInit غير موجود")
        }
        AcapelaHostSession.installNativeEvidenceForTests(
            AcapelaNativeElfProbe.BridgeEvidence(
                libraryFound = true,
                libraryPath = "failed.so",
                elf = facts
            )
        )

        val evidence = AcapelaNativeElfProbe.inspectAndSave(null)
        val block = AcapelaNativeElfProbe.reportBlock(evidence)

        assertFalse(evidence.loaded)
        assertTrue(
            evidence.loadAttempts.any {
                it.contains("UnsatisfiedLinkError") &&
                    it.contains("رمز nInit غير موجود")
            }
        )
        assertTrue(block.contains("UnsatisfiedLinkError"))
    }

    @Test
    fun buildLibraryVocabularySection_extractsUpTo40FilteredUniqueTerms() {
        val blob = buildString {
            append("\u0000foo\u0000")
            append("E_BABILE_LICENSE\u0000")
            append("E_BABILE_LICENSE\u0000")
            append("check license done\u0000")
            append("BABILE_initEx\u0000")
            append("tts_function_load_voice\u0000")
            append("initError\u0000")
            for (i in 1..50) {
                append("voice_term_extra_$i\u0000")
            }
        }.toByteArray(Charsets.US_ASCII)

        val terms = AcapelaNativeElfProbe.extractLibraryVocabulary(
            bytes = blob,
            limit = 40
        )
        assertEquals(40, terms.size)
        assertEquals(40, terms.distinct().size)
        assertTrue(terms.contains("E_BABILE_LICENSE"))
        assertTrue(terms.contains("BABILE_initEx"))
        assertFalse(terms.contains("foo"))

        val sec = AcapelaNativeElfProbe.buildLibraryVocabularySection(
            AcapelaNativeElfProbe.FoundLibrary("lib/apk.so", blob)
        )
        assertTrue(sec.contains("=== مفردات المكتبة ==="))
        assertTrue(sec.contains("هل تحمل أسماء أكواد E_BABILE_*: نعم"))
        assertTrue(sec.contains("عدد المفردات الفريدة (حد 40): 40"))
    }

    companion object {
        private const val PREFIX = "Java_com_acapelagroup_android_tts_"
        private const val SUFFIX = "__Ljava_lang_String_2"
        private const val BASE = 0x10000L
        private const val PH_COUNT = 2
        private const val DYN_COUNT = 6

        /** بناء ELF64 حقيقي البنية بجدول رموز ديناميكي مُصنَّع. */
        private fun elf64(
            names: List<String>,
            withSections: Boolean
        ): ByteArray {
            val symbolCount = names.size + 1
            val stringOffsets = mutableListOf<Int>()
            var cursor = 1
            names.forEach { name ->
                stringOffsets += cursor
                cursor += name.toByteArray(Charsets.UTF_8).size + 1
            }
            val strSize = cursor
            val phOff = 64
            val symOff = phOff + PH_COUNT * 56
            val strOff = symOff + symbolCount * 24
            val hashOff = strOff + strSize
            val dynOff = hashOff + 12
            val shOff = dynOff + DYN_COUNT * 16
            val total = shOff + if (withSections) 3 * 64 else 0
            val b = ByteArray(total)

            b[0] = 0x7f
            b[1] = 'E'.code.toByte()
            b[2] = 'L'.code.toByte()
            b[3] = 'F'.code.toByte()
            b[4] = 2
            b[5] = 1
            put16(b, 16, 2)
            put16(b, 18, 183)
            put32(b, 20, 1L)
            put64(b, 32, phOff.toLong())
            put64(b, 40, if (withSections) shOff.toLong() else 0L)
            put16(b, 52, 64)
            put16(b, 54, 56)
            put16(b, 56, PH_COUNT)
            put16(b, 58, if (withSections) 64 else 0)
            put16(b, 60, if (withSections) 3 else 0)

            putPhdr(b, 0, 1, 0, BASE, total.toLong(), 16_384L)
            putPhdr(b, 1, 2, dynOff, BASE + dynOff, DYN_COUNT * 16L, 8L)

            put32(b, symOff, 0L)
            names.forEachIndexed { i, name ->
                val off = symOff + (i + 1) * 24
                put32(b, off, stringOffsets[i].toLong())
                b[off + 4] = 0x12
                put16(b, off + 6, 1)
                val bytes = name.toByteArray(Charsets.UTF_8)
                bytes.copyInto(b, strOff + stringOffsets[i])
            }

            put32(b, hashOff, 1L)
            put32(b, hashOff + 4, symbolCount.toLong())
            put32(b, hashOff + 8, 0L)

            var d = dynOff
            put64(b, d, 6); put64(b, d + 8, BASE + symOff); d += 16
            put64(b, d, 5); put64(b, d + 8, BASE + strOff); d += 16
            put64(b, d, 10); put64(b, d + 8, strSize.toLong()); d += 16
            put64(b, d, 11); put64(b, d + 8, 24L); d += 16
            put64(b, d, 4); put64(b, d + 8, BASE + hashOff); d += 16
            put64(b, d, 0); put64(b, d + 8, 0L)

            if (withSections) {
                putShdr(b, shOff, 1, 11, symOff, symbolCount * 24, 2, 24)
                putShdr(b, shOff, 2, 3, strOff, strSize, 0, 0)
            }
            return b
        }

        private fun putPhdr(
            b: ByteArray,
            index: Int,
            type: Int,
            offset: Int,
            vaddr: Long,
            fileSize: Long,
            align: Long
        ) {
            val p = 64 + index * 56
            put32(b, p, type.toLong())
            put64(b, p + 8, offset.toLong())
            put64(b, p + 16, vaddr)
            put64(b, p + 32, fileSize)
            put64(b, p + 48, align)
        }

        private fun putShdr(
            b: ByteArray,
            shOff: Int,
            index: Int,
            type: Int,
            offset: Int,
            size: Int,
            link: Int,
            entrySize: Int
        ) {
            val p = shOff + index * 64
            put32(b, p + 4, type.toLong())
            put64(b, p + 16, BASE + offset)
            put64(b, p + 24, offset.toLong())
            put64(b, p + 32, size.toLong())
            put32(b, p + 40, link.toLong())
            put64(b, p + 48, 8L)
            put64(b, p + 56, entrySize.toLong())
        }

        private fun put16(b: ByteArray, off: Int, value: Int) {
            b[off] = (value and 0xff).toByte()
            b[off + 1] = ((value ushr 8) and 0xff).toByte()
        }

        private fun put32(b: ByteArray, off: Int, value: Long) {
            for (i in 0 until 4) {
                b[off + i] = (((value ushr (i * 8)) and 0xff)).toByte()
            }
        }

        private fun put64(b: ByteArray, off: Int, value: Long) {
            for (i in 0 until 8) {
                b[off + i] = (((value ushr (i * 8)) and 0xff)).toByte()
            }
        }
    }
}
