package com.aymankhattab.nateq.settings

import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import com.aymankhattab.nateq.feature.settings.R
import com.aymankhattab.nateq.util.LanguageCode
import com.aymankhattab.nateq.util.announceCompat
import com.aymankhattab.nateq.util.setSeekStateDescription
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.audio.providers.EnginePicker
import com.aymankhattab.nateq.core.audio.providers.EngineStatusRegistry
import com.aymankhattab.nateq.core.audio.providers.EmbeddedStorage
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.lifecycle.lifecycleScope
import com.aymankhattab.nateq.core.audio.engine.VoiceCatalog
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.providers.AcapelaEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaModuleProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceRepository
import com.aymankhattab.nateq.core.audio.providers.EmbeddedProviders
import com.aymankhattab.nateq.core.audio.providers.MicrosoftDownloader
import com.aymankhattab.nateq.core.audio.providers.MicrosoftEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.MicrosoftModelCatalog
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerDownloader
import com.aymankhattab.nateq.core.audio.providers.VocalizerEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerModelCatalog
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleProvider
import com.aymankhattab.nateq.core.common.AppDispatchers
import com.aymankhattab.nateq.core.common.VisibleEngines
import com.aymankhattab.nateq.core.common.VisibleLanguages
import java.util.Locale
import com.aymankhattab.nateq.util.LocaleUtils
import com.aymankhattab.nateq.util.VoiceIdContract
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.aymankhattab.nateq.core.audio.accessibility.A11ySpeechCoordinator
import com.aymankhattab.nateq.util.ToastDebouncer

/**
 * فئات السبnner العلوي في «الصوت الافتراضي»: خمس فئات صوتية + إعلان المتصل.
 * [categoryKey] هو المفتاح المحفوظ في [SettingsRepository] للفئة الصوتية،
 * أما المتصل فيُحمل عبر مفاتيحه الفرعية (عربي/إنجليزي).
 */
internal enum class CategoryPanelEntry(
    val categoryKey: String,
    val labelRes: Int
) {
    TIME(
        SettingsRepository.VOICE_CATEGORY_TIME,
        R.string.voice_category_time
    ),
    BATTERY(
        SettingsRepository.VOICE_CATEGORY_BATTERY,
        R.string.voice_category_battery
    ),
    NUMBERS(
        SettingsRepository.VOICE_CATEGORY_NUMBERS,
        R.string.voice_category_numbers
    ),
    DIALOGUE(
        SettingsRepository.VOICE_CATEGORY_DIALOGUE,
        R.string.voice_category_dialogue
    ),
    NARRATION(
        SettingsRepository.VOICE_CATEGORY_NARRATION,
        R.string.voice_category_narration
    ),
    NOTIFICATIONS(
        SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS,
        R.string.voice_category_notifications
    ),
    EMOJI(
        SettingsRepository.VOICE_CATEGORY_EMOJI,
        R.string.voice_category_emoji
    ),
    CALLER(
        SettingsRepository.ANNOUNCE_CATEGORY_CALLER,
        R.string.section_caller_announcement
    );

    /** هل هذه فئة «إعلان المتصل» (لوحة مستقلة بلا صف الفئة العام)؟ */
    val isCaller: Boolean
        get() = this == CALLER
}

/** مفتاح فئة المتصل الفرعي حسب اللغة المختارة في مُحدِّد لغته. */
internal fun callerSubCategory(languageTag: String): String =
    if (LanguageCode.isEnglish(languageTag)) {
        SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN
    } else {
        SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR
    }

/**
 * الفئات الصوتية تملك محركاً مخصصاً يختاره المستخدم لكل فئة.
 */
internal fun categoryHasDedicatedEngine(categoryKey: String): Boolean = true

/**
 * مهلة جلب أصوات المحرك. أكبر من مهلة تهيئة المحرك (INIT_TIMEOUT_MS = 30s)
 * كي لا ينقضي انتظار القائمة قبل أن يُجهِز المحرك نفسه.
 */
internal const val VOICE_FETCH_TIMEOUT_MS = 45_000L

/** بند ٧: نتيجة فحص غياب الصوت المحفوظ من جرد المحرك الكامل. */
internal data class SavedVoiceAbsence(
    /** هل ثبت الغياب وجاز كتابة بديل؟ */
    val replacementAllowed: Boolean,
    /** حجم الجرد الكامل للمحرك (-1 إن لم يُحمّل). */
    val engineListSize: Int,
    /** حجم القائمة المصفّاة للغة اللوحة. */
    val availableListSize: Int,
    /** مفاتيح المطابقة التي رُصدت في الجرد الكامل. */
    val matchKeys: List<String>,
    /** سطر جاهز للسجلّ يضم العدّ والمفاتيح. */
    val summary: String
)

/**
 * بند ٧: لا يُكتب صوت بديل إلا إن ثبت غياب المحفوظ من **جرد المحرك
 * الكامل**، لا من القائمة المصفّاة للغة اللوحة. كثيراً ما يكون الصوت
 * المحفوظ موجوداً في الجرد لكنه خارج لغة اللوحة الحالية، فكان يُظَنّ
 * غائباً ويُكتب بديلٌ فوقه. الجرد غير المحمّل ([fullEngineNames] ==
 * null) لا يثبت غياباً، فيُمنع التبديل تحرّياً كذلك.
 *
 * تُسجَّل أسماء مفاتيح المطابقة وعددُ القائمتين حتى يبقى القرار قابلاً
 * للتدقيق عند مراجعة تقارير الأجهزة.
 */
internal fun analyzeSavedVoiceAbsence(
    savedName: String,
    fullEngineNames: List<String>?,
    availableNames: List<String>
): SavedVoiceAbsence {
    val suffixRegex = Regex(
        """(_\d+-\d+-\d+|[-\s](compact|high|standard|enhanced|premium)|""" +
            """\s*\([^)]*\))$""",
        RegexOption.IGNORE_CASE
    )
    fun familyOf(name: String): String =
        VoiceIdContract.canonicalVoiceName(
            name.replace(suffixRegex, "").trim()
        )

    val keys = LinkedHashSet<String>()
    val full = fullEngineNames
    if (full != null) {
        val savedFamily = familyOf(savedName)
        for (candidate in full) {
            when {
                candidate.equals(savedName, ignoreCase = true) ->
                    keys.add("exact:$candidate")
                VoiceIdContract.sameVoiceName(candidate, savedName) ->
                    keys.add("canonical:$candidate")
                familyOf(candidate).equals(
                    savedFamily,
                    ignoreCase = true
                ) -> keys.add("family:$candidate")
            }
        }
    }

    val allowed = !full.isNullOrEmpty() && keys.isEmpty()
    val visibleMatches = availableNames.count { name ->
        name.equals(savedName, ignoreCase = true) ||
            VoiceIdContract.sameVoiceName(name, savedName)
    }
    val summary =
        "جرد المحرك=${if (full == null) "غير محمّل" else full.size} | " +
            "القائمة المعروضة=${availableNames.size} | " +
            "مطابقات المعروض=$visibleMatches | " +
            "مفاتيح المطابقة=[${keys.joinToString(", ")}] | " +
            "البديل مسموح=$allowed"

    return SavedVoiceAbsence(
        replacementAllowed = allowed,
        engineListSize = full?.size ?: -1,
        availableListSize = availableNames.size,
        matchKeys = keys.toList(),
        summary = summary
    )
}

