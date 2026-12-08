package com.aymankhattab.nateq.core.audio.engine

import android.content.Context
import android.util.Log
import com.aymankhattab.nateq.core.audio.announcement.EventVoiceTrace
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.providers.AcapelaEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceManifest
import com.aymankhattab.nateq.core.audio.providers.EmbeddedStorage
import com.aymankhattab.nateq.core.audio.providers.EnginePicker
import com.aymankhattab.nateq.core.audio.providers.MicrosoftDownloader
import com.aymankhattab.nateq.core.audio.providers.MicrosoftEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.MicrosoftModelCatalog
import com.aymankhattab.nateq.core.audio.providers.MicrosoftVoiceManifest
import com.aymankhattab.nateq.core.audio.providers.AcapelaModuleProvider
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleProvider
import com.aymankhattab.nateq.core.audio.providers.SystemVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerInstallationCache
import com.aymankhattab.nateq.core.audio.providers.canonicalVocalizerVoiceName
import com.aymankhattab.nateq.core.common.VisibleEngines
import com.aymankhattab.nateq.core.common.VisibleLanguages
import com.aymankhattab.nateq.core.data.EffectiveVoice
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.util.LanguageCode
import com.aymankhattab.nateq.util.VoiceIdContract
import kotlinx.coroutines.runBlocking
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * نتيجة حسم صوت المقطع (محرك وصوت ومصدر) موحدة للمعاينة والقراءة الحية.
 */
data class ResolvedSegmentVoice(
    val engine: String?,
    val voiceName: String?,
    val source: String
)

/**
 * نتيجة حل الصوت مع تحديد مصدر القرار (الأمر 5).
 */
data class ResolvedVoice(
    val voiceId: String?,
    val source: String
)

/**
 * سياسة حل الأصوات الموحدة (الأمر 5):
 * تضمن عدم طغيان صوت التطبيق المخصص أو جهة الاتصال على فئة الأرقام أو الإيموجي.
 */
object VoiceResolutionPolicy {

    const val SOURCE_CONTACT = "contact"
    const val SOURCE_APP = "app"
    const val SOURCE_CATEGORY_NUMBER = "category_number"
    const val SOURCE_CATEGORY_NUMBER_PARAMS = "category_number_params"
    const val SOURCE_CATEGORY_EMOJI = "category_emoji"
    const val SOURCE_CATEGORY_DIALOGUE = "category_dialogue"
    const val SOURCE_CATEGORY_NARRATION = "category_narration"
    const val SOURCE_CATEGORY = "category"
    const val SOURCE_LANGUAGE_DEFAULT = "language_default"
    const val SOURCE_EMERGENCY = "emergency"

    /**
     * استخراج كود لغة معرّف الصوت لتحديد ما إذا كان متطابقاً مع لغة المقطع.
     */
    fun languageOfVoiceId(voiceId: String?): String? {
        if (voiceId.isNullOrBlank()) return null
        val lower = voiceId.lowercase()
        if (lower.startsWith("ar-") || lower.startsWith("ar_") ||
            lower.startsWith("ara-") || lower.startsWith("ara_") ||
            lower == "ar" || lower == "ara" || lower.contains(":ar-") ||
            lower.contains(":ar_") || lower.contains(":ara") ||
            lower.contains("arabic")
        ) {
            return LanguageCode.AR.tag
        }
        if (lower.startsWith("en-") || lower.startsWith("en_") ||
            lower.startsWith("eng-") || lower.startsWith("eng_") ||
            lower == "en" || lower == "eng" || lower.contains(":en-") ||
            lower.contains(":en_") || lower.contains(":eng") ||
            lower.contains("english")
        ) {
            return LanguageCode.EN.tag
        }
        if (lower.contains("laila") || lower.contains("leila") ||
            lower.contains("maged") || lower.contains("majed") ||
            lower.contains("tarik") || lower.contains("tariq") ||
            lower.contains("mariam") || lower.contains("maryam")
        ) {
            return LanguageCode.AR.tag
        }
        if (lower.contains("samantha") || lower.contains("ava") ||
            lower.contains("tom") || lower.contains("serena") ||
            lower.contains("daniel") || lower.contains("oliver")
        ) {
            return LanguageCode.EN.tag
        }
        return null
    }

