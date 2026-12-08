package com.aymankhattab.nateq.core.audio.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Log
import com.aymankhattab.nateq.core.audio.providers.AcapelaEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.EmbeddedProviders
import com.aymankhattab.nateq.core.audio.providers.EnginePicker
import com.aymankhattab.nateq.core.audio.providers.EngineStatusRegistry
import com.aymankhattab.nateq.core.audio.providers.MicrosoftEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VoiceDescriptor
import com.aymankhattab.nateq.core.audio.providers.VoiceProvider
import com.aymankhattab.nateq.core.common.VisibleEngines
import com.aymankhattab.nateq.core.common.VisibleLanguages
import com.aymankhattab.nateq.util.LanguageCode
import com.aymankhattab.nateq.util.LocaleUtils
import com.aymankhattab.nateq.util.VoiceIdContract
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** محرك TTS يوفّر لغةً محددة، مع الأصوات المتاحة له داخلها. */
data class EngineWithVoices(
    val enginePackage: String,
    val engineLabel: String,
    /** الأصوات (android.speech.tts.Voice) التي يقدّمها هذا
     *  المحرك لهذه اللغة. */
    val voices: List<Voice>
)

/**
 * محرك غير متاح حالياً (ع٣١-5): مهيّأ بالملفات لكن تعذرت قراءة أصواته
 * أو واجه عطلاً — يُعرض في القوائم بصف معطّل وشارة السبب.
 */
data class UnavailableEngine(
    val enginePackage: String,
    val engineLabel: String,
    val code: String? = null,
    val message: String? = null
)

/**
 * نتيجة اكتشاف اللغات عبر كل المحركات (ع٣١-5).
 * تمثّل خريطة اللغات مع قائمة المحركات غير المتاحة.
 */
data class DiscoveryResult(
    val languages: Map<String, List<EngineWithVoices>>,
    val unavailableEngines: List<UnavailableEngine> = emptyList()
) : Map<String, List<EngineWithVoices>> by languages

/**
 * يجمّع كل الأصوات المتاحة من كل المزودين (النشطين/المُهيّئين فقط)
 * في قائمة واحدة موحّدة، كما يدير اكتشاف اللغات المتاحة فعلياً عبر
 * كل محركات TTS المثبتة (ديناميكياً بدل قائمة ar/en الثابتة). يُعتمد
 * في الاكتشاف حصرياً على نتيجة [TextToSpeech.getVoices] الفعلية لكل
 * محرك — فلا تُعرض لغةُ لم تُرجعها getVoices حتى لو أعلن المحرك دعمها
 * نظرياً — مع فحص إضافي isLanguageAvailable يستبعد لغات البيانات غير
 * المثبتة ([TextToSpeech.LANG_MISSING_DATA]).
 */
class VoiceCatalog(private val providers: List<VoiceProvider>) {

