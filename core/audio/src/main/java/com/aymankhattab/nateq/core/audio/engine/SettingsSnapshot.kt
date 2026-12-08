package com.aymankhattab.nateq.core.audio.engine

import com.aymankhattab.nateq.core.audio.accessibility.FeatureFlags
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.core.engine.AudioExpansionLevels
import com.aymankhattab.nateq.util.LanguageCode

/**
 * لقطة غير قابلة للتغيير من إعدادات خدمة النطق في الذاكرة؛ تُبنى عند
 * [NateqTtsService.onCreate] وتُحدَّث عبر مستمع تغيّر التفضيلات فقط دون أي
 * فحص أو قراءة لملف الإعدادات أثناء [NateqTtsService.onSynthesizeText].
 */
internal data class SettingsSnapshot(
    val audioExpansionLevel: Int = AudioExpansionLevels.DEFAULT,
    val audioReverbEnabled: Boolean = false,
    val audioEffectsDisabledCategories: Set<String> = emptySet(),
    val appProfilesEnabled: Boolean = false,
    val contactVoicesEnabled: Boolean = false,
    val readMoreFeatureEnabled: Boolean = false,
    val readMoreAllowedPackages: Set<String> = emptySet(),
    val languageDiagnosticsEnabled: Boolean = false,
    val secondaryLanguage: String = LanguageCode.EN.tag,
    val numberReadingLanguage: String = LanguageCode.AR.tag,
    val emojiPronunciationEnabled: Boolean = false,
    val followReaderRateEnabled: Boolean = false,
    val dynamicSpeedEnabled: Boolean = false,
    val multiVoiceReaderEnabled: Boolean = false,
    val speechBoostEnabled: Boolean = false,
    val speechBoostValue: Float = 1.0f,
    val volumeBoostEnabled: Boolean = false,
    val volumeBoostValue: Float = 1.0f,
    val shakeToStopEnabled: Boolean = false,
    val proximitySilenceEnabled: Boolean = false,
    val fallbackVoiceSpokenAlertEnabled: Boolean = true,
    val languageFilterEnabled: Boolean = false,
    val languageFilterSet: Set<String> = emptySet(),
    val engineFilterEnabled: Boolean = false,
    val engineFilterSet: Set<String> = emptySet()
) {
    companion object {
        val LANGUAGE_FILTER_KEYS = setOf(
            SettingsRepository.KEY_FILTER_LANGUAGES_ENABLED,
            SettingsRepository.KEY_FILTER_LANGUAGES_SET
        )

        val ENGINE_FILTER_KEYS = setOf(
            SettingsRepository.KEY_FILTER_ENGINES_ENABLED,
            SettingsRepository.KEY_FILTER_ENGINES_SET
        )

        fun from(settings: SettingsRepository): SettingsSnapshot =
            SettingsSnapshot(
                audioExpansionLevel = runCatching {
                    settings.getAudioExpansionLevel()
                }.getOrDefault(AudioExpansionLevels.DEFAULT),
                audioReverbEnabled = runCatching {
                    settings.isAudioReverbEnabled()
                }.getOrDefault(false),
                audioEffectsDisabledCategories = runCatching {
                    settings.getAudioEffectsDisabledCategories().toSet()
                }.getOrDefault(emptySet()),
                appProfilesEnabled = runCatching {
                    settings.isAccessibilityFeatureEnabled(
                        FeatureFlags.FEATURE_APP_PROFILES
                    )
                }.getOrDefault(false),
                contactVoicesEnabled = runCatching {
                    settings.isAccessibilityFeatureEnabled(
                        FeatureFlags.FEATURE_CONTACT_VOICES
                    )
                }.getOrDefault(false),
                readMoreFeatureEnabled = runCatching {
                    settings.isAccessibilityFeatureEnabled(
                        FeatureFlags.FEATURE_READ_MORE_EXPAND
                    )
                }.getOrDefault(false),
                readMoreAllowedPackages = runCatching {
                    settings.getReadMoreAllowedPackages().toSet()
                }.getOrDefault(emptySet()),
                languageDiagnosticsEnabled = runCatching {
                    settings.isLanguageDiagnosticsEnabled()
                }.getOrDefault(false),
                secondaryLanguage = runCatching {
                    settings.getSecondaryLanguage()
                }.getOrDefault(LanguageCode.EN.tag),
                numberReadingLanguage = runCatching {
                    settings.getNumberReadingLanguage()
                }.getOrDefault(LanguageCode.AR.tag),
                emojiPronunciationEnabled = runCatching {
                    settings.isEmojiPronunciationEnabled()
                }.getOrDefault(false),
                followReaderRateEnabled = runCatching {
                    settings.isFollowReaderRateEnabled()
                }.getOrDefault(false),
                dynamicSpeedEnabled = runCatching {
                    settings.isDynamicSpeedEnabled()
                }.getOrDefault(false),
                multiVoiceReaderEnabled = runCatching {
                    settings.isMultiVoiceReaderEnabled()
                }.getOrDefault(false),
                speechBoostEnabled = runCatching {
                    settings.isSpeechBoostEnabled()
                }.getOrDefault(false),
                speechBoostValue = runCatching {
                    settings.getSpeechBoostValue()
                }.getOrDefault(1.0f),
                volumeBoostEnabled = runCatching {
                    settings.isVolumeBoostEnabled()
                }.getOrDefault(false),
                volumeBoostValue = runCatching {
                    settings.getVolumeBoostValue()
                }.getOrDefault(1.0f),
                shakeToStopEnabled = runCatching {
                    settings.isShakeToStopEnabled()
                }.getOrDefault(false),
                proximitySilenceEnabled = runCatching {
                    settings.isProximitySilenceEnabled()
                }.getOrDefault(false),
                fallbackVoiceSpokenAlertEnabled = runCatching {
                    settings.isFallbackVoiceSpokenAlertEnabled()
                }.getOrDefault(true),
                languageFilterEnabled = runCatching {
                    settings.isLanguageFilterEnabled()
                }.getOrDefault(false),
                languageFilterSet = runCatching {
                    settings.getLanguageFilterSet().toSet()
                }.getOrDefault(emptySet()),
                engineFilterEnabled = runCatching {
                    settings.isEngineFilterEnabled()
                }.getOrDefault(false),
                engineFilterSet = runCatching {
                    settings.getEngineFilterSet().toSet()
                }.getOrDefault(emptySet())
            )
    }
}