/**
 * ضابط لوحة فئات الأصوات في شاشة «الصوت الافتراضي» بعد إعادة التصميم:
 * spinner فئة علوي واحد يختار الفئة فيُعرض تحكّمها فقط (لغة/محرك/صوت/
 * أشرطة + معاينة) أو لوحة إعلان المتصل (عربي/إنجليزي عبر مُحدِّد لغة).
 *
 * التعديلات «قيد الانتظار» حتى زر الحفظ: علم «متسخ» يفرض تأكيداً عند
 * مغادرة فئة بتعديلات غير محفوظة (لا فقدان صامت ولا حفظ تلقائي)، والحفظ
 * يكتب الفئة المعروضة فقط. المعاينة تُبنى من قيم العرض الحالية وقت الضغط
 * (بند الأوامر 4) لا من القيم المحفوظة القديمة.
 */
internal class CategoryVoicePanelController(
    private val fragment: VoiceSelectionFragment,
    private val settings: SettingsRepository,
    private val catalog: EngineVoicesCatalog,
    private val onPreviewCaller: (languageTag: String) -> Unit
) {

    // ===== مراجع العرض (تُصفَّر في cleanup — بند 4.1) =====
    private var spinnerSelector: Spinner? = null
    private var llCategoryPanel: View? = null
    private var llCallerPanel: View? = null
    private var llCallerArGroup: View? = null
    private var llCallerEnGroup: View? = null
    private var spinnerCallerLang: Spinner? = null

    // عناصر الصف الواحد (item_category_voice) المُضخوخة في ll_category_panel.
    private var tvCategoryName: TextView? = null
    private var tvCategoryDescription: TextView? = null
    private var spinnerLanguage: Spinner? = null
    private var tvLanguageLabel: TextView? = null
    private var spinnerEngine: Spinner? = null
    private var tvEngineLabel: TextView? = null
    private var spinnerVoice: Spinner? = null
    private var seekRate: SeekBar? = null
    private var tvRateValue: TextView? = null
    private var seekPitch: SeekBar? = null
    private var tvPitchValue: TextView? = null
    private var seekVolume: SeekBar? = null
    private var tvVolumeValue: TextView? = null
    private var btnTest: View? = null

    /** الفئة المعروضة حالياً. */
    private var currentEntry: CategoryPanelEntry = CategoryPanelEntry.TIME

    /** لغة اللوحة الصوتية الحالية (تُحدَّث من سبnner اللغة). */
    private var currentPanelLanguage: String = "ar"

    /** لغة إعلان المتصل المختارة في مُحدِّد اللغتين (ar/en). */
    private var currentCallerLang: String = LanguageCode.AR.tag

    /** خيارات الصوت المعروضة للغة/محرك الفئة الحالية. */
    private var voiceOptions: List<VoiceOption> = emptyList()

    /** تعديلات غير محفوظة على الفئة المعروضة (تُصفَّر بالتحميل/الحفظ). */
    private var dirtyPanel = false

    // لغات فئات الأصوات المنبثقة من المحركات المرئية ومحركات
    // المتصّل.
    private var languages: List<String> = catalog.languages()
    private var languageAdapter = simpleAdapter(
        fragment.requireContext(),
        languages.map { catalog.languageDisplayName(it) }
    )
    private var categoryEngines: List<EnginePicker.InstalledEngine> =
        runCatching {
            EnginePicker.installedEngines(fragment.requireContext())
        }.getOrDefault(emptyList()).filter {
            VisibleEngines.isVisible(it.packageName)
        }
    private val categoryEngineLabels = mutableListOf<String>().apply {
        addAll(categoryEngines.map { it.label })
    }
    private val engineAdapter = simpleAdapter(
        fragment.requireContext(),
        categoryEngineLabels
    )
    private var lastStorageVersion: Int = EmbeddedStorage.version
    private var callerLanguages: List<Pair<String, String>> = emptyList()

    // **بند 6.2:** علم الربط البرمجي — يُسنَّع حول setSelection وsetProgress
    // حتى لا يُسجَّل اختيارٌ برمجي أو يُفسَّر إسنادُ الشريط تعديلَ مستخدم.
    private var bindingInputs = false
    private var lastSelectedEnginePkg: String? = null

    /** يربط العرض: سبnner الفئة واللوحتين ومستمعي كل تحكّم، ثم يفتح
     *  على فئة «صوت الساعة» (أول الفئات). */
    fun setup(view: View) {
        bindingInputs = true
        try {
            spinnerSelector =
                view.findViewWithTag<Spinner>("spinner_category_selector")
            llCategoryPanel =
                view.findViewWithTag<View>("ll_category_panel")
            llCallerPanel =
                view.findViewWithTag<View>("ll_caller_default_voice_panel")
            llCallerArGroup =
                view.findViewWithTag<View>("ll_caller_voice_ar_group")
            llCallerEnGroup =
                view.findViewWithTag<View>("ll_caller_voice_en_group")
            spinnerCallerLang =
                view.findViewWithTag<Spinner>("spinner_caller_default_lang")
            inflateVoicePanelRow()
            bindSelector(view)
            bindCallerPanel(view)
            currentEntry = CategoryPanelEntry.TIME
            bindEntry(currentEntry)
        } finally {
            bindingInputs = false
        }
    }

    /** يضخ صف الفئة الواحدة (item_category_voice) ويُثبّت مستمعيه مرة
     *  واحدة — كل تعديل يُعلّم اللوحة «متسخة» بلا كتابة فورية. */
    private fun inflateVoicePanelRow() {
        val container = llCategoryPanel as? ViewGroup ?: return
        val row = LayoutInflater.from(fragment.requireContext())
            .inflate(R.layout.item_category_voice, container, false)
        container.addView(row)
        tvCategoryName = row.findViewById(R.id.tv_category_name)
        tvCategoryDescription = row.findViewById(R.id.tv_category_description)
        spinnerLanguage = row.findViewById(R.id.spinner_category_language)
        tvLanguageLabel = row.findViewById(R.id.tv_category_language_label)
        spinnerEngine = row.findViewById(R.id.spinner_category_engine)
        tvEngineLabel = row.findViewById(R.id.tv_category_engine_label)
        spinnerVoice = row.findViewById(R.id.spinner_category_voice)
        seekRate = row.findViewById(R.id.seek_category_speech_rate)
        tvRateValue = row.findViewById(R.id.tv_category_speech_rate_value)
        seekPitch = row.findViewById(R.id.seek_category_pitch)
        tvPitchValue = row.findViewById(R.id.tv_category_pitch_value)
        seekVolume = row.findViewById(R.id.seek_category_volume)
        tvVolumeValue = row.findViewById(R.id.tv_category_volume_value)
        btnTest = row.findViewById(R.id.btn_test_category_voice)

        spinnerLanguage?.adapter = languageAdapter
        spinnerEngine?.adapter = engineAdapter

        // تغيير لغة الفئة: تحديث أصوات اللغة الجديدة فقط — بلا كتابة حتى
        // زر الحفظ.
        spinnerLanguage?.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    pos: Int,
                    id: Long
                ) {
                    if (bindingInputs) return
                    val language = languages.getOrNull(pos) ?: return
                    if (language == currentPanelLanguage) return
                    currentPanelLanguage = language
                    markDirty()
                    refreshVoiceSpinner()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        spinnerEngine?.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    pos: Int,
                    id: Long
                ) {
                    if (bindingInputs) return
                    if (currentEntry.isCaller) return
                    val engine = categoryEngines.getOrNull(pos)
                    val enginePkg = engine?.packageName
                    if (enginePkg == lastSelectedEnginePkg) return
                    lastSelectedEnginePkg = enginePkg
                    updateLanguagesForEngine(enginePkg)
                    if (engine != null &&
                        engine.packageName ==
                        MicrosoftEmbeddedVoiceProvider.PROVIDER_ID &&
                        !NeuralEngineProvider.isAvailable(
                            fragment.requireContext()
                        )
                    ) {
                        val ctx = fragment.requireContext()
                        NeuralModulePromptHelper.promptOrInstall(
                            ctx,
                            fragment.activity
                        ) {
                            refreshVoiceSpinner(engine.packageName)
                        }
                    } else if (engine != null &&
                        engine.packageName ==
                        VocalizerEmbeddedVoiceProvider.PROVIDER_ID &&
                        !VocalizerModuleProvider.isAvailable(
                            fragment.requireContext()
                        )
                    ) {
                        val ctx = fragment.requireContext()
                        NeuralModulePromptHelper.promptOrInstallVocalizer(
                            ctx,
                            fragment.activity
                        ) {
                            refreshVoiceSpinner(engine.packageName)
                        }
                    } else if (engine != null &&
                        engine.packageName ==
                        AcapelaEmbeddedVoiceProvider.PROVIDER_ID &&
                        !AcapelaModuleProvider.isAvailable(
                            fragment.requireContext()
                        )
                    ) {
                        val ctx = fragment.requireContext()
                        if (EmbeddedStorage.inventory(
                                ctx,
                                EmbeddedStorage.Engine.ACAPELA
                            ).isCompleteVoicePresent
                        ) {
                            NeuralModulePromptHelper.promptOrInstallAcapela(
                                ctx,
                                fragment.activity
                            ) {
                                refreshVoiceSpinner(engine.packageName)
                            }
                        } else {
                            ToastDebouncer.show(
                                ctx,
                                AcapelaModuleProvider.unavailableReasonAr(ctx),
                                Toast.LENGTH_LONG
                            )
                        }
                    } else if (engine != null &&
                        isEmbeddedEngine(engine.packageName)
                    ) {
                        val status = EngineStatusRegistry.statusOf(
                            fragment.requireContext(), engine.packageName
                        )
                        if (status.state != EngineStatusRegistry.State.READY &&
                            status.state !=
                            EngineStatusRegistry.State.VOICES_PRESENT
                        ) {

                            val reason = status.lastError
                                ?: EngineStatusRegistry.labelAr(status.state)
                            ToastDebouncer.show(
                                fragment.requireContext(),
                                "${engine.label}: $reason",
                                Toast.LENGTH_LONG
                            )
                        }
                    }
                    markDirty()
                    if (enginePkg != null) {
                        val existing = catalog.voicesFor(
                            currentPanelLanguage, enginePkg
                        )
                        if (existing.isEmpty()) {
                            fetchVoicesOnDemand(
                                enginePkg,
                                engine?.label ?: enginePkg,
                                currentPanelLanguage
                            ) {
                                updateLanguagesForEngine(enginePkg)
                                refreshVoiceSpinner(enginePkg)
                            }
                        } else {
                            refreshVoiceSpinner(enginePkg)
                        }
                    } else {
                        refreshVoiceSpinner()
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        spinnerVoice?.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    pos: Int,
                    id: Long
                ) {
                    if (bindingInputs) return
                    val chosen = voiceOptions.getOrNull(pos) ?: return
                    val currentEngPos =
                        spinnerEngine?.selectedItemPosition ?: -1
                    val currentEng =
                        categoryEngines.getOrNull(currentEngPos)
                            ?.packageName
                    val owningEngine = chosen.enginePackage
                        ?: (if (currentEng == null) {
                            catalog.engineOfVoice(
                                chosen.name,
                                currentPanelLanguage
                            )
                        } else null)
                    if (currentEng == null && owningEngine != null) {
                        val newEngIdx = categoryEngines.indexOfFirst {
                            it.packageName == owningEngine
                        }
                        if (newEngIdx >= 0) {
                            bindingInputs = true
                            try {
                                spinnerEngine?.setSelection(newEngIdx)
                            } finally {
                                bindingInputs = false
                            }
                        }
                    }
                    markDirty()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

        // أشرطة السرعة/النبرة/الصوت: تحديث التسمية والحالة ثم «متسخ».
        val appContext = fragment.requireContext()
        bindSeekBar(
            seekRate, tvRateValue, R.string.seek_category_speech_rate
        ) { value -> RateLabel.of(appContext, value.speedFactor()) }
        bindSeekBar(
            seekPitch, tvPitchValue, R.string.seek_category_pitch
        ) { value -> RateLabel.of(appContext, value.speedFactor()) }
        bindSeekBar(
            seekVolume, tvVolumeValue, R.string.seek_category_volume
        ) { value -> "$value%" }

        // زر معاينة الفئة: يُبنى من قيم العرض الحالية (سرعات/نبرة/صوت
        // معروضة حتى غير محفوظة).
        btnTest?.setOnClickListener { previewCurrentCategory() }
    }

    /** مثبّت مشترك لأشرطة اللوحة: تحديث القيمة وتطبيقها وحفظها فورياً. */
    private fun bindSeekBar(
        seekBar: SeekBar?,
        valueView: TextView?,
        descriptionRes: Int,
        format: (Int) -> String
    ) {
        seekBar?.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    if (bindingInputs) return
                    val text = format(progress)
                    valueView?.text = text
                    seekBar.setSeekStateDescription(text)
                    if (fromUser) {
                        applyCategorySliderChange(descriptionRes, progress)
                        markDirty()
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) {}

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    if (bindingInputs) return
                    bindSeekBarSnap(seekBar, descriptionRes, format)
                    applyCategorySliderChange(descriptionRes, seekBar.progress)
                    markDirty()
                }
            }
        )
    }

    private fun applyCategorySliderChange(
        descriptionRes: Int,
        progress: Int
    ) {
        if (currentEntry.isCaller) return
        val catKey = currentEntry.categoryKey
        runCatching {
            when (descriptionRes) {
                R.string.seek_category_speech_rate -> {
                    val factor = progress.speedFactor()
                    settings.setSpeechRateForCategory(catKey, factor)
                    if (settings.isFollowReaderRateEnabled()) {
                        settings.setFollowReaderRateEnabled(false)
                    }
                }
                R.string.seek_category_pitch -> {
                    val factor = progress.speedFactor()
                    settings.setPitchForCategory(catKey, factor)
                }
                R.string.seek_category_volume -> {
                    val vol = progress / 100f
                    settings.setVolumeForCategory(catKey, vol)
                }
            }
        }
    }

    /** لقطة نهاية اللمس: تثبيت الحد الأدنى وإعلان القيمة لقارئ الشاشة. */
    private fun bindSeekBarSnap(
        seekBar: SeekBar,
        descriptionRes: Int,
        format: (Int) -> String
    ) {
        if (currentEntry.isCaller) return
        seekBar.snapSpeedMin()
        val text = format(seekBar.progress)
        seekBar.announceCompat(text)
        valueFor(descriptionRes)?.text = text
    }

    /** يربط سبnner الفئة: تغييره يعرض فئة أخرى بتعديلاتها المحفوظة مع
     *  تأكيد عند التعديلات غير المحفوظة. */
    private fun bindSelector(view: View) {
        val adapter = simpleAdapter(
            view.context,
            CategoryPanelEntry.entries.map { entry ->
                view.context.getString(entry.labelRes)
            }
        )
        spinnerSelector?.adapter = adapter
        spinnerSelector?.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    pos: Int,
                    id: Long
                ) {
                    val entry = CategoryPanelEntry.entries
                        .getOrNull(pos) ?: return
                    requestSwitch(entry)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
    }

    private fun updateCallerLanguages(viewContext: android.content.Context) {
        val list = mutableListOf<Pair<String, String>>()
        list.add(
            LanguageCode.AR.tag to
                viewContext.getString(R.string.language_arabic)
        )
        list.add(
            LanguageCode.EN.tag to
                viewContext.getString(R.string.language_english)
        )
        callerLanguages = list
        spinnerCallerLang?.adapter = simpleAdapter(
            viewContext,
            callerLanguages.map { it.second }
        )
        val selectedIdx = callerLanguages.indexOfFirst {
            it.first == currentCallerLang
        }
        if (selectedIdx >= 0) {
            spinnerCallerLang?.setSelection(selectedIdx)
        } else {
            currentCallerLang = callerLanguages.first().first
            spinnerCallerLang?.setSelection(0)
            selectCallerLanguage(currentCallerLang)
        }
    }

    /** يربط لوحة إعلان المتصل: مُحدِّد اللغة (عربي/إنجليزي) يبدّل ترائية
     *  المجموعتين، وزر المعاينة يقرأ القيم المعروضة للغة المختارة. */
    private fun bindCallerPanel(view: View) {
        updateCallerLanguages(view.context)
        spinnerCallerLang?.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    pos: Int,
                    id: Long
                ) {
                    val tag = callerLanguages.getOrNull(pos)?.first ?: return
                    selectCallerLanguage(tag)
                    // تغيير اللغة مجرد تنقّل داخل نفس الفئة —
                    // يُحافظ على حالة «متسخ» الحالية إن وجدت.
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        view.findViewById<View>(R.id.btnPreviewCaller)
            ?.setOnClickListener { onPreviewCaller(currentCallerLang) }
    }

    /** يعرض لغة المتصل المختارة (عربي/إنجليزي) ويُخفي الأخرى. */
    private fun selectCallerLanguage(languageTag: String) {
        val isArabic = !LanguageCode.isEnglish(languageTag)
        currentCallerLang = if (isArabic) {
            LanguageCode.AR.tag
        } else {
            LanguageCode.EN.tag
        }
        llCallerArGroup?.isVisible = isArabic
        llCallerEnGroup?.isVisible = !isArabic
    }

    /** طلب تبديل الفئة: تعديلاتٌ غير محفوظة تفرض تأكيد المستخدم. */
    private fun requestSwitch(newEntry: CategoryPanelEntry) {
        if (newEntry == currentEntry) return
if (!dirtyPanel) {
            bindEntry(newEntry)
            return
        }
        // لا يُسقَط الاختيار بصمت: حفظ / تجاهل / إلغاء قبل التبديل.
        val ctx = fragment.requireContext()
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.categories_unsaved_dialog_title)
            .setMessage(R.string.categories_unsaved_dialog_message)
            .setPositiveButton(R.string.save) { _, _ ->
                // لا ننتقل إلا بعد نجاح الحفظ فعلاً.
                if (saveCurrent()) bindEntry(newEntry)
            }
            .setNegativeButton(R.string.categories_unsaved_discard) { _, _ ->
                dirtyPanel = false
                bindEntry(newEntry)
            }
            .setNeutralButton(R.string.cancel, null)
            .create()
            .show()
    }

    /** يعرض الفئة المختارة: لوحة الفئة العامّة أو لوحة إعلان المتصل،
     *  ويربط قيم [CategoryPanelEntry] إلى تحكّم العرض. */
    private fun bindEntry(entry: CategoryPanelEntry) {
        currentEntry = entry
        dirtyPanel = false
        if (!entry.isCaller) {
            selectorVisible()
            callerHidden()
            bindCategoryRow(entry)
        } else {
            selectorHidden()
            callerVisible()
            selectCallerLanguage(currentCallerLang)
        }
    }

    private fun selectorVisible() {
        llCallerPanel?.isVisible = false
        llCategoryPanel?.isVisible = true
    }

    private fun callerVisible() {
        llCategoryPanel?.isVisible = false
        llCallerPanel?.isVisible = true
    }

    private fun callerHidden() {
        llCallerPanel?.isVisible = false
    }

    private fun selectorHidden() {
        llCategoryPanel?.isVisible = false
    }

    /** يملأ صف الفئة العامّة بقيم [categoryKey] المحفوظة تحت علم الربط. */
    private fun bindCategoryRow(entry: CategoryPanelEntry) {
        val key = entry.categoryKey
        val context = fragment.requireContext()
        currentPanelLanguage = runCatching {
            settings.getLanguageForCategory(key)
        }.getOrNull() ?: defaultLanguageFor(key)
        if (!languages.contains(currentPanelLanguage)) {
            currentPanelLanguage = languages.firstOrNull() ?: "ar"
        }
        tvCategoryName?.text = context.getString(entry.labelRes)
        tvCategoryDescription?.text = categoryDescription(context, key)

        val savedVoice = runCatching {
            settings.getPreferredVoiceIdForCategory(key)
        }.getOrNull()
        val storedEngine = runCatching {
            settings.getEngineForCategory(key)
        }.getOrNull()
        val voiceEngine = savedVoice?.let {
            catalog.engineOfVoice(
                it,
                currentPanelLanguage,
                preferredEngine = storedEngine
            )
        }
        val storedBelongs = if (storedEngine != null && savedVoice != null) {
            val valid = catalog.voicesFor(currentPanelLanguage, storedEngine)
            if (valid.isNotEmpty()) {
                valid.any { it.name == savedVoice }
            } else {
                VoiceIdContract.isVoiceBelongingToEngine(
                    storedEngine,
                    savedVoice
                )
            }
        } else {
            true
        }
        val effectiveEngine = if (storedEngine != null && !storedBelongs) {
            voiceEngine ?: storedEngine
        } else {
            storedEngine ?: voiceEngine
        }

        val hasEngine = categoryHasDedicatedEngine(key) &&
            categoryEngines.isNotEmpty()
        tvEngineLabel?.isVisible = hasEngine
        spinnerEngine?.isVisible = hasEngine

        bindingInputs = true
        try {
            spinnerEngine?.setSelection(
                engineIndexFor(categoryEngines, effectiveEngine)
            )
        } finally {
            bindingInputs = false
        }

        val displayedEngine = effectiveEngine ?: categoryEngines.getOrNull(
            spinnerEngine?.selectedItemPosition ?: 0
        )?.packageName
        val chosenEngine = if (hasEngine) displayedEngine else null
        lastSelectedEnginePkg = chosenEngine ?: displayedEngine
        updateLanguagesForEngine(chosenEngine)

        refreshVoiceSpinner(effectiveEngine)

        val rate = runCatching { settings.getSpeechRateForCategory(key) }
            .getOrDefault(1.0f)
            .coerceAtLeast(MIN_SPEED_PITCH_FACTOR)
        tvRateValue?.text = RateLabel.of(context, rate)
        val pitch = runCatching { settings.getPitchForCategory(key) }
            .getOrDefault(1.0f)
            .coerceAtLeast(MIN_SPEED_PITCH_FACTOR)
        tvPitchValue?.text = RateLabel.of(context, pitch)
        val volume = runCatching { settings.getVolumeForCategory(key) }
            .getOrDefault(1.0f)
        tvVolumeValue?.text = "${(volume * 100).toInt()}%"
        bindingInputs = true
        try {
            seekRate?.progress = (rate * 100).toInt().coerceIn(0, 200)
            seekPitch?.progress = (pitch * 100).toInt().coerceIn(0, 200)
            seekVolume?.progress = (volume * 100).toInt().coerceIn(0, 100)
        } finally {
            bindingInputs = false
        }
    }

    /** وصف الفئة المقروء أسفل عنوانها. */
    private fun categoryDescription(
        context: android.content.Context,
        key: String
    ): String =
        when (key) {
            SettingsRepository.VOICE_CATEGORY_TIME ->
                context.getString(R.string.voice_category_time_summary)
            SettingsRepository.VOICE_CATEGORY_NUMBERS ->
                context.getString(R.string.voice_category_numbers_summary)
            SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS ->
                context.getString(
                    R.string.voice_category_notifications_summary
                )
            SettingsRepository.VOICE_CATEGORY_EMOJI ->
                context.getString(R.string.voice_category_emoji_summary)
            SettingsRepository.VOICE_CATEGORY_BATTERY ->
                context.getString(R.string.voice_category_battery_summary)
            else -> ""
        }

    /** لغة الفئة إن لم تُحفظ صراحةً: تُستنتج من صوتها المحفوظ عبر الكتالوج،
     *  وإلا فالعربية — منطق [defaultLanguageFor] القديم دون تغيير. */
    private fun defaultLanguageFor(categoryKey: String): String {
        val saved = runCatching {
            settings.getPreferredVoiceIdForCategory(categoryKey)
        }.getOrNull().orEmpty()
        if (saved.isBlank()) return "ar"
        return catalog.languageForSavedVoice(saved) ?: "ar"
    }

    private fun isEmbeddedEngine(pkg: String?): Boolean =
        HostProtocol.isEmbeddedEngine(pkg)

    private fun fetchVoicesOnDemand(
        enginePkg: String,
        engineLabel: String,
        language: String,
        onComplete: () -> Unit
    ) {
        val norm = HostProtocol.normalizeEngineId(enginePkg)
        val context = fragment.context ?: run {
            onComplete()
            return
        }
        catalog.setLoading(enginePkg, true)

        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val voices = withContext(AppDispatchers.io) {
                withTimeoutOrNull(VOICE_FETCH_TIMEOUT_MS) {
                    try {
                        val provider = when (norm) {
                            HostProtocol.ENGINE_VOCALIZER ->
                                EmbeddedProviders.vocalizer(context)
                            HostProtocol.ENGINE_MICROSOFT ->
                                EmbeddedProviders.microsoft(context)
                            HostProtocol.ENGINE_ACAPELA ->
                                EmbeddedProviders.acapela(context)
                            else -> null
                        }
                        if (provider != null) {
                            val loc = Locale.forLanguageTag(language)
                            provider.listVoices(loc).map { desc ->
                                VoiceOption(
                                    name = desc.displayName,
                                    label = desc.displayName,
                                    enginePackage = enginePkg
                                )
                            }
                        } else {
                            val locLang = Locale.forLanguageTag(
                                language
                            ).language
                            val engineVoices =
                                VoiceCatalog.getVoicesForEngine(
                                    context, enginePkg
                                )
                            engineVoices
                                .filter {
                                    val l = LocaleUtils
                                        .normalizeLanguageCode(
                                            it.locale?.language
                                        )
                                    l == LocaleUtils
                                        .normalizeLanguageCode(locLang)
                                }
                                .map {
                                    VoiceOption(
                                        name = it.name,
                                        label = it.name,
                                        enginePackage = enginePkg
                                    )
                                }
                        }
                    } catch (t: Throwable) {
                        // سجّل الفشل في EngineStatusRegistry لتظهر
                        // السبب في الواجهة
                        val msg = t.localizedMessage
                            ?: t.message
                            ?: t.javaClass.simpleName
                        EngineStatusRegistry.noteFailure(
                            norm,
                            "FETCH_ERROR",
                            msg
                        )
                        Log.w(TAG, "On-demand voice fetch error", t)
                        emptyList()
                    }
                } ?: emptyList()
            }
            catalog.setLoading(enginePkg, false)
            if (voices.isNotEmpty()) {
                catalog.addVoicesForEngine(
                    language,
                    enginePkg,
                    engineLabel,
                    voices
                )
            }
            if (fragment.isAdded) {
                onComplete()
            }
        }
    }

    /** لاحقة إصدار الرأس أو الجودة — تُجرَّد قبل مقارنة عائلة الصوت. */
    private val voiceSuffixRegex = Regex(
        """(_\d+-\d+-\d+|[-\s](compact|high|standard|enhanced|premium)|""" +
            """\s*\([^)]*\))$""",
        RegexOption.IGNORE_CASE
    )

    private fun voiceFamily(name: String): String {
        val raw = name.replace(voiceSuffixRegex, "").trim()
        return VoiceIdContract.canonicalVoiceName(raw)
    }

    private fun voiceQuality(name: String): String? {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            lower.contains("high") -> "high"
            lower.contains("compact") -> "compact"
            lower.contains("premium") -> "premium"
            lower.contains("enhanced") -> "enhanced"
            lower.contains("standard") -> "standard"
            else -> null
        }
    }

    private fun actualEngineVoiceNames(enginePkg: String?): List<String>? {
        if (enginePkg.isNullOrBlank()) return null
        val cached = VoiceCatalog.getCachedEngineVoices(enginePkg)
            ?.map { it.name }
            ?.filter { it.isNotBlank() }
        if (!cached.isNullOrEmpty()) return cached
        val ctx = fragment.context ?: return null
        val norm = HostProtocol.normalizeEngineId(enginePkg)
        return when (norm) {
            HostProtocol.ENGINE_VOCALIZER -> {
                val baseDir = VocalizerDownloader.getVocalizerBaseDir(ctx)
                val installed = VocalizerModelCatalog.ITEMS.filter {
                    VocalizerModelCatalog.isVoiceInstalled(baseDir, it)
                }.flatMap {
                    listOf(
                        "${it.voiceName} ${it.quality}",
                        it.displayNameEn,
                        it.voiceName
                    )
                }.distinct()
                installed.takeIf { it.isNotEmpty() }
            }
            HostProtocol.ENGINE_MICROSOFT -> {
                val baseDir = MicrosoftDownloader.getMicrosoftBaseDir(ctx)
                val installed = MicrosoftModelCatalog.getItems(ctx).filter {
                    MicrosoftModelCatalog.isVoiceInstalled(baseDir, it)
                }.flatMap {
                    listOf(it.voiceName, it.displayNameEn)
                }.distinct()
                installed.takeIf { it.isNotEmpty() }
            }
            HostProtocol.ENGINE_ACAPELA -> {
                val voices = AcapelaVoiceRepository.getSnapshot().voices
                    .map { it.voiceName }
                    .filter { it.isNotBlank() }
                    .distinct()
                voices.takeIf { it.isNotEmpty() }
            }
            else -> null
        }
    }

    /**
     * مقارنة الاسم المحفوظ بالأسماء المتاحة وتحديثه عند وجود بديل واضح
     * فقط. لا يُسقط المحفوظ لمصلحة `available.first()` عند غياب التطابق،
     * ولا يُمسح إلا الاسم الوهمي الموثّق (ع٤٠-4) لمحرك مدمج بلا أصوات.
     */
    private fun reconcileSavedVoiceName(
        categoryKey: String,
        available: List<VoiceOption>,
        enginePkg: String? = null
    ) {
        val savedName = settings.getPreferredVoiceIdForCategory(categoryKey)
            ?: return
        if (available.any { it.name.equals(savedName, ignoreCase = true) }) {
            return
        }
        val savedFam = voiceFamily(savedName)
        val savedQual = voiceQuality(savedName)
        if (savedQual != null && available.any {
                voiceFamily(it.name).equals(savedFam, ignoreCase = true) &&
                    voiceQuality(it.name) == savedQual
            }
        ) {
            return
        }

        // ع٤٠-4 (سلوك مقصود موثّق): الاسم الوهمي ar-EG/en-US لمحرك مدمج
        // بلا أصوات متاحة يُمسح لتفشل المعاينة بوضوح بدل نطقٍ صامت.
        // يبقى قبل حارس البند ٧ لأنه ليس «بديلاً» بل تنظيف لاسم وهمي.
        val isEmbedded = isEmbeddedEngine(enginePkg)
        if (isEmbedded &&
            (savedName == "ar-EG" || savedName == "en-US") &&
            available.isEmpty()
        ) {
            Log.w(
                TAG,
                "Clearing legacy dummy voice $savedName " +
                    "for $categoryKey (engine=$enginePkg)"
            )
            settings.setPreferredVoiceIdForCategory(categoryKey, "")
            return
        }

        // بند ٧: لا يُكتب أي بديل إلا إن ثبت غياب المحفوظ من جرد المحرك
        // الكامل. الصوت قد يكون موجوداً لكنه خارج لغة اللوحة الحالية.
        val fullNames = actualEngineVoiceNames(enginePkg)
        val absence = analyzeSavedVoiceAbsence(
            savedName,
            fullNames,
            available.map { it.name }
        )
        Log.i(TAG, "Saved voice absence ($categoryKey, engine=$enginePkg): " +
            absence.summary)
        if (!absence.replacementAllowed) {
            Log.w(
                TAG,
                "لا يُكتب صوت بديل لـ$savedName في $categoryKey: " +
                    "الغياب لم يثبت من جرد المحرك الكامل " +
                    "(engine=$enginePkg)"
            )
            return
        }

        val sameFamily = available.filter { voice ->
            voiceFamily(voice.name).equals(
                voiceFamily(savedName), ignoreCase = true
            )
        }
        val savedQuality = voiceQuality(savedName)
        val match = savedQuality?.let { quality ->
            sameFamily.firstOrNull {
                voiceQuality(it.name)?.equals(quality, ignoreCase = true) ==
                    true
            }
        } ?: sameFamily.firstOrNull()
        if (match != null) {
            Log.i(TAG, "Reconciling voice name: $savedName → ${match.name}")
            settings.setPreferredVoiceIdForCategory(categoryKey, match.name)
            return
        }

        // لا بديل واضح بالاسم/العائلة: جرّب تطابقاً قانونياً
        // ثم تراجع لصوت صالح.
        val canonicalSaved = VoiceIdContract.canonicalVoiceName(savedName)
        val canonicalMatch = available.firstOrNull {
            VoiceIdContract.sameVoiceName(it.name, canonicalSaved) ||
                VoiceIdContract.sameVoiceName(it.name, savedName)
        }
        if (canonicalMatch != null) {
            Log.i(
                TAG,
                "Reconciling voice by canonical match: " +
                    "$savedName → ${canonicalMatch.name}"
            )
            settings.setPreferredVoiceIdForCategory(
                categoryKey, canonicalMatch.name
            )
            return
        }

        val fallback = available.firstOrNull { opt ->
            enginePkg == null ||
                VoiceIdContract.isVoiceBelongingToEngine(enginePkg, opt.name)
        } ?: available.firstOrNull()
        if (fallback != null) {
            Log.w(
                TAG,
                "الصوت المحفوظ $savedName غير متاح في $categoryKey " +
                    "(engine=$enginePkg) — تراجع تلقائي إلى ${fallback.name}"
            )
            settings.setPreferredVoiceIdForCategory(categoryKey, fallback.name)
            runCatching {
                ToastDebouncer.show(
                    fragment.requireContext(),
                    "الصوت المحفوظ غير متاح ($savedName)، " +
                        "تم التراجع إلى ${fallback.name}"
                )
            }
            return
        }

        Log.w(
            TAG,
            "لا مطابقة واضحة للصوت $savedName في $categoryKey " +
                "(engine=$enginePkg) — لا يوجد بديل صالح"
        )
        runCatching {
            ToastDebouncer.show(
                fragment.requireContext(),
                "الصوت المحفوظ غير متاح: $savedName"
            )
        }
    }

    /** يعيد بناء سبnner الأصوات للغة/محرك الفئة الحالية: أصوات (اللغة،
     *  محرك الفئة) مع سقوطٍ منطقي ثم اختيار الصوت المحفوظ تحت علم الربط. */
    private fun refreshVoiceSpinner(forcedEngine: String? = null) {
        val key = currentEntry.categoryKey
        val engine = forcedEngine ?: if (categoryHasDedicatedEngine(key)) {
            val engineIdx = spinnerEngine?.selectedItemPosition ?: -1
            if (engineIdx in categoryEngines.indices) {
                categoryEngines[engineIdx].packageName
            } else {
                runCatching { settings.getEngineForCategory(key) }.getOrNull()
                    ?.takeIf { VisibleEngines.isVisible(it) }
            }
        } else {
            null
        }
        voiceOptions = catalog.voicesFor(currentPanelLanguage, engine)
        if (voiceOptions.isEmpty()) {
            val engineObj = categoryEngines
                .firstOrNull { it.packageName == engine }
            val label = engineObj?.label ?: (engine ?: "Default")
            val targetEngine = engine
                ?: categoryEngines.firstOrNull()?.packageName
            if (targetEngine != null &&
                catalog.reasonFor(targetEngine, currentPanelLanguage) !=
                "جارٍ التحميل"
            ) {
                fetchVoicesOnDemand(
                    targetEngine,
                    label,
                    currentPanelLanguage
                ) {
                    refreshVoiceSpinner(forcedEngine)
                }
            }
        }
        reconcileSavedVoiceName(key, voiceOptions, engine)
        val saved = runCatching {
            settings.getPreferredVoiceIdForCategory(key)
        }.getOrNull()
        bindingInputs = true
        try {
            spinnerVoice?.adapter = simpleAdapter(
                fragment.requireContext(),
                voiceOptions.map { it.label }
            )
            val idx = voiceOptions.indexOfFirst { it.name == saved }
            spinnerVoice?.setSelection(if (idx >= 0) idx else 0)
        } finally {
            bindingInputs = false
        }
    }

    /**
     * يحدّث سبnner اللغات بحيث يعرض اللغات التي يدعمها هذا المحرك فقط
     * (المحرك ينبثق منه لغاته فقط).
     */
    private fun updateLanguagesForEngine(enginePkg: String?) {
        languages = catalog.languagesForEngine(enginePkg)
        languageAdapter = simpleAdapter(
            fragment.requireContext(),
            languages.map { catalog.languageDisplayName(it) }
        )
        spinnerLanguage?.adapter = languageAdapter
        if (!languages.contains(currentPanelLanguage)) {
            currentPanelLanguage = languages.firstOrNull() ?: "ar"
        }
        val langIdx = languages.indexOf(currentPanelLanguage)
        val prevBinding = bindingInputs
        bindingInputs = true
        try {
            spinnerLanguage?.setSelection(if (langIdx >= 0) langIdx else 0)
        } finally {
            bindingInputs = prevBinding
        }
    }

    /** يعيد بناء قوائم اللغات بعد اكتمال الاكتشاف الخلفي ثم يعيد ربط
     *  الفئة المعروضة (المعادل لـ refreshLanguages القديم). */
    internal fun refreshLanguages() {
        if (currentEntry.isCaller) {
            updateCallerLanguages(fragment.requireContext())
            return
        }
        val key = currentEntry.categoryKey
        val engine = if (categoryHasDedicatedEngine(key)) {
            val engineIdx = spinnerEngine?.selectedItemPosition ?: -1
            if (engineIdx in categoryEngines.indices) {
                categoryEngines[engineIdx].packageName
            } else {
                runCatching { settings.getEngineForCategory(key) }.getOrNull()
            }
        } else {
            null
        }
        updateLanguagesForEngine(engine)
        refreshVoiceSpinner(engine)
    }

    /** يعيد تحميل الفئة المعروضة من القيم المحفوظة (بعد استعادة/إعادة
     *  ضبط) — يُصفّر أي تعديلات غير محفوظة سابقة. */
    internal fun reloadCurrent() {
        dirtyPanel = false
        if (currentEntry.isCaller) {
            selectCallerLanguage(currentCallerLang)
        } else {
            bindCategoryRow(currentEntry)
        }
    }

    /**
     * يعيد استكشاف المحركات المثبتة ويحدّث محول السبنر مع الحفاظ على الاختيار
     * (ع٣١-5).
     */
    internal fun refreshCategoryEngines() {
        val context = fragment.context ?: return
        val currentIdx = spinnerEngine?.selectedItemPosition ?: -1
        val currentSelectedPkg = if (currentIdx in categoryEngines.indices) {
            categoryEngines[currentIdx].packageName
        } else {
            runCatching {
                settings.getEngineForCategory(currentEntry.categoryKey)
            }.getOrNull()
        }

        categoryEngines = runCatching {
            EnginePicker.installedEngines(context)
        }.getOrDefault(emptyList()).filter {
            VisibleEngines.isVisible(it.packageName)
        }

        categoryEngineLabels.clear()
        categoryEngineLabels.addAll(categoryEngines.map { it.label })
        engineAdapter.notifyDataSetChanged()

        val newIdx = engineIndexFor(categoryEngines, currentSelectedPkg)
        bindingInputs = true
        try {
            spinnerEngine?.setSelection(newIdx)
        } finally {
            bindingInputs = false
        }
        lastStorageVersion = EmbeddedStorage.version
        refreshVoiceSpinner()
    }

    /** يُستدعى في onResume لتحديث المحركات عند تغيّر التخزين (ع٣١-5). */
    internal fun onResume() {
        refreshCategoryEngines()
    }

    /** حفظٌ صريح: يكتب الفئة المعروضة فقط. للمتصل يكتب فرعيَّ اللغة
     *  معاً (كلاهما محمّل في اللوحة ومحرَّر)، وللفئة الصوتية يكتب
     *  لغتها ومحركها وصوتها وأشرطتها. */
    internal fun saveCurrent(): Boolean {
        val entry = currentEntry
        val saved = if (entry.isCaller) {
            saveCallerCategory()
        } else {
            saveVoiceCategory(entry.categoryKey)
        }
        if (saved) dirtyPanel = false
        return saved
    }

    /** فشل الحفظ يُعلَن بصرياً وسمعياً بسبب واضح — بلا إيهام بالنجاح. */
    private fun announceSaveFailure(reason: String) {
        ToastDebouncer.show(
            fragment.requireContext(), reason, Toast.LENGTH_LONG
        )
        A11ySpeechCoordinator.speakAnnouncement(
            context = fragment.requireContext(),
            text = reason,
            isInterruptAllowed = true,
        )
    }

    private fun saveVoiceCategory(key: String): Boolean {
        val langIdx = spinnerLanguage?.selectedItemPosition ?: -1
        if (langIdx in languages.indices) {
            runCatching {
                settings.setLanguageForCategory(key, languages[langIdx])
            }
        }
        val voiceIdx = spinnerVoice?.selectedItemPosition ?: -1
        if (voiceOptions.isEmpty() || voiceIdx !in voiceOptions.indices) {
            announceSaveFailure(
                fragment.getString(R.string.voice_cannot_save_invalid)
            )
            return false
        }
        val chosenVoice = voiceOptions[voiceIdx]
        if (categoryHasDedicatedEngine(key)) {
            val engineIdx = spinnerEngine?.selectedItemPosition ?: -1
            val selectedEngine =
                categoryEngines.getOrNull(engineIdx)?.packageName
            val owningEngine = chosenVoice.enginePackage
                ?: catalog.engineOfVoice(
                    chosenVoice.name,
                    currentPanelLanguage,
                    preferredEngine = selectedEngine
                )
            val effectiveEngine = selectedEngine ?: owningEngine
            if (effectiveEngine != null && isEmbeddedEngine(effectiveEngine)) {
                val status = EngineStatusRegistry.statusOf(
                    fragment.requireContext(), effectiveEngine
                )
                if (status.state != EngineStatusRegistry.State.READY &&
                    status.state !=
                    EngineStatusRegistry.State.VOICES_PRESENT
                ) {
                    val reason = status.lastError
                        ?: EngineStatusRegistry.labelAr(status.state)
                    // المحرك غير الجاهز: فشل صريح مسموع، ولا نكمل الحفظ
                    // كي لا تتعارض الرسالة مع الفعل (البند ٤).
                    announceSaveFailure(
                        "لا يمكن حفظ $effectiveEngine: $reason"
                    )
                    return false
                }
            }
            if (effectiveEngine != null) {
                val validVoices = catalog.voicesFor(
                    currentPanelLanguage,
                    effectiveEngine
                )
                val belongs = if (validVoices.isNotEmpty()) {
                    // البند ٣: المقارنة غير حساسة لحالة الأحرف منظّمة
                    // من المسافات، كي لا يُرفض صوتٌ مطابق باختلاف الشكل.
                    validVoices.any {
                        it.name.trim().equals(
                            chosenVoice.name.trim(), ignoreCase = true
                        )
                    }
                } else {
                    VoiceIdContract.isVoiceBelongingToEngine(
                        effectiveEngine,
                        chosenVoice.name
                    )
                }
                if (!belongs) {
                    announceSaveFailure(
                        "الصوت المختار لا يتبع هذا المحرك"
                    )
                    return false
                }
                runCatching {
                    settings.setEngineForCategory(
                        key, effectiveEngine
                    )
                }
            }
        }
        runCatching {
            settings.setPreferredVoiceIdForCategory(
                key, chosenVoice.name
            )
        }
        val voiceLang = catalog.languageForSavedVoice(chosenVoice.name)
            ?: catalog.languageOfVoice(chosenVoice.name)
            ?: currentPanelLanguage
        runCatching {
            settings.setLanguageForCategory(key, voiceLang)
        }
        val chosenRate = seekRate?.progress?.speedFactor() ?: 1.0f
        runCatching {
            settings.setSpeechRateForCategory(key, chosenRate)
            if (chosenRate != 1.0f &&
                settings.isFollowReaderRateEnabled()
            ) {
                settings.setFollowReaderRateEnabled(false)
            }
        }
        val chosenPitch = seekPitch?.progress?.speedFactor() ?: 1.0f
        runCatching {
            settings.setPitchForCategory(key, chosenPitch)
        }
        val chosenVol = (seekVolume?.progress ?: 100) / 100f
        runCatching {
            settings.setVolumeForCategory(key, chosenVol)
        }
        return true
    }

    private fun saveCallerCategory(): Boolean {
        // ننفّذ الجانبين معاً ثم نجمع النتيجة كي لا يُلغى أحدهما.
        val arSaved = saveCallerSide(
            spinnerCallerEngineArFor(),
            spinnerCallerVoiceArFor(),
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR
        )
        val enSaved = saveCallerSide(
            spinnerCallerEngineEnFor(),
            spinnerCallerVoiceEnFor(),
            SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN
        )
        return arSaved && enSaved
    }

    /** يكتب محرك وصوت جانبٍ واحدٍ من المتصل (عربي أو إنجليزي) من مواضع
     *  سبنريه الحالية. */
    private fun saveCallerSide(
        engineSpinner: Spinner?,
        voiceSpinner: Spinner?,
        categoryKey: String
    ): Boolean {
        val engineIdx = engineSpinner?.selectedItemPosition ?: -1
        if (engineIdx in categoryEngines.indices) {
            val engine = categoryEngines[engineIdx]
            if (isEmbeddedEngine(engine.packageName)) {
                val status = EngineStatusRegistry.statusOf(
                    fragment.requireContext(), engine.packageName
                )
                if (status.state != EngineStatusRegistry.State.READY &&
                    status.state !=
                    EngineStatusRegistry.State.VOICES_PRESENT
                ) {
                    val reason = status.lastError
                        ?: EngineStatusRegistry.labelAr(status.state)
                    announceSaveFailure(
                        "لا يمكن حفظ ${engine.label}: $reason"
                    )
                    return false
                }
            }
            runCatching {
                settings.setEngineForCategory(
                    categoryKey, engine.packageName
                )
            }
        }
        val callerVoices = callerVoicesFor(categoryKey)
        val voiceIdx = voiceSpinner?.selectedItemPosition ?: -1
        if (callerVoices.isEmpty() || voiceIdx !in callerVoices.indices) {
            announceSaveFailure(
                fragment.getString(R.string.voice_cannot_save_invalid)
            )
            return false
        }
        val voice = callerVoices[voiceIdx]
        runCatching {
            settings.setPreferredVoiceIdForCategory(
                categoryKey, voice.name
            )
            if (categoryKey ==
                SettingsRepository.ANNOUNCE_CATEGORY_CALLER_AR
            ) {
                settings.setCallerAnnouncementArabicVoiceId(voice.name)
            } else if (categoryKey ==
                SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN
            ) {
                settings.setCallerAnnouncementEnglishVoiceId(voice.name)
            }
        }
        return true
    }

    private fun spinnerCallerEngineArFor(): Spinner? =
        fragment.view?.findViewById(R.id.spinner_caller_engine_ar)

    private fun spinnerCallerVoiceArFor(): Spinner? =
        fragment.view?.findViewById(R.id.spinner_caller_voice_ar)

    private fun spinnerCallerEngineEnFor(): Spinner? =
        fragment.view?.findViewById(R.id.spinner_caller_engine_en)

    private fun spinnerCallerVoiceEnFor(): Spinner? =
        fragment.view?.findViewById(R.id.spinner_caller_voice_en)

    /** أصوات جانب متصل محفوظة (caller_ar/caller_en) من كتالوج الفئات —
     *  تُستخدم فقط لحفظ اختيار الـ Spinner الحالي. */
    private fun callerVoicesFor(categoryKey: String): List<VoiceOption> {
        val engine = runCatching {
            settings.getEngineForCategory(categoryKey)
        }.getOrNull()
        val language = if (
            categoryKey == SettingsRepository.ANNOUNCE_CATEGORY_CALLER_EN
        ) {
            "en"
        } else {
            "ar"
        }
        return catalog.voicesFor(language, engine)
    }

    /** معاينة فئة عامّة من قيم العرض الحالية (بند الأوامر 4). */
    private fun previewCurrentCategory() {
        val entry = currentEntry
        if (entry.isCaller) return
        val isArabic = LanguageCode.isArabic(currentPanelLanguage)
        val sampleText = categorySampleText(entry.categoryKey, isArabic)
        val voiceIndex = spinnerVoice?.selectedItemPosition ?: 0
        val voiceName = voiceOptions
            .getOrNull(voiceIndex)?.name.orEmpty()
        val chosenOpt = voiceOptions.getOrNull(voiceIndex)
        val enginePkg = if (categoryHasDedicatedEngine(entry.categoryKey)) {
            val selected = categoryEngines
                .getOrNull(spinnerEngine?.selectedItemPosition ?: 0)
                ?.packageName
            selected ?: chosenOpt?.enginePackage ?: catalog.engineOfVoice(
                voiceName,
                currentPanelLanguage
            )
        } else {
            chosenOpt?.enginePackage ?: catalog.engineOfVoice(
                voiceName,
                currentPanelLanguage
            )
        }
        val canonEngine = enginePkg?.let {
            HostProtocol.normalizeEngineId(it)
        } ?: enginePkg
        fragment.previewSpeech(
            buildPreviewParamsFrom(
                voiceName = voiceName,
                languageTag = currentPanelLanguage,
                enginePkg = canonEngine,
                rateProgress = seekRate?.progress ?: 100,
                pitchProgress = seekPitch?.progress ?: 100,
                volumePercent = seekVolume?.progress ?: 100,
                sampleText = sampleText,
                category = entry.categoryKey
            )
        )
    }

    /** نص عينة الفئة بلغة العرض (مطابق سلوك صف الكتالوج القديم). */
    private fun categorySampleText(
        categoryKey: String,
        isArabic: Boolean
    ): String {
        val res = fragment.resources
        return when {
            !isArabic &&
                categoryKey == SettingsRepository.VOICE_CATEGORY_TIME ->
                res.getString(R.string.sample_text_time_en)
            !isArabic &&
                categoryKey == SettingsRepository.VOICE_CATEGORY_NUMBERS ->
                res.getString(R.string.sample_text_numbers_en)
            !isArabic &&
                categoryKey ==
                    SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS ->
                res.getString(R.string.sample_text_notifications_en)
            !isArabic &&
                categoryKey == SettingsRepository.VOICE_CATEGORY_EMOJI ->
                res.getString(R.string.sample_text_emoji_en)
            !isArabic &&
                categoryKey == SettingsRepository.VOICE_CATEGORY_BATTERY ->
                res.getString(R.string.sample_text_battery_preview)
            !isArabic ->
                res.getString(R.string.sample_text_default_en)
            categoryKey == SettingsRepository.VOICE_CATEGORY_TIME ->
                res.getString(R.string.sample_text_time_ar)
            categoryKey == SettingsRepository.VOICE_CATEGORY_NUMBERS ->
                res.getString(R.string.sample_text_numbers_ar)
            categoryKey ==
                SettingsRepository.VOICE_CATEGORY_NOTIFICATIONS ->
                res.getString(R.string.sample_text_notifications_ar)
            categoryKey == SettingsRepository.VOICE_CATEGORY_EMOJI ->
                res.getString(R.string.sample_text_emoji_ar)
            categoryKey == SettingsRepository.VOICE_CATEGORY_BATTERY ->
                res.getString(R.string.sample_text_battery_preview)
            else -> res.getString(R.string.sample_text_default_ar)
        }
    }

    private fun markDirty() {
        dirtyPanel = true
    }

    /** عنصر القيمة المصاحب لشريط ما عند لقطة نهاية اللمس. */
    private fun valueFor(descriptionRes: Int): TextView? =
        when (descriptionRes) {
        R.string.seek_category_speech_rate -> tvRateValue
        R.string.seek_category_pitch -> tvPitchValue
        else -> tvVolumeValue
    }

    /** يصفّر كل مراجع العرض (بند 4.1) — يُستدعى من onDestroyView. */
    fun cleanup() {
        spinnerSelector = null
        llCategoryPanel = null
        llCallerPanel = null
        llCallerArGroup = null
        llCallerEnGroup = null
        spinnerCallerLang = null
        tvCategoryName = null
        tvCategoryDescription = null
        spinnerLanguage = null
        tvLanguageLabel = null
        spinnerEngine = null
        tvEngineLabel = null
        spinnerVoice = null
        seekRate = null
        tvRateValue = null
        seekPitch = null
        tvPitchValue = null
        seekVolume = null
        tvVolumeValue = null
        btnTest = null
    }

    companion object {
        private const val TAG = "NATEQ_SETTINGS"
    }
}