    /**
     * هل تطابق لغة صوت الفئة لغة المقطع المطلوب؟
     */
    fun isVoiceLanguageMatch(voiceId: String?, languageTag: String): Boolean {
        if (voiceId.isNullOrBlank()) return true
        val voiceLang = languageOfVoiceId(voiceId) ?: return true
        val segCanonical = when {
            LanguageCode.isArabic(languageTag) -> LanguageCode.AR.tag
            LanguageCode.isEnglish(languageTag) -> LanguageCode.EN.tag
            else -> languageTag.substringBefore('-').substringBefore('_')
                .trim().lowercase()
        }
        return voiceLang.equals(segCanonical, ignoreCase = true)
    }

    /**
     * هل ينتمي معرّف الصوت إلى المحرك المعين؟
     */
    fun isVoiceBelongingToEngine(
        engine: String?,
        voiceId: String?,
        knownVoices: List<String>? = null
    ): Boolean = VoiceIdContract.isVoiceBelongingToEngine(
        engine,
        voiceId,
        knownVoices
    )

    fun resolve(
        role: SpeechRole,
        languageTag: String,
        categoryVoice: String?,
        appVoice: String?,
        contactVoice: String?,
        languageDefaultVoice: String?,
        categoryEngine: String? = null,
        emergencyVoice: String? = null
    ): ResolvedVoice {
        var effectiveCategoryVoice = categoryVoice
        if (!categoryVoice.isNullOrBlank() &&
            !categoryEngine.isNullOrBlank()
        ) {
            if (!isVoiceBelongingToEngine(categoryEngine, categoryVoice)) {
                effectiveCategoryVoice = null
                EventVoiceTrace.record(
                    category = role.name.lowercase(),
                    savedVoiceId = categoryVoice,
                    resolvedEngine = categoryEngine,
                    dispatchedVoiceId = null,
                    fallbackReason = "صوت لا يتبع المحرك"
                )
            }
        }

        return when (role) {
            SpeechRole.NUMBER -> {
                val match = isVoiceLanguageMatch(
                    effectiveCategoryVoice,
                    languageTag
                )
                if (!effectiveCategoryVoice.isNullOrBlank() && match) {
                    ResolvedVoice(
                        effectiveCategoryVoice,
                        SOURCE_CATEGORY_NUMBER
                    )
                } else if (!contactVoice.isNullOrBlank()) {
                    ResolvedVoice(contactVoice, SOURCE_CONTACT)
                } else if (!appVoice.isNullOrBlank()) {
                    ResolvedVoice(appVoice, SOURCE_APP)
                } else if (!effectiveCategoryVoice.isNullOrBlank() && !match) {
                    ResolvedVoice(
                        languageDefaultVoice,
                        SOURCE_CATEGORY_NUMBER_PARAMS
                    )
                } else if (!languageDefaultVoice.isNullOrBlank()) {
                    ResolvedVoice(
                        languageDefaultVoice,
                        SOURCE_LANGUAGE_DEFAULT
                    )
                } else if (!emergencyVoice.isNullOrBlank()) {
                    ResolvedVoice(emergencyVoice, SOURCE_EMERGENCY)
                } else {
                    ResolvedVoice(
                        null,
                        SOURCE_LANGUAGE_DEFAULT
                    )
                }
            }
            SpeechRole.EMOJI -> {
                // صوت فئة الإيموجي دائماً ولا يعلوه صوت التطبيق أو جهة الاتصال
                if (!effectiveCategoryVoice.isNullOrBlank()) {
                    ResolvedVoice(
                        effectiveCategoryVoice,
                        SOURCE_CATEGORY_EMOJI
                    )
                } else if (!contactVoice.isNullOrBlank()) {
                    ResolvedVoice(contactVoice, SOURCE_CONTACT)
                } else if (!appVoice.isNullOrBlank()) {
                    ResolvedVoice(appVoice, SOURCE_APP)
                } else if (!languageDefaultVoice.isNullOrBlank()) {
                    ResolvedVoice(
                        languageDefaultVoice, SOURCE_LANGUAGE_DEFAULT
                    )
                } else if (!emergencyVoice.isNullOrBlank()) {
                    ResolvedVoice(emergencyVoice, SOURCE_EMERGENCY)
                } else {
                    ResolvedVoice(null, SOURCE_LANGUAGE_DEFAULT)
                }
            }
            SpeechRole.DIALOGUE -> {
                // صوت الحوار (متعدد الأصوات): فئة الحوار إن وُجدت، وإلا النص
                if (!effectiveCategoryVoice.isNullOrBlank()) {
                    ResolvedVoice(
                        effectiveCategoryVoice,
                        SOURCE_CATEGORY_DIALOGUE
                    )
                } else if (!contactVoice.isNullOrBlank()) {
                    ResolvedVoice(contactVoice, SOURCE_CONTACT)
                } else if (!appVoice.isNullOrBlank()) {
                    ResolvedVoice(appVoice, SOURCE_APP)
                } else if (!languageDefaultVoice.isNullOrBlank()) {
                    ResolvedVoice(
                        languageDefaultVoice, SOURCE_LANGUAGE_DEFAULT
                    )
                } else if (!emergencyVoice.isNullOrBlank()) {
                    ResolvedVoice(emergencyVoice, SOURCE_EMERGENCY)
                } else {
                    ResolvedVoice(null, SOURCE_LANGUAGE_DEFAULT)
                }
            }
            SpeechRole.NARRATION -> {
                // صوت السرد (قارئ متعدد الأصوات): فئة السرد إن وُجدت، وإلا النص
                if (!effectiveCategoryVoice.isNullOrBlank()) {
                    ResolvedVoice(
                        effectiveCategoryVoice,
                        SOURCE_CATEGORY_NARRATION
                    )
                } else if (!contactVoice.isNullOrBlank()) {
                    ResolvedVoice(contactVoice, SOURCE_CONTACT)
                } else if (!appVoice.isNullOrBlank()) {
                    ResolvedVoice(appVoice, SOURCE_APP)
                } else if (!languageDefaultVoice.isNullOrBlank()) {
                    ResolvedVoice(
                        languageDefaultVoice, SOURCE_LANGUAGE_DEFAULT
                    )
                } else if (!emergencyVoice.isNullOrBlank()) {
                    ResolvedVoice(emergencyVoice, SOURCE_EMERGENCY)
                } else {
                    ResolvedVoice(null, SOURCE_LANGUAGE_DEFAULT)
                }
            }
            SpeechRole.TEXT -> {
                when {
                    !contactVoice.isNullOrBlank() -> {
                        ResolvedVoice(contactVoice, SOURCE_CONTACT)
                    }
                    !appVoice.isNullOrBlank() -> {
                        ResolvedVoice(appVoice, SOURCE_APP)
                    }
                    !effectiveCategoryVoice.isNullOrBlank() -> {
                        ResolvedVoice(
                            effectiveCategoryVoice,
                            SOURCE_CATEGORY
                        )
                    }
                    !languageDefaultVoice.isNullOrBlank() -> {
                        ResolvedVoice(
                            languageDefaultVoice,
                            SOURCE_LANGUAGE_DEFAULT
                        )
                    }
                    !emergencyVoice.isNullOrBlank() -> {
                        ResolvedVoice(
                            emergencyVoice,
                            SOURCE_EMERGENCY
                        )
                    }
                    else -> {
                        ResolvedVoice(
                            null,
                            SOURCE_LANGUAGE_DEFAULT
                        )
                    }
                }
            }
        }
    }