    companion object {
        private const val TAG = "NATEQ_TTS"

        /** مهلة استجابة المحرك الواحد أثناء الاكتشاف (ثوانٍ) —
         *  بعض المحركات تعلّق. خُفّضت إلى 5 ث للحد
         *  من تأثير المحركات البطيئة. */
        private const val ENGINE_PROBE_TIMEOUT_MS = 5_000L

        /** بند 30: مهلة أطول للمحاولة الثانية عند بطء المحرك. */
        private const val ENGINE_PROBE_RETRY_TIMEOUT_MS = 8_000L

        /** سقف عدد استعلامات المحركات المتزامنة لمنع إغراق الموارد. */
        internal const val MAX_CONCURRENT_ENGINE_PROBES = 3

        internal val engineProbeSemaphore =
            Semaphore(MAX_CONCURRENT_ENGINE_PROBES)

        internal const val DISCOVERY_CACHE_TTL_MS = 24 * 60 * 60 * 1000L

        private const val ENGINE_VOICE_CACHE_TTL_MS = DISCOVERY_CACHE_TTL_MS

        internal val totalExternalProbeCalls =
            java.util.concurrent.atomic.AtomicInteger(0)

        @androidx.annotation.VisibleForTesting
        internal var testSingleEngineProber:
            (suspend (Context, String) -> List<Voice>)? = null

        data class CachedVoiceEntry(
            val timestampMs: Long,
            val voices: List<Voice>
        )

        private val engineVoicesCache =
            ConcurrentHashMap<String, CachedVoiceEntry>()

        private const val PREFS_BLACKLIST = "nateq_engine_blacklist"
        private const val PREFS_VOICE_CACHE = "nateq_cached_engine_voices"

        @Volatile
        private var discoveryCancelled = false

        fun cancelActiveDiscovery() {
            discoveryCancelled = true
        }

        fun resetDiscoveryCancellation() {
            discoveryCancelled = false
        }

        fun isDiscoveryCancelled(): Boolean = discoveryCancelled

        private val simulatedTimeoutEngines =
            ConcurrentHashMap.newKeySet<String>()
        private val simulatedDefinitiveFailureEngines =
            ConcurrentHashMap.newKeySet<String>()

        @androidx.annotation.VisibleForTesting
        internal fun simulateProbeTimeoutForTesting(
            pkg: String,
            simulate: Boolean
        ) {
            if (simulate) {
                simulatedTimeoutEngines.add(pkg)
            } else {
                simulatedTimeoutEngines.remove(pkg)
            }
        }

        @androidx.annotation.VisibleForTesting
        internal fun simulateDefinitiveFailureForTesting(
            pkg: String,
            simulate: Boolean
        ) {
            if (simulate) {
                simulatedDefinitiveFailureEngines.add(pkg)
            } else {
                simulatedDefinitiveFailureEngines.remove(pkg)
            }
        }

        fun getCachedEngineVoices(enginePackage: String): List<Voice>? {
            val entry = engineVoicesCache[enginePackage] ?: return null
            if (System.currentTimeMillis() - entry.timestampMs >
                ENGINE_VOICE_CACHE_TTL_MS
            ) {
                engineVoicesCache.remove(enginePackage)
                return null
            }
            return entry.voices
        }

        fun cacheEngineVoices(
            enginePackage: String,
            voices: List<Voice>,
            context: Context? = null
        ) {
            val now = System.currentTimeMillis()
            engineVoicesCache[enginePackage] = CachedVoiceEntry(
                now,
                voices
            )
            if (context != null && voices.isNotEmpty()) {
                saveEngineVoicesToDisk(context, enginePackage, voices, now)
            }
        }

        fun getLastKnownEngineVoices(
            context: Context?,
            enginePackage: String
        ): List<Voice>? {
            engineVoicesCache[enginePackage]?.voices?.let { return it }
            if (context != null) {
                loadEngineVoicesFromDisk(context, enginePackage)?.let {
                    return it
                }
            }
            return null
        }

        /**
         * إبطال كاش محرك واحد وإزالة قائمة الحظر المؤقتة له فقط (عند تثبيت أو
         * استبدال أو إزالة حزمة محرك نطق) دون لمس بقية المحركات.
         */
        fun invalidateEnginePackageCache(
            context: Context,
            enginePackage: String,
            catalog: VoiceCatalog? = null
        ) {
            engineVoicesCache.remove(enginePackage)
            engineBlacklist = engineBlacklist - enginePackage
            runCatching {
                context.getSharedPreferences(
                    PREFS_VOICE_CACHE,
                    Context.MODE_PRIVATE
                ).edit()
                    .remove(enginePackage)
                    .remove("${enginePackage}_ts")
                    .apply()
            }
            runCatching {
                context.getSharedPreferences(
                    PREFS_BLACKLIST,
                    Context.MODE_PRIVATE
                ).edit()
                    .remove("${enginePackage}_reason")
                    .remove("${enginePackage}_time")
                    .apply()
            }
            catalog?.removeEnginePackage(enginePackage)
        }

        /**
         * هل [enginePackage] معروف محلياً كمحرك نطق (في الكاش أو الكتالوج أو
         * القرص)؟ يُستخدم مع `ACTION_PACKAGE_REMOVED` عند إزالة الحزمة.
         */
        fun isKnownOrCachedEnginePackage(
            context: Context,
            enginePackage: String?,
            catalog: VoiceCatalog? = null
        ): Boolean {
            if (enginePackage.isNullOrBlank()) return false
            if (catalog?.containsEnginePackage(enginePackage) == true) {
                return true
            }
            if (engineVoicesCache.containsKey(enginePackage) ||
                engineBlacklist.containsKey(enginePackage)
            ) {
                return true
            }
            return runCatching {
                context.getSharedPreferences(
                    PREFS_VOICE_CACHE,
                    Context.MODE_PRIVATE
                ).contains(enginePackage)
            }.getOrDefault(false)
        }

        /**
         * ربط TextToSpeech بمحرك واحد فقط عند الحاجة الفعلية (سؤال النظام عن
         * محرك بعينه أو تثبيت/تحديث حزمة محرك نطق) وتحديث [catalog] بأصواته.
         */
        suspend fun discoverSingleEngineAndUpdateCatalog(
            context: Context,
            enginePackage: String,
            catalog: VoiceCatalog,
            forceRefresh: Boolean = true
        ): List<Voice> {
            if (isDiscoveryCancelled()) {
                return getLastKnownEngineVoices(context, enginePackage)
                    ?: emptyList()
            }
            if (forceRefresh) {
                invalidateEnginePackageCache(context, enginePackage)
            }
            val voices = getVoicesForEngine(
                context = context,
                enginePackage = enginePackage,
                forceRefresh = forceRefresh
            )
            val label = EnginePicker.allInstalledEngines(context)
                .firstOrNull { it.packageName == enginePackage }
                ?.label ?: enginePackage
            catalog.mergeEngineDiscovery(enginePackage, label, voices)
            return voices
        }

        /**
         * تحميل الكتالوج المخزّن في الذاكرة والقرص والمحركات المدمجة (صلاحية
         * 24 ساعة) دون أي ربط `TextToSpeech` خارجي — مناسب لـ onGetVoices و
         * onIsLanguageAvailable وتهيئة الخدمة السريعة.
         */
        fun loadCachedDiscoverySync(
            context: Context,
            catalog: VoiceCatalog,
            maxAgeMs: Long = DISCOVERY_CACHE_TTL_MS
        ): Boolean {
            val prefs = runCatching {
                context.getSharedPreferences(
                    PREFS_VOICE_CACHE,
                    Context.MODE_PRIVATE
                )
            }.getOrNull() ?: return false
            val cachedTs = prefs.getLong("discovery_catalog_ts", 0L)
            val voicesByEngine = mutableMapOf<String, List<Voice>>()
            val labels = mutableListOf<Pair<String, String>>()

            val installed = runCatching {
                EnginePicker.installedEngines(context)
                    .filterNot { EnginePicker.isScreenReader(it.packageName) }
            }.getOrDefault(emptyList())
            for (eng in installed) {
                labels += eng.packageName to eng.label
                val cached = getCachedEngineVoices(eng.packageName)
                    ?: loadEngineVoicesFromDisk(
                        context,
                        eng.packageName,
                        maxAgeMs
                    )
                if (!cached.isNullOrEmpty()) {
                    voicesByEngine[eng.packageName] = cached
                }
            }
            if (voicesByEngine.isEmpty()) return false
            val grouped = groupVoicesByLanguage(labels, voicesByEngine)
            val effectiveTs = if (cachedTs > 0L) {
                cachedTs
            } else {
                System.currentTimeMillis()
            }
            catalog.applyDiscovery(grouped, effectiveTs)
            return true
        }

        /** تفريغ الكاش والعدادات بين الاختبارات. */
        @androidx.annotation.VisibleForTesting
        internal fun clearDiskVoiceCacheForTesting(context: Context) {
            clearEngineVoicesCache()
            testSingleEngineProber = null
            totalExternalProbeCalls.set(0)
            runCatching {
                context.getSharedPreferences(
                    PREFS_VOICE_CACHE,
                    Context.MODE_PRIVATE
                ).edit().clear().commit()
            }
        }

        private fun saveEngineVoicesToDisk(
            context: Context,
            enginePackage: String,
            voices: List<Voice>,
            timestampMs: Long
        ) {
            runCatching {
                val arr = JSONArray()
                for (v in voices) {
                    val obj = JSONObject()
                    obj.put("name", v.name)
                    obj.put("locale", v.locale?.toLanguageTag().orEmpty())
                    obj.put("quality", v.quality)
                    obj.put("latency", v.latency)
                    obj.put("requiresNetwork", v.isNetworkConnectionRequired)
                    val featArr = JSONArray()
                    v.features?.forEach { featArr.put(it) }
                    obj.put("features", featArr)
                    arr.put(obj)
                }
                val prefs = context.getSharedPreferences(
                    PREFS_VOICE_CACHE, Context.MODE_PRIVATE
                )
                prefs.edit()
                    .putString(enginePackage, arr.toString())
                    .putLong("${enginePackage}_ts", timestampMs)
                    .putLong("discovery_catalog_ts", timestampMs)
                    .apply()
            }
        }

        private fun loadEngineVoicesFromDisk(
            context: Context,
            enginePackage: String,
            maxAgeMs: Long = Long.MAX_VALUE
        ): List<Voice>? {
            return runCatching {
                val prefs = context.getSharedPreferences(
                    PREFS_VOICE_CACHE, Context.MODE_PRIVATE
                )
                val json = prefs.getString(enginePackage, null)
                    ?: return null
                val ts = prefs.getLong("${enginePackage}_ts", 0L)
                if (maxAgeMs < Long.MAX_VALUE &&
                    (ts <= 0L || System.currentTimeMillis() - ts > maxAgeMs)
                ) {
                    return null
                }
                val arr = JSONArray(json)
                val result = mutableListOf<Voice>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val name = obj.getString("name")
                    val localeTag = obj.optString("locale")
                    val locale = if (localeTag.isNotEmpty()) {
                        Locale.forLanguageTag(localeTag)
                    } else {
                        Locale.ROOT
                    }
                    val quality = obj.optInt(
                        "quality", Voice.QUALITY_NORMAL
                    )
                    val latency = obj.optInt(
                        "latency", Voice.LATENCY_NORMAL
                    )
                    val reqNet = obj.optBoolean(
                        "requiresNetwork", false
                    )
                    val featArr = obj.optJSONArray("features")
                    val features = mutableSetOf<String>()
                    if (featArr != null) {
                        for (j in 0 until featArr.length()) {
                            features.add(featArr.getString(j))
                        }
                    }
                    result.add(
                        Voice(
                            name, locale, quality, latency, reqNet, features
                        )
                    )
                }
                if (result.isNotEmpty()) {
                    engineVoicesCache[enginePackage] =
                        CachedVoiceEntry(ts, result)
                }
                result
            }.getOrNull()
        }

