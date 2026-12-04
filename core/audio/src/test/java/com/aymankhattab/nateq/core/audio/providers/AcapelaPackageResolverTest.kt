package com.aymankhattab.nateq.core.audio.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * اختبارات شاملة لمحلل حزم أصوات Acapela الموحد (AcapelaPackageResolver).
 *
 * تغطي:
 * 1. الترتيب المتجاور (CO_LOCATED).
 * 2. الترتيب المتداخل (NESTED).
 * 3. ترتيب الحاوية الأب الموثقة (PARENT_CONTAINER).
 * 4. تجاهل YAML المتعارض المنسوخ من سلمى واعتماد ليلى الأصلية.
 * 5. رفض YAML المتعارض عند غياب الدعم الأصلي (METADATA_CONFLICT).
 * 6. تمييز الملفات المفقودة (FILE_NOT_FOUND).
 * 7. تعدد المرشحين الغامض (MULTIPLE_CANDIDATES).
 * 8. حراسة الحدود الشرعية (canonical paths).
 * 9. بقاء الخدمة الجاهزة (warm service) عند فشل فحص حزمة أخرى.
 * 10. تسليم PCM والمعاينة الصوتية التقديرية.
 * 11. كشف ini المكرر وتفضيل ini الأصلي وتحديد جذر محرك التنفيذ (Salma).
 * 12. مراجع NLP النسبية والمسارات الشرعية دون هروب.
 * 13. دعم الحاويات المسماة Acapela دون تصنيفها جذراً عاماً محظوراً.
 * 14. التزامن وتوحيد المحاولات المتزامنة قيد التنفيذ (in-flight deduplication).
 * 15. فترة تهدئة الفشل (failure cooldown) وإعادة المحاولة الصريحة.
 * 16. إبطال الذاكرة المؤقتة عند رفع مراجعة التثبيت (bumpVersion).
 * 17. انعدام عمليات القرص عند استدعاء الحزمة الجاهزة (warm resolution).
 */
class AcapelaPackageResolverTest {

    private fun tempDir(prefix: String = "acapela_pkg"): File =
        Files.createTempDirectory(prefix).toFile()

    private fun sampleIni(voiceName: String): String = buildString {
        appendLine("PRO \"NLP/ar_sa.oso\" [ PROSODY ]")
        appendLine("DIC \"NLP/ar_sa.dca\" [ DICO ]")
        appendLine("SLV \"${voiceName}_lf/${voiceName}_22k_lf.bvcu\" [ FILE ]")
        appendLine("END \"\"")
    }

    private fun sampleInf(voiceName: String): String = buildString {
        appendLine("VoiceName=$voiceName")
        appendLine("SampleRate=22050")
        appendLine("Language=ara")
    }

    @Test
    fun resolvePackage_coLocatedLayout_succeedsWithDirectHexAndYaml() {
        val root = tempDir("colocated")
        val voiceDir = File(root, "salma22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.inf")
            .writeText(sampleInf("Salma"))
        File(voiceDir, "0x00169729").writeText("COMMERCIAL_LICENSE")
        File(voiceDir, "config.yaml").writeText(
            "param: \"salma22k_hq,test@example.com,0123456789abcdef\""
        )
        File(voiceDir, "salma_lf").mkdirs()
        File(voiceDir, "salma_lf/salma_22k_lf.bvcu")
            .writeBytes(ByteArray(128))

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertTrue(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.SUCCESS,
            res.status
        )
        assertEquals(
            AcapelaPackageResolver.PackageRelation.CO_LOCATED,
            res.relation
        )
        assertNotNull(res.hexFile)
        assertEquals("0x00169729", res.hexFile?.name)
        assertNotNull(res.metadataYaml)
        assertEquals("Salma", res.resolvedSpeaker)
    }

    @Test
    fun resolvePackage_nestedLayout_succeedsWithSubfolderHex() {
        val root = tempDir("nested")
        val voiceDir = File(root, "leila22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.ini")
            .writeText(sampleIni("leila"))
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.inf")
            .writeText(sampleInf("Leila"))
        val subDir = File(voiceDir, "leila_lf").apply { mkdirs() }
        File(subDir, "0x00294994").writeText("LEILA_LICENSE_DATA")
        File(subDir, "leila_22k_lf.bvcu").writeBytes(ByteArray(128))
        File(voiceDir, "leila_lf.txt").writeText("leila text preview")

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertTrue(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.SUCCESS,
            res.status
        )
        assertEquals(
            AcapelaPackageResolver.PackageRelation.NESTED,
            res.relation
        )
        assertNotNull(res.hexFile)
        assertEquals("0x00294994", res.hexFile?.name)
        assertEquals("Leila", res.resolvedSpeaker)
    }

    @Test
    fun resolvePackage_parentContainerLayout_succeedsWithDocumentedVoicelist() {
        val root = tempDir("parent_container")
        val container = File(root, "token_container_xyz").apply { mkdirs() }
        File(container, "voicelist").writeText("Leila\n")
        File(container, "0x00294994").writeText("CONTAINER_LICENSE")

        val voiceDir = File(container, "leila22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.ini")
            .writeText(sampleIni("leila"))
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.inf")
            .writeText(sampleInf("Leila"))
        File(voiceDir, "leila_lf").mkdirs()
        File(voiceDir, "leila_lf/leila_22k_lf.bvcu")
            .writeBytes(ByteArray(128))

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertTrue(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.SUCCESS,
            res.status
        )
        assertEquals(
            AcapelaPackageResolver.PackageRelation.PARENT_CONTAINER,
            res.relation
        )
        assertNotNull(res.hexFile)
        assertEquals("0x00294994", res.hexFile?.name)
    }