    @Volatile
    private var defaultContext: Context? = null

    private val repairedLogKeys = ConcurrentHashMap.newKeySet<String>()

    fun init(context: Context) {
        defaultContext = context.applicationContext
    }

    internal fun currentContext(): Context? = defaultContext

    internal fun resetRepairLogForTest() {
        repairedLogKeys.clear()
    }

    private fun isVocalizerEngine(engine: String?): Boolean =
        engine.equals(VocalizerEmbeddedVoiceProvider.PROVIDER_ID, true) ||
            engine.equals(HostProtocol.ENGINE_VOCALIZER, true) ||
            engine.equals("vocalizer", true)

    private fun isAcapelaEngine(engine: String?): Boolean =
        engine.equals(AcapelaEmbeddedVoiceProvider.PROVIDER_ID, true) ||
            engine.equals(HostProtocol.ENGINE_ACAPELA, true) ||
            engine.equals("acapela", true)

    private fun isMicrosoftEngine(engine: String?): Boolean =
        engine.equals(MicrosoftEmbeddedVoiceProvider.PROVIDER_ID, true) ||
            engine.equals(HostProtocol.ENGINE_MICROSOFT, true) ||
            engine.equals("microsoft", true)

    private fun installedVocalizerForLang(
        context: Context,
        canonLang: String
    ): List<String> = runCatching {
        if (!VocalizerModuleProvider.isAvailable(context)) {
            return@runCatching emptyList()
        }
        VocalizerInstallationCache.installedVoices(context).filter {
            VisibleLanguages.normalize(it.language) == canonLang
        }.map { it.name }.distinct()
    }.getOrDefault(emptyList())

