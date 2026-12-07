package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import android.widget.Toast
import com.aymankhattab.nateq.core.audio.announcement.LoudnessStage
import com.aymankhattab.nateq.core.audio.engine.SpeechFallbackTracker
import com.aymankhattab.nateq.core.audio.engine.UnifiedSpeechTracker
import com.aymankhattab.nateq.core.audio.engine.VoiceResolutionPolicy
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.enginehost.HostWarmStatusRegistry
import com.aymankhattab.nateq.core.audio.enginehost.VocalizerHostSession
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.util.LocaleUtils
import com.aymankhattab.nateq.util.LanguageCode
import com.aymankhattab.nateq.util.VoiceIdContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * مزود صوت محرك Nuance Vocalizer Expressive 2 (Embedded Engine) —
 * **لا تُحمَّل المكتبة الأصلية في هذه العملية أبداً** (ع٢٩-5): كل
 * نداء (تهيئة/قائمة أصوات/نطق) يمرّ عبر [EngineHostClient] إلى
 * `:engine_host`، فيه يعيش `VocalizerEngine` وحده؛ فإن انهار
 *JNI قُتلت تلك العملية فقط.
 */
class VocalizerEmbeddedVoiceProvider(
    private val context: Context,
    private val customVoiceDir: File? = null
) : VoiceProvider {

    companion object {
        private const val TAG = "VocalizerEmbedded"
        const val PROVIDER_ID = "vocalizer_embedded"

        /**
         * هل جُرّبت إعادةُ المحاولة التلقائية بعد علامة انهيارٍ في هذه
         * العملية؟ **مرّة واحدة فقط:** العلامةُ الحقيقية تعني انهياراً
         * أصلياً أثناء `init`، فتكرارُ المحاولة في كل نداء يُدخل المضيف
         * في حلقة انهيار. أمّا العلامةُ البائتة (بعد [HostProtocol.
         * MARKER_TTL_MS]) فقد مُسحت في [HostProtocol.hasMarker] فلم
         * يصلنا رمزها أصلاً.
         */
        private val crashRetryDone = AtomicBoolean(false)

        /** تصفير حارس إعادة المحاولة — للاختبارات فقط. */
        internal fun resetCrashRetryForTest() {
            crashRetryDone.set(false)
        }

        /**
         * بند ٨: هل أُنشئ عميل TTS المستقل لتنبيه الفشل في هذه العملية؟
         * سطر «استثناء مستقل» في التقرير مشروط بهذه الحالة، لأن العميل
         * لا يُنشأ إلا عند فشل نطق فعلي؛ وادّعاء وجوده دائماً كان يُوهم
         * القارئ بوجود عميل ثانٍ لا يعيش في الواقع.
         */
        @Volatile
        private var independentFailureTtsUsed = false

        /** يُنادى عند الإنشاء الفعلي لعميل تنبيه الفشل المستقل. */
        fun markIndependentFailureTtsUsed() {
            independentFailureTtsUsed = true
        }

        fun independentFailureTtsWasUsed(): Boolean =
            independentFailureTtsUsed

        /** تصفير الحالة — للاختبارات فقط. */
        fun resetIndependentFailureTtsForTest() {
            independentFailureTtsUsed = false
        }

        fun resolveDataDir(context: Context): File? =
            VocalizerEmbeddedVoiceProvider(context).resolveDataDir()

        /**
         * بند 12: إعلان مسموع فعلي (أفضل جهد) لفشل الصوت مع الحفاظ على
         * سبب الخطأ، عبر تنبيه مرئي ومحاولة نطق بنظام TTS الافتراضي.
         */
        internal fun announceVoiceFailureAudibly(
            context: Context,
            message: String
        ) {
            val appCtx = context.applicationContext ?: context
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    Toast.makeText(
                        appCtx, message, Toast.LENGTH_LONG
                    ).show()
                }
                runCatching {
                    // استثناء مقصود من SharedTtsClient: هذا تنبيه فشل لمرة
                    // واحدة يملك دورة حياة خاصة (stop/shutdown بعد 6000ms
                    // من الخيط الرئيسي). مشاركته تعني أن إغلاق
                    // مرجع واحد من شاشة أخرى قد يقطع تنبيه الفشل أو يُبقي
                    // المستمع مسجلاً بعد انتهاء الخدمة. يُسجَّل في تقرير
                    // التشخيص كعميل مستقل وحيد.
                    markIndependentFailureTtsUsed()
                    var tts: TextToSpeech? = null
                    tts = TextToSpeech(appCtx) { status ->
                        if (status == TextToSpeech.SUCCESS) {
                            runCatching {
                                tts?.language =
                                    Locale.forLanguageTag("ar")
                                tts?.speak(
                                    message,
                                    TextToSpeech.QUEUE_FLUSH,
                                    null,
                                    "nateq_voice_fail"
                                )
                            }
                        } else {
                            runCatching { tts?.shutdown() }
                        }
                    }
                    Handler(Looper.getMainLooper()).postDelayed({
                        runCatching { tts?.stop() }
                        runCatching { tts?.shutdown() }
                    }, 6000L)
                }
            }
        }
    }

    /**
     * ع٣١-2: تحديد مجلد البيانات الفعلي لـ Vocalizer.
     */
    fun resolveDataDir(): File? {
        EmbeddedStorage.migrateExternalToInternal(
            context,
            EmbeddedStorage.Engine.VOCALIZER
        )
        return findDataDir()
    }

    override val providerId: String = PROVIDER_ID
    override val displayName: String = "Vocalizer Expressive 2 (مدمج)"

    /** معرّف الطلب الجاري — لربط قياسات المشغل به لا بسجلٍ قديم. */
    @Volatile
    private var activeRequestId: String? = null

    override fun currentSpeechCorrelationId(): String? = activeRequestId

    /** مسار بيانات مُتحقق منه يُعاد استخدامه (بلا مسح قرصي متكرر). */
    @Volatile
    private var cachedDataPath: String? = null

    /** كل مجلدات البحث من المصدر الموحّد (ع٢٩-3) — بلا مسارات خام. */
    private fun searchDirs(): List<File> {
        val extra = listOfNotNull(customVoiceDir)
        return EmbeddedStorage.allSearchDirs(
            context,
            EmbeddedStorage.Engine.VOCALIZER,
            extra
        )
    }

    /**
     * يبحث عن مجلد فيه ملفات بيانات Vocalizer (.dat/.hdr) لصوت مكتمل.
     * فحصُ قرصٍ فقط — لا يلمس المكتبة الأصلية ولا المضيف ولا يُنشئ مجلدات.
     */
    private fun findDataDir(): File? {
        for (dir in searchDirs()) {
            if (VocalizerVoiceManifest.hasCompleteVoice(dir)) {
                return dir
            }
        }
        return null
    }

    /**
     * ع٣١-4: فحص خفيف لا يلمس المكتبة الأصلية — يعود true
     * فقط عند وجود صوت مكتمل واحد على الأقل (.hdr + .dat >= 1MB).
     */
    override fun isConfigured(): Boolean {
        if (customVoiceDir != null) {
            if (!VocalizerModuleProvider.isAvailable(context)) {
                return false
            }
            return EmbeddedStorage.inventory(
                context,
                EmbeddedStorage.Engine.VOCALIZER,
                listOfNotNull(customVoiceDir)
            ).isCompleteVoicePresent
        }
        val snapshot = VocalizerVoiceRepository.getSnapshot()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!snapshot.isLoaded) {
                VocalizerVoiceRepository.triggerBackgroundRefresh(context)
                return false
            }
            return snapshot.isConfigured &&
                VocalizerModuleProvider.isAvailable(context)
        }
        if (!VocalizerModuleProvider.isAvailable(context)) {
            return false
        }
        return if (snapshot.isLoaded) {
            snapshot.isConfigured
        } else {
            EmbeddedStorage.inventory(
                context,
                EmbeddedStorage.Engine.VOCALIZER
            ).isCompleteVoicePresent
        }
    }

    /**
     * ع٢٩-5: تهيئة المحرّك **في المضيف**. المسار يُحقَن مرة واحدة،
     * ثم يُستدعى init عند كل نطق/قائمة حتى يعود المضيف المُعاد
     * تشغيله (session جديدة) إلى جاهزيته بنداءٍ واحد سريع.
     */
    private suspend fun ensureInitialized(): Boolean {
        if (!VocalizerModuleProvider.isAvailable(context)) {
            EngineStatusRegistry.record(
                PROVIDER_ID,
                EngineStatusRegistry.State.NOT_INSTALLED,
                code = "MODULE_NOT_INSTALLED",
                message = "محرك Vocalizer غير مثبت، اضغط للتنزيل"
            )
            return false
        }
        if (cachedDataPath == null) {
            // ع٢٩-3: تُنجَز هجرة المجلد الخارجي قبل البحث.
            EmbeddedStorage.migrateExternalToInternal(
                context,
                EmbeddedStorage.Engine.VOCALIZER
            )
            // ع٢٩-2 (6): بلا مجلد بيانات صالح لا ننشئ محركاً أصلاً.
            val dataDir = findDataDir()
            if (dataDir == null) {
                Log.w(
                    TAG,
                    "No Vocalizer data dir (.dat/.hdr) found — " +
                        "engine will not be created"
                )
                EngineStatusRegistry.record(
                    PROVIDER_ID,
                    EngineStatusRegistry.State.NOT_INSTALLED,
                    message = "لا ملفات أصوات Vocalizer على القرص"
                )
                return false
            }
            cachedDataPath = dataDir.absolutePath
        }
        val prevState = EngineStatusRegistry.statusOf(PROVIDER_ID)?.state
        EngineStatusRegistry.noteInitPending(PROVIDER_ID)
        val dataDir = cachedDataPath.orEmpty()
        var result = EngineHostClient.init(
            context,
            HostProtocol.ENGINE_VOCALIZER,
            dataDir
        )
        // **شفاءٌ تلقائي من علامة انهيارٍ عالقة:** علامةٌ كُتبت ثم قُتلت
        // العملية قبل محوها (LMK/ANR/إغلاق قسري) كانت تُبقي المحرّك
        // «فاشل التهيئة» أبداً مع سلامة بياناته. إن كانت العلامة حديثة
        // فعلاً فإعادةُ المحاولة الواحدة تكشفها: ينهار المضيف وحده ولا
        // تتكرر المحاولة في هذه العملية.
        if (!result.ok &&
            result.code == HostProtocol.CODE_CRASHED_LAST_RUN &&
            crashRetryDone.compareAndSet(false, true)
        ) {
            Log.w(
                TAG,
                "علامة انهيار عالقة — محوها وإعادة محاولة واحدة"
            )
            HostProtocol.clearMarker(
                context.filesDir,
                HostProtocol.ENGINE_VOCALIZER
            )
            result = EngineHostClient.init(
                context,
                HostProtocol.ENGINE_VOCALIZER,
                dataDir,
                force = true
            )
        }
        if (!result.ok) {
            Log.e(
                TAG,
                "تهيئة المضيف فشلت [${result.code}]: ${result.message}"
            )
            EngineStatusRegistry.noteFailure(
                PROVIDER_ID,
                result.code,
                result.message
            )
            return false
        }
        EngineStatusRegistry.noteReady(PROVIDER_ID)
        // ع٣٠-9: إبطال الكاش فقط عند الانتقال إلى READY من غيرها
        if (prevState != EngineStatusRegistry.State.READY) {
            EnginePicker.invalidateAfterStorageChange()
        }
        return true
    }

    override suspend fun listVoices(locale: Locale): List<VoiceDescriptor> {
        return withContext(Dispatchers.IO) {
            if (!ensureInitialized()) {
                // بند 5: عدم إرجاع قائمة فارغة بلا سبب واضح للواجهة.
                val st = EngineStatusRegistry.statusOf(context, PROVIDER_ID)
                val reason = st.lastError ?: st.code
                if (reason.isNullOrBlank()) {
                    val msg =
                        "تعذّرت تهيئة محرك Vocalizer أو لم " +
                            "يُعثر على بيانات أصوات"
                    EngineStatusRegistry.noteFailure(
                        PROVIDER_ID, "NOT_INITIALIZED", msg
                    )
                    Log.w(TAG, "listVoices: غير مهيّأ — $msg")
                } else {
                    Log.w(TAG, "listVoices: غير مهيّأ — $reason")
                }
                return@withContext emptyList()
            }
            val result = EngineHostClient.listVoices(
                context,
                HostProtocol.ENGINE_VOCALIZER
            )
            result.failure?.let { failure ->
                val msg = failure.message
                    ?: "فشل جلب أصوات Vocalizer"
                Log.e(
                    TAG,
                    "قائمة أصوات المضيف فشلت " +
                        "[${failure.code}]: $msg"
                )
                EngineStatusRegistry.noteFailure(
                    PROVIDER_ID,
                    failure.code,
                    msg
                )
                // بند 5: تمرير سبب الفشل للواجهة عبر سجل الحالة.
                return@withContext emptyList()
            }
            result.voices.mapNotNull { voice ->
                val name = voice.name.ifBlank { return@mapNotNull null }
                val rawLang = voice.langTag
                // بند 6: تسجيل اسم الصوت واللغة الخام لكل صوت.
                Log.i(
                    TAG,
                    "listVoices voice: name=$name rawLang=$rawLang"
                )

                // ع٣١-10 (4): langTag القادم من المضيف هو مصدر اللغة؛
                // تطبيع الوسم إلى BCP-47 صحيح (بند 6).
                val normalizedTag = LocaleUtils.toBcp47Tag(rawLang)
                    ?.takeIf { it.isNotBlank() }
                    ?: rawLang.takeIf { it.isNotBlank() }
                val voiceLocale = if (!normalizedTag.isNullOrBlank()) {
                    runCatching {
                        Locale.forLanguageTag(normalizedTag)
                    }.getOrDefault(locale)
                } else {
                    // بند 5: اشتقاق اللغة عند فراغها وتسجيل ذلك.
                    val derived = LocaleUtils.toBcp47Tag(name)
                        ?: locale.toLanguageTag()
                    Log.w(
                        TAG,
                        "listVoices: لغة فارغة للصوت $name، " +
                            "اشتُقّت: $derived"
                    )
                    runCatching {
                        Locale.forLanguageTag(derived)
                    }.getOrDefault(locale)
                }

                // البند 6: طَبِّع رمز اللغة قبل المقارنة كي تُقبل
                // الصيغ الثلاثية (ara/enu/…) والثنائية (ar/en) معاً.
                // إصلاح 1.6.142 (ع4): استنتاج لغة مفقودة (مثل Mariam→ara/ar)
                // أو لغة المحرك الافتراضية لمنع مجموعة لغة فارغة.
                val inferredLocale = resolveVoiceLocale(
                    candidate = voiceLocale,
                    rawLang = rawLang,
                    voiceId = voice.id,
                    voiceName = name,
                    fallback = locale
                )
                val requestedLang = locale.language.takeIf {
                    it.isNotBlank()
                }?.let { LocaleUtils.normalizeLanguageCode(it) }
                val voiceLangCode = LocaleUtils.normalizeLanguageCode(
                    inferredLocale.toLanguageTag().ifBlank { rawLang }
                )
                val matchesLang = requestedLang == null ||
                    voiceLangCode.equals(requestedLang, ignoreCase = true)
                if (!matchesLang) return@mapNotNull null

                VoiceDescriptor(
                    id = voice.id,
                    providerId = PROVIDER_ID,
                    displayName = name,
                    locale = inferredLocale
                )
            }
        }
    }


    /**
     * يضمن أن يكون للغة الصوت قيمة غير فارغة. عند غياب اللغة يستنتجها من
     * المعرّف/الاسم (مثل Mariam → ara/ar)، وإلا يستخدم لغة المحرك/السياق
     * الافتراضية [fallback]، منعاً لمجموعة لغة فارغة.
     */
    private fun resolveVoiceLocale(
        candidate: Locale,
        rawLang: String,
        voiceId: String,
        voiceName: String,
        fallback: Locale
    ): Locale {
        if (candidate.language.isNotBlank()) return candidate
        val inferredTag = inferLanguageTag(voiceId, voiceName, rawLang)
            ?: fallback.toLanguageTag()
                .takeIf { fallback.language.isNotBlank() }
            ?: LanguageCode.AR.tag
        return runCatching { Locale.forLanguageTag(inferredTag) }
            .getOrDefault(fallback)
            .takeIf { it.language.isNotBlank() }
            ?: Locale.forLanguageTag(LanguageCode.AR.tag)
    }

    private fun inferLanguageTag(
        voiceId: String,
        voiceName: String,
        rawLang: String
    ): String? {
        val combined = "$voiceId $voiceName $rawLang"
        if (combined.contains("mariam", ignoreCase = true)) {
            return LanguageCode.AR.tag
        }
        if (combined.contains("tarik", ignoreCase = true) ||
            combined.contains("salma", ignoreCase = true) ||
            combined.contains("leila", ignoreCase = true) ||
            combined.contains("mehdi", ignoreCase = true)
        ) {
            return LanguageCode.AR.tag
        }
        val normalized = LocaleUtils.toBcp47Tag(rawLang)
            ?.takeIf { it.isNotBlank() }
            ?: LocaleUtils.toBcp47Tag(voiceName)
            ?: LocaleUtils.toBcp47Tag(voiceId)
        val tag = normalized?.let { Locale.forLanguageTag(it) }
        return tag?.toLanguageTag()?.takeIf { tag.language.isNotBlank() }
    }

    private fun providerForFallbackEngine(engineId: String?): VoiceProvider? =
        when (engineId) {
            AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
            HostProtocol.ENGINE_ACAPELA,
            "acapela" -> AcapelaEmbeddedVoiceProvider(context)
            MicrosoftEmbeddedVoiceProvider.PROVIDER_ID,
            HostProtocol.ENGINE_MICROSOFT,
            "microsoft" -> MicrosoftEmbeddedVoiceProvider(context)
            SystemVoiceProvider.SYSTEM_PROVIDER_ID,
            "system" -> SystemVoiceProvider(context)
            else -> null
        }

    /**
     * بند 3: عند VOICE_NOT_FOUND أو LOAD_VOICE_FAILED لمقطع إنجليزي،
     * يعيد المحاولة مرة واحدة بالصوت المُصلَح لنفس اللغة (بمحرك آخر إن
     * لزم)، وإن غاب أي صوت إنجليزي مثبت يعلن بالعربية ويسجل actualVoice=null.
     */
    private suspend fun retryEnglishVoiceOnceOrAnnounceMissing(
        text: String,
        requestedId: String,
        failedVoiceId: String?,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        onFormatInfo: (sampleRateInHz: Int, channelCount: Int) -> Unit,
        chunkConsumer: (ByteArray, Int) -> Unit,
        category: String?
    ): Boolean {
        val (repEngine, repVoice) = VoiceResolutionPolicy.repairLanguageVoice(
            context = context,
            languageTag = LanguageCode.EN.tag,
            engine = PROVIDER_ID,
            voiceId = requestedId
        )
        if (!repVoice.isNullOrBlank() &&
            (!repVoice.equals(failedVoiceId, true) ||
                (repEngine != null && repEngine != PROVIDER_ID))
        ) {
            val useSameEngine = repEngine.isNullOrBlank() ||
                repEngine == PROVIDER_ID ||
                repEngine == HostProtocol.ENGINE_VOCALIZER ||
                repEngine == "vocalizer"
            if (useSameEngine) {
                var produced = false
                val retryRes = EngineHostClient.synthesize(
                    context = context,
                    engineId = HostProtocol.ENGINE_VOCALIZER,
                    voiceId = repVoice,
                    text = text,
                    rate = speechRate,
                    pitch = pitch,
                    volume = volume,
                    onFormatInfo = onFormatInfo,
                    onAudioChunk = { b, len ->
                        if (len > 0) produced = true
                        chunkConsumer(b, len)
                    }
                )
                if (retryRes.ok && produced) {
                    runCatching {
                        SpeechFallbackTracker.record(
                            text = text,
                            languageTag = LanguageCode.EN.tag,
                            requestedEngine = PROVIDER_ID,
                            requestedVoice = requestedId,
                            actualEngine = PROVIDER_ID,
                            actualVoice = repVoice,
                            isFallback = true,
                            fallbackReason = "إعادة محاولة صوت إنجليزي مثبت",
                            source = category ?: "VocalizerEmbedded"
                        )
                    }
                    return true
                }
            } else {
                val altProvider = providerForFallbackEngine(repEngine)
                if (altProvider != null) {
                    var produced = false
                    runCatching {
                        altProvider.synthesize(
                            text = text,
                            voice = VoiceDescriptor(
                                id = repVoice,
                                providerId = altProvider.providerId,
                                displayName = repVoice,
                                locale = Locale.US
                            ),
                            speechRate = speechRate,
                            pitch = pitch,
                            volume = volume,
                            onFormatInfo = onFormatInfo,
                            onAudioChunk = { b, len ->
                                if (len > 0) produced = true
                                chunkConsumer(b, len)
                            },
                            enginePackage = repEngine,
                            voiceLocale = Locale.US,
                            desiredVoiceName = repVoice,
                            category = category
                        )
                    }
                    if (produced) {
                        runCatching {
                            SpeechFallbackTracker.record(
                                text = text,
                                languageTag = LanguageCode.EN.tag,
                                requestedEngine = PROVIDER_ID,
                                requestedVoice = requestedId,
                                actualEngine = repEngine,
                                actualVoice = repVoice,
                                isFallback = true,
                                fallbackReason = "تحويل الإنجليزية لمحرك مثبت",
                                source = category ?: "VocalizerEmbedded"
                            )
                        }
                        return true
                    }
                }
            }
        }
        val missingMsg = "صوت الإنجليزية غير مثبت على الجهاز"
        Log.e(TAG, "$missingMsg (requested=$requestedId)")
        EngineStatusRegistry.noteFailure(
            PROVIDER_ID, "VOICE_NOT_FOUND", missingMsg
        )
        announceVoiceFailureAudibly(context, missingMsg)
        runCatching {
            SpeechFallbackTracker.record(
                text = text,
                languageTag = LanguageCode.EN.tag,
                requestedEngine = PROVIDER_ID,
                requestedVoice = requestedId,
                actualEngine = PROVIDER_ID,
                actualVoice = null,
                isFallback = true,
                fallbackReason = missingMsg,
                source = category ?: "VocalizerEmbedded"
            )
        }
        runCatching {
            SettingsRepository.create(context)
                .setLastFallbackFailureInfo(missingMsg)
        }
        return false
    }

    override suspend fun synthesize(
        text: String,
        voice: VoiceDescriptor,
        speechRate: Float,
        pitch: Float,
        volume: Float,
        onFormatInfo: (sampleRateInHz: Int, channelCount: Int) -> Unit,
        onAudioChunk: (ByteArray, Int) -> Unit,
        enginePackage: String?,
        voiceLocale: Locale?,
        desiredVoiceName: String?,
        category: String?
    ) {
        withContext(Dispatchers.IO) {
            if (!ensureInitialized()) {
                Log.e(TAG, "Cannot synthesize: host not initialized")
                return@withContext
            }
            val requestedLocale = voiceLocale ?: voice.locale
            val isEnglishSegment = LanguageCode.isEnglish(
                requestedLocale.language
            ) || LanguageCode.isEnglish(
                VoiceResolutionPolicy.languageOfVoiceId(
                    desiredVoiceName ?: voice.id
                ).orEmpty()
            )
            var englishRetryUsed = false
            // بند 2/4: مرّر هوية الصوت المثبت المحدد للمستخدم (معرّف
            // المتغيّر/الهيدر) إن وُجدت، ولا تعتمد على معرّف لغة فقط.
            val requestedId = desiredVoiceName?.takeIf { it.isNotBlank() }
                ?: voice.id.takeIf { it.isNotBlank() }
                ?: voice.displayName
            val rawName = requestedId.removePrefix("vocalizer_").trim()
            // المضيف (`listVoices`) مصدر الأصوات المثبتة فعلياً.
            val installedDescriptors = runCatching {
                listVoices(requestedLocale)
            }.getOrDefault(emptyList())
            val installed = installedDescriptors.map {
                InstalledVocalizerVoice(
                    name = it.displayName,
                    language = it.locale.language
                )
            }
            val resolution = resolveInstalledVocalizerVoice(
                context = context,
                requestedName = rawName,
                requestedLanguage = requestedLocale.language,
                installed = installed
            )
            // إن لم يُطابق المطلوب ولم يكن اسم الصوت محدداً من المستخدم
            // (معرّف لغة فقط) فلا نختار بديلاً بصمتاً (بند 2).
            val targetVoiceId = when {
                resolution.matched -> {
                    // فضّل المعرّف الثابت للمتغيّر المطابق إن وُجد.
                    installedDescriptors.firstOrNull {
                        it.id.equals(resolution.name, true) ||
                            it.displayName.equals(resolution.name, true)
                    }?.id ?: installedDescriptors.firstOrNull {
                        VoiceIdContract.sameVoiceName(
                            it.displayName, resolution.name
                        )
                    }?.id ?: resolution.name
                }
                VocalizerHostSession.isLanguageOnlyVoiceId(rawName) ||
                    VocalizerHostSession
                        .isLanguageOnlyVoiceId(requestedId) -> {
                    if (isEnglishSegment && !englishRetryUsed) {
                        englishRetryUsed = true
                        val recovered = retryEnglishVoiceOnceOrAnnounceMissing(
                            text = text,
                            requestedId = requestedId,
                            failedVoiceId = null,
                            speechRate = speechRate,
                            pitch = pitch,
                            volume = volume,
                            onFormatInfo = onFormatInfo,
                            chunkConsumer = onAudioChunk,
                            category = category
                        )
                        if (recovered) return@withContext
                        return@withContext
                    }
                    val msg = "معرّف لغة فقط بلا صوت محدد: $requestedId"
                    Log.e(TAG, msg)
                    EngineStatusRegistry.noteFailure(
                        PROVIDER_ID, "VOICE_NOT_FOUND", msg
                    )
                    announceVoiceFailureAudibly(context, msg)
                    val failureReason =
                        "فشل نطق Vocalizer [VOICE_NOT_FOUND]: $msg"
                    runCatching {
                        SpeechFallbackTracker.record(
                            text = text,
                            languageTag = requestedLocale.language
                                .ifBlank { "ar" },
                            requestedEngine = PROVIDER_ID,
                            requestedVoice = requestedId,
                            actualEngine = PROVIDER_ID,
                            actualVoice = null,
                            isFallback = true,
                            fallbackReason = failureReason,
                            source = category ?: "VocalizerEmbedded"
                        )
                    }
                    runCatching {
                        SettingsRepository.create(context)
                            .setLastFallbackFailureInfo(
                                "$failureReason | requested=$requestedId"
                            )
                    }
                    return@withContext
                }
                else -> resolution.name.ifBlank { requestedId }
            }
            val isEvent = LoudnessStage.isEventCategory(category)
            val chunkConsumer: (ByteArray, Int) -> Unit = if (isEvent) {
                val gainDb = runCatching {
                    SettingsRepository.create(context).getEventPcmGainDb()
                }.getOrDefault(LoudnessStage.DEFAULT_GAIN_DB)
                if (gainDb > 0f) {
                    { chunk, validLength ->
                        if (validLength > 0) {
                            LoudnessStage.processPcm16(
                                chunk, 0, validLength, gainDb
                            )
                        }
                        onAudioChunk(chunk, validLength)
                    }
                } else {
                    onAudioChunk
                }
            } else {
                onAudioChunk
            }
            val isWarm = HostWarmStatusRegistry.isVoiceWarm(
                context = context,
                engineId = HostProtocol.ENGINE_VOCALIZER,
                voiceId = targetVoiceId,
                expectedRevision =
                    VocalizerVoiceRepository.getStorageRevision(context)
            ) || VocalizerHostSession.isWarmVoiceLoaded(targetVoiceId)

            val callCategory = when {
                category == "warmup" ->
                    UnifiedSpeechTracker.Category.WARMUP
                category == "preview" || category == "diagnostic" ->
                    UnifiedSpeechTracker.Category.DIAGNOSTIC
                isWarm ->
                    UnifiedSpeechTracker.Category.WARM
                else -> UnifiedSpeechTracker.Category.COLD
            }
            val tracker = UnifiedSpeechTracker.startRequest(
                engine = UnifiedSpeechTracker.Engine.VOCALIZER,
                category = callCategory,
                voiceName = targetVoiceId,
                textLength = text.length
            )
            activeRequestId = tracker.correlationId
            try {
                tracker.markSpeakCallStart()
                var firstPcmRecorded = false
                val trackedChunkConsumer: (ByteArray, Int) -> Unit =
                    { chunk, len ->
                        if (!firstPcmRecorded && len > 0) {
                            firstPcmRecorded = true
                            tracker.markFirstPcm()
                        }
                        chunkConsumer(chunk, len)
                    }

                val synthResult = EngineHostClient.synthesize(
                    context = context,
                    engineId = HostProtocol.ENGINE_VOCALIZER,
                    voiceId = targetVoiceId,
                    text = text,
                    rate = speechRate,
                    pitch = pitch,
                    volume = volume,
                    onFormatInfo = onFormatInfo,
                    onAudioChunk = trackedChunkConsumer
                )

                tracker.markSpeakCallEnd()
                if (synthResult.ok) {
                    tracker.complete(UnifiedSpeechTracker.Status.SUCCESS)
                } else {
                    tracker.complete(
                        UnifiedSpeechTracker.Status.FAILED,
                        synthResult.message
                    )
                }
            if (!synthResult.ok) {
                val isMissingErr = synthResult.code == "VOICE_NOT_FOUND" ||
                    synthResult.code == "LOAD_VOICE_FAILED"
                if (isEnglishSegment && isMissingErr && !englishRetryUsed) {
                    englishRetryUsed = true
                    val recovered = retryEnglishVoiceOnceOrAnnounceMissing(
                        text = text,
                        requestedId = requestedId,
                        failedVoiceId = targetVoiceId,
                        speechRate = speechRate,
                        pitch = pitch,
                        volume = volume,
                        onFormatInfo = onFormatInfo,
                        chunkConsumer = chunkConsumer,
                        category = category
                    )
                    if (recovered) {
                        tracker.complete(UnifiedSpeechTracker.Status.SUCCESS)
                        return@withContext
                    }
                    return@withContext
                }
                val msg = synthResult.message
                    ?: "فشل تخليق صوت Vocalizer"
                Log.e(
                    TAG,
                    "نطق المضيف فشل [${synthResult.code}]: $msg"
                )
                EngineStatusRegistry.noteFailure(
                    PROVIDER_ID,
                    synthResult.code,
                    msg
                )
                // بند 12: إعلان مسموع فعلي عند فشل تحميل/وجود الصوت.
                if (isMissingErr) {
                    announceVoiceFailureAudibly(context, msg)
                }
                val failureReason =
                    "فشل نطق Vocalizer [${synthResult.code}]: $msg"
                runCatching {
                    SpeechFallbackTracker.record(
                        text = text,
                        languageTag = requestedLocale.language
                            .ifBlank { "ar" },
                        requestedEngine = PROVIDER_ID,
                        requestedVoice = requestedId,
                        actualEngine = PROVIDER_ID,
                        actualVoice = null,
                        isFallback = true,
                        fallbackReason = failureReason,
                        source = category ?: "VocalizerEmbedded"
                    )
                }
                runCatching {
                    SettingsRepository.create(context)
                        .setLastFallbackFailureInfo(
                            "$failureReason | requested=$requestedId"
                        )
                }
            }
        } finally {
            activeRequestId = null
            if (!tracker.isCompletedRequest) {
                tracker.complete(
                    UnifiedSpeechTracker.Status.CANCELLED,
                    "انتهى أو ألغي طلب Vocalizer"
                )
            }
        }
        }
    }

    override fun shutdown() {
        cachedDataPath = null
        EngineHostClient.release(
            context,
            HostProtocol.ENGINE_VOCALIZER
        )
    }
}