        fun clearEngineVoicesCache() {
            engineVoicesCache.clear()
        }

        enum class BlacklistReason {
            DEFINITIVE_ERROR,
            SLOW_TIMEOUT
        }

        data class BlacklistEntry(
            val timestamp: Long,
            val reason: BlacklistReason
        )

        private const val BLACKLIST_TTL_MS = 24 * 60 * 60 * 1000L // 24 ساعة
        private const val SLOW_ENGINE_TTL_MS = 10 * 60 * 1000L     // 10 دقائق

        @Volatile
        private var engineBlacklist: Map<String, BlacklistEntry> = emptyMap()

        fun isBlacklisted(pkg: String, context: Context? = null): Boolean {
            val entry = engineBlacklist[pkg]
                ?: loadBlacklistEntryFromDisk(context, pkg)
            if (entry == null) return false
            val now = System.currentTimeMillis()
            val ttl = if (entry.reason == BlacklistReason.DEFINITIVE_ERROR) {
                BLACKLIST_TTL_MS
            } else {
                SLOW_ENGINE_TTL_MS
            }
            val active = (now - entry.timestamp < ttl)
            if (!active) {
                engineBlacklist = engineBlacklist - pkg
            }
            return active
        }

        fun blacklistEngine(
            pkg: String,
            reason: BlacklistReason,
            context: Context? = null
        ) {
            val entry = BlacklistEntry(System.currentTimeMillis(), reason)
            engineBlacklist = engineBlacklist + (pkg to entry)
            saveBlacklistEntryToDisk(context, pkg, entry)
        }

        private fun loadBlacklistEntryFromDisk(
            context: Context?,
            pkg: String
        ): BlacklistEntry? {
            if (context == null) return null
            return runCatching {
                val prefs = context.getSharedPreferences(
                    PREFS_BLACKLIST, Context.MODE_PRIVATE
                )
                val typeStr = prefs.getString("${pkg}_reason", null)
                    ?: return null
                val time = prefs.getLong("${pkg}_time", 0L)
                if (time == 0L) return null
                val reason = runCatching {
                    BlacklistReason.valueOf(typeStr)
                }.getOrDefault(BlacklistReason.DEFINITIVE_ERROR)
                val entry = BlacklistEntry(time, reason)
                engineBlacklist = engineBlacklist + (pkg to entry)
                entry
            }.getOrNull()
        }

        private fun saveBlacklistEntryToDisk(
            context: Context?,
            pkg: String,
            entry: BlacklistEntry
        ) {
            if (context == null) return
            runCatching {
                val prefs = context.getSharedPreferences(
                    PREFS_BLACKLIST, Context.MODE_PRIVATE
                )
                prefs.edit()
                    .putString("${pkg}_reason", entry.reason.name)
                    .putLong("${pkg}_time", entry.timestamp)
                    .apply()
            }
        }

        @androidx.annotation.VisibleForTesting
        internal fun clearBlacklistForTesting(context: Context? = null) {
            engineBlacklist = emptyMap()
            if (context != null) {
                runCatching {
                    context.getSharedPreferences(
                        PREFS_BLACKLIST, Context.MODE_PRIVATE
                    ).edit().clear().apply()
                }
            }
        }

        @androidx.annotation.VisibleForTesting
        internal fun getBlacklistEntryForTesting(
            pkg: String
        ): BlacklistEntry? = engineBlacklist[pkg]

        suspend fun getVoicesForEngine(
            context: Context,
            enginePackage: String,
            forceRefresh: Boolean = false
        ): List<Voice> {
            if (!forceRefresh) {
                getCachedEngineVoices(enginePackage)?.let { return it }
                loadEngineVoicesFromDisk(
                    context,
                    enginePackage,
                    ENGINE_VOICE_CACHE_TTL_MS
                )?.let { return it }
            }
            if (isBlacklisted(enginePackage, context)) return emptyList()
            if (enginePackage == VocalizerEmbeddedVoiceProvider.PROVIDER_ID) {
                val list = runCatching {
                    val vocalizer = EmbeddedProviders.vocalizer(context)
                    if (vocalizer.isConfigured()) {
                        vocalizer.listVoices(Locale.ROOT).map { d ->
                            Voice(
                                d.displayName,
                                d.locale,
                                Voice.QUALITY_HIGH,
                                Voice.LATENCY_LOW,
                                false,
                                offlineFeature
                            )
                        }
                    } else emptyList()
                }.getOrDefault(emptyList())
                if (list.isNotEmpty()) cacheEngineVoices(enginePackage, list)
                return list
            }
            if (enginePackage == MicrosoftEmbeddedVoiceProvider.PROVIDER_ID) {
                val list = runCatching {
                    val ms = EmbeddedProviders.microsoft(context)
                    if (ms.isConfigured()) {
                        ms.listVoices(Locale.ROOT).map { d ->
                            Voice(
                                d.displayName,
                                d.locale,
                                Voice.QUALITY_HIGH,
                                Voice.LATENCY_LOW,
                                false,
                                offlineFeature
                            )
                        }
                    } else emptyList()
                }.getOrDefault(emptyList())
                if (list.isNotEmpty()) cacheEngineVoices(enginePackage, list)
                return list
            }
            if (enginePackage == AcapelaEmbeddedVoiceProvider.PROVIDER_ID) {
                val list = runCatching {
                    val acapela = EmbeddedProviders.acapela(context)
                    if (acapela.isConfigured()) {
                        acapela.listVoices(Locale.ROOT).map { d ->
                            Voice(
                                d.displayName,
                                d.locale,
                                Voice.QUALITY_HIGH,
                                Voice.LATENCY_LOW,
                                false,
                                offlineFeature
                            )
                        }
                    } else emptyList()
                }.getOrDefault(emptyList())
                if (list.isNotEmpty()) cacheEngineVoices(enginePackage, list)
                return list
            }
            return engineProbeSemaphore.withPermit {
                if (!forceRefresh) {
                    getCachedEngineVoices(enginePackage)?.let { return it }
                }
                val voices = probeEngineVoices(context, enginePackage)
                if (voices.isNotEmpty()) {
                    cacheEngineVoices(enginePackage, voices, context)
                }
                voices
            }
        }

        /**
         * ع٢٩-9: عدّاد تغيّر محتوى التخزين (تنزيل/حذف/استيراد/هجرة)
         * من أي مكوّن في العملية؛ تقارن كل نسخة كتالوج برقمه في
         * [needsRefresh] حتى يُعاد الاكتشاف فوراً بدل انتظار المهلة.
         */
        private val storageEpoch =
            java.util.concurrent.atomic.AtomicLong(0L)