    private fun installedAcapelaForLang(
        context: Context,
        canonLang: String
    ): List<AcapelaVoiceManifest.VoiceInfo> = runCatching {
        if (!AcapelaModuleProvider.isAvailable(context)) {
            return@runCatching emptyList()
        }
        EmbeddedStorage.allSearchDirs(
            context, EmbeddedStorage.Engine.ACAPELA
        ).flatMap { dir ->
            AcapelaVoiceManifest.listVoices(dir)
        }.filter {
            it.languageKnown &&
                it.locale.language.isNotBlank() &&
                VisibleLanguages.normalize(it.locale.language) == canonLang
        }
    }.getOrDefault(emptyList())

    private fun installedMicrosoftForLang(
        context: Context,
        canonLang: String
    ): List<String> = runCatching {
        if (!NeuralEngineProvider.isAvailable(context)) {
            return@runCatching emptyList()
        }
        val msBase = MicrosoftDownloader.getMicrosoftBaseDir(context)
        val items = MicrosoftModelCatalog.getItems(context)
        val fromCat = items.filter { item ->
            (VisibleLanguages.normalize(item.languageCategory) == canonLang ||
                VisibleLanguages.normalize(item.locale.language) ==
                canonLang) &&
                MicrosoftModelCatalog.isVoiceInstalled(msBase, item)
        }.map { it.voiceName }
        if (fromCat.isNotEmpty()) {
            fromCat.distinct()
        } else {
            MicrosoftVoiceManifest.completeVoiceDirs(msBase)
                .map { it.name }
                .filter {
                    val vLang = languageOfVoiceId(it)
                    vLang == null || vLang == canonLang
                }.distinct()
        }
    }.getOrDefault(emptyList())

    private val systemProviderLock = Any()

    @Volatile
    private var cachedSystemProvider: SystemVoiceProvider? = null

    private fun getOrCreateSystemProvider(
        context: Context
    ): SystemVoiceProvider {
        cachedSystemProvider?.let { return it }
        return synchronized(systemProviderLock) {
            cachedSystemProvider ?: SystemVoiceProvider(
                context.applicationContext ?: context
            ).also { cachedSystemProvider = it }
        }
    }

    /** إغلاق وإزالة تسجيل مزوّد النظام لمنع تسرب NetworkCallback. */
    fun shutdownSystemProvider() {
        val provider = synchronized(systemProviderLock) {
            cachedSystemProvider.also { cachedSystemProvider = null }
        }
        runCatching { provider?.shutdown() }
    }

    private fun systemVoicesForLang(
        context: Context,
        canonLang: String
    ): List<String> = runCatching {
        val locale = Locale.forLanguageTag(canonLang)
        runBlocking {
            getOrCreateSystemProvider(context).listVoices(locale)
        }.map { it.id }.distinct()
    }.getOrDefault(emptyList())

    private fun hasRealSystemEngine(context: Context): Boolean = runCatching {
        EnginePicker.installedEngines(context).any {
            !isVocalizerEngine(it.packageName) &&
                !isAcapelaEngine(it.packageName) &&
                !isMicrosoftEngine(it.packageName) &&
                !EnginePicker.isScreenReader(it.packageName)
        }
    }.getOrDefault(false)

    private fun matchesVocalizerVoice(
        voiceId: String,
        installed: List<String>
    ): Boolean {
        val clean = voiceId.removePrefix("vocalizer_").trim()
        val reqCanon = canonicalVocalizerVoiceName(clean)
        return installed.any { name ->
            name.equals(clean, ignoreCase = true) ||
                canonicalVocalizerVoiceName(name)
                    .equals(reqCanon, ignoreCase = true) ||
                VoiceIdContract.sameVoiceName(clean, name)
        }
    }

