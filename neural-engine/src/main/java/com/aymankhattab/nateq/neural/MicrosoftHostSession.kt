package com.aymankhattab.nateq.neural

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.aymankhattab.nateq.core.audio.engine.EnginePerformanceCounters
import com.aymankhattab.nateq.core.audio.enginehost.HostEngineSession
import com.aymankhattab.nateq.core.audio.enginehost.HostLog
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.enginehost.HostResult
import com.aymankhattab.nateq.core.audio.enginehost.HostWarmStatusRegistry
import com.aymankhattab.nateq.core.audio.enginehost.MicrosoftLicenseExtractor
import com.aymankhattab.nateq.core.audio.enginehost.MicrosoftSsml
import com.aymankhattab.nateq.core.audio.enginehost.PcmSink
import com.aymankhattab.nateq.core.audio.enginehost.SpeakRequest
import com.aymankhattab.nateq.core.audio.providers.MicrosoftModelCatalog
import com.aymankhattab.nateq.core.audio.providers.MicrosoftStagesLog
import com.aymankhattab.nateq.core.audio.providers.MicrosoftVoiceManifest
import com.aymankhattab.nateq.core.audio.providers.MicrosoftVoiceRepository
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineWarmState
import com.microsoft.cognitiveservices.speech.EmbeddedSpeechConfig
import com.microsoft.cognitiveservices.speech.PropertyId
import com.microsoft.cognitiveservices.speech.ResultReason
import com.microsoft.cognitiveservices.speech.SpeechSynthesisCancellationDetails
import com.microsoft.cognitiveservices.speech.SpeechSynthesisOutputFormat
import com.microsoft.cognitiveservices.speech.SpeechSynthesisResult
import com.microsoft.cognitiveservices.speech.SpeechSynthesizer
import com.microsoft.cognitiveservices.speech.audio.AudioConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * جلسة محرك مايكروسوفت المدمج (Microsoft Neural Embedded)
 * داخل وحدة `:neural-engine`.
 *
 * الخصائص:
 *  1. الاحتفاظ بمثيل دافئ من [SpeechSynthesizer] و [EmbeddedSpeechConfig]
 *     عبر العبارات المتتابعة لنفس الصوت لتفادي إعادة قراءة وتحميل أوزان ONNX.
 *  2. تخزين مؤقت لمفتاح الترخيص واسم النموذج لتجنب فحص القرص المتكرر.
 *  3. إفراغ وإغلاق آمن للموارد الأصلية عند تبديل الصوت أو الإغلاق.
 */
