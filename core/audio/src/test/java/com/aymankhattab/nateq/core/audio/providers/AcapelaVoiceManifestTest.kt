package com.aymankhattab.nateq.core.audio.providers

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

class AcapelaVoiceManifestTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseVoice_readsInfPropertiesCorrectly() {
        val voiceDir = tempFolder.newFolder("mehdi")
        val infFile = File(voiceDir, "mehdi.inf")
        infFile.writeText(
            """
            [Voice]
            Speaker=Mehdi
            IsoCode=ara
            SampleRate=22050
            """.trimIndent()
        )

        val voiceInfo = AcapelaVoiceManifest.parseVoice(voiceDir)
        assertEquals("Mehdi", voiceInfo.voiceName)
        assertEquals("ar", voiceInfo.locale.language)
        assertEquals(22050, voiceInfo.sampleRate)
        assertTrue(voiceInfo.displayName.contains("Mehdi"))
    }

    @Test
    fun isCompleteVoiceDir_requiresAuthenticCompatibleIni() {
        val emptyDir = tempFolder.newFolder("empty")
        assertFalse(AcapelaVoiceManifest.isCompleteVoiceDir(emptyDir))

        // تهيئة غير جوهرية لا تُعدّ أصيلة متوافقة.
        val configDir = tempFolder.newFolder("configOnly")
        File(configDir, "voice.ini").writeText("Speaker=Salma")
        assertFalse(AcapelaVoiceManifest.isCompleteVoiceDir(configDir))

        // بيانات بلا تهيئة أصلية متوافقة لا تكفي.
        val dataDir = tempFolder.newFolder("dataOnly")
        File(dataDir, "voice.dat").writeBytes(ByteArray(20_000))
        assertFalse(AcapelaVoiceManifest.isCompleteVoiceDir(dataDir))

        // تهيئة أصلية جوهرية متوافقة = صوت مكتمل.
        val authentic = tempFolder.newFolder("authentic")
        File(authentic, "salma.ini").writeText(
            "PRO \"NLP/ar_sa.oso\" [ PROSODY ]\n" +
                "SLV \"salma.bvcu\" [ FILE ]\n"
        )
        File(authentic, "salma.bvcu").writeBytes(ByteArray(20_000))
        File(authentic, "NLP").mkdirs()
        File(authentic, "NLP/ar_sa.oso").writeBytes(ByteArray(64))
        assertTrue(AcapelaVoiceManifest.isCompleteVoiceDir(authentic))
    }

    @Test
    fun listVoices_discoversNestedVoices() {
        val baseDir = tempFolder.newFolder("Acapela")
        val v1 = File(baseDir, "mehdi").apply { mkdirs() }
        File(v1, "mehdi.inf").writeText("Speaker=Mehdi\nIsoCode=ara")
        File(v1, "mehdi.ini").writeText(
            "PRO \"NLP/mehdi.oso\" [ PROSODY ]\n" +
                "SLV \"mehdi.bvcu\" [ FILE ]\n"
        )
        File(v1, "mehdi.dat").writeBytes(ByteArray(15_000))
        File(v1, "NLP").mkdirs()
        File(v1, "NLP/mehdi.oso").writeBytes(ByteArray(32))

        val v2 = File(baseDir, "salma").apply { mkdirs() }
        File(v2, "salma.inf").writeText("Speaker=Salma\nIsoCode=ara")
        File(v2, "salma.ini").writeText(
            "PRO \"NLP/salma.oso\" [ PROSODY ]\n" +
                "SLV \"salma.bvcu\" [ FILE ]\n"
        )
        File(v2, "salma.dat").writeBytes(ByteArray(15_000))
        File(v2, "NLP").mkdirs()
        File(v2, "NLP/salma.oso").writeBytes(ByteArray(32))

        val voices = AcapelaVoiceManifest.listVoices(baseDir)
        assertEquals(2, voices.size)
        assertTrue(voices.any { it.voiceName == "Mehdi" })
        assertTrue(voices.any { it.voiceName == "Salma" })
    }

    @Test
    fun cleanAcapelaSpeaker_normalizesRealWorldNames() {
        assertEquals(
            "Salma",
            AcapelaVoiceManifest.cleanAcapelaSpeaker(
                "ar_sa_salma_22k_ns.bvcu"
            )
        )
        assertEquals(
            "Salma",
            AcapelaVoiceManifest.cleanAcapelaSpeaker("Salma_HM")
        )
        assertEquals(
            "Mehdi",
            AcapelaVoiceManifest.cleanAcapelaSpeaker("ar_sa_mehdi_22k_ns")
        )
        assertEquals(
            "Leila",
            AcapelaVoiceManifest.cleanAcapelaSpeaker("acapela_leila")
        )
        assertEquals(
            "Salma",
            AcapelaVoiceManifest.cleanAcapelaSpeaker("Salma (العربية)")
        )
        assertEquals(
            "Salma",
            AcapelaVoiceManifest.cleanAcapelaSpeaker(
                "ar_sa_hd_salma_22k_lf.bvcu"
            )
        )
    }

    @Test
    fun pruneSyntheticConfigs_neverCreatesConfigFiles() {
        val baseDir = tempFolder.newFolder("voices_without_inf")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "ar_sa_salma_22k_ns.bvcu")
            .writeBytes(ByteArray(10_000))

        AcapelaVoiceManifest.pruneSyntheticConfigs(baseDir)

        // لا كتابة إطلاقاً: لا توليد تهيئة ولا تعديل مصدر.
        assertFalse(File(voiceFolder, "salma.inf").exists())
        assertFalse(File(voiceFolder, "salma.ini").exists())
        // بلا تهيئة أصلية متوافقة لا يُعدّ الصوت مكتملاً.
        assertEquals(0, AcapelaVoiceManifest.listVoices(baseDir).size)
    }

    @Test
    fun pruneSyntheticConfigs_neverRewritesRichInf() {
        val baseDir = tempFolder.newFolder("voices_unspaced_inf")
        val voiceFolder = File(baseDir, "mehdi").apply { mkdirs() }
        File(voiceFolder, "mehdi.bvcu").writeBytes(ByteArray(10_000))
        val inf = File(voiceFolder, "mehdi.inf")
        val original = "[Voice]\n" +
            "speaker=\"Mehdi\"\n" +
            "frequency=22050\n" +
            "FILE \"mehdi.bvcu\" [ RAM ]\n"
        inf.writeText(original)

        AcapelaVoiceManifest.pruneSyntheticConfigs(baseDir)

        assertEquals(original, inf.readText())
        assertFalse(File(voiceFolder, "mehdi.ini").exists())
    }

    @Test
    fun pruneSyntheticConfigs_keepsOnlyConfigWhenNoRichAlternative() {
        val baseDir = tempFolder.newFolder("voices_only_plain")
        val voiceFolder = File(baseDir, "nizar").apply { mkdirs() }
        val inf = File(voiceFolder, "nizar.inf")
        inf.writeText("[Voice]\nspeaker = \" Nizar\"\n")
        val ini = File(voiceFolder, "nizar.ini")
        ini.writeText("[Voice]\nspeaker = \" Nizar\"\n")

        AcapelaVoiceManifest.pruneSyntheticConfigs(baseDir)

        // بلا بديل غنيّ في المجلد نفسه لا يُحذف شيء.
        assertTrue(inf.exists())
        assertTrue(ini.exists())
    }

    @Test
    fun collectVoiceSearchPaths_findsNestedVoiceFoldersDirectly() {
        val baseDir = tempFolder.newFolder("search_bases")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "salma.inf").writeText(
            "[Voice]\nspeaker = \" Salma\"\n"
        )
        File(voiceFolder, "salma.ini").writeText(
            "[Voice]\nspeaker = \" Salma\"\n"
        )

        val paths = com.aymankhattab.nateq.core.audio.enginehost
            .AcapelaHostSession.collectVoiceSearchPaths(baseDir)

        assertEquals(1, paths.size)
        assertEquals(voiceFolder.absolutePath, paths[0])
    }

    @Test
    fun pruneSyntheticConfigs_keepsAllWhenAuthenticIniPresent() {
        val baseDir = tempFolder.newFolder("voices_with_stubs")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "salma.bvcu").writeBytes(ByteArray(10_000))
        val richBody = "[Voice]\n" +
            "speaker = \" Salma\"\n" +
            "frequency = 22050\n" +
            "FILE \"salma.bvcu\" [ RAM ]\n"
        val mainInf = File(voiceFolder, "salma.inf")
        mainInf.writeText(richBody)
        val mainIni = File(voiceFolder, "salma.ini")
        mainIni.writeText(richBody)

        val stubInf = File(voiceFolder, "salma_22k.inf")
        stubInf.writeText("[Voice]\nspeaker = \" Salma\"\n")
        val stubIni = File(voiceFolder, "salma_22k.ini")
        stubIni.writeText("[Voice]\nspeaker = \" Salma\"\n")

        AcapelaVoiceManifest.pruneSyntheticConfigs(baseDir)

        // وجود تهيئة أصلية يمنع أي حذف: لا يُخاطر بتهيئة الصوت الأصلية.
        assertTrue(mainInf.exists())
        assertTrue(mainIni.exists())
        assertTrue(stubInf.exists())
        assertTrue(stubIni.exists())
    }

    @Test
    fun pruneSyntheticConfigs_neverDeletesOrModifiesSource() {
        val baseDir = tempFolder.newFolder("voices_stubs_no_ini")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "salma.bvcu").writeBytes(ByteArray(10_000))
        val mainInf = File(voiceFolder, "salma.inf")
        val mainText = "[Voice]\nspeaker = \" Salma\"\n" +
            "FILE \"salma.bvcu\" [ RAM ]\n"
        mainInf.writeText(mainText)
        val stubInf = File(voiceFolder, "salma_22k.inf")
        val stubText = "[Voice]\nspeaker = \" Salma\"\n"
        stubInf.writeText(stubText)

        AcapelaVoiceManifest.pruneSyntheticConfigs(baseDir)

        // حياد تام: لا حذف ولا تعديل لمصدر الصوت.
        assertTrue(mainInf.exists())
        assertTrue(stubInf.exists())
        assertEquals(mainText, mainInf.readText())
        assertEquals(stubText, stubInf.readText())
    }

    @Test
    fun ensureVoiceConfigs_neverGeneratesIniWithoutInf() {
        val baseDir = tempFolder.newFolder("bvcu_only")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "ar_sa_hd_salma_22k_lf.bvcu")
            .writeBytes(ByteArray(10_000))
        File(voiceFolder, "ar_sa_hd_salma_22k_lf.dat")
            .writeBytes(ByteArray(10_000))

        AcapelaVoiceManifest.ensureVoiceConfigs(baseDir)

        // حياد تام: لا توليد ولا حشو ولا تعديل لأي ملف/مجلد.
        assertFalse(File(voiceFolder, "Salma.inf").exists())
        assertFalse(File(voiceFolder, "Salma.ini").exists())
        assertFalse(File(voiceFolder, "Salma.cfg").exists())
        assertFalse(File(voiceFolder, "userdicos").exists())
    }

    @Test
    fun ensureVoiceConfigs_neverModifiesExistingInf() {
        val baseDir = tempFolder.newFolder("rich_existing")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "salma.bvcu").writeBytes(ByteArray(10_000))
        val inf = File(voiceFolder, "salma.inf")
        val original = "[Voice]\n" +
            "speaker = \" Salma\"\n" +
            "frequency = 22050\n" +
            "PATH my_special_path\n" +
            "BNF \"salma.bnf\" [ RAM ]\n"
        inf.writeText(original)

        AcapelaVoiceManifest.ensureVoiceConfigs(baseDir)

        // حياد تام: لا حشو ولا تعديل لمحتوى المصدر.
        assertEquals(original, inf.readText())
    }

    @Test
    fun ensureVoiceConfigs_neverCopiesRegistrationKey() {
        val baseDir = tempFolder.newFolder("pack_root")
        File(baseDir, "0x1A2B3C4D").writeText("key")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "salma.inf").writeText(
            "[Voice]\nspeaker = \"Salma\"\nISOCode = \"ara-SAU\"\n"
        )

        AcapelaVoiceManifest.ensureVoiceConfigs(baseDir)

        // حياد تام: لا نسخ/تعديل للمصدر.
        assertFalse(File(voiceFolder, "0x1A2B3C4D").exists())
    }

    @Test
    fun ensureVoiceConfigs_neverGeneratesIniFromInfDirectives() {
        val baseDir = tempFolder.newFolder("ini_from_inf")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "salma.bvcu").writeBytes(ByteArray(10_000))
        File(voiceFolder, "salma.dat").writeBytes(ByteArray(10_000))
        File(voiceFolder, "salma_lf.bnf").writeBytes(ByteArray(10_000))
        File(voiceFolder, "salma.inf").writeText(
            "[Voice]\n" +
                "speaker = \"Salma\"\n" +
                "ISOCode = \"ara-SAU\"\n" +
                "freq = \"22050\"\n" +
                "FILEMAP = \"salma.bvcu\"\n" +
                "BNF \"salma_lf.bnf\" [ RAM ]\n"
        )

        AcapelaVoiceManifest.ensureVoiceConfigs(baseDir)

        // لا تُختلَق تهيئة ini من توجيهات .inf؛ التهيئة الأصلية مطلوبة.
        assertFalse(File(voiceFolder, "salma.ini").exists())
    }

    @Test
    fun ensureVoiceConfigs_neverGeneratesRamSuffixedIni() {
        val baseDir = tempFolder.newFolder("ini_line_shape")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "salma.inf").writeText(
            "[Voice]\nspeaker = \"Salma\"\n"
        )
        File(voiceFolder, "salma_lf.slv").writeBytes(ByteArray(2_000))
        File(voiceFolder, "salma.bvcu").writeBytes(ByteArray(10_000))

        AcapelaVoiceManifest.ensureVoiceConfigs(baseDir)

        // أي نموذج MODE/FILEMAP مولّد ممنوع حتى لو طابق الصيغة.
        assertFalse(File(voiceFolder, "salma.ini").exists())
    }

    @Test
    fun ensureVoiceConfigs_neverDerivesIniFromDataFiles() {
        val baseDir = tempFolder.newFolder("ini_from_files")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "salma.inf").writeText(
            "[Voice]\nspeaker = \"Salma\"\nISOCode = \"ara-SAU\"\n"
        )
        File(voiceFolder, "salma_lf.bvcu").writeBytes(ByteArray(10_000))
        val nested = File(voiceFolder, "salma_lf").apply { mkdirs() }
        File(nested, "salma_lf.sll").writeBytes(ByteArray(1_000))

        AcapelaVoiceManifest.ensureVoiceConfigs(baseDir)

        // لا تُستنتج مسارات NLP من أسماء الملفات وتُكتب في ini مولّد.
        assertFalse(File(voiceFolder, "salma.ini").exists())
        // الملف الأصلي يبقى في مساره النسبي دون حذف.
        assertTrue(File(nested, "salma_lf.sll").exists())
    }

    @Test
    fun ensureVoiceConfigs_leavesExistingIniUntouched() {
        val baseDir = tempFolder.newFolder("ini_existing")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "salma.bvcu").writeBytes(ByteArray(10_000))
        File(voiceFolder, "salma.inf").writeText(
            "[Voice]\nspeaker = \"Salma\"\n"
        )
        val original = "MODE=prep_hd\n" +
            "#1 FILEMAP \"salma.bvcu\" [ RAM ]\n"
        val ini = File(voiceFolder, "salma.ini")
        ini.writeText(original)

        AcapelaVoiceManifest.ensureVoiceConfigs(baseDir)

        assertEquals(original, ini.readText())
    }

    @Test
    fun ensureVoiceConfigs_skipsDirectivesPointingToMissingFiles() {
        val baseDir = tempFolder.newFolder("ini_missing_target")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "salma.inf").writeText(
            "[Voice]\n" +
                "speaker = \"Salma\"\n" +
                "FILEMAP \"ghost.bvcu\" [ RAM ]\n"
        )

        AcapelaVoiceManifest.ensureVoiceConfigs(baseDir)

        // لا ملف بيانات ولا توجيه صالح: لا تهيئة تُشير إلى العدم.
        assertFalse(File(voiceFolder, "salma.ini").exists())
    }

    @Test
    fun collectVoiceSearchPaths_discoversVoiceFoldersEvenWithoutExistingInf() {
        val baseDir = tempFolder.newFolder("no_prior_inf")
        val voiceFolder = File(baseDir, "salma").apply { mkdirs() }
        File(voiceFolder, "ar_sa_salma_22k_ns.bvcu")
            .writeBytes(ByteArray(10_000))

        val paths = com.aymankhattab.nateq.core.audio.enginehost
            .AcapelaHostSession.collectVoiceSearchPaths(baseDir)

        assertTrue(paths.contains(voiceFolder.absolutePath))
    }

    @Test
    fun acapelaParameters_rateAndPitchCalculations() {
        assertEquals(30, AcapelaParameters.sdkRate(10))
        assertEquals(100, AcapelaParameters.sdkRate(100))
        assertEquals(400, AcapelaParameters.sdkRate(500))

        assertEquals(70, AcapelaParameters.sdkPitch(50))
        assertEquals(100, AcapelaParameters.sdkPitch(100))
        assertEquals(130, AcapelaParameters.sdkPitch(150))

        assertEquals(100, AcapelaParameters.registeredPitch(100))
        assertEquals(40, AcapelaParameters.registeredPitch(70))
        assertEquals(160, AcapelaParameters.registeredPitch(130))

        val map = mutableMapOf<String, String>()
        val code = AcapelaParameters.applyRegistered(120, 100) { k, v ->
            map[k] = v
            0
        }
        assertEquals(0, code)
        assertEquals("120", map["rate"])
        assertEquals("100", map["pitch"])
        assertEquals("0", map["volume"])
    }

    @Test
    fun acapelaParameters_applyRegisteredContinuesOnError() {
        val map = mutableMapOf<String, String>()
        val code = AcapelaParameters.applyRegistered(120, 100) { k, v ->
            map[k] = v
            if (k == "pitch") -1 else 0
        }
        assertEquals(-1, code)
        assertEquals("120", map["rate"])
        assertEquals("100", map["pitch"])
        assertEquals("0", map["volume"])
    }

    @Test
    fun resolveRegistration_readsDirectRegistrationField() {
        val baseDir = tempFolder.newFolder("voice_json_test")
        val jsonFile = File(baseDir, "voice.json")
        jsonFile.writeText("{\"registration\": \"test-license-1234\"}")

        val reg = AcapelaVoiceManifest.resolveRegistration(baseDir)
        assertEquals("test-license-1234", reg)
    }

    @Test
    fun resolveRegistration_rejectsHexFileNameAsMetadata() {
        val baseDir = tempFolder.newFolder("hex_only")
        File(baseDir, "0x1A2B3C4D").writeText("??? !!! ***")

        // اسم الملف ليس بيانات تسجيل: تمريره للمحرك الممتد يُفسد بناؤه.
        assertEquals("", AcapelaVoiceManifest.resolveRegistration(baseDir))
    }

    @Test
    fun resolveRegistration_readsHexFileContentAsMetadata() {
        val baseDir = tempFolder.newFolder("hex_content_valid")
        File(baseDir, "0x00169729").writeText("valid-meta-string@123")

        val reg = AcapelaVoiceManifest.resolveRegistration(baseDir)
        assertEquals("valid-meta-string@123", reg)
    }

    @Test
    fun resolveRegistration_rejectsInvalidHexFileContent() {
        val dirInvalid = tempFolder.newFolder("hex_invalid")
        File(dirInvalid, "0x00112233").writeText("??? !!! ***")
        assertEquals("", AcapelaVoiceManifest.resolveRegistration(dirInvalid))

        val dirCommentsOnly = tempFolder.newFolder("hex_comments")
        File(dirCommentsOnly, "0x00223344").writeText(
            "# only comments\n# no tokens\n"
        )
        assertEquals(
            "",
            AcapelaVoiceManifest.resolveRegistration(dirCommentsOnly)
        )

        val dirHexContent = tempFolder.newFolder("hex_itself")
        File(dirHexContent, "0x00445566").writeText("0x00169729")
        val hexReg = AcapelaVoiceManifest
            .resolveRegistration(dirHexContent)
        assertEquals("", hexReg)

        val dirTooLong = tempFolder.newFolder("hex_too_long")
        File(dirTooLong, "0x00778899").writeText("a".repeat(300))
        assertEquals("", AcapelaVoiceManifest.resolveRegistration(dirTooLong))
    }

    @Test
    fun resolveRegistration_readsHexFileWithCommentsAndQuotes() {
        val baseDir = tempFolder.newFolder("hex_structured")
        File(baseDir, "0x00169729").writeText(
            "# Key file for Salma HD\n" +
                "registration: \"AR_SA_HD_KEY_9988\" # trailing comment\n"
        )
        val reg = AcapelaVoiceManifest.resolveRegistration(baseDir)
        assertEquals("AR_SA_HD_KEY_9988", reg)
    }

    @Test
    fun resolveRegistration_readsBareQuotedKeyWithComment() {
        val baseDir = tempFolder.newFolder("hex_bare_quoted")
        File(baseDir, "0x00169729").writeText(
            "\"bare_salma_meta_123\" # comment for key\n"
        )
        val reg = AcapelaVoiceManifest.resolveRegistration(baseDir)
        assertEquals("bare_salma_meta_123", reg)
    }

    @Test
    fun resolveRegistration_prefersRegistrationOrLicenseKey() {
        val baseDir = tempFolder.newFolder("hex_prefer_reg")
        File(baseDir, "0x00169729").writeText(
            "name = \"Salma\"\n" +
                "license = \"PREF_LIC_123\"\n" +
                "other = \"LONGER_NON_PREFERRED_TOKEN_456\"\n"
        )
        val reg = AcapelaVoiceManifest.resolveRegistration(baseDir)
        assertEquals("PREF_LIC_123", reg)
    }

    @Test
    fun resolveRegistration_picksLongestWhenNoKeyPreferred() {
        val baseDir = tempFolder.newFolder("hex_longest")
        File(baseDir, "0x00169729").writeText(
            "foo = \"short\"\n" +
                "bar = \"longest_token_value_789\"\n"
        )
        val reg = AcapelaVoiceManifest.resolveRegistration(baseDir)
        assertEquals("longest_token_value_789", reg)
    }

    @Test
    fun maskFileShape_replacesLettersAndDigits() {
        val shape = AcapelaVoiceManifest.maskFileShape(
            "# Comment\nreg: \"KEY_123\" # info"
        )
        assertEquals("# aaaaaaa⏎aaa: \"aaa_999\" # aaaa", shape)
    }

    @Test
    fun resolveRegistration_readsYamlRegistration() {
        val baseDir = tempFolder.newFolder("yaml_valid")
        File(baseDir, "config.yaml").writeText(
            "name: Salma\nregistration: \"yaml-meta-token_456\"\n"
        )
        val reg = AcapelaVoiceManifest.resolveRegistration(baseDir)
        assertEquals("yaml-meta-token_456", reg)

        val enginesDir = tempFolder.newFolder("yaml_engines")
        File(enginesDir, "engines.yaml").writeText(
            "registration: engines_meta_789\n"
        )
        val regEngines = AcapelaVoiceManifest.resolveRegistration(enginesDir)
        assertEquals("engines_meta_789", regEngines)
    }

    @Test
    fun resolveRegistration_rejectsInvalidYamlRegistration() {
        val baseDir = tempFolder.newFolder("yaml_invalid")
        File(baseDir, "config.yaml").writeText(
            "registration: \"invalid spaces token\"\n"
        )
        assertEquals("", AcapelaVoiceManifest.resolveRegistration(baseDir))
    }

    @Test
    fun resolveRegistration_readsParamFromConfigYaml() {
        val baseDir = tempFolder.newFolder("yaml_param")
        File(baseDir, "config.yaml").writeText(
            "speaker:\n  param: \"salma22k_hq," +
                "test@example.com,0123456789abcdef\"\n"
        )
        val reg = AcapelaVoiceManifest.resolveRegistration(baseDir)
        assertEquals("test@example.com0123456789abcdef", reg)
    }

    @Test
    fun resolveRegistration_findsConfigYamlInAcapelaRootOnly() {
        val root = tempFolder.newFolder("Acapela")
        val voiceDir = File(root, "voice/acapela/salma22k_hq").apply {
            mkdirs()
        }
        File(root, "config.yaml").writeText(
            "param: \"salma22k_hq,user@domain.com,fedcba9876543210\"\n"
        )

        val reg = AcapelaVoiceManifest.resolveRegistration(voiceDir)

        assertEquals("user@domain.comfedcba9876543210", reg)
        assertTrue(AcapelaVoiceManifest.isRegistrationMetadata(reg))
    }

    @Test
    fun resolveRegistration_prefersConfigYamlOverHexFile() {
        val baseDir = tempFolder.newFolder("yaml_over_hex")
        File(baseDir, "config.yaml").writeText(
            "param: \"salma22k_hq,user@domain.com,fedcba9876543210\"\n"
        )
        File(baseDir, "0x00169729").writeText(
            "reg: \"hex_token_123456789_meta\"\n"
        )
        val reg = AcapelaVoiceManifest.resolveRegistration(baseDir)
        assertEquals("user@domain.comfedcba9876543210", reg)
    }

    @Test
    fun findConfigYamlWithParam_findsFileInSubdirectory() {
        val root = tempFolder.newFolder("Acapela_sub_test")
        val voiceDir = File(root, "acapela_ara-SAU-Salma").apply { mkdirs() }
        File(voiceDir, "config.yaml").writeText(
            "speaker:\n  param: aljl0123456789d1b7\n"
        )
        val queryDir = File(root, "Salma").apply { mkdirs() }
        val found = AcapelaVoiceManifest.findConfigYamlWithParam(queryDir)
        assertNotNull(found)
        assertEquals("acapela_ara-SAU-Salma", found?.first?.parentFile?.name)
        assertEquals("aljl0123456789d1b7", found?.second)
    }

    @Test
    fun extractRegistrationFromParam_detectsAljlD1b7() {
        val standalone = AcapelaVoiceManifest.extractRegistrationFromParam(
            "\"aljl1122334455d1b7\""
        )
        assertEquals("aljl1122334455d1b7", standalone)

        val csv = AcapelaVoiceManifest.extractRegistrationFromParam(
            "salma22k_hq, user@test.com, aljl9988776655d1b7"
        )
        assertEquals("user@test.comaljl9988776655d1b7", csv)
    }

    @Test
    fun resolveRegistration_resolvesAljlD1b7FromSubdirectory() {
        val root = tempFolder.newFolder("Acapela_reg_sub")
        val voiceDir = File(root, "acapela_ara-SAU-Salma").apply { mkdirs() }
        File(voiceDir, "config.yaml").writeText(
            "speaker:\n  param: aljl_target_code_d1b7\n"
        )
        val queryDir = File(root, "Salma").apply { mkdirs() }
        val reg = AcapelaVoiceManifest.resolveRegistration(queryDir)
        assertEquals("aljl_target_code_d1b7", reg)
    }

    @Test
    fun parseVoice_keepsCountryFromIsoCode() {
        val voiceDir = tempFolder.newFolder("iso3_country")
        File(voiceDir, "mehdi.inf").writeText(
            "[Voice]\n" +
                "speaker = \"Mehdi\"\n" +
                "ISOCode = \"ara-SAU\"\n"
        )

        val info = AcapelaVoiceManifest.parseVoice(voiceDir)
        assertEquals(
            Locale.Builder().setLanguage("ar").setRegion("SA").build(),
            info.locale
        )
    }

    @Test
    fun parseVoice_mapsKhzFreqToRealSampleRate() {
        val voiceDir = tempFolder.newFolder("khz_22")
        File(voiceDir, "mehdi.inf").writeText(
            "[Voice]\n" +
                "speaker = \"Mehdi\"\n" +
                "ISOCode = \"ara-SAU\"\n" +
                "freq = \"22.0\"\n"
        )
        assertEquals(
            22050,
            AcapelaVoiceManifest.parseVoice(voiceDir).sampleRate
        )

        val second = tempFolder.newFolder("khz_11")
        File(second, "salma.inf").writeText(
            "[Voice]\n" +
                "speaker = \"Salma\"\n" +
                "ISOCode = \"ara-SAU\"\n" +
                "freq = \"11.0\"\n"
        )
        assertEquals(
            11025,
            AcapelaVoiceManifest.parseVoice(second).sampleRate
        )
    }

    /**
     * حارس التخزين المؤقت: النداء الثاني لا يعيد قراءة القرص.
     *
     * حذف ملف الصوت بين النداءين دليلٌ قاطع: لو أُعيد التعداد لعادت
     * القائمة فارغة، وبقاؤها صوتاً واحداً يثبت أنها لقطة مخزَّنة.
     * وبعد انتهاء المدة يعود التعداد للقرص فتصير فارغة فعلاً.
     */
    @Test
    fun readVoicesCached_reusesSnapshotWithoutReadingDiskAgain() = runTest {
        EmbeddedStorage.resetBumpTimeForTest(1_000L)
        AcapelaVoiceManifest.invalidateVoicesCache()
        val baseDir = tempFolder.newFolder("cache_hit")
        File(baseDir, "salma.inf").writeText(
            "[Voice]\nspeaker = \"Salma\"\nISOCode = \"ara-SAU\"\n"
        )
        File(baseDir, "salma.ini").writeText(
            "PRO \"NLP/ar_sa.oso\" [ PROSODY ]\n" +
                "SLV \"salma.bvcu\" [ FILE ]\n"
        )
        File(baseDir, "NLP").mkdirs()
        File(baseDir, "NLP/ar_sa.oso").writeBytes(ByteArray(16))
        File(baseDir, "salma.bvcu").writeBytes(ByteArray(16))

        var clock = 0L
        val first = AcapelaVoiceManifest.readVoicesCached(
            baseDir, 30_000L
        ) { clock }
        assertEquals(1, first.size)

        // حذف تهيئة أصلية جوهرية يُبطل الاكتمال عند القراءة الطازجة.
        assertTrue(File(baseDir, "salma.ini").delete())

        val second = AcapelaVoiceManifest.readVoicesCached(
            baseDir, 30_000L
        ) { clock }
        assertEquals(1, second.size)

        clock = 30_001L
        val expired = AcapelaVoiceManifest.readVoicesCached(
            baseDir, 30_000L
        ) { clock }
        assertTrue(expired.isEmpty())
    }

    /** رفع بصمة التخزين (استيراد/تنزيل/حذف) يُبطل اللقطة فوراً. */
    @Test
    fun readVoicesCached_invalidatesWhenStorageBumps() = runTest {
        EmbeddedStorage.resetBumpTimeForTest(5_000L)
        AcapelaVoiceManifest.invalidateVoicesCache()
        val baseDir = tempFolder.newFolder("cache_bump")
        File(baseDir, "salma.inf").writeText("[Voice]\nspeaker = \"Salma\"\n")
        File(baseDir, "salma.ini").writeText(
            "PRO \"NLP/ar_sa.oso\" [ PROSODY ]\n" +
                "SLV \"salma.bvcu\" [ FILE ]\n"
        )
        File(baseDir, "NLP").mkdirs()
        File(baseDir, "NLP/ar_sa.oso").writeBytes(ByteArray(16))
        File(baseDir, "salma.bvcu").writeBytes(ByteArray(16))

        val clock = { 0L }
        val cached = AcapelaVoiceManifest.readVoicesCached(
            baseDir, 30_000L, clock
        )
        assertEquals(1, cached.size)

        assertTrue(File(baseDir, "salma.ini").delete())
        EmbeddedStorage.resetBumpTimeForTest(6_000L)

        val afterBump = AcapelaVoiceManifest.readVoicesCached(
            baseDir, 30_000L, clock
        )
        assertTrue(afterBump.isEmpty())
    }

    /** الإبطال الصريح يكسر اللقطة حتى لو بقيت البصمة والمدة صالحتين. */
    @Test
    fun invalidateVoicesCache_forcesFreshReadAfterFileChanges() = runTest {
        EmbeddedStorage.resetBumpTimeForTest(7_000L)
        AcapelaVoiceManifest.invalidateVoicesCache()
        val baseDir = tempFolder.newFolder("cache_invalidate")
        File(baseDir, "salma.inf").writeText("[Voice]\nspeaker = \"Salma\"\n")
        File(baseDir, "salma.ini").writeText(
            "PRO \"NLP/ar_sa.oso\" [ PROSODY ]\n" +
                "SLV \"salma.bvcu\" [ FILE ]\n"
        )
        File(baseDir, "NLP").mkdirs()
        File(baseDir, "NLP/ar_sa.oso").writeBytes(ByteArray(16))
        File(baseDir, "salma.bvcu").writeBytes(ByteArray(16))

        val clock = { 0L }
        assertEquals(
            1,
            AcapelaVoiceManifest.readVoicesCached(
                baseDir, 30_000L, clock
            ).size
        )

        assertTrue(File(baseDir, "salma.ini").delete())
        AcapelaVoiceManifest.invalidateVoicesCache()

        assertTrue(
            AcapelaVoiceManifest.readVoicesCached(
                baseDir, 30_000L, clock
            ).isEmpty()
        )
    }

    /**
     * لقطة الخيط الرئيسي: طزاجة صحيحة، وآخر تعداد معروف يبقى معروضاً
     * بعد رفع البصمة حتى يكتمل التحديث الخلفي (لا يعود الملخص صفراً).
     */
    @Test
    fun voicesSnapshot_freshOnlyWithinTtlAndBump() = runTest {
        EmbeddedStorage.resetBumpTimeForTest(9_000L)
        AcapelaVoiceManifest.invalidateVoicesCache()
        val baseDir = tempFolder.newFolder("snapshot")
        File(baseDir, "salma.inf")
            .writeText("[Voice]\nspeaker = \"Salma\"\n")
        File(baseDir, "salma.ini").writeText(
            "PRO \"NLP/ar_sa.oso\" [ PROSODY ]\n" +
                "SLV \"salma.bvcu\" [ FILE ]\n"
        )
        File(baseDir, "NLP").mkdirs()
        File(baseDir, "NLP/ar_sa.oso").writeBytes(ByteArray(16))
        File(baseDir, "salma.bvcu").writeBytes(ByteArray(16))

        var clock = 1_000L
        assertFalse(
            AcapelaVoiceManifest.readVoicesSnapshot(baseDir) { clock }.fresh
        )

        AcapelaVoiceManifest.readVoicesCached(baseDir, 30_000L) { clock }
        val fresh = AcapelaVoiceManifest.readVoicesSnapshot(baseDir) { clock }
        assertTrue(fresh.fresh)
        assertEquals(1, fresh.voices.size)

        clock = 31_001L
        assertFalse(
            AcapelaVoiceManifest.readVoicesSnapshot(baseDir) { clock }.fresh
        )

        EmbeddedStorage.resetBumpTimeForTest(10_000L)
        clock = 1_500L
        val bumped = AcapelaVoiceManifest.readVoicesSnapshot(baseDir) { clock }
        assertFalse(bumped.fresh)
        assertEquals(1, bumped.voices.size)
    }

    @Test
    fun classifyParamPart_correctlyClassifiesParts() {
        assertEquals(
            "بريد",
            AcapelaVoiceManifest.classifyParamPart("user@example.com")
        )
        assertEquals(
            "كود 16 خانة",
            AcapelaVoiceManifest.classifyParamPart("0123456789abcdef")
        )
        assertEquals(
            "كود صوت",
            AcapelaVoiceManifest.classifyParamPart("salma22k_hq")
        )
    }

    @Test
    fun ensureIniFor_neverGeneratesModeOrNumberedDirectives() {
        val dir = tempFolder.newFolder("ini_test")
        val inf = File(dir, "voice.inf").apply {
            writeText("speaker = \"Salma\"\nISOCode = \"ara-SAU\"\n")
        }
        File(dir, "voice.bvcu").writeBytes(ByteArray(10_000))
        AcapelaVoiceManifest.ensureIniFor(inf)
        // بوابة التوافق لا تكتب أي ملف: التهيئة الأصلية فقط هي المصدر.
        assertFalse(File(dir, "voice.ini").exists())
    }

    @Test
    fun ensureIniFor_neverRewritesExistingIni() {
        val dir = tempFolder.newFolder("ini_regen_test")
        val inf = File(dir, "voice.inf").apply {
            writeText("speaker = \"Salma\"\nISOCode = \"ara-SAU\"\n")
        }
        File(dir, "voice.bvcu").writeBytes(ByteArray(10_000))
        val original = "FILEMAP \"voice.bvcu\" [ RAM ]\n"
        val ini = File(dir, "voice.ini").apply {
            writeText(original)
        }
        AcapelaVoiceManifest.ensureIniFor(inf)
        // حتى ini ناقص/مصنّع لا يُعاد كتابته بالحشو.
        assertEquals(original, ini.readText())
    }

    @Test
    fun extractRegistrationFromParam_concatenatesEmailAndHexCode() {
        val param = "salma22k_hq,test@example.com,0123456789abcdef"
        val reg = AcapelaVoiceManifest.extractRegistrationFromParam(param)
        assertEquals("test@example.com0123456789abcdef", reg)
    }

    @Test
    fun parseConfigFile_requires22050AndNonZeroHexFile() {
        val dir = tempFolder.newFolder("voice_req_test")
        File(dir, "config.yaml").writeText(
            "param: salma22k_hq,test@example.com,0123456789abcdef\n"
        )
        val hex = File(dir, "0x00169729").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val inf22k = File(dir, "salma22k.inf").apply {
            writeText("speaker = \"salma\"\nfreq = \"22050\"\n")
        }
        val info22k = AcapelaVoiceManifest.parseConfigFile(inf22k)
        assertEquals(
            "test@example.com0123456789abcdef",
            info22k.registration
        )

        // معدل عينات غير 22050 يُرفض تسجيله
        val inf16k = File(dir, "salma16k.inf").apply {
            writeText("speaker = \"salma\"\nfreq = \"16000\"\n")
        }
        val info16k = AcapelaVoiceManifest.parseConfigFile(inf16k)
        assertEquals("", info16k.registration)

        // ملف 0x... بحجم 0 يُرفض تسجيله
        hex.writeBytes(ByteArray(0))
        val infoZeroHex = AcapelaVoiceManifest.parseConfigFile(inf22k)
        assertEquals("", infoZeroHex.registration)
    }


    @Test
    fun hdInfWithDataAndConfigYamlParam_isAcceptedWithoutIni() {
        val baseDir = tempFolder.newFolder("AcapelaHd")
        val voiceDir = File(baseDir, "mariam").apply { mkdirs() }
        // حزمة HD ممتدة: .inf + بيانات + config.yaml(param) بلا .ini
        File(voiceDir, "mariam.inf").writeText(
            "[Voice]\n" +
                "Speaker=Mariam\n" +
                "IsoCode=ara\n" +
                "SampleRate=22050\n"
        )
        File(voiceDir, "mariam.bvcu").writeBytes(ByteArray(20_000))
        File(voiceDir, "config.yaml").writeText(
            "param: \"voicecode,user@example.com,0011223344556677\"\n"
        )

        assertTrue(
            "حزمة HD الممتدة يجب أن تُقبل كمكتملة",
            AcapelaVoiceManifest.isCompleteVoiceDir(voiceDir)
        )
        val complete = AcapelaVoiceManifest.completeVoiceDirs(baseDir)
        assertEquals(1, complete.size)
        assertEquals(voiceDir.canonicalPath, complete[0].canonicalPath)

        val voices = AcapelaVoiceManifest.listVoices(baseDir)
        assertEquals(1, voices.size)
        assertTrue(
            voices.first().voiceName.contains("Mariam", true) ||
                voices.first().id.contains("mariam", true)
        )
    }

    @Test
    fun classicIniStrictness_stillRequiredForClassicPackage() {
        val dir = tempFolder.newFolder("classic_no_ini")
        File(dir, "voice.inf").writeText("Speaker=Salma\nIsoCode=ara\n")
        File(dir, "voice.dat").writeBytes(ByteArray(20_000))
        // بلا config.yaml(param) وبلا .ini أصلي => غير مكتمل
        assertFalse(AcapelaVoiceManifest.isCompleteVoiceDir(dir))
    }

    @Test
    fun multiTtsPackageInVoiceAcapelaMehdi_withConfigInVoice_isDiscovered() {
        val baseDir = tempFolder.newFolder("AcapelaMulti")
        val voiceDir = File(baseDir, "voice").apply { mkdirs() }
        val acapelaSub = File(voiceDir, "acapela").apply { mkdirs() }
        val mehdiDir = File(acapelaSub, "Mehdi").apply { mkdirs() }

        File(mehdiDir, "Mehdi.inf").writeText(
            "[Voice]\nSpeaker=Mehdi\nIsoCode=ara\nSampleRate=22050\n"
        )
        File(mehdiDir, "mehdi.dat").writeBytes(ByteArray(20_000))
        File(voiceDir, "config.yaml").writeText(
            "param: \"Mehdi,user@example.com,0011223344556677\"\n"
        )

        AcapelaVoiceManifest.invalidateVoicesCache()
        val complete = AcapelaVoiceManifest.completeVoiceDirs(baseDir)
        assertEquals(1, complete.size)
        assertEquals(mehdiDir.canonicalPath, complete[0].canonicalPath)

        val voices = AcapelaVoiceManifest.listVoices(baseDir)
        assertEquals(1, voices.size)
        assertEquals("Mehdi", voices.first().id)
        assertEquals("Mehdi", voices.first().voiceName)
    }

    @Test
    fun packageWithFilesDirectlyInVoice_isDiscovered() {
        val baseDir = tempFolder.newFolder("AcapelaDirectVoice")
        val voiceDir = File(baseDir, "voice").apply { mkdirs() }

        File(voiceDir, "Mehdi.inf").writeText(
            "[Voice]\nSpeaker=Mehdi\nIsoCode=ara\nSampleRate=22050\n"
        )
        File(voiceDir, "mehdi.bvcu").writeBytes(ByteArray(20_000))
        File(voiceDir, "config.yaml").writeText(
            "param: \"Mehdi,user@example.com,0011223344556677\"\n"
        )

        AcapelaVoiceManifest.invalidateVoicesCache()
        val complete = AcapelaVoiceManifest.completeVoiceDirs(baseDir)
        assertEquals(1, complete.size)
        assertEquals(voiceDir.canonicalPath, complete[0].canonicalPath)

        val voices = AcapelaVoiceManifest.listVoices(baseDir)
        assertEquals(1, voices.size)
        assertEquals("Mehdi", voices.first().id)
    }

    @Test
    fun hiddenFolderAndUserdicos_areIgnored() {
        val baseDir = tempFolder.newFolder("AcapelaIgnored")
        val tmpDir = File(baseDir, ".tmp_mehdi").apply { mkdirs() }
        val userdicosDir = File(baseDir, "userdicos").apply { mkdirs() }
        val subHidden = File(tmpDir, "voice").apply { mkdirs() }

        assertTrue(AcapelaVoiceManifest.isIgnoredOrNonVoiceDirectory(tmpDir))
        assertTrue(
            AcapelaVoiceManifest.isIgnoredOrNonVoiceDirectory(userdicosDir)
        )
        assertTrue(
            AcapelaVoiceManifest.isIgnoredOrNonVoiceDirectory(subHidden)
        )

        val normalVoice = File(baseDir, "voice").apply { mkdirs() }
        val normalFiles = File(baseDir, "files").apply { mkdirs() }
        assertFalse(
            AcapelaVoiceManifest.isIgnoredOrNonVoiceDirectory(normalVoice)
        )
        assertFalse(
            AcapelaVoiceManifest.isIgnoredOrNonVoiceDirectory(normalFiles)
        )
    }

    @Test
    fun identicalVoiceInTwoPaths_isDeduplicated() {
        val baseDir = tempFolder.newFolder("AcapelaDedup")
        val v1 = File(baseDir, "voice/acapela/Mehdi").apply { mkdirs() }
        val v2 = File(baseDir, "voice/backup/Mehdi").apply { mkdirs() }

        listOf(v1, v2).forEach { d ->
            File(d, "Mehdi.inf").writeText(
                "[Voice]\nSpeaker=Mehdi\nIsoCode=ara\nSampleRate=22050\n"
            )
            File(d, "mehdi.dat").writeBytes(ByteArray(20_000))
            File(d, "config.yaml").writeText(
                "param: \"Mehdi,user@example.com,0011223344556677\"\n"
            )
        }

        AcapelaVoiceManifest.invalidateVoicesCache()
        val voices = AcapelaVoiceManifest.listVoices(baseDir)
        assertEquals(1, voices.size)
        assertEquals("Mehdi", voices.first().id)
    }

    @Test
    fun compareVoiceFilesWithManifest_reportsMissingFilesByName() {
        val voiceDir = tempFolder.newFolder("SalmaComparison")
        File(voiceDir, "Salma.inf").writeText("[Voice]\nSpeaker=Salma\n")
        File(voiceDir, "salma.bvcu").writeBytes(ByteArray(100))
        File(voiceDir, "config.yaml").writeText(
            "param: Salma,a@b.com,1122334455667788\n"
        )

        val comp = AcapelaVoiceManifest.compareVoiceFilesWithManifest(
            voiceDir = voiceDir,
            speakerHint = "salma"
        )
        assertEquals(3, comp.presentCount)
        assertEquals(50, comp.expectedCount)
        assertTrue(comp.missingFiles.isNotEmpty())
        assertTrue(
            "يجب أن يظهر ملف roots.dico بالاسم",
            comp.missingFiles.contains("roots.dico")
        )
        assertTrue(
            "يجب أن يظهر ملف pos.dico بالاسم",
            comp.missingFiles.contains("pos.dico")
        )
        assertTrue(
            "يجب أن يظهر ملف engines.yaml بالاسم",
            comp.missingFiles.contains("engines.yaml")
        )
        assertTrue(
            comp.presentFiles.any {
                it.first == "Salma.inf" && it.second > 0L
            }
        )
    }
}