    private fun matchesAcapelaVoice(
        voiceId: String,
        installed: List<AcapelaVoiceManifest.VoiceInfo>
    ): Boolean {
        val clean = voiceId
            .removePrefix("acapela_embedded:")
            .removePrefix("acapela:")
            .removePrefix("acapela_")
            .substringBefore('(')
            .trim()
        return installed.any { v ->
            v.id.equals(voiceId, true) ||
                v.id.equals(clean, true) ||
                v.voiceName.equals(clean, true) ||
                v.rawSpeaker.equals(clean, true) ||
                v.displayName.equals(clean, true)
        }
    }

    private fun matchesMicrosoftVoice(
        voiceId: String,
        installed: List<String>
    ): Boolean {
        val clean = voiceId.removePrefix("microsoft_").trim()
        return installed.any {
            it.equals(voiceId, true) || it.equals(clean, true)
        }
    }

    private fun matchesSystemVoice(
        voiceId: String,
        systemIds: List<String>
    ): Boolean = systemIds.any {
        it.equals(voiceId, ignoreCase = true)
    }

    /**
     * التحقق من أن [voiceId] مثبّت فعلاً للغة [languageTag] عبر مصادره
     * الحقيقية (Vocalizer / Acapela / Microsoft / محرك النظام).
     */
    fun isVoiceInstalledForLanguage(
        context: Context,
        languageTag: String,
        engine: String?,
        voiceId: String?
    ): Boolean {
        if (voiceId.isNullOrBlank()) return false
        val canonLang = VisibleLanguages.normalize(languageTag)
            .ifBlank { languageTag.lowercase(Locale.ROOT) }
        val voc = installedVocalizerForLang(context, canonLang)
        val aca = installedAcapelaForLang(context, canonLang)
        val ms = installedMicrosoftForLang(context, canonLang)
        val sys = systemVoicesForLang(context, canonLang)
        return when {
            isVocalizerEngine(engine) -> matchesVocalizerVoice(voiceId, voc)
            isAcapelaEngine(engine) -> matchesAcapelaVoice(voiceId, aca)
            isMicrosoftEngine(engine) -> matchesMicrosoftVoice(voiceId, ms)
            !engine.isNullOrBlank() ->
                matchesSystemVoice(voiceId, sys) &&
                    hasRealSystemEngine(context)
            else -> matchesVocalizerVoice(voiceId, voc) ||
                matchesAcapelaVoice(voiceId, aca) ||
                matchesMicrosoftVoice(voiceId, ms) ||
                (matchesSystemVoice(voiceId, sys) &&
                    hasRealSystemEngine(context))
        }
    }

    private fun firstInstalledInEngine(
        context: Context,
        canonLang: String,
        engine: String?
    ): String? = when {
        isVocalizerEngine(engine) ->
            installedVocalizerForLang(context, canonLang).firstOrNull()
        isAcapelaEngine(engine) ->
            installedAcapelaForLang(context, canonLang)
                .firstOrNull()?.voiceName
        isMicrosoftEngine(engine) ->
            installedMicrosoftForLang(context, canonLang).firstOrNull()
        engine == SystemVoiceProvider.SYSTEM_PROVIDER_ID ||
            !engine.isNullOrBlank() ->
            if (hasRealSystemEngine(context)) {
                systemVoicesForLang(context, canonLang).firstOrNull()
            } else null
        else -> null
    }

    private fun firstInstalledInAnyVisibleEngine(
        context: Context,
        canonLang: String
    ): Pair<String, String>? {
        val vocId = VocalizerEmbeddedVoiceProvider.PROVIDER_ID
        if (VisibleEngines.isVisible(vocId)) {
            installedVocalizerForLang(context, canonLang).firstOrNull()
                ?.let { return vocId to it }
        }
        val acaId = AcapelaEmbeddedVoiceProvider.PROVIDER_ID
        if (VisibleEngines.isVisible(acaId)) {
            installedAcapelaForLang(context, canonLang)
                .firstOrNull()?.voiceName
                ?.let { return acaId to it }
        }
        val msId = MicrosoftEmbeddedVoiceProvider.PROVIDER_ID
        if (VisibleEngines.isVisible(msId)) {
            installedMicrosoftForLang(context, canonLang).firstOrNull()
                ?.let { return msId to it }
        }
        val sysId = SystemVoiceProvider.SYSTEM_PROVIDER_ID
        if (VisibleEngines.isVisible(sysId) && hasRealSystemEngine(context)) {
            systemVoicesForLang(context, canonLang).firstOrNull()
                ?.let { return sysId to it }
        }
        return null
    }