        /** تُستدعى عند أي تغيير في محتوى التخزين المدمج. */
        fun noteStorageChange() {
            storageEpoch.incrementAndGet()
        }

        /**
         * يكتشف فعلياً كل اللغات المتاحة عبر كل محركات TTS المثبتة في النظام:
         * يبني لكل محرك نسخة مؤقتة من [TextToSpeech] ويسألها [getVoices]، ثم
         * يغلقه فوراً ([shutdown]) مهما كانت النتيجة حتى لا تُسرّب موارد.
         * لكل لغة مرشّحة يفحص [TextToSpeech.isLanguageAvailable] فيستبعد أي
         * لغة تعود [TextToSpeech.LANG_MISSING_DATA] (بيانات غير مثبتة).
         *
         * النتيجة: languageTag -> قائمة المحركات التي توفّر اللغة، وكل محرك
         * يحمل أصواته لهذه اللغة مجمّعةً تحت اللسان نفسه (بلا تكرار محركات).
         */
        suspend fun discoverAllLanguagesAcrossEngines(
            context: Context,
            enginesToProbe: Set<String>? = null
        ): DiscoveryResult {
            // نستبعد قارئات الشاشة (TalkBack/Jieshuo/Talkman…)
            // من مساهمة اللغات: يسجّلون أنفسهم محركات TTS لكن
            // قرارهم (getVoices/isLanguageAvailable) يعلن لغات
            // نظريةً (eSpeak مثلاً) بلا بيانات مثبتة فعلياً
            // على الجهاز، فتظهر في القائمة لغاتٌ لا تُنطق.
            // يبقى الاختيار اليدوي صريحاً لهم.
            val engines = EnginePicker.installedEngines(context)
                .filterNot { EnginePicker.isScreenReader(it.packageName) }
                .filterNot { isBlacklisted(it.packageName, context) }
            if (isDiscoveryCancelled()) {
                return DiscoveryResult(emptyMap(), emptyList())
            }
            val vocalizerPkg = VocalizerEmbeddedVoiceProvider.PROVIDER_ID
            val microsoftPkg = MicrosoftEmbeddedVoiceProvider.PROVIDER_ID
            val acapelaPkg = AcapelaEmbeddedVoiceProvider.PROVIDER_ID
            val embeddedPkgs = setOf(vocalizerPkg, microsoftPkg, acapelaPkg)
            val externalEngines = engines.filterNot {
                it.packageName in embeddedPkgs
            }

            fun labelFor(pkg: String): String =
                engines.firstOrNull { it.packageName == pkg }?.label
                    ?: when (pkg) {
                        vocalizerPkg ->
                            EmbeddedProviders.vocalizer(context).displayName
                        microsoftPkg ->
                            EmbeddedProviders.microsoft(context).displayName
                        acapelaPkg ->
                            EmbeddedProviders.acapela(context).displayName
                        else -> pkg
                    }

            val embeddedVoicesMap = mutableMapOf<String, List<Voice>>()
            val unavailableEngines = mutableListOf<UnavailableEngine>()

            for (embPkg in listOf(vocalizerPkg, microsoftPkg, acapelaPkg)) {
                try {
                    val prov = when (embPkg) {
                        vocalizerPkg -> EmbeddedProviders.vocalizer(context)
                        microsoftPkg -> EmbeddedProviders.microsoft(context)
                        else -> EmbeddedProviders.acapela(context)
                    }
                    if (prov.isConfigured() &&
                        VisibleEngines.isVisible(embPkg)
                    ) {
                        val vList = prov
                            .listVoices(Locale.ROOT)
                            .map { d ->
                                Voice(
                                    d.displayName,
                                    d.locale,
                                    Voice.QUALITY_HIGH,
                                    Voice.LATENCY_LOW,
                                    false,
                                    offlineFeature
                                )
                            }
                        if (vList.isNotEmpty()) {
                            embeddedVoicesMap[embPkg] = vList
                        } else {
                            val st = EngineStatusRegistry.statusOf(
                                context, embPkg
                            )
                            unavailableEngines.add(
                                UnavailableEngine(
                                    enginePackage = embPkg,
                                    engineLabel = labelFor(embPkg),
                                    code = st.code ?: "NO_VOICES",
                                    message = st.lastError ?: (
                                        "لم تُرجع أصواتاً " +
                                        "رغم وجود الملفات"
                                    )
                                )
                            )
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                        Log.w(
                            TAG,
                            "Failed to list voices for $embPkg: " +
                                t.message,
                            t
                        )
                        EngineStatusRegistry.noteFailure(
                            embPkg,
                            "LIST_VOICES_FAILED",
                            t.message
                        )
                        val st = EngineStatusRegistry.statusOf(
                            context, embPkg
                        )
                        unavailableEngines.add(
                            UnavailableEngine(
                                enginePackage = embPkg,
                                engineLabel = labelFor(embPkg),
                                code = st.code ?: "LIST_VOICES_FAILED",
                                message = st.lastError ?: t.message
                            )
                        )
                    }
                }
            // الفحص بالتوازي مع سقف المحركات المتزامنة عبر Semaphore
            // لمنع فتح مثيلات غير محدودة في نفس اللحظة وإغراق الموارد.
            val toProbe = if (enginesToProbe != null) {
                externalEngines.filter {
                    it.packageName in enginesToProbe ||
                        getCachedEngineVoices(it.packageName) != null
                }
            } else {
                externalEngines
            }
            val toProbePkgs = toProbe.map { it.packageName }.toSet()
            val voicesByEngine = try {
                coroutineScope {
                    val externalResults = externalEngines
                        .map { engine ->
                            async(Dispatchers.IO) {
                                if (isDiscoveryCancelled()) {
                                    return@async engine.packageName to
                                        (getLastKnownEngineVoices(
                                            context,
                                            engine.packageName
                                        ) ?: emptyList())
                                }
                                if (engine.packageName !in toProbePkgs) {
                                    return@async engine.packageName to
                                        emptyList<Voice>()
                                }
                                val voices = try {
                                    run {
                                        getVoicesForEngine(
                                            context, engine.packageName
                                        )
                                    }
                                } catch (
                                    e: kotlinx.coroutines.CancellationException
                                ) {
                                    throw e
                                } catch (t: Throwable) {
                                    Log.w(
                                        TAG,
                                        "Failed to probe voices for " +
                                            "${engine.packageName}: " +
                                            "${t.message}",
                                        t
                                    )
                                    EngineStatusRegistry.noteFailure(
                                        engine.packageName,
                                        "LIST_VOICES_FAILED",
                                        t.message
                                    )
                                    emptyList()
                                }
                                engine.packageName to voices
                            }
                        }
                        .awaitAll()
                        .toMap()
                        .toMutableMap()
                    for ((pkg, vList) in embeddedVoicesMap) {
                        externalResults[pkg] = vList
                    }
                    externalResults
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // إلغاء تعاوني (onStop/استباق): لا نصطاده مع بقية الأخطاء.
                throw e
            } catch (t: Throwable) {
                Log.w(
                    TAG,
                    "Failed in discoverAllLanguagesAcrossEngines: " +
                        t.message,
                    t
                )
                for (engine in engines) {
                    val st = EngineStatusRegistry.statusOf(
                        context, engine.packageName
                    )
                    unavailableEngines.add(
                        UnavailableEngine(
                            enginePackage = engine.packageName,
                            engineLabel = engine.label,
                            code = st.code ?: "DISCOVERY_FAILED",
                            message = st.lastError ?: t.message
                        )
                    )
                }
                emptyMap<String, List<Voice>>()
            }

            for (engine in externalEngines) {
                val v = voicesByEngine[engine.packageName]
                if (v.isNullOrEmpty()) {
                    val st = EngineStatusRegistry.statusOf(
                        context, engine.packageName
                    )
                    if (st.state != EngineStatusRegistry.State.READY &&
                        st.state != EngineStatusRegistry.State.NOT_INSTALLED
                    ) {
                        unavailableEngines.add(
                            UnavailableEngine(
                                enginePackage = engine.packageName,
                                engineLabel = engine.label,
                                code = st.code,
                                message = st.lastError
                            )
                        )
                    }
                }
            }

            val allEngineLabels = engines.map { it.packageName to it.label } +
                listOf(
                    vocalizerPkg to labelFor(vocalizerPkg),
                    microsoftPkg to labelFor(microsoftPkg),
                    acapelaPkg to labelFor(acapelaPkg)
                )
            val grouped = groupVoicesByLanguage(
                allEngineLabels,
                voicesByEngine
            )
            return DiscoveryResult(
                languages = grouped,
                unavailableEngines = unavailableEngines
                    .distinctBy { it.enginePackage }
            )
        }
        /**
         * يبني خريطة (languageTag -> المحركات التي توفرها) من أصوات المحركات
         * الفعلية فقط (بعد فلترة [filterVoicesWithInstalledData]) — أي لغة لم
         * تُرجعها getVoices لا تُدرج إطلاقاً حتى لو أعلن المحرك دعمها نظرياً.
         * دالة نقية قابلة للاختبار الآلي.
         */

        /**
         * يستنتج رمز لغة صوتٍ تفتقر لغته (مثل Mariam → ar) أو يعيد الافتراضي
         * المناسب للمحرك، منعاً لمجموعة لغة فارغة.
         */
        private fun inferVoiceLanguageTag(voice: Voice, pkg: String): String {
            val name = voice.name.orEmpty()
            val localeTag = voice.locale?.toLanguageTag().orEmpty()
            val combined = "$name $localeTag $pkg"
            if (combined.contains("mariam", ignoreCase = true) ||
                combined.contains("tarik", ignoreCase = true) ||
                combined.contains("salma", ignoreCase = true) ||
                combined.contains("leila", ignoreCase = true) ||
                combined.contains("mehdi", ignoreCase = true)
            ) {
                return LanguageCode.AR.tag
            }
            val fromName = LocaleUtils.toBcp47Tag(name)
                ?.let { LocaleUtils.normalizeLanguageCode(it) }
                ?.takeIf { it.isNotBlank() }
            if (fromName != null) return fromName
            val fromLocale = LocaleUtils.normalizeLanguageCode(localeTag)
                .takeIf { it.isNotBlank() }
            if (fromLocale != null) return fromLocale
            return when {
                pkg.contains("vocalizer", ignoreCase = true) ||
                    pkg.contains("acapela", ignoreCase = true) ->
                    LanguageCode.AR.tag
                else -> ""
            }
        }

        fun groupVoicesByLanguage(
            engineLabels: List<Pair<String, String>>,
            voicesByEngine: Map<String, List<Voice>>
        ): Map<String, List<EngineWithVoices>> {
            // lang -> engine -> voices
            val grouped = mutableMapOf<
            String, MutableMap<String, MutableList<Voice>>
        >()
            for ((pkg, voices) in voicesByEngine) {
                for (voice in voices) {
                    val rawLang = voice.locale?.language.orEmpty()
                    if (rawLang.isBlank()) {
                        val derived = inferVoiceLanguageTag(voice, pkg)
                        if (derived.isBlank()) {
                            Log.w(
                                TAG,
                                "groupVoicesByLanguage: تخطي صوت بلا لغة " +
                                    "voice=${voice.name} pkg=$pkg"
                            )
                            continue
                        }
                        Log.w(
                            TAG,
                            "groupVoicesByLanguage: استُنتجت لغة " +
                                "voice=${voice.name} pkg=$pkg " +
                                "derived=$derived"
                        )
                        val effectiveVoice = if (voice.locale == null ||
                            voice.locale.language.isBlank()
                        ) {
                            Voice(
                                voice.name,
                                Locale.forLanguageTag(derived),
                                voice.quality,
                                voice.latency,
                                voice.isNetworkConnectionRequired,
                                voice.features
                            )
                        } else {
                            voice
                        }
                        grouped.getOrPut(derived) { LinkedHashMap() }
                            .getOrPut(pkg) { mutableListOf() }
                            .add(effectiveVoice)
                        continue
                    }
                    val lang = LocaleUtils.normalizeLanguageCode(rawLang)
                        .ifBlank { inferVoiceLanguageTag(voice, pkg) }
                    if (lang.isBlank()) continue
                    grouped.getOrPut(lang) { LinkedHashMap() }
                        .getOrPut(pkg) { mutableListOf() }
                        .add(voice)
                }
            }
            val labelByPkg = engineLabels.toMap()
            return grouped.mapValues { (_, byEngine) ->
                byEngine.map { (pkg, engineVoices) ->
                    EngineWithVoices(
                        pkg,
                        labelByPkg[pkg] ?: pkg,
                        engineVoices.toList()
                    )
                }
            }
        }

        /**
         * فحص إضافي صريح لتوفر البيانات الصوتية: يستبعد أي أصواتٍ لغتُها تعود
         * من دالة التوفر (عادةً [TextToSpeech.isLanguageAvailable]) بنتيجة
         * [TextToSpeech.LANG_MISSING_DATA] — بياناتُها غير مثبتة على الجهاز
         * بعد — ويستبعد أيضاً أي صوتَ غير جاهز محلياً: صوته يحمل ميزة
         * [TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED] (لم يُنزَّل بعد)
         * أو صوته يتطلب اتصالَ شبكة ([Voice.isNetworkConnectionRequired]):
         * بعض المحركات (جوجل خاصةً) تُعلن اللسانَ متاحاً في التوفر لكن صوتَها
         * المطابق يُخلَّق عبر الشبكة لا من ملفات محلية مثبّتة، فيُستظهر في
         * القائمة لغةٌ لا تُنطق (توزّع "متاح" وليس جاهزاً للعمل الفعلي).
         * المعايير الثلاثة معاً تحجب اللغة من واجهة الاختيار تماماً (لا
         * تُعرض حتى معطّلة/رمادية) مع بقاء صندوق المحركات اليدوي كما هو.
         * دالة نقية قابلة للاختبار الآلي.
         */
        fun filterVoicesWithInstalledData(
            voices: List<Voice>,
            languageAvailability: (Locale) -> Int
        ): List<Voice> {
            val missingLangs = voices
                .mapNotNull { voice ->
                    LocaleUtils.normalizeLanguageCode(voice.locale?.language)
                        .takeIf { it.isNotBlank() }
                }
                .distinct()
                .filter { lang ->
                    val voicesForLang = voices.filter { v ->
                        LocaleUtils.normalizeLanguageCode(
                            v.locale?.language
                        ) == lang
                    }
                    val anyVoiceAvailable = voicesForLang.any { v ->
                        val loc = v.locale ?: return@any false
                        languageAvailability(loc) >=
                            TextToSpeech.LANG_AVAILABLE
                    }
                    if (anyVoiceAvailable) {
                        false
                    } else {
                        val availability = languageAvailability(
                            Locale.forLanguageTag(lang)
                        )
                        availability == TextToSpeech.LANG_MISSING_DATA
                    }
                }
                .toSet()
            val isNotInstalled = { voice: Voice ->
                voice.features.orEmpty().contains(
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED
                ) ||
                    voice.isNetworkConnectionRequired
            }
            if (missingLangs.isEmpty() && voices.none(isNotInstalled)) {
                return voices
            }
            return voices.filter { voice ->
                val lang = LocaleUtils.normalizeLanguageCode(
                    voice.locale?.language
                )
                lang !in missingLangs && !isNotInstalled(voice)
            }
        }

        /**
         * يسبر محركاً واحداً: نسخة مؤقتة تُربط بالمحرك المعيّن مباشرةً
         * (منشئ ثلاثي المعاملات) ثم استعلام الأصوات ثم إغلاق إجباري.
         *
         * الربط المباشر ضروري: الربط عبر المُنشئ الافتراضي ثم
         * `setEngineByPackageName` ملحوظ كـ Deprecated وغير موثوق على كل
         * الأجهزة — خصوصاً حين يكون محرك النطق الافتراضي هو حزمة LORD نفسها
         * (التطبيق محرك TTS أصلياً)، إذ كان الاكتشاف يعود بأصوات المحرك
         * الافتراضي (فارغة) بدل المحرك المقصود فيتسرب غيابُ لغات.
         */
        @Suppress("DEPRECATION")
        private suspend fun singleProbeAttempt(
            context: Context,
            enginePackage: String,
            timeoutMs: Long,
            onDefinitiveFailure: () -> Unit
        ): List<Voice>? {
            if (simulatedDefinitiveFailureEngines.contains(enginePackage)) {
                onDefinitiveFailure()
                return emptyList()
            }
            if (simulatedTimeoutEngines.contains(enginePackage)) {
                return null
            }
            totalExternalProbeCalls.incrementAndGet()
            testSingleEngineProber?.let { prober ->
                return withTimeoutOrNull(timeoutMs) {
                    runCatching { prober(context, enginePackage) }.getOrNull()
                }
            }
            return withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<List<Voice>> { cont ->
                    var probe: TextToSpeech? = null
                    val finished = AtomicBoolean(false)
                    val mainHandler = Handler(Looper.getMainLooper())
                    val created = runCatching {
                        probe = SharedTtsClient.acquire(
                            context, enginePackage
                        ) { status ->
                            mainHandler.post {
                                if (finished.getAndSet(true)) {
                                    runCatching {
                                        SharedTtsClient.release(probe)
                                    }
                                    return@post
                                }
                                try {
                                    if (status != TextToSpeech.SUCCESS) {
                                        onDefinitiveFailure()
                                        Log.w(
                                            TAG,
                                            "محرك $enginePackage فشل في " +
                                                "التهيئة (status=$status)"
                                        )
                                        if (cont.isActive) {
                                            cont.resume(emptyList())
                                        }
                                    } else {
                                        if (cont.isActive) {
                                            cont.resume(
                                                probeInstalledVoices(probe)
                                            )
                                        }
                                    }
                                } catch (_: Throwable) {
                                    if (cont.isActive) cont.resume(emptyList())
                                } finally {
                                    runCatching {
                                        SharedTtsClient.release(probe)
                                    }
                                }
                            }
                        }
                    }
                    if (created.isFailure) {
                        onDefinitiveFailure()
                        cont.resume(emptyList())
                    }
                    cont.invokeOnCancellation {
                        if (finished.getAndSet(true)) {
                            return@invokeOnCancellation
                        }
                        runCatching { SharedTtsClient.release(probe) }
                    }
                }
            }
        }

        @Suppress("DEPRECATION")
        private suspend fun probeEngineVoices(
            context: Context,
            enginePackage: String
        ): List<Voice> {
            if (isDiscoveryCancelled()) {
                return getLastKnownEngineVoices(context, enginePackage)
                    ?: emptyList()
            }
            var definitiveFailure = false
            val firstAttempt = singleProbeAttempt(
                context,
                enginePackage,
                ENGINE_PROBE_TIMEOUT_MS,
                onDefinitiveFailure = {
                    definitiveFailure = true
                    blacklistEngine(
                        enginePackage,
                        BlacklistReason.DEFINITIVE_ERROR,
                        context
                    )
                }
            )
            if (definitiveFailure) {
                return emptyList()
            }
            if (firstAttempt != null) {
                return firstAttempt
            }
            if (isDiscoveryCancelled()) {
                return getLastKnownEngineVoices(context, enginePackage)
                    ?: emptyList()
            }
            Log.w(
                TAG,
                "محرك $enginePackage بطيء في الفحص الأول " +
                    "(${ENGINE_PROBE_TIMEOUT_MS}ms) — إعادة المحاولة بمهلة " +
                    "${ENGINE_PROBE_RETRY_TIMEOUT_MS}ms"
            )
            var retryDefinitiveFailure = false
            val retryAttempt = singleProbeAttempt(
                context,
                enginePackage,
                ENGINE_PROBE_RETRY_TIMEOUT_MS,
                onDefinitiveFailure = {
                    retryDefinitiveFailure = true
                    blacklistEngine(
                        enginePackage,
                        BlacklistReason.DEFINITIVE_ERROR,
                        context
                    )
                }
            )
            if (retryDefinitiveFailure) {
                return emptyList()
            }
            if (retryAttempt != null) {
                return retryAttempt
            }
            // تجاوز المهلة للمرة الثانية: محرك بطيء (10 دقائق)
            blacklistEngine(
                enginePackage,
                BlacklistReason.SLOW_TIMEOUT,
                context
            )
            Log.w(
                TAG,
                "محرك $enginePackage تجاوز مهلة الإعادة — تم تعليمه " +
                    "كمحرك بطيء لمدة ${SLOW_ENGINE_TTL_MS / 60000} دقيقة"
            )
            return getLastKnownEngineVoices(context, enginePackage)
                ?: emptyList()
        }

        /**
         * الأصوات المثبتة فعلياً لنسخة السبر: يقرأ [getVoices] ثم يفلترها
         * عبر [filterVoicesWithInstalledData] (بيانات غير مثبتة تُحجب).
         * مستخرجة خارج عمق لامبدا [TextToSpeech] لتقليل التعشيش والتزاماً
         * بحدود الطول (80 حرفاً لكل سطر).
         */
        @Suppress("DEPRECATION")
        private fun probeInstalledVoices(probe: TextToSpeech?): List<Voice> {
            // الاعتماد على النتيجة الفعلية لـ getVoices فقط،
            // مع فحص صريح لكل لغة: البيانات غير المثبتة
            // (LANG_MISSING_DATA) تُحجب من القائمة النهائية.
            val voices = runCatching { probe?.getVoices().orEmpty() }
                .getOrDefault(emptySet())
            return filterVoicesWithInstalledData(
                voices.toList()
            ) { locale ->
                val availability = runCatching {
                    probe?.isLanguageAvailable(locale)
                }.getOrNull()
                availability ?: TextToSpeech.LANG_NOT_SUPPORTED
            }
        }

        /**
         * أصواتُ اللغاتِ المُعلَنة الثابتة (tts_engine.xml) ككائناتِ Voice
         * جاهزةً — بنفس خصائص [supportedVoices] (جودة عالية/تأخير منخفض/
         * محلية بالكامل بلا شبكة) ليفحصها فحصُ النظام CHECK_TTS_DATA عبر
         * [filterVoicesWithInstalledData] دون مدخلاتٍ من سياقِ النشاط.
         */
        @Suppress("DEPRECATION")
        fun declaredVoices(): List<Voice> =
            VoiceIdContract.declaredVoiceNames().map { name ->
                val language = name.substringBefore('-')
                Voice(
                    name,
                    localeWithCountryFor(language),
                    Voice.QUALITY_HIGH,
                    Voice.LATENCY_LOW,
                    false, // requiresNetworkConnection = false (محلي بالكامل)
                    offlineFeature
                )
            }

        /**
         * ميزة التخليق المدمج (offline): تُعلن للأصوات في القائمتين
         * المضمونة والمكتشفة — الثابت مُهمَل في المنصة الحديثة لكن
         * إزالته تفاقم تصفية سامسونج لقائمة الأصوات، فيُبقى مع كتم
         * تحذير الإهمال. موجودة هنا (companion) لتتقاسمها supportedVoices
         * وdeclaredVoices من غير تكرار.
         */
        @Suppress("DEPRECATION")
        private val offlineFeature = setOf(
            TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS
        )

        /**
         * يبني رمزَ اللغةِ بالبلدِ للغتينِ المضمونتين (ar → ar-EG و en →
         * en-US) ليطابقا الأصواتَ المعلنةَ في tts_engine.xml؛ فيُجيبُ
         * التحققُ من اللغةِ بـ LANG_COUNTRY_AVAILABLE بدلَ LANG_AVAILABLE
         * فتعرفُ المحركاتُ (سامسونج خاصةً) صوتَ البلدِ الصحيحَ. اللغاتُ
         * المكتشفةُ ديناميكياً (fr/de/…) تُبنى بحرفِها كما هي —
         * أصواتُها بأسمائها الصالحةِ كـ Locale (fr/de/…) بلا ضمانِ بلدٍ.
         */
        private fun localeWithCountryFor(language: String): Locale =
            when (language) {
                LanguageCode.AR.tag -> Locale.forLanguageTag("ar-EG")
                LanguageCode.EN.tag -> Locale.forLanguageTag("en-US")
                else -> Locale.forLanguageTag(language)
            }
    }

    /**
     * ذاكرة الاكتشاف داخل عملية المحرك (:tts) — تُبنى خلفياً عند إنشاء الخدمة
     * ومرة كل عهد فتح قوائم الأصوات، وحين تكون فارغة تعود القوائم للحد الأدنى
     * المضمون (العربية/الإنجليزية) فتبقى الخدمة تعمل دائماً.
     */
    @Volatile
    private var discoveredByLanguage:
        Map<String, List<EngineWithVoices>>? = null

    @Volatile
    private var lastDiscoveryAtMs = 0L

    /** رقم عدّاد التخزين السائد عند بناء ذاكرة الاكتشاف الحالية. */
    @Volatile
    private var discoveredAtEpoch = 0L

    /** هل يحمل الكتالوج بيانات اكتشاف مبنية حالياً؟ */
    fun hasDiscoveredData(): Boolean = discoveredByLanguage != null

    /** لقطة القراءة الحالية لخريطة الاكتشاف دون إطلاق ربط. */
    internal fun currentDiscoverySnapshot():
        Map<String, List<EngineWithVoices>> = discoveredByLanguage.orEmpty()

    /** يُحدّث ذاكرة الاكتشاف (يستدعيها المتصل بعد اكتشاف خلفي). */
    fun applyDiscovery(
        map: Map<String, List<EngineWithVoices>>,
        discoveredAtMs: Long = System.currentTimeMillis()
    ) {
        discoveredByLanguage = map
        lastDiscoveryAtMs = discoveredAtMs
        discoveredAtEpoch = storageEpoch.get()
    }

    /** دمج أصوات محرك واحد في الكتالوج الحالي دون مساس ببقية المحركات. */
    @Synchronized
    internal fun mergeEngineDiscovery(
        enginePackage: String,
        engineLabel: String,
        voices: List<Voice>
    ) {
        val current = discoveredByLanguage.orEmpty()
        val mutable = linkedMapOf<String, MutableList<EngineWithVoices>>()
        for ((lang, entries) in current) {
            val kept = entries.filterNot { it.enginePackage == enginePackage }
            if (kept.isNotEmpty()) {
                mutable[lang] = kept.toMutableList()
            }
        }
        if (voices.isNotEmpty()) {
            val singleGrouped = groupVoicesByLanguage(
                listOf(enginePackage to engineLabel),
                mapOf(enginePackage to voices)
            )
            for ((lang, entries) in singleGrouped) {
                val bucket = mutable.getOrPut(lang) { mutableListOf() }
                bucket.addAll(entries)
            }
        }
        applyDiscovery(mutable.mapValues { it.value.toList() })
    }

    /** إزالة محرك من الكتالوج (عند إزالة حزمة المحرك من النظام). */
    @Synchronized
    internal fun removeEnginePackage(enginePackage: String) {
        val current = discoveredByLanguage ?: return
        val updated = linkedMapOf<String, List<EngineWithVoices>>()
        for ((lang, entries) in current) {
            val kept = entries.filterNot { it.enginePackage == enginePackage }
            if (kept.isNotEmpty()) {
                updated[lang] = kept
            }
        }
        applyDiscovery(updated)
    }

    /** هل يضم الكتالوج الحالي أصواتاً مسجلة للمحرك [enginePackage]؟ */
    fun containsEnginePackage(enginePackage: String): Boolean =
        discoveredByLanguage?.values?.any { list ->
            list.any { it.enginePackage == enginePackage }
        } == true

    /** هل الاكتشاف مُعدَم أو انتهت صلاحيته (بعد مرور ttlMs)؟
     *  أو تغيّر محتوى التخزين بعد بنائه (ع٢٩-9)؟ */
    fun needsRefresh(ttlMs: Long): Boolean =
        lastDiscoveryAtMs == 0L ||
            discoveredAtEpoch != storageEpoch.get() ||
            System.currentTimeMillis() - lastDiscoveryAtMs > ttlMs

    /**
     * يُبطل نتيجة الاكتشاف الحالية (بند 6.5): يُستدعى من مستقبلٍ يراقب
     * تثبيت/إزالة/تحديث محركات TTS الجاهزة في الحزم — فيتجدَّد الاكتشاف
     * عند المطالبة التالية فوراً بدل انتظار انقضاء فترة الصلاحية السابقة
     * (كان المحركُ المثبَّت حديثاً لا يظهر إلا بعد ساعة).
     */
    fun invalidateDiscovery() {
        lastDiscoveryAtMs = 0L
    }

    /**
     * محركات TTS المثبّتة المكتشفة التي توفّر لغةً معيّنة فعلياً، أو null
     * إن لم يكتمل الاكتشاف بعد. تُستخدم في بناء سلسلة التراجع لكل لغة
     * ([SystemVoiceProvider]) فلا يُحاوَل محركٌ لا ينطق اللغة أصلاً؛ لما
     * تبقى الذاكرة فارغة يعود null فيتراجع المتصل لقائمة المثبّتة كلها.
     * تطبيع اللغة بنفس قاعدة الاكتشاف (ISO-2) ليطابق مفتاح الخريطة.
     */
    fun discoveredEnginePackagesFor(languageTag: String): List<String>? {
        val lang = LocaleUtils.normalizeLanguageCode(languageTag)
        return discoveredByLanguage?.get(lang)?.map { it.enginePackage }
    }

    suspend fun allAvailableVoices(locale: Locale): List<VoiceDescriptor> =
        providers
            .filter { it.isConfigured() }
            .flatMap { it.listVoices(locale) }

    fun findProvider(providerId: String): VoiceProvider? {
        val norm = if (providerId == "vocalizer" ||
            providerId == "vocalizer_embedded"
        ) {
            "vocalizer_embedded"
        } else if (providerId == "microsoft" ||
            providerId == "microsoft_embedded"
        ) {
            "microsoft_embedded"
        } else if (providerId == "acapela" ||
            providerId == "acapela_embedded"
        ) {
            "acapela_embedded"
        } else {
            providerId
        }
        return providers.find {
            it.providerId == norm ||
                (norm == "vocalizer_embedded" &&
                    it.providerId == "vocalizer") ||
                (norm == "microsoft_embedded" &&
                    it.providerId == "microsoft") ||
                (norm == "acapela_embedded" &&
                    it.providerId == "acapela")
        }
    }

    /** إغلاق نهائي لكل المزودين (الاتصالات الخارجية لمن يحتاجها) — يُستدعى من
     *  [NateqTtsService.onDestroy] حتى لا تبقى روابط Binder IPC معلقة بعد
     *  تدمير الخدمة. استدعاءات لاحقة لا أثر لها (كل مزود يضمن التسامح). */
    fun shutdown() {
        providers.forEach { provider ->
            runCatching { provider.shutdown() }
        }
    }

    /**
     * اللغات المدعومة إجمالاً (تُستخدم في onIsLanguageAvailable).
     * تُبنى ديناميكياً من نتيجة الاكتشاف عبر كل المحركات، مع بقاء لغات
     * الإعلان الثابت في tts_engine.xml (ar/en/fr/de/es من
     * [VoiceIdContract.declaredVoiceNames]) حداً أدنى مضموناً دائماً
     * حتى لو لم يُكتشف أي محرك إضافي — فيتطابق onGetVoices مع أسماء
     * الملف حرفاً بحرف (اتساق CHECK_TTS_DATA).
     */
    fun supportedLocales(): List<Locale> {
        val languages = LinkedHashSet<String>()
        discoveredByLanguage?.keys?.forEach { languages.add(it) }
        VoiceIdContract.declaredVoiceNames().forEach { name ->
            languages.add(name.substringBefore('-'))
        }
        return languages
            .filter { VisibleLanguages.isVisible(it) }
            .map { localeWithCountryFor(it) }
            .sortedBy { it.language }
    }

    /**
     * قائمة الأصوات (android.speech.tts.Voice) المُعلنة للنظام.
     * هذا هو المصدر الوحيد الذي يقرأ منه النظام في شاشة
     * "تعيين الصوت الخاص بلغة النص المنطوق" (onGetVoices).
     * تُشتق من اللغات المدعومة فعلياً حتى لا تظهر أصوات لا تُنطق.
     *
     * ملاحظة مهمة (سامسونج/بعض المَشغلين): الأصوات يجب أن تُعلن صراحةً
     * بـ KEY_FEATURE_EMBEDDED_SYNTHESIS (offline) وإلا تُصفَّى وتُهمَل من
     * قائمة اللغات. ولا يُضاف KEY_FEATURE_NOT_INSTALLED أبداً. (الثابت
     * offlineFeature في الـ companion ليشاركه declaredVoices أيضاً.)
     */
    private fun voiceNameFor(locale: Locale): String {
        // أسماء الأصوات المعلنة في tts_engine.xml هي "ar-EG"/"en-US" للغتين
        // الأساسيتين، وهي نفسها المعرّفات التي يخزنها تطبيقنا في الإعدادات
        // (بطارية/رسائل/متصل/فئات) والمعرّفات التي يُنتجها
        // SystemVoiceProvider. للّغات المكتشفة حديثاً (fr/de/zh/…) نُصدِر
        // اسمَ اللغة نفسِه (مثل "fr") كصوت موحّد صالح كـ Locale — سامسونج
        // تفتت أسماء الأصوات عبر Locale.forLanguageTag فتنهار على صيغة
        // "<lang>-local" القديمة؛ النطق الفعلي يذهب إلى المحرك الطرفي عبر
        // خريطة التحويل (desiredVoiceName/engine). الصيغة كلها مولّدة من عقد
        // واحد ([VoiceIdContract]) يشارك المزوّد في استخدامه فلا تنحرف الأسماء
        // المعلنة عن معرّفات الواصفات مجدداً.
        return VoiceIdContract.createId(locale.language)
    }

    fun supportedVoices(): List<Voice> =
        supportedLocales().map { locale ->
            Voice(
                voiceNameFor(locale),
                locale,
                Voice.QUALITY_HIGH,
                Voice.LATENCY_LOW,
                false, // requiresNetworkConnection = false (محلي بالكامل)
                offlineFeature
            )
        }

    /** معرّف الصوت الافتراضي للغة (يُطابق أسماء supportedVoices) */
    fun defaultVoiceNameForLanguage(language: String): String? =
        supportedLocales()
            .firstOrNull { it.language == language }
            ?.let { voiceNameFor(it) }

    /**
     * يتحقق مما إذا كانت اللغة مرئية وفق محددات تصفية المحركات.
     * العربية والإنجليزية مرئيتان دائماً كأساس للتطبيق.
     */
    fun isLanguageVisible(lang: String): Boolean {
        if (!VisibleEngines.isFilterEnabled()) return true
        if (lang == LanguageCode.AR.tag || lang == LanguageCode.EN.tag) {
            return true
        }
        val engines = discoveredByLanguage?.get(lang) ?: return false
        return engines.any { VisibleEngines.isVisible(it.enginePackage) }
    }
}