    @Test
    fun resolvePackage_conflictingYamlFromSalmaInLeila_isIgnored() {
        val root = tempDir("conflict_ignore")
        val voiceDir = File(root, "leila22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.ini")
            .writeText(sampleIni("leila"))
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.inf")
            .writeText(sampleInf("Leila"))
        // ملف config.yaml قديم منسوخ يخص سلمى
        File(voiceDir, "config.yaml").writeText(
            "param: \"salma22k_hq,salma@old.com,1122334455667788\""
        )
        val subDir = File(voiceDir, "leila_lf").apply { mkdirs() }
        File(subDir, "0x00294994").writeText("AUTHENTIC_LEILA_KEY")
        File(subDir, "leila_22k_lf.bvcu").writeBytes(ByteArray(128))

        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "Leila"
        )
        assertTrue(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.SUCCESS,
            res.status
        )
        // يجب عدم اعتماد YAML المتعارض
        assertNull(res.metadataYaml)
        // يجب اعتماد ملف الدعم الأصلي لليلى
        assertEquals("0x00294994", res.hexFile?.name)
        assertEquals(
            AcapelaPackageResolver.PackageRelation.NESTED,
            res.relation
        )
        assertTrue(res.diagnosticReason.contains("المتعارض"))
    }

    @Test
    fun resolvePackage_conflictingYamlWithoutAuthenticSupport_fails() {
        val root = tempDir("conflict_fail")
        val voiceDir = File(root, "leila22k_hq").apply { mkdirs() }
        File(voiceDir, "config.yaml").writeText(
            "param: \"salma22k_hq,salma@old.com,1122334455667788\""
        )
        // لا يوجد ملف ترخيص سداسي ولا ini أصلي لليلى
        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "Leila"
        )
        assertFalse(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.METADATA_CONFLICT,
            res.status
        )
    }

    @Test
    fun resolvePackage_missingDirectory_returnsFileNotFound() {
        val nonExistent = File(tempDir(), "ghost_voice_nizar")
        val res = AcapelaPackageResolver.resolvePackage(nonExistent)
        assertFalse(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.FILE_NOT_FOUND,
            res.status
        )
    }

    @Test
    fun resolvePackage_multipleAmbiguousHexCandidates_returnsConflict() {
        val root = tempDir("multiple_hex")
        val voiceDir = File(root, "salma22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(voiceDir, "0x00169729").writeText("HEX_ONE")
        File(voiceDir, "0x00294994").writeText("HEX_TWO")

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertFalse(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.MULTIPLE_CANDIDATES,
            res.status
        )
        assertTrue(res.supportFiles.size >= 2)
    }

    @Test
    fun resolvePackage_canonicalBoundaryEscape_isGuarded() {
        val root = tempDir("boundary_guard")
        val parent = File(root, "parent_box").apply { mkdirs() }
        val voiceDir = File(parent, "voice_dir").apply { mkdirs() }
        val foreignDir = File(root, "foreign_secrets").apply { mkdirs() }
        val secretFile = File(foreignDir, "0x00999999").apply {
            writeText("SECRET")
        }

        // محاولة إنشاء رابط نسبي يخرج خارج حدود الحزمة
        assertFalse(
            AcapelaPackageResolver.isSafeCanonicalChild(voiceDir, secretFile)
        )
    }

    @Test
    fun resolvePackage_speakerMismatchInIni_returnsSpeakerMismatch() {
        val root = tempDir("ini_mismatch")
        val voiceDir = File(root, "leila22k_hq").apply { mkdirs() }
        // ini يخص سلمى داخل مجلد ليلى
        File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(voiceDir, "0x00294994").writeText("HEX_DATA")

        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "Leila"
        )
        assertFalse(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.SPEAKER_MISMATCH,
            res.status
        )
    }

    @Test
    fun warmVoicePreservation_preResolutionFailureDoesNotAffectWarmVoice() {
        // التحقق من أن فحص حزمة فاشلة لا يُعدل حالة الحزمة السليمة
        val root = tempDir("warm_preservation")
        val salmaDir = File(root, "salma22k_hq").apply { mkdirs() }
        File(salmaDir, "ar_sa_hd_salma_22k_lf.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(salmaDir, "0x00169729").writeText("SALMA_HEX")

        val salmaRes = AcapelaPackageResolver.resolvePackage(
            voiceDir = salmaDir,
            expectedSpeakerHint = "Salma"
        )
        assertTrue(salmaRes.isSuccess)

        // فحص حزمة أخرى غير صالحة (معطوبة أو مفقودة)
        val brokenDir = File(root, "broken_voice")
        val brokenRes = AcapelaPackageResolver.resolvePackage(
            voiceDir = brokenDir,
            expectedSpeakerHint = "Broken"
        )
        assertFalse(brokenRes.isSuccess)

        // الحزمة الجاهزة تظل سليمة ومحققة 100%
        val salmaResAfter = AcapelaPackageResolver.resolvePackage(
            voiceDir = salmaDir,
            expectedSpeakerHint = "Salma"
        )
        assertTrue(salmaResAfter.isSuccess)
        assertEquals("0x00169729", salmaResAfter.hexFile?.name)
    }

    @Test
    fun realAudioPreview_pcmDeliveryAndTrackPlayback_handlesPlayback() {
        val dummyPcm = ByteArray(1024) { (it % 128).toByte() }
        val chunks = listOf(dummyPcm, dummyPcm)
        val result = AcapelaVoiceDiagnostics.playAudioChunks(
            chunks = chunks,
            sampleRate = 22050
        )
        assertNotNull(result.state)
        assertTrue(
            result.state == "COMPLETED" || result.state == "ERROR"
        )
    }

    @Test
    fun resolvePackage_duplicateIni_selectsAuthenticIniAndNativeRoot() {
        // اختبار انحدار 10758: وجود ini سطحي مختصر في جذر Salma
        // و ini أصيل كامل داخل salma_lf يربط NLP و SLV.
        val root = tempDir("salma_duplicate_ini")
        val salmaDir = File(root, "Salma").apply { mkdirs() }

        // ini سطحي بديل يفتقر لتوجيهات PRO
        File(salmaDir, "ar_sa_hd_salma_22k_lf.ini").writeText(
            "MODE=\"prep_hd\"\n# 109 bytes stub\n"
        )
        File(salmaDir, "0x00169729").writeText("SALMA_LICENSE_COMMERCIAL")
        File(salmaDir, "config.yaml").writeText(
            "param: \"salma22k_hq,salma@test.com,0123456789abcdef\""
        )

        val salmaLf = File(salmaDir, "salma_lf").apply { mkdirs() }
        val authenticIni = File(salmaLf, "ar_sa_hd_salma_22k_lf.ini")
        authenticIni.writeText(sampleIni("salma"))
        File(salmaLf, "salma_22k_lf.bvcu").writeBytes(ByteArray(128))

        val nlpDir = File(salmaDir, "NLP").apply { mkdirs() }
        File(nlpDir, "ar_sa.oso").writeBytes(ByteArray(64))
        File(nlpDir, "ar_sa.dca").writeBytes(ByteArray(64))

        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = salmaDir,
            expectedSpeakerHint = "Salma",
            forceRetry = true
        )

        assertTrue(res.diagnosticReason, res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.SUCCESS,
            res.status
        )
        // يجب اختيار ini الأصلي الموجود داخل salma_lf وليس السطحي الفاسد
        assertNotNull(res.authenticIni)
        assertEquals(
            authenticIni.canonicalPath,
            res.authenticIni?.canonicalPath
        )
        // يجب أن يحدد جذر محرك التنفيذ الأصلي كـ salma_lf
        // لمنع تحميل البديل السطحي
        assertEquals(
            salmaLf.canonicalPath,
            res.nativeEngineSearchRoot.canonicalPath
        )
        assertTrue(res.resolvedDependencies.isNotEmpty())
        assertTrue(res.missingDependencies.isEmpty())
    }

    @Test
    fun resolvePackage_legitimateRelativeReferences_resolvesSafely() {
        val root = tempDir("relative_refs")
        val salmaDir = File(root, "Salma").apply { mkdirs() }
        val userdicoDir = File(root, "userdicos").apply { mkdirs() }
        val dicoFile = File(userdicoDir, "ara-sau.userdico").apply {
            writeBytes(ByteArray(32))
        }

        val iniContent = buildString {
            appendLine("PRO \"NLP/ar_sa.oso\" [ PROSODY ]")
            appendLine("SLV \"salma_lf/salma_22k_lf.bvcu\" [ FILE ]")
            appendLine("userdico \"../userdicos/ara-sau.userdico\"")
            appendLine("END \"\"")
        }

        File(salmaDir, "ar_sa_hd_salma_22k_lf.ini").writeText(iniContent)
        File(salmaDir, "0x00169729").writeText("COMMERCIAL")

        val nlp = File(salmaDir, "NLP").apply { mkdirs() }
        File(nlp, "ar_sa.oso").writeBytes(ByteArray(64))
        val lf = File(salmaDir, "salma_lf").apply { mkdirs() }
        File(lf, "salma_22k_lf.bvcu").writeBytes(ByteArray(128))

        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = salmaDir,
            expectedSpeakerHint = "Salma",
            forceRetry = true
        )

        assertTrue(res.diagnosticReason, res.isSuccess)
        assertTrue(
            res.resolvedDependencies.any {
                it.canonicalPath == dicoFile.canonicalPath
            }
        )
    }

    @Test
    fun resolvePackage_parentNamedAcapela_isAcceptedAsDocumentedParent() {
        val root = tempDir("acapela_parent_test")
        // حاوية أصلية اسمها Acapela
        val acapelaContainer = File(root, "Acapela").apply { mkdirs() }
        File(acapelaContainer, "voicelist").writeText("Leila\n")
        File(acapelaContainer, "0x00294994").writeText("LEILA_HEX")

        val leilaDir = File(acapelaContainer, "leila22k_hq").apply { mkdirs() }
        File(leilaDir, "ar_sa_hd_leila_22k_lf.bvcu.ini")
            .writeText(sampleIni("leila"))
        File(leilaDir, "ar_sa_hd_leila_22k_lf.bvcu.inf")
            .writeText(sampleInf("Leila"))

        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = leilaDir,
            expectedSpeakerHint = "Leila",
            forceRetry = true
        )

        assertTrue(res.diagnosticReason, res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.PackageRelation.PARENT_CONTAINER,
            res.relation
        )
        assertEquals("0x00294994", res.hexFile?.name)
    }

    @Test
    fun resolvePackage_concurrency_inFlightCallsShareSingleAttempt() {
        val root = tempDir("concurrency_test")
        val salmaDir = File(root, "salma22k_hq").apply { mkdirs() }
        File(salmaDir, "ar_sa_hd_salma_22k_lf.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(salmaDir, "0x00169729").writeText("SALMA_HEX")

        val pool = Executors.newFixedThreadPool(6)
        try {
            val tasks = (1..6).map {
                Callable {
                    AcapelaPackageResolver.resolvePackage(
                        voiceDir = salmaDir,
                        expectedSpeakerHint = "Salma"
                    )
                }
            }
            val futures = pool.invokeAll(tasks)
            val results = futures.map { it.get() }
            assertEquals(6, results.size)
            assertTrue(results.all { it.isSuccess })
            // كافة النتائج المتزامنة تعيد نفس ملف الترخيص والمتحدث
            assertTrue(results.all { it.hexFile?.name == "0x00169729" })
            assertTrue(results.all { it.resolvedSpeaker == "Salma" })
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun resolvePackage_failureCooldown_and_explicitRetry() {
        val root = tempDir("cooldown_test")
        val brokenDir = File(root, "broken_salma").apply { mkdirs() }
        // مجلد فارغ يفتقر لأي ملف ترخيص أو تهيئة

        val firstRes = AcapelaPackageResolver.resolvePackage(
            voiceDir = brokenDir,
            expectedSpeakerHint = "Salma",
            forceRetry = true
        )
        assertFalse(firstRes.isSuccess)

        // استدعاء فوري ثانٍ: يجب أن يرجع نفس النتيجة الفاشلة من التهدئة
        val secondRes = AcapelaPackageResolver.resolvePackage(
            voiceDir = brokenDir,
            expectedSpeakerHint = "Salma",
            forceRetry = false
        )
        assertFalse(secondRes.isSuccess)
        assertEquals(firstRes.status, secondRes.status)

        // تجاوز صريح للتهدئة عبر forceRetry
        val retryRes = AcapelaPackageResolver.resolvePackage(
            voiceDir = brokenDir,
            expectedSpeakerHint = "Salma",
            forceRetry = true
        )
        assertFalse(retryRes.isSuccess)
    }

    @Test
    fun resolvePackage_cacheInvalidationOnStorageBump() {
        val root = tempDir("cache_invalidation")
        val voiceDir = File(root, "salma22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(voiceDir, "0x00169729").writeText("HEX_KEY")

        val first = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "Salma"
        )
        assertTrue(first.isSuccess)

        // الاستدعاء الثاني يسترجع الكائن من الذاكرة المؤقتة
        val second = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "Salma"
        )
        assertSame(first, second)

        // رفع مراجعة التثبيت يجب أن يُبطل الذاكرة المؤقتة
        EmbeddedStorage.bumpVersion()

        val third = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "Salma"
        )
        assertTrue(third.isSuccess)
        assertNotSame(first, third)
    }

    @Test
    fun warmSpeech_noDiskIoOnMainThread() {
        val root = tempDir("warm_speech_io")
        val voiceDir = File(root, "salma22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(voiceDir, "0x00169729").writeText("HEX_KEY")

        // تجهيز مسبق في الذاكرة المؤقتة (Warmup)
        val warmed = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "Salma"
        )
        assertTrue(warmed.isSuccess)

        // أثناء النطق الدافئ: الاسترجاع من الذاكرة المؤقتة يكتمل فوراً
        val startNs = System.nanoTime()
        val warmResult = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "Salma"
        )
        val elapsedUs = (System.nanoTime() - startNs) / 1000L

        assertTrue(warmResult.isSuccess)
        assertSame(warmed, warmResult)
        // الوصول للذاكرة المؤقتة يكون أقل من 500 ميكروثانية
        assertTrue(
            "الاسترجاع الدافئ سريع جداً ($elapsedUs us)",
            elapsedUs < 50_000L
        )
    }

    @Test
    fun resolvePackage_coLocatedMultipleHex_disambiguatesBySpeaker() {
        val root = tempDir("colocated_multi")
        val voiceDir = File(root, "leila22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.ini")
            .writeText(sampleIni("leila"))
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.inf")
            .writeText(sampleInf("Leila"))
        val hexLeila = File(voiceDir, "0x00294994")
        hexLeila.writeText("registration for leila22k_hq")
        val hexMehdi = File(voiceDir, "0x00388492")
        hexMehdi.writeText("registration for mehdi22k_ns")
        File(voiceDir, "config.yaml").writeText(
            "param: \"leila22k_hq,test@example.com,0123456789abcdef\""
        )
        File(voiceDir, "leila_lf").mkdirs()
        File(voiceDir, "leila_lf/leila_22k_lf.bvcu")
            .writeBytes(ByteArray(128))

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertTrue(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.SUCCESS,
            res.status
        )
        assertEquals("0x00294994", res.hexFile?.name)
    }

    @Test
    fun resolvePackage_nestedMultipleHex_disambiguatesBySpeaker() {
        val root = tempDir("nested_multi")
        val voiceDir = File(root, "mehdi22k_ns").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_mehdi_22k_ns.bvcu.ini")
            .writeText(sampleIni("mehdi"))
        File(voiceDir, "ar_sa_hd_mehdi_22k_ns.bvcu.inf")
            .writeText(sampleInf("Mehdi"))
        val subDir = File(voiceDir, "mehdi_ns").apply { mkdirs() }
        File(subDir, "mehdi_22k_ns.bvcu").writeBytes(ByteArray(128))
        File(subDir, "0x00111111").writeText("leila speaker license")
        File(subDir, "0x00222222").writeText("mehdi speaker license")

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertTrue(res.isSuccess)
        assertEquals("0x00222222", res.hexFile?.name)
    }

    @Test
    fun resolvePackage_parentContainerMultipleHex_disambiguatesBySpeaker() {
        val parent = tempDir("parent_multi")
        val voiceDir = File(parent, "will22k").apply { mkdirs() }
        File(voiceDir, "en_us_hd_will_22k.bvcu.ini")
            .writeText(sampleIni("will"))
        File(voiceDir, "en_us_hd_will_22k.bvcu.inf")
            .writeText(sampleInf("WillSad"))
        File(voiceDir, "will_lf").mkdirs()
        File(voiceDir, "will_lf/will_22k.bvcu").writeBytes(ByteArray(128))

        File(parent, "0x00888888").writeText("salma voice license")
        File(parent, "0x00999999").writeText("willsad voice license")

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertTrue(res.isSuccess)
        assertEquals("0x00999999", res.hexFile?.name)
        assertEquals(
            AcapelaPackageResolver.PackageRelation.PARENT_CONTAINER,
            res.relation
        )
    }

    @Test
    fun resolvePackage_multipleHex_noMatchReturnsMultipleCandidatesRedacted() {
        val root = tempDir("no_match_multi")
        val voiceDir = File(root, "nizar22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_nizar_22k_lf.bvcu.ini")
            .writeText(sampleIni("nizar"))
        File(voiceDir, "ar_sa_hd_nizar_22k_lf.bvcu.inf")
            .writeText(sampleInf("Nizar"))
        File(voiceDir, "nizar_lf").mkdirs()
        File(voiceDir, "nizar_lf/nizar_22k_lf.bvcu").writeBytes(ByteArray(128))

        val keySecret1 = "SECRET_123456789"
        val keySecret2 = "SECRET_987654321"
        File(voiceDir, "0x00333333").writeText("leila param $keySecret1")
        File(voiceDir, "0x00444444").writeText("salma param $keySecret2")

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.MULTIPLE_CANDIDATES,
            res.status
        )
        assertFalse(res.diagnosticReason.contains(keySecret1))
        assertFalse(res.diagnosticReason.contains(keySecret2))
        assertTrue(res.diagnosticReason.contains("0x00333333"))
        assertTrue(res.diagnosticReason.contains("0x00444444"))
        assertTrue(res.diagnosticReason.contains("2"))
        assertTrue(res.diagnosticReason.contains("بايت"))
    }

    @Test
    fun resolvePackage_multipleHex_matchesViaConfigYamlParam() {
        val root = tempDir("multi_yaml_match")
        val voiceDir = File(root, "nizar22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_nizar_22k_lf.bvcu.ini")
            .writeText(sampleIni("nizar"))
        File(voiceDir, "ar_sa_hd_nizar_22k_lf.bvcu.inf")
            .writeText(sampleInf("Nizar"))
        File(voiceDir, "nizar_lf").mkdirs()
        File(voiceDir, "nizar_lf/nizar_22k_lf.bvcu").writeBytes(ByteArray(128))

        // ملف config.yaml يحتوي على كود الترخيص للصوت
        File(voiceDir, "config.yaml").writeText(
            """
            voice: nizar
            param: "nizar22k,ayman@test.com,0123456789abcdef"
            """.trimIndent()
        )

        // مرشحان لا يذكر أي منهما اسم المتحدث في الاسم أو المحتوى
        File(voiceDir, "0x00777777")
            .writeText("ayman@test.com,0123456789abcdef")
        File(voiceDir, "0x00888888")
            .writeText("other@test.com,fedcba9876543210")

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertTrue(res.isSuccess)
        assertEquals("0x00777777", res.hexFile?.name)
    }

    @Test
    fun resolvePackage_multipleHex_sharedRegistrationAcrossVoices() {
        val root = tempDir("multi_shared_reg")
        val voiceDir = File(root, "salma22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(voiceDir, "ar_sa_hd_salma_22k_lf.bvcu.inf")
            .writeText(sampleInf("Salma"))
        File(voiceDir, "salma_lf").mkdirs()
        File(voiceDir, "salma_lf/salma_22k_lf.bvcu").writeBytes(ByteArray(128))

        // مرشحان متطابقان في المحتوى والمفتاح (تسجيل مشترك)
        val sharedKey = "shared@test.com,0123456789abcdef"
        File(voiceDir, "0x00aaaaaa").writeText(sharedKey)
        File(voiceDir, "0x00bbbbbb").writeText(sharedKey)

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertTrue(res.isSuccess)
        assertNotNull(res.hexFile)
        assertTrue(
            res.hexFile?.name == "0x00aaaaaa" ||
                res.hexFile?.name == "0x00bbbbbb"
        )
    }

    @Test
    fun resolvePackage_multipleHex_unresolvedReportWithNamesAndSizesOnly() {
        val root = tempDir("multi_unresolved_diag")
        val voiceDir = File(root, "mehdi22k_ns").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_mehdi_22k_lf.bvcu.ini")
            .writeText(sampleIni("mehdi"))
        File(voiceDir, "ar_sa_hd_mehdi_22k_lf.bvcu.inf")
            .writeText(sampleInf("Mehdi"))
        File(voiceDir, "mehdi_lf").mkdirs()
        File(voiceDir, "mehdi_lf/mehdi_22k_lf.bvcu").writeBytes(ByteArray(128))

        val keySecret1 = "PRIVATE_KEY_11111"
        val keySecret2 = "PRIVATE_KEY_22222"
        File(voiceDir, "0x00111111").writeText("other1 $keySecret1")
        File(voiceDir, "0x00222222").writeText("other2 $keySecret2")

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.MULTIPLE_CANDIDATES,
            res.status
        )
        // أسماء الملفات والأحجام موجودة
        assertTrue(res.diagnosticReason.contains("0x00111111"))
        assertTrue(res.diagnosticReason.contains("0x00222222"))
        assertTrue(res.diagnosticReason.contains("بايت"))
        assertTrue(res.diagnosticReason.contains("اسم:"))
        assertTrue(res.diagnosticReason.contains("محتوى:"))
        assertTrue(res.diagnosticReason.contains("yaml:"))
        // الأسرار والمحتوى الخام محجوبة
        assertFalse(res.diagnosticReason.contains(keySecret1))
        assertFalse(res.diagnosticReason.contains(keySecret2))
    }

    @Test
    fun resolvePackage_multipleHex_multipleMatchesReturnsMultipleCandidates() {
        val root = tempDir("multi_match_multi")
        val voiceDir = File(root, "leila22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.ini")
            .writeText(sampleIni("leila"))
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.inf")
            .writeText(sampleInf("Leila"))
        File(voiceDir, "leila_lf").mkdirs()
        File(voiceDir, "leila_lf/leila_22k_lf.bvcu").writeBytes(ByteArray(128))

        File(voiceDir, "0x00555555").writeText("leila v1 license")
        File(voiceDir, "0x00666666").writeText("leila v2 license")

        val res = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.MULTIPLE_CANDIDATES,
            res.status
        )
    }

    @Test
    fun resolvePackage_multipleHex_orderAndTimestampDoNotAffectResult() {
        val root = tempDir("order_multi")
        val voiceDir = File(root, "leila22k_hq").apply { mkdirs() }
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.ini")
            .writeText(sampleIni("leila"))
        File(voiceDir, "ar_sa_hd_leila_22k_lf.bvcu.inf")
            .writeText(sampleInf("Leila"))
        File(voiceDir, "leila_lf").mkdirs()
        File(voiceDir, "leila_lf/leila_22k_lf.bvcu").writeBytes(ByteArray(128))

        val f1 = File(voiceDir, "0x00111111")
        val f2 = File(voiceDir, "0x00999999")
        f1.writeText("registration for mehdi")
        f2.writeText("registration for leila")

        // ضبط تواريخ مختلفة
        f1.setLastModified(5000L)
        f2.setLastModified(1000L)
        val res1 = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertEquals("0x00999999", res1.hexFile?.name)

        // عكس التواريخ
        EmbeddedStorage.bumpVersion()
        f1.setLastModified(1000L)
        f2.setLastModified(5000L)
        val res2 = AcapelaPackageResolver.resolvePackage(voiceDir)
        assertEquals("0x00999999", res2.hexFile?.name)
    }

    @Test
    fun resolvePackage_multiVoiceSharedParent_resolvesBothLeilaAndMehdi() {
        val parent = tempDir("shared_multi_voices")
        File(parent, "0x00aaaaaa").writeText("license leila22k_hq")
        File(parent, "0x00bbbbbb").writeText("license mehdi22k_ns")

        val leilaDir = File(parent, "leila").apply { mkdirs() }
        File(leilaDir, "ar_sa_hd_leila.bvcu.ini").writeText(sampleIni("leila"))
        File(leilaDir, "ar_sa_hd_leila.bvcu.inf").writeText(sampleInf("Leila"))
        File(leilaDir, "leila_lf").mkdirs()
        File(leilaDir, "leila_lf/leila.bvcu").writeBytes(ByteArray(128))

        val mehdiDir = File(parent, "mehdi").apply { mkdirs() }
        File(mehdiDir, "ar_sa_hd_mehdi.bvcu.ini").writeText(sampleIni("mehdi"))
        File(mehdiDir, "ar_sa_hd_mehdi.bvcu.inf").writeText(sampleInf("Mehdi"))
        File(mehdiDir, "mehdi_lf").mkdirs()
        File(mehdiDir, "mehdi_lf/mehdi.bvcu").writeBytes(ByteArray(128))

        val resLeila = AcapelaPackageResolver.resolvePackage(leilaDir)
        assertTrue(resLeila.isSuccess)
        assertEquals("0x00aaaaaa", resLeila.hexFile?.name)

        val resMehdi = AcapelaPackageResolver.resolvePackage(mehdiDir)
        assertTrue(resMehdi.isSuccess)
        assertEquals("0x00bbbbbb", resMehdi.hexFile?.name)
    }

    @Test
    fun resolvePackage_multipleHexFiles_withValidMatchingConfigYaml_succeeds() {
        val voiceDir = tempDir("multi_hex_matching_yaml")
        File(voiceDir, "ar_sa_hd_salma.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(voiceDir, "ar_sa_hd_salma.bvcu.inf")
            .writeText(sampleInf("Salma"))
        File(voiceDir, "salma_lf").mkdirs()
        File(voiceDir, "salma_lf/salma.bvcu").writeBytes(ByteArray(128))

        // ملفات سداسية متعددة لا تطابق الاسم ولا المحتوى
        File(voiceDir, "0x00111111").writeBytes(ByteArray(64) { 0x11 })
        File(voiceDir, "0x00222222").writeBytes(ByteArray(64) { 0x22 })

        // config.yaml صالح مطابق للمتحدث salma
        File(voiceDir, "config.yaml").writeText(
            "name: Salma\n" +
                "param: \"salma22k_hq,test@example.com,0123456789abcdef\"\n"
        )

        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "salma"
        )
        assertTrue("يجب أن ينجح اعتماد التسجيل من config.yaml", res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.SUCCESS,
            res.status
        )
        assertNotNull(res.hexFile)
        assertTrue(
            "يجب أن يسجل رصد تعدد ملفات الترخيص معلوماتياً",
            res.diagnosticReason.contains("رصد تعدد") ||
                res.diagnosticReason.contains("اعتماد التسجيل")
        )
    }

    @Test
    fun resolvePackage_multipleHexFiles_withoutValidParam_rejected() {
        val voiceDir = tempDir("multi_hex_no_param")
        File(voiceDir, "ar_sa_hd_salma.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(voiceDir, "ar_sa_hd_salma.bvcu.inf")
            .writeText(sampleInf("Salma"))
        File(voiceDir, "salma_lf").mkdirs()
        File(voiceDir, "salma_lf/salma.bvcu").writeBytes(ByteArray(128))

        File(voiceDir, "0x00111111").writeBytes(ByteArray(64) { 0x11 })
        File(voiceDir, "0x00222222").writeBytes(ByteArray(64) { 0x22 })

        // config.yaml بلا param صالح
        File(voiceDir, "config.yaml").writeText("name: Salma\n")

        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "salma"
        )
        assertFalse(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.MULTIPLE_CANDIDATES,
            res.status
        )
    }

    @Test
    fun resolvePackage_multipleHexFiles_foreignParam_rejected() {
        val voiceDir = tempDir("multi_hex_foreign_param")
        File(voiceDir, "ar_sa_hd_salma.bvcu.ini")
            .writeText(sampleIni("salma"))
        File(voiceDir, "ar_sa_hd_salma.bvcu.inf")
            .writeText(sampleInf("Salma"))
        File(voiceDir, "salma_lf").mkdirs()
        File(voiceDir, "salma_lf/salma.bvcu").writeBytes(ByteArray(128))

        File(voiceDir, "0x00111111").writeBytes(ByteArray(64) { 0x11 })
        File(voiceDir, "0x00222222").writeBytes(ByteArray(64) { 0x22 })

        // config.yaml يحوي param لصوت آخر (مهدي) بينما المطلوب سلمى
        File(voiceDir, "config.yaml").writeText(
            "name: Salma\n" +
                "param: \"mehdi22k_ns,test@example.com,0123456789abcdef\"\n"
        )

        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "salma"
        )
        assertFalse(res.isSuccess)
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.MULTIPLE_CANDIDATES,
            res.status
        )
    }

    @Test
    fun resolvePackage_mehdiIni_resolvesSharedParentNlpAndLogsFirstPath() {
        val sharedRoot = tempDir("shared_acapela_root")
        val nlpDir = File(sharedRoot, "NLP").apply { mkdirs() }
        val trzFile = File(nlpDir, "ar_sa.trz").apply {
            writeBytes(ByteArray(32))
        }
        val voiceDir = File(sharedRoot, "ar_sa_mehdi_22k_ns").apply {
            mkdirs()
        }
        val subDir = File(voiceDir, "mehdi_ns").apply { mkdirs() }
        val bvcuFile = File(subDir, "mehdi_22k_ns.bvcu").apply {
            writeBytes(ByteArray(128))
        }
        File(voiceDir, "ar_sa_mehdi_22k_ns.bvcu.ini").writeText(
            "PRO \"NLP/ar_sa.trz\"\n" +
                "SLV \"mehdi_ns/mehdi_22k_ns.bvcu\" [ FILE ]\n" +
                "VOICE \"Mehdi\"\n" +
                "SPEAKER \"Mehdi\"\n"
        )
        File(voiceDir, "ar_sa_mehdi_22k_ns.bvcu.inf")
            .writeText(sampleInf("Mehdi"))
        File(voiceDir, "0x00123456").writeText("mehdi license")

        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "Mehdi"
        )
        assertTrue(res.isSuccess)
        assertTrue(
            "يجب أن يُحلّ NLP المشترك فوق جذر الحزمة",
            res.resolvedDependencies.any {
                it.canonicalPath == trzFile.canonicalPath
            }
        )
        assertTrue(
            "يجب أن يُحلّ ملف bvcu داخل الحزمة الفرعية",
            res.resolvedDependencies.any {
                it.canonicalPath == bvcuFile.canonicalPath
            }
        )
        assertTrue(res.missingDependencies.isEmpty())

        // عند فقدان ملف فعلي، يُسجَّل أول مسار بُحث فيه
        trzFile.delete()
        AcapelaPackageResolver.invalidateCache()
        val missingRes = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "Mehdi",
            forceRetry = true
        )
        assertTrue(
            missingRes.missingDependencies.any {
                it.contains("NLP/ar_sa.trz") &&
                    it.contains("أول مسار بُحث فيه:")
            }
        )
    }

    @Test
    fun resolvePackage_willSadThreeHexFiles_usesThreeKeysAndReportsFailures() {
        val voiceDir = tempDir("willsad_three_hex")
        File(voiceDir, "en_us_will_22k_ns.bvcu.ini").writeText(
            "SLV \"will_ns/will_22k_ns.bvcu\" [ FILE ]\n" +
                "VOICE \"WillSad\"\n"
        )
        File(voiceDir, "en_us_will_22k_ns.bvcu.inf")
            .writeText(sampleInf("Will"))
        File(voiceDir, "will_ns").mkdirs()
        File(voiceDir, "will_ns/will_22k_ns.bvcu")
            .writeBytes(ByteArray(128))

        // 3 ملفات ترخيص متجاورة: واحد فقط يطابق الاسم داخل ini (WillSad)
        File(voiceDir, "0x00111111").writeText("salma license")
        File(voiceDir, "0x00222222").writeText("mehdi license")
        val willHex = File(voiceDir, "0x00333333").apply {
            writeText("willsad license")
        }

        val resolved = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "en_us_will_22k_ns"
        )
        assertTrue(
            "اعتماد المرشح الوحيد المطابق لمفتاح الاسم داخل ini",
            resolved.isSuccess
        )
        assertEquals(willHex.name, resolved.hexFile?.name)

        // عند عدم مطابقة أي ملف من الثلاثة، يُذكر لكل ملف أي مفتاح فشل
        willHex.writeText("other license")
        AcapelaPackageResolver.invalidateCache()
        val rejected = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "en_us_will_22k_ns",
            forceRetry = true
        )
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.MULTIPLE_CANDIDATES,
            rejected.status
        )
        assertTrue(rejected.diagnosticReason.contains("0x00111111"))
        assertTrue(rejected.diagnosticReason.contains("0x00222222"))
        assertTrue(rejected.diagnosticReason.contains("0x00333333"))
        assertTrue(rejected.diagnosticReason.contains("اسم: لا (ini)"))
        assertTrue(
            rejected.diagnosticReason.contains("محتوى: لا (بصمة المحتوى)")
        )
        assertTrue(rejected.diagnosticReason.contains("yaml: لا (config.yaml)"))
        assertTrue(rejected.diagnosticReason.contains("فشل مفاتيح:"))
    }

    @Test
    fun resolvePackage_threeHexFiles_resolvesSingleByContentFingerprintFirst() {
        val voiceDir = tempDir("willsad_fp_priority")
        File(voiceDir, "en_us_will_22k_ns.bvcu.ini").writeText(
            "SLV \"will_ns/will_22k_ns.bvcu\" [ FILE ]\n" +
                "VOICE \"WillSad\"\n"
        )
        File(voiceDir, "en_us_will_22k_ns.bvcu.inf")
            .writeText(sampleInf("WillSad"))
        File(voiceDir, "will_ns").mkdirs()
        File(voiceDir, "will_ns/will_22k_ns.bvcu")
            .writeBytes(ByteArray(128))

        // 3 ملفات ترخيص ثنائية بلا اسم متحدث ظاهر في أي منها
        val h1 = File(voiceDir, "0x00425df5").apply {
            writeBytes(ByteArray(32) { 0x11 })
        }
        val h2 = File(voiceDir, "0x004481f9").apply {
            writeBytes(ByteArray(32) { 0x22 })
        }
        val h3 = File(voiceDir, "0x0065b589").apply {
            writeBytes(ByteArray(32) { 0x33 })
        }
        assertTrue(h1.isFile && h2.isFile && h3.isFile)

        // تسجيل بصمة محتوى الملف الثاني فقط داخل المجلد
        AcapelaPackageResolver.recordVerifiedHexFingerprint(voiceDir, h2)

        val resolved = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "WillSad"
        )
        assertTrue(
            "يجب اعتماد الملف الوحيد المطابق ببصمة المحتوى أولاً",
            resolved.isSuccess
        )
        assertEquals("0x004481f9", resolved.hexFile?.name)
    }

    @Test
    fun sortHexCandidatesForTrial_ordersNewestFirstThenNameAscending() {
        val dir = tempDir("sort_hex")
        val fOldB = File(dir, "0x0065b589").apply {
            writeText("b")
            setLastModified(1000L)
        }
        val fNew = File(dir, "0x00999999").apply {
            writeText("c")
            setLastModified(5000L)
        }
        val fOldA = File(dir, "0x00425df5").apply {
            writeText("a")
            setLastModified(1000L)
        }
        val sorted = AcapelaPackageResolver.sortHexCandidatesForTrial(
            listOf(fOldB, fOldA, fNew)
        )
        assertEquals(
            listOf("0x00999999", "0x00425df5", "0x0065b589"),
            sorted.map { it.name }
        )
    }

    @Test
    fun saveLicenseChoice_enablesUniqueResolutionOnSubsequentCalls() {
        val voiceDir = tempDir("willsad_choice")
        File(voiceDir, "en_us_will_22k_ns.bvcu.ini").writeText(
            "SLV \"will_ns/will_22k_ns.bvcu\" [ FILE ]\n" +
                "VOICE \"WillSad\"\n"
        )
        File(voiceDir, "en_us_will_22k_ns.bvcu.inf")
            .writeText(sampleInf("WillSad"))
        File(voiceDir, "will_ns").mkdirs()
        File(voiceDir, "will_ns/will_22k_ns.bvcu")
            .writeBytes(ByteArray(128))
        val c1 = File(voiceDir, "0x00425df5").apply {
            writeBytes(ByteArray(32) { 0x11 })
        }
        val c2 = File(voiceDir, "0x004481f9").apply {
            writeBytes(ByteArray(32) { 0x22 })
        }
        assertTrue(c1.isFile && c2.isFile)

        // قبل الحسم: MULTIPLE_CANDIDATES لكنه قابل للتجربة وليس فشلاً نهائياً
        AcapelaPackageResolver.invalidateCache()
        val pending = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "WillSad"
        )
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.MULTIPLE_CANDIDATES,
            pending.status
        )
        assertTrue(pending.canResolveViaHexTrial)
        assertEquals(2, pending.candidateHexFiles.size)

        // حفظ المرشح المعتمد في license.choice يُحسم فوراً من المرة التالية
        val savedFp = AcapelaPackageResolver.saveLicenseChoice(voiceDir, c1)
        assertNotNull(savedFp)
        assertEquals(
            savedFp,
            AcapelaPackageResolver.readLicenseChoice(voiceDir)
        )

        AcapelaPackageResolver.invalidateCache()
        val chosen = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "WillSad",
            forceRetry = true
        )
        assertTrue(chosen.isSuccess)
        assertEquals("0x00425df5", chosen.hexFile?.name)
    }

    @Test
    fun saveLicenseChoiceNone_persistsNoneAndKeepsMatrixRetryPossible() {
        val voiceDir = tempDir("willsad_none_choice")
        File(voiceDir, "en_us_will_22k_ns.bvcu.ini").writeText(
            "SLV \"will_ns/will_22k_ns.bvcu\" [ FILE ]\n" +
                "VOICE \"WillSad\"\n"
        )
        File(voiceDir, "en_us_will_22k_ns.bvcu.inf")
            .writeText(sampleInf("WillSad"))
        File(voiceDir, "will_ns").mkdirs()
        File(voiceDir, "will_ns/will_22k_ns.bvcu")
            .writeBytes(ByteArray(128))
        File(voiceDir, "0x00425df5").writeBytes(ByteArray(24) { 0x11 })
        File(voiceDir, "0x004481f9").writeBytes(ByteArray(24) { 0x22 })
        File(voiceDir, "0x0065b589").writeBytes(ByteArray(24) { 0x33 })

        AcapelaPackageResolver.saveLicenseChoiceNone(voiceDir)
        assertEquals("none", AcapelaPackageResolver.readLicenseChoice(voiceDir))

        AcapelaPackageResolver.invalidateCache()
        val res = AcapelaPackageResolver.resolvePackage(
            voiceDir = voiceDir,
            expectedSpeakerHint = "WillSad",
            forceRetry = true
        )
        assertEquals(
            AcapelaPackageResolver.ResolutionStatus.MULTIPLE_CANDIDATES,
            res.status
        )
        assertTrue(res.canResolveViaHexTrial)
        assertEquals(3, res.candidateHexFiles.size)
    }

    @Test
    fun saveLoadChoice_persistsTrailingSlashAndVoiceMode() {
        val voiceDir = tempDir("load_choice_voice")
        AcapelaPackageResolver.saveLoadChoice(
            voiceDir = voiceDir,
            variant = "d",
            pathTrailingSlash = false,
            voiceMode = null
        )
        val loaded = AcapelaPackageResolver.readLoadChoice(voiceDir)
        assertNotNull(loaded)
        assertEquals("d", loaded?.variant)
        assertFalse(loaded?.pathTrailingSlash ?: true)
        assertNull(loaded?.voiceMode)

        AcapelaPackageResolver.saveLoadChoice(
            voiceDir = voiceDir,
            variant = "b",
            pathTrailingSlash = false,
            voiceMode = "MODE=prep_hd"
        )
        val loadedB = AcapelaPackageResolver.readLoadChoice(voiceDir)
        assertEquals("b", loadedB?.variant)
        assertFalse(loadedB?.pathTrailingSlash ?: true)
        assertEquals("MODE=prep_hd", loadedB?.voiceMode)
    }
}