    /** نتيجة فحص تثبيت صوت اللغة وإصلاحه بدون كتابة (للتقارير). */
    data class LanguageVoiceRepairInspection(
        val installed: Boolean,
        val repairedEngine: String?,
        val repairedVoice: String?
    )

    /** فحص تثبيت صوت اللغة وإيجاد البديل المثبت بدون تعديل الإعدادات. */
    fun inspectLanguageVoiceRepair(
        context: Context,
        languageTag: String,
        engine: String?,
        voiceId: String?
    ): LanguageVoiceRepairInspection {
        val canonLang = VisibleLanguages.normalize(languageTag)
            .ifBlank { languageTag.lowercase(Locale.ROOT) }
        if (voiceId.isNullOrBlank()) {
            val fromSame = if (
                !engine.isNullOrBlank() && VisibleEngines.isVisible(engine)
            ) {
                firstInstalledInEngine(context, canonLang, engine)?.let {
                    engine to it
                }
            } else null
            val chosen = fromSame
                ?: firstInstalledInAnyVisibleEngine(context, canonLang)
            return LanguageVoiceRepairInspection(
                installed = chosen != null,
                repairedEngine = chosen?.first ?: engine,
                repairedVoice = chosen?.second
            )
        }
        if (isVoiceInstalledForLanguage(context, canonLang, engine, voiceId)) {
            return LanguageVoiceRepairInspection(
                installed = true,
                repairedEngine = engine,
                repairedVoice = voiceId
            )
        }
        val sameEngineCandidate = if (
            !engine.isNullOrBlank() && VisibleEngines.isVisible(engine)
        ) {
            firstInstalledInEngine(context, canonLang, engine)
        } else null
        val repaired = if (!sameEngineCandidate.isNullOrBlank()) {
            Pair(engine, sameEngineCandidate)
        } else {
            firstInstalledInAnyVisibleEngine(context, canonLang)
                ?: Pair(engine, null)
        }
        return LanguageVoiceRepairInspection(
            installed = false,
            repairedEngine = repaired.first,
            repairedVoice = repaired.second
        )
    }

    /**
     * إصلاح صوت اللغة غير المثبّت إلى أول صوت مثبت بنفس اللغة (من نفس
     * المحرك أولاً، ثم من أي محرك مرئي، وإلا إرجاع (engine, null)).
     * يُحفظ أي تصحيح فوراً في SettingsRepository مع سطر قياس وحيد.
     */
    fun repairLanguageVoice(
        context: Context,
        languageTag: String,
        engine: String?,
        voiceId: String?
    ): Pair<String?, String?> {
        // أ. إن كان voiceId فارغاً فأرجعه كما هو.
        if (voiceId.isNullOrBlank()) return Pair(engine, voiceId)

        val canonLang = VisibleLanguages.normalize(languageTag)
            .ifBlank { languageTag.lowercase(Locale.ROOT) }

        val check = inspectLanguageVoiceRepair(
            context, languageTag, engine, voiceId
        )
        // ب. إن كان الصوت مثبتاً فعلاً لتلك اللغة فأرجعه كما هو.
        if (check.installed) return Pair(engine, voiceId)

        // ج / د. البديل المثبت أو (engine, null).
        val newEngine = check.repairedEngine
        val newVoice = check.repairedVoice
        val repairedPair = Pair(newEngine, newVoice)

        // هـ. حفظ التصحيح فوراً + سطر سجل واحد لكل تصحيح.
        if (newEngine != engine || newVoice != voiceId) {
            runCatching {
                val repo = SettingsRepository.create(context)
                val cur = repo.getEnginePreferenceForLanguage(languageTag)
                repo.setEnginePreferenceForLanguage(
                    languageTag = languageTag,
                    engine = newEngine,
                    voiceName = newVoice,
                    rate = cur.rate,
                    pitch = cur.pitch,
                    volume = cur.volume
                )
            }
            val repairKey = "$canonLang|${engine.orEmpty()}|$voiceId->" +
                "${newEngine.orEmpty()}|${newVoice.orEmpty()}"
            if (repairedLogKeys.add(repairKey)) {
                Log.w(
                    "LangVoiceRepair",
                    "lang=$languageTag engine=$engine saved=$voiceId " +
                        "installed=false -> engine=$newEngine voice=$newVoice"
                )
            }
        }
        return repairedPair
    }