class MicrosoftHostSession(
    private val context: Context
) : HostEngineSession {

    companion object {
        private const val TAG = "MsHostSession"
        private const val SAMPLE_RATE_HZ = 24000
    }

    private data class WarmSession(
        val key: String,
        val config: EmbeddedSpeechConfig,
        val synthesizer: SpeechSynthesizer,
        val lastUsedRealtimeMs: Long
    )

    private var baseDataDir: File? = null
    @Volatile private var activeSynthesizer: SpeechSynthesizer? = null
    @Volatile private var warmSession: WarmSession? = null
    @Volatile private var boundRevision: Long = -1L
    private val activeSynthInUse =
        AtomicReference<SpeechSynthesizer?>(null)
    private val pendingDeferredCloseSynthesizer =
        AtomicReference<SpeechSynthesizer?>(null)
    private val sessionLock = Any()

    private val voiceDirCache = ConcurrentHashMap<String, File>()
    private val licenseKeyCache = ConcurrentHashMap<String, String>()
    private val modelNameCache = ConcurrentHashMap<String, String>()

    override fun init(dataDir: String): HostResult {
        MicrosoftStagesLog.recordStage(context, "init entered dir=$dataDir")
        NeuralEngineWarmState.registerTrimListener { trimResources() }
        MicrosoftStagesLog.recordStage(
            context,
            "init after NeuralEngineWarmState.registerTrimListener"
        )
        val dir = File(dataDir)
        baseDataDir = dir
        val currentRev = MicrosoftVoiceRepository.getStorageRevision(context)
        MicrosoftStagesLog.recordStage(
            context,
            "init after MicrosoftVoiceRepository.getStorageRevision " +
                "rev=$currentRev"
        )
        synchronized(sessionLock) {
            if (boundRevision != -1L && boundRevision != currentRev) {
                closeWarmSessionLocked()
                voiceDirCache.clear()
                licenseKeyCache.clear()
                modelNameCache.clear()
            }
            boundRevision = currentRev
        }
        MicrosoftStagesLog.recordStage(
            context,
            "init after synchronized boundRev=$boundRevision"
        )
        HostLog.i(
            HostProtocol.ENGINE_MICROSOFT,
            "تهيئة مايكروسوفت في: $dataDir"
        )
        MicrosoftStagesLog.recordStage(context, "init after HostLog.i")
        runCatching {
            val mismatches =
                MicrosoftModelCatalog.compareVoiceFilesWithCatalog(
                    context = context,
                    baseDirOverride = dir,
                    saveReport = true
                )
            MicrosoftStagesLog.recordStage(
                context,
                "init after catalog check mismatches=${mismatches.size}"
            )
        }.onFailure { err ->
            MicrosoftStagesLog.recordStage(
                context,
                "init after catalog check failed=${err.javaClass.simpleName}"
            )
        }
        MicrosoftStagesLog.recordStage(context, "init before return ok=true")
        return HostResult(ok = true)
    }

    override suspend fun speak(
        req: SpeakRequest,
        sink: PcmSink,
        cancelled: AtomicBoolean
    ): HostResult = withContext(Dispatchers.IO) {
        MicrosoftStagesLog.recordStage(
            context,
            "speak entered voice=${req.voiceId}"
        )
        var synthResult: SpeechSynthesisResult? = null
        var activeSynthesizerLocal: SpeechSynthesizer? = null
        var config: EmbeddedSpeechConfig? = null
        var isWarmHit = false
        val modelName: String
        val langTag: String

        try {
            if (cancelled.get()) {
                return@withContext HostResult.failure(
                    "CANCELLED",
                    "أُلغي الطلب"
                )
            }

            val base = baseDataDir ?: return@withContext HostResult.failure(
                "NOT_INITIALIZED",
                "لم يتم تهيئة مجلد بيانات مايكروسوفت"
            )

            MicrosoftStagesLog.recordStage(
                context,
                "before resolveVoiceDirectory voice=${req.voiceId}"
            )
            val voiceDir = resolveVoiceDirectory(base, req.voiceId)
            MicrosoftStagesLog.recordStage(
                context,
                "after resolveVoiceDirectory found=${voiceDir?.absolutePath}"
            )
            if (voiceDir == null) {
                return@withContext HostResult.failure(
                    "VOICE_NOT_FOUND",
                    "تعذر العثور على مجلد الصوت: ${req.voiceId}"
                )
            }

            val dirPath = voiceDir.absolutePath
            MicrosoftStagesLog.recordStage(
                context,
                "before license extraction dir=$dirPath"
            )
            val cachedLic = licenseKeyCache[dirPath]
            val licenseKey = if (cachedLic != null && cachedLic.isNotBlank()) {
                EnginePerformanceCounters.microsoft.licenseCacheHits
                    .incrementAndGet()
                cachedLic
            } else {
                EnginePerformanceCounters.microsoft.licenseCacheMisses
                    .incrementAndGet()
                val lic = MicrosoftLicenseExtractor.extractLicense(voiceDir)
                if (lic.isNotBlank()) {
                    licenseKeyCache[dirPath] = lic
                }
                lic
            }
            MicrosoftStagesLog.recordStage(
                context,
                "after license extraction len=${licenseKey.length} " +
                    "cached=${cachedLic != null}"
            )

            if (licenseKey.isBlank()) {
                return@withContext HostResult.failure(
                    "LICENSE_MISSING",
                    "مفتاح ترخيص النموذج مفقود في am_v5_decoder.bin"
                )
            }

            val cachedModel = modelNameCache[dirPath]
            val extractedModel = if (cachedModel != null) {
                EnginePerformanceCounters.microsoft.modelNameCacheHits
                    .incrementAndGet()
                cachedModel
            } else {
                EnginePerformanceCounters.microsoft.modelNameCacheMisses
                    .incrementAndGet()
                val m = extractModelName(voiceDir)
                if (!m.isNullOrBlank()) {
                    modelNameCache[dirPath] = m
                }
                m
            }

            MicrosoftStagesLog.recordStage(
                context,
                "before MicrosoftModelCatalog.findItemByNameOrModel " +
                    "voice=${req.voiceId}"
            )
            val catalogItem = MicrosoftModelCatalog.findItemByNameOrModel(
                context,
                req.voiceId
            )
            MicrosoftStagesLog.recordStage(
                context,
                "after MicrosoftModelCatalog.findItemByNameOrModel " +
                    "found=${catalogItem?.id}"
            )
            modelName = extractedModel
                ?: catalogItem?.modelName
                ?: req.voiceId
            langTag = catalogItem?.locale?.toLanguageTag()
                ?: Regex("""\(([a-zA-Z]{2,3}-[a-zA-Z]{2,3})""")
                    .find(modelName)?.groupValues?.get(1)
                ?: "ar-EG"

            val warmKey = "$dirPath|$modelName"
            var synthesizer: SpeechSynthesizer? = null

            MicrosoftStagesLog.recordStage(context, "before getStorageRevision")
            val currentRev =
                MicrosoftVoiceRepository.getStorageRevision(context)
            MicrosoftStagesLog.recordStage(
                context,
                "after getStorageRevision rev=$currentRev"
            )
            synchronized(sessionLock) {
                val warm = warmSession
                if (warm != null &&
                    (boundRevision != currentRev ||
                        (warm.lastUsedRealtimeMs > 0 &&
                            voiceDir.lastModified() > warm.lastUsedRealtimeMs))
                ) {
                    closeWarmSessionLocked()
                    voiceDirCache.clear()
                    licenseKeyCache.clear()
                    modelNameCache.clear()
                }
                boundRevision = currentRev

                val freshWarm = warmSession
                if (freshWarm != null && freshWarm.key == warmKey) {
                    EnginePerformanceCounters.microsoft.synthWarmHits
                        .incrementAndGet()
                    synthesizer = freshWarm.synthesizer
                    config = freshWarm.config
                    isWarmHit = true
                    warmSession = freshWarm.copy(
                        lastUsedRealtimeMs = SystemClock.elapsedRealtime()
                    )
                } else {
                    EnginePerformanceCounters.microsoft.synthWarmMisses
                        .incrementAndGet()
                    closeWarmSessionLocked()

                    try {
                        EnginePerformanceCounters.microsoft.engineInitCount
                            .incrementAndGet()
                        MicrosoftStagesLog.recordStage(
                            context,
                            "before EmbeddedSpeechConfig.fromPaths dir=$dirPath"
                        )
                        val newConfig = EmbeddedSpeechConfig.fromPaths(
                            listOf(dirPath)
                        )
                        MicrosoftStagesLog.recordStage(
                            context,
                            "after EmbeddedSpeechConfig.fromPaths"
                        )
                        MicrosoftStagesLog.recordStage(
                            context,
                            "before setSpeechSynthesisVoice voice=$modelName"
                        )
                        newConfig.setSpeechSynthesisVoice(modelName, licenseKey)
                        MicrosoftStagesLog.recordStage(
                            context,
                            "after setSpeechSynthesisVoice voice=$modelName"
                        )
                        newConfig.setProperty(
                            PropertyId.SpeechServiceConnection_SynthModelKey,
                            licenseKey
                        )
                        newConfig.setSpeechSynthesisOutputFormat(
                            SpeechSynthesisOutputFormat.Raw24Khz16BitMonoPcm
                        )

                        // تمرير null كـ AudioConfig لمنع تكرار الإخراج الصوتي
                        MicrosoftStagesLog.recordStage(
                            context,
                            "before SpeechSynthesizer"
                        )
                        val newSynth = SpeechSynthesizer(
                            newConfig,
                            null as AudioConfig?
                        )
                        MicrosoftStagesLog.recordStage(
                            context,
                            "after SpeechSynthesizer"
                        )
                        config = newConfig
                        synthesizer = newSynth
                        warmSession = WarmSession(
                            key = warmKey,
                            config = newConfig,
                            synthesizer = newSynth,
                            lastUsedRealtimeMs = SystemClock.elapsedRealtime()
                        )
                        NeuralEngineWarmState.noteWarmVoiceLoaded(modelName)
                    } catch (t: Throwable) {
                        Log.e(TAG, "فشل إنشاء جلسة مايكروسوفت الدافئة", t)
                        return@withContext HostResult.failure(
                            "INIT_FAILED",
                            t.message ?: "Failed to create synthesizer"
                        )
                    }
                }
            }

            activeSynthesizerLocal = synthesizer
                ?: return@withContext HostResult.failure(
                    "SYNTH_UNAVAILABLE",
                    "محرك مايكروسوفت غير متاح"
                )
            activeSynthesizer = activeSynthesizerLocal
            activeSynthInUse.set(activeSynthesizerLocal)
        } catch (t: Throwable) {
            val fullTrace = t.stackTraceToString().trimEnd()
            val fullText = "${t.javaClass.name}: ${t.message ?: ""}\n$fullTrace"
            MicrosoftStagesLog.recordStage(
                context,
                "speak SYNC_PREP_FAILED: ${t.javaClass.name}: ${t.message}"
            )
            Log.e(TAG, "فشلت مقدمة النطق SYNC_PREP_FAILED", t)
            return@withContext HostResult.failure("SYNC_PREP_FAILED", fullText)
        }

        val activeSynth = activeSynthesizerLocal

        try {
            val isSsml = req.text.trimStart()
                .startsWith("<speak", ignoreCase = true)
            synthResult = if (isSsml) {
                MicrosoftStagesLog.recordStage(
                    context,
                    "before SpeakSsml len=${req.text.length}"
                )
                val r = activeSynth.SpeakSsml(req.text)
                MicrosoftStagesLog.recordStage(
                    context,
                    "after SpeakSsml reason=${r.reason}"
                )
                r
            } else {
                val ssml = MicrosoftSsml.build(
                    text = req.text,
                    modelName = modelName,
                    langTag = langTag,
                    rate = req.rate
                )
                MicrosoftStagesLog.recordStage(
                    context,
                    "before SpeakSsml len=${ssml.length}"
                )
                val res = activeSynth.SpeakSsml(ssml)
                MicrosoftStagesLog.recordStage(
                    context,
                    "after SpeakSsml reason=${res.reason}"
                )
                if (res.reason == ResultReason.Canceled) {
                    val cancelDetails = SpeechSynthesisCancellationDetails
                        .fromResult(res)
                    Log.w(
                        TAG,
                        "SpeakSsml canceled: [${cancelDetails.errorCode}] " +
                            "${cancelDetails.errorDetails}; trying SpeakText"
                    )
                    runCatching { res.close() }
                    activeSynth.SpeakText(req.text)
                } else {
                    res
                }
            }
            activeSynthesizer = null

            val reason = synthResult.reason
            MicrosoftStagesLog.recordStage(
                context,
                "speak result returned reason=$reason"
            )
            MicrosoftStagesLog.writeLoadedLibrariesSummaryLine(context)
            when (reason) {
                ResultReason.SynthesizingAudioCompleted -> {
                    val pcm = synthResult.audioData
                    if (pcm != null && pcm.isNotEmpty()) {
                        sink.writeHeader(SAMPLE_RATE_HZ, 1)
                        val chunkSize = 16384
                        var offset = 0
                        while (offset < pcm.size && !cancelled.get()) {
                            val len = minOf(chunkSize, pcm.size - offset)
                            val chunk = pcm.copyOfRange(offset, offset + len)
                            sink.writePcm(chunk, len)
                            offset += len
                        }
                        HostWarmStatusRegistry.recordWarmVoice(
                            context = context,
                            engineId = HostProtocol.ENGINE_MICROSOFT,
                            actualVoiceId = modelName,
                            dataRevision = boundRevision,
                            hostGeneration = 1L,
                            pcmSuccess = true
                        )
                        HostResult(ok = true)
                    } else {
                        HostResult.failure(
                            "EMPTY_PCM",
                            "لم يتم توليد أي بيانات صوتية"
                        )
                    }
                }
                ResultReason.Canceled -> {
                    val details = SpeechSynthesisCancellationDetails
                        .fromResult(synthResult)
                    Log.w(
                        TAG,
                        "Synthesis canceled: [${details.errorCode}] " +
                            "${details.errorDetails}"
                    )
                    HostResult.failure(
                        "SYNTH_CANCELED",
                        details.errorDetails ?: "Cancelled"
                    )
                }
                else -> {
                    Log.w(TAG, "Synthesis failed with reason: $reason")
                    HostResult.failure("SYNTH_FAILED", reason.toString())
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "فشل تخليق صوت مايكروسوفت", t)
            HostResult.failure("SYNTH_EXCEPTION", t.message ?: "Unknown error")
        } finally {
            activeSynthesizer = null
            activeSynthInUse.set(null)
            runCatching { synthResult?.close() }
            pendingDeferredCloseSynthesizer.getAndSet(null)?.let {
                runCatching { it.close() }
            }
            if (!isWarmHit && warmSession?.synthesizer != activeSynth) {
                runCatching { activeSynth.close() }
                runCatching { config?.close() }
            }
        }
    }

    override fun stop() {
        runCatching {
            activeSynthesizer?.StopSpeakingAsync()
        }
    }

    private fun closeWarmSessionLocked() {
        val warm = warmSession
        warmSession = null
        NeuralEngineWarmState.noteWarmVoiceClosed()
        HostWarmStatusRegistry.clearWarmStatus(
            context,
            HostProtocol.ENGINE_MICROSOFT
        )
        if (warm != null) {
            EnginePerformanceCounters.microsoft.serviceCloseCount
                .incrementAndGet()
            if (activeSynthInUse.get() === warm.synthesizer) {
                pendingDeferredCloseSynthesizer.set(warm.synthesizer)
                runCatching { warm.config.close() }
            } else {
                runCatching { warm.synthesizer.close() }
                runCatching { warm.config.close() }
            }
        }
    }

    override fun trimResources() {
        synchronized(sessionLock) {
            closeWarmSessionLocked()
            voiceDirCache.clear()
            licenseKeyCache.clear()
            modelNameCache.clear()
        }
        HostWarmStatusRegistry.clearWarmStatus(
            context,
            HostProtocol.ENGINE_MICROSOFT
        )
    }

    override fun shutdown() {
        stop()
        trimResources()
        activeSynthesizer = null
        NeuralEngineWarmState.registerTrimListener(null)
    }

    private fun resolveVoiceDirectory(
        base: File,
        voiceId: String
    ): File? {
        val cached = voiceDirCache[voiceId]
        if (cached != null && cached.exists() && cached.isDirectory) {
            return cached
        }
        val completeDirs = MicrosoftVoiceManifest.completeVoiceDirs(base)
        if (completeDirs.isEmpty()) return null

        val exactMatch = completeDirs.firstOrNull {
            it.name.equals(voiceId, ignoreCase = true)
        }
        if (exactMatch != null) {
            voiceDirCache[voiceId] = exactMatch
            return exactMatch
        }

        val q = voiceId.trim()
        val partial = completeDirs.firstOrNull {
            it.name.contains(q, ignoreCase = true) ||
                q.contains(it.name, ignoreCase = true)
        }
        if (partial != null) {
            voiceDirCache[voiceId] = partial
            return partial
        }

        val item = MicrosoftModelCatalog.findItemByNameOrModel(context, q)
        if (item != null) {
            val fromItem = MicrosoftModelCatalog.findInstalledVoiceDir(
                base,
                item
            )
            if (fromItem != null) {
                voiceDirCache[voiceId] = fromItem
                return fromItem
            }
        }

        val fallback = completeDirs.firstOrNull()
        if (fallback != null) {
            voiceDirCache[voiceId] = fallback
        }
        return fallback
    }

    private fun extractModelName(voiceDir: File): String? {
        val directTokens = File(voiceDir, "Tokens.xml")
        val tokensFile = if (directTokens.exists() && directTokens.isFile) {
            directTokens
        } else {
            voiceDir.walkTopDown().maxDepth(3).firstOrNull {
                it.name.equals("Tokens.xml", ignoreCase = true)
            }
        } ?: return null
        return runCatching {
            val content = tokensFile.readText(Charsets.UTF_8)
            val pattern = java.util.regex.Pattern.compile(
                "<String\\s+name=\"\"\\s+value=\"([^\"]+)\""
            )
            val matcher = pattern.matcher(content)
            if (matcher.find()) matcher.group(1) else null
        }.getOrNull()
    }
}
