package com.aymankhattab.nateq.core.audio.providers

/**
 * حالة الدفء المشتركة لمحرك مايكروسوفت العصبي بدون أي اعتماد أصلي.
 * تبقى في الحزمة الأساسية ليصل إليها [VoiceReadinessCoordinator]
 * و [MicrosoftEmbeddedVoiceProvider] حتى عند غياب وحدة `:neural-engine`.
 */
object NeuralEngineWarmState {

    @Volatile
    private var warmVoiceKey: String? = null

    @Volatile
    private var trimListener: (() -> Unit)? = null

    fun registerTrimListener(listener: (() -> Unit)?) {
        trimListener = listener
    }

    fun isWarmReady(voiceId: String): Boolean {
        val warm = warmVoiceKey ?: return false
        val clean = voiceId.trim()
        if (clean.isEmpty()) return false
        return warm.equals(clean, ignoreCase = true) ||
            warm.contains(clean, ignoreCase = true) ||
            clean.contains(warm, ignoreCase = true) ||
            clean.contains(warm.substringAfter('|'), ignoreCase = true)
    }

    fun noteWarmVoiceLoaded(voiceId: String) {
        warmVoiceKey = voiceId.trim()
    }

    fun noteWarmVoiceClosed() {
        warmVoiceKey = null
    }

    fun trimResources() {
        trimListener?.invoke()
        noteWarmVoiceClosed()
    }
}
