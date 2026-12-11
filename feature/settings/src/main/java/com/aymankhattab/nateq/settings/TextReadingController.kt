package com.aymankhattab.nateq.settings

import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import com.aymankhattab.nateq.core.audio.engine.LatinLanguageDetector
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.engine.PunctuationLevels
import com.aymankhattab.nateq.feature.settings.R
import com.aymankhattab.nateq.util.LanguageCode
import com.aymankhattab.nateq.util.announceCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import java.util.Locale

/** ضابط قسم «قراءة النصوص»: مستوى نطق علامات الترقيم + إبقاء التشكيل. */
internal class TextReadingController(
    private val fragment: VoiceSelectionFragment,
    private val settings: SettingsRepository,
    private val onStatusChanged: () -> Unit
) {

    // مراجع العرض قابلة للتصفير في cleanup() عند تدمير عرض الفصيل
    // (بند 4.1) حتى لا تبقى شجرة العرض القديمة محتجزة في الخلفية.
    private var spinnerPunctuationLevel: Spinner? = null
    private var switchTashkeelPreserved: SwitchMaterial? = null
    private var switchEgyptianSpeechProcessing: SwitchMaterial? = null
    private var switchDynamicSpeed: SwitchMaterial? = null
    private var switchMultiVoiceReader: SwitchMaterial? = null
    private var switchCompleteSentenceBeforeNew: SwitchMaterial? = null
    private var btnSecondaryLanguage: MaterialButton? = null
    private var btnNumberReadingLanguage: MaterialButton? = null

    /** الفاصل اللفظي: «،» لواجهة عربية و«, » لإنجليزية — كانت الفاصلة
     *  العربية تظهر حرفياً في اسم اللغة الاحتياطية بإنجليزية الواجهة. */
    private val listSeparator: String
        get() = if (LanguageCode.isEnglish(Locale.getDefault().language)) {
            ", "
        } else {
            "، "
        }

    fun setup(view: View) {
        spinnerPunctuationLevel =
            view.findViewById(R.id.spinner_punctuation_level)
        switchTashkeelPreserved =
            view.findViewById(R.id.switch_tashkeel_preserved)

        // خيارات مستوى نطق الترقيم (0..2) ثنائية اللغة
        val levelLabels = arrayOf(
            fragment.getString(R.string.punctuation_level_none),
            fragment.getString(R.string.punctuation_level_some),
            fragment.getString(R.string.punctuation_level_all)
        )
        val savedLevel = runCatching { settings.getPunctuationLevel() }
            .getOrDefault(PunctuationLevels.SOME)
            .coerceIn(PunctuationLevels.MIN, PunctuationLevels.MAX)
        spinnerPunctuationLevel?.adapter = ArrayAdapter(
            fragment.requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            levelLabels
        )
        spinnerPunctuationLevel?.setSelection(savedLevel)
        spinnerPunctuationLevel?.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                runCatching {
                    settings.setPunctuationLevel(position)
                }
                onStatusChanged()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        switchTashkeelPreserved?.isChecked =
            runCatching { settings.isTashkeelPreserved() }
                .getOrDefault(false)
        switchTashkeelPreserved?.setOnCheckedChangeListener {
            _, checked ->
            runCatching { settings.setTashkeelPreserved(checked) }
            onStatusChanged()
            fragment.view?.announceCompat(
                fragment.getString(
                    if (checked) R.string.announcement_turned_on
                    else R.string.announcement_turned_off
                )
            )
        }

        switchEgyptianSpeechProcessing =
            view.findViewById(R.id.switch_egyptian_speech_processing)
        switchEgyptianSpeechProcessing?.isChecked = runCatching {
            settings.isEgyptianSpeechProcessingEnabled()
        }.getOrDefault(false)
        switchEgyptianSpeechProcessing?.setOnCheckedChangeListener {
            _, checked ->
            runCatching {
                settings.setEgyptianSpeechProcessingEnabled(checked)
            }
            onStatusChanged()
            fragment.view?.announceCompat(
                fragment.getString(
                    if (checked) R.string.announcement_turned_on
                    else R.string.announcement_turned_off
                )
            )
        }

        switchDynamicSpeed =
            view.findViewById(R.id.switch_dynamic_speed)
        switchDynamicSpeed?.isChecked = runCatching {
            settings.isDynamicSpeedEnabled()
        }.getOrDefault(false)
        switchDynamicSpeed?.setOnCheckedChangeListener {
            _, checked ->
            runCatching { settings.setDynamicSpeedEnabled(checked) }
            onStatusChanged()
            fragment.view?.announceCompat(
                fragment.getString(
                    if (checked) R.string.announcement_turned_on
                    else R.string.announcement_turned_off
                )
            )
        }

        switchMultiVoiceReader =
            view.findViewById(R.id.switch_multi_voice_reader)
        val isMvChecked = runCatching {
            settings.isMultiVoiceReaderEnabled()
        }.getOrDefault(false)
        switchMultiVoiceReader?.isChecked = isMvChecked
        updateMultiVoiceReaderContentDescription(isMvChecked)
        switchMultiVoiceReader?.setOnCheckedChangeListener {
            _, checked ->
            runCatching { settings.setMultiVoiceReaderEnabled(checked) }
            updateMultiVoiceReaderContentDescription(checked)
            onStatusChanged()
            fragment.view?.announceCompat(
                fragment.getString(
                    if (checked) R.string.announcement_turned_on
                    else R.string.announcement_turned_off
                )
            )
        }

        switchCompleteSentenceBeforeNew =
            view.findViewById(R.id.switch_complete_sentence_before_new)
        switchCompleteSentenceBeforeNew?.isChecked = runCatching {
            settings.isCompleteSentenceBeforeNewEnabled()
        }.getOrDefault(true)
        switchCompleteSentenceBeforeNew?.setOnCheckedChangeListener {
            _, checked ->
            runCatching {
                settings.setCompleteSentenceBeforeNewEnabled(checked)
            }
            onStatusChanged()
            fragment.view?.announceCompat(
                fragment.getString(
                    if (checked) R.string.announcement_turned_on
                    else R.string.announcement_turned_off
                )
            )
        }

        // لغة النطق الاحتياطية (بند اللغة الثانية): الكلمات الأجنبية القصيرة
        // غير المتحسَّمة الحُكم ضمن النص العربي تُنطق باللغة المختارة هاهنا
        // عوضاً عن الإنجليزية الافتراضية — حوارُ اختيارٍ من اللغات التي
        // يكشفها الكاشف اللاتيني.
        btnSecondaryLanguage = view.findViewById(R.id.btn_secondary_language)
        val supportedLanguages = LatinLanguageDetector.SUPPORTED_LANGUAGES
        updateSecondaryLanguageLabel(supportedLanguages)
        btnSecondaryLanguage?.setOnClickListener {
            val current = runCatching { settings.getSecondaryLanguage() }
                .getOrDefault(LanguageCode.EN.tag)
            val currentIndex = supportedLanguages.indexOf(current)
                .coerceAtLeast(0)
            val labels = supportedLanguages.map { languageDisplayName(it) }
            MaterialAlertDialogBuilder(fragment.requireContext())
                .setTitle(R.string.secondary_language_dialog_title)
                .setSingleChoiceItems(labels.toTypedArray(), currentIndex) {
                    dialog, which ->
                    val chosen = supportedLanguages[which]
                    runCatching { settings.setSecondaryLanguage(chosen) }
                    updateSecondaryLanguageLabel(supportedLanguages)
                    onStatusChanged()
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .create()
                .also(fragment::trackDialog)
                .show()
        }

        // لغة نطق الأرقام: تلقائي / عربي / إنجليزي
        btnNumberReadingLanguage =
            view.findViewById(R.id.btn_number_reading_language)
        updateNumberReadingLanguageLabel()
        btnNumberReadingLanguage?.setOnClickListener {
            val current = runCatching { settings.getNumberReadingLanguage() }
                .getOrDefault("ar")
            val currentIndex = when (current.lowercase()) {
                "auto" -> 0
                "en" -> 2
                else -> 1
            }
            val options = arrayOf(
                fragment.getString(R.string.number_reading_language_auto),
                fragment.getString(R.string.number_reading_language_arabic),
                fragment.getString(R.string.number_reading_language_english)
            )
            MaterialAlertDialogBuilder(fragment.requireContext())
                .setTitle(R.string.number_reading_language_title)
                .setSingleChoiceItems(options, currentIndex) { dialog, which ->
                    val chosen = when (which) {
                        0 -> "auto"
                        2 -> "en"
                        else -> "ar"
                    }
                    runCatching { settings.setNumberReadingLanguage(chosen) }
                    updateNumberReadingLanguageLabel()
                    onStatusChanged()
                    val announcement = fragment.getString(
                        R.string.number_reading_language_btn,
                        options[which]
                    )
                    fragment.view?.announceCompat(announcement)
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .create()
                .also(fragment::trackDialog)
                .show()
        }

        val switchDiagnostics = view.findViewById<SwitchMaterial>(
            R.id.switch_language_diagnostics
        )
        if (switchDiagnostics != null) {
            switchDiagnostics.isChecked = runCatching {
                settings.isLanguageDiagnosticsEnabled()
            }.getOrDefault(false)
            switchDiagnostics.setOnCheckedChangeListener { _, checked ->
                runCatching { settings.setLanguageDiagnosticsEnabled(checked) }
                val msg = fragment.getString(
                    if (checked) R.string.announcement_turned_on
                    else R.string.announcement_turned_off
                )
                fragment.view?.announceCompat(msg)
            }
        }

        val spinnerSingleLetter = view.findViewById<Spinner>(
            R.id.spinner_single_letter_mode
        )
        if (spinnerSingleLetter != null) {
            val modes = listOf(
                fragment.getString(R.string.single_letter_mode_name),
                fragment.getString(R.string.single_letter_mode_as_written),
                fragment.getString(R.string.single_letter_mode_dictionary)
            )
            spinnerSingleLetter.adapter = ArrayAdapter(
                fragment.requireContext(),
                android.R.layout.simple_spinner_dropdown_item,
                modes
            )
            val currentMode = runCatching {
                settings.getSingleLetterMode()
            }.getOrDefault("name")
            val modeIdx = when (currentMode) {
                "as_written" -> 1
                "dictionary" -> 2
                else -> 0
            }
            spinnerSingleLetter.setSelection(modeIdx)
            spinnerSingleLetter.onItemSelectedListener =
                object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(
                        p: AdapterView<*>?,
                        v: View?,
                        pos: Int,
                        id: Long
                    ) {
                        val selected = when (pos) {
                            1 -> "as_written"
                            2 -> "dictionary"
                            else -> "name"
                        }
                        runCatching {
                            settings.setSingleLetterMode(selected)
                        }
                        onStatusChanged()
                    }

                    override fun onNothingSelected(p: AdapterView<*>?) {}
                }
        }

        val switchNumberSpelled = view.findViewById<SwitchMaterial>(
            R.id.switch_number_voice_spelled_words
        )
        if (switchNumberSpelled != null) {
            switchNumberSpelled.isChecked = runCatching {
                settings.isNumberVoiceSpelledWordsEnabled()
            }.getOrDefault(true)
            switchNumberSpelled.setOnCheckedChangeListener { _, checked ->
                runCatching {
                    settings.setNumberVoiceSpelledWordsEnabled(checked)
                }
                onStatusChanged()
            }
        }
    }

    /** تحديث تسمية زر لغة نطق الأرقام. */
    private fun updateNumberReadingLanguageLabel() {
        val current = runCatching { settings.getNumberReadingLanguage() }
            .getOrDefault("ar")
        val label = when (current.lowercase()) {
            "auto" -> fragment.getString(
                R.string.number_reading_language_auto
            )
            "en" -> fragment.getString(
                R.string.number_reading_language_english
            )
            else -> fragment.getString(
                R.string.number_reading_language_arabic
            )
        }
        btnNumberReadingLanguage?.text =
            fragment.getString(R.string.number_reading_language_btn, label)
    }

    /** يعرض اسم اللغة الحالية الفعلية على زر اللغة الاحتياطية (بند اللغة
     *  الثانية) — خلفيةٌ آمنة على قيمةٍ غير مدعومة من حدثٍ قديم. */
    private fun updateSecondaryLanguageLabel(
        supportedLanguages: List<String>
    ) {
        val stored = runCatching { settings.getSecondaryLanguage() }
            .getOrDefault(LanguageCode.EN.tag)
        val language = supportedLanguages.firstOrNull { it == stored }
            ?: LanguageCode.EN.tag
        btnSecondaryLanguage?.text =
            fragment.getString(R.string.secondary_language_title) +
                listSeparator + languageDisplayName(language)
    }

    /** الاسم المقروء للغة من الموارد — سقوطٌ على الوسام إن لم يُعرَف. */
    private fun languageDisplayName(language: String): String =
        when (language) {
            "en" -> fragment.getString(R.string.language_english)
            "fr" -> fragment.getString(R.string.language_french)
            "de" -> fragment.getString(R.string.language_german)
            "es" -> fragment.getString(R.string.language_spanish)
            else -> language
        }

    private fun updateMultiVoiceReaderContentDescription(checked: Boolean) {
        val baseDesc = fragment.getString(R.string.multi_voice_reader_enabled)
        val stateDesc = fragment.getString(
            if (checked) R.string.toggle_on else R.string.toggle_off
        )
        switchMultiVoiceReader?.contentDescription = "$baseDesc، $stateDesc"
    }

    /** يصفّر مراجع العرض (بند 4.1) — يُستدعى من onDestroyView. */
    fun cleanup() {
        spinnerPunctuationLevel = null
        switchTashkeelPreserved = null
        switchCompleteSentenceBeforeNew = null
        btnSecondaryLanguage = null
        btnNumberReadingLanguage = null
    }
}