    fun resolveSegmentVoice(
        role: SpeechRole,
        languageTag: String
    ): ResolvedSegmentVoice {
        val ctx = defaultContext
        val repo = if (ctx != null) {
            SettingsRepository.create(ctx)
        } else {
            null
        }
        return if (repo != null) {
            resolveSegmentVoice(role, languageTag, repo)
        } else {
            ResolvedSegmentVoice(
                engine = null,
                voiceName = VoiceIdContract.createId(languageTag),
                source = SOURCE_LANGUAGE_DEFAULT
            )
        }
    }

    fun resolveSegmentVoice(
        role: SpeechRole,
        languageTag: String,
        context: Context
    ): ResolvedSegmentVoice = resolveSegmentVoice(
        role,
        languageTag,
        SettingsRepository.create(context)
    )

    fun resolveSegmentVoice(
        role: SpeechRole,
        languageTag: String,
        settings: SettingsRepository,
        appVoice: EffectiveVoice? = null,
        contactVoice: String? = null,
        emergencyVoice: String? = null
    ): ResolvedSegmentVoice {
        val categoryVoice = when (role) {
            SpeechRole.EMOJI -> settings.getPreferredVoiceIdForCategory(
                SettingsRepository.VOICE_CATEGORY_EMOJI
            )
            SpeechRole.NUMBER -> settings.getPreferredVoiceIdForCategory(
                SettingsRepository.VOICE_CATEGORY_NUMBERS
            )
            SpeechRole.DIALOGUE -> settings.getPreferredVoiceIdForCategory(
                SettingsRepository.VOICE_CATEGORY_DIALOGUE
            )
            SpeechRole.NARRATION -> settings.getPreferredVoiceIdForCategory(
                SettingsRepository.VOICE_CATEGORY_NARRATION
            )
            SpeechRole.TEXT -> null
        }
        val categoryEngine = when (role) {
            SpeechRole.EMOJI -> settings.getEngineForCategory(
                SettingsRepository.VOICE_CATEGORY_EMOJI
            )
            SpeechRole.NUMBER -> settings.getEngineForCategory(
                SettingsRepository.VOICE_CATEGORY_NUMBERS
            )
            SpeechRole.DIALOGUE -> settings.getEngineForCategory(
                SettingsRepository.VOICE_CATEGORY_DIALOGUE
            )
            SpeechRole.NARRATION -> settings.getEngineForCategory(
                SettingsRepository.VOICE_CATEGORY_NARRATION
            )
            SpeechRole.TEXT -> null
        }?.takeIf { VisibleEngines.isVisible(it) }
        val rawLangEngine = settings.getEngineForLanguage(languageTag)
        val rawLangVoice = settings.getVoiceForLanguage(languageTag)
        val (repairedLangEngine, repairedLangVoice) = repairLanguageVoice(
            context = settings.appContext,
            languageTag = languageTag,
            engine = rawLangEngine,
            voiceId = rawLangVoice
        )
        val routed = LanguageSpeechRouter.route(
            matchesRequest = true,
            convertEngine = null,
            convertVoiceName = null,
            perLanguageEngine = repairedLangEngine,
            perLanguageVoiceName = repairedLangVoice,
            defaultEngine = null
        )
        val resolvedVoice = resolve(
            role = role,
            languageTag = languageTag,
            categoryVoice = categoryVoice,
            appVoice = appVoice?.voiceId,
            contactVoice = contactVoice,
            languageDefaultVoice = routed.voiceName
                ?: settings.getPreferredVoiceId(languageTag),
            categoryEngine = categoryEngine,
            emergencyVoice = emergencyVoice
        )
        val targetEngine = when (resolvedVoice.source) {
            SOURCE_CATEGORY_EMOJI,
            SOURCE_CATEGORY_NUMBER,
            SOURCE_CATEGORY_DIALOGUE,
            SOURCE_CATEGORY_NARRATION -> {
                categoryEngine ?: routed.engine
            }
            SOURCE_APP -> {
                appVoice?.engine ?: routed.engine
            }
            else -> routed.engine
        }
        val preferredForEngine = targetEngine?.let {
            settings.getPreferredVoiceForEngine(it, languageTag)
        }
        val targetVoiceName = resolvedVoice.voiceId
            ?: preferredForEngine
            ?: VoiceIdContract.createId(languageTag)

        return ResolvedSegmentVoice(
            engine = targetEngine,
            voiceName = targetVoiceName,
            source = resolvedVoice.source
        )
    }
}
