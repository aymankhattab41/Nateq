package com.aymankhattab.nateq.core.audio.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.providers.EnginePicker
import com.aymankhattab.nateq.core.common.VisibleEngines
import com.aymankhattab.nateq.core.common.VisibleLanguages
import com.aymankhattab.nateq.core.data.SettingsRepository
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class VoiceCatalogOnDemandDiscoveryTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        EnginePicker.invalidateCache()
        VoiceCatalog.clearBlacklistForTesting(context)
        VoiceCatalog.clearDiskVoiceCacheForTesting(context)
        VoiceCatalog.resetDiscoveryCancellation()
        SettingsRepository.resetInstanceForTesting()
        VisibleLanguages.resetForTest()
        VisibleEngines.resetForTest()
    }

    @After
    fun tearDown() {
        EnginePicker.invalidateCache()
        VoiceCatalog.clearBlacklistForTesting(context)
        VoiceCatalog.clearDiskVoiceCacheForTesting(context)
        VoiceCatalog.resetDiscoveryCancellation()
        SettingsRepository.resetInstanceForTesting()
        VisibleLanguages.resetForTest()
        VisibleEngines.resetForTest()
    }

    private fun registerFakeTtsEngine(pkg: String, label: String) {
        val pm = shadowOf(context.packageManager)
        val serviceName = ComponentName(pkg, "$pkg.TtsService")
        pm.addOrUpdateService(
            android.content.pm.ServiceInfo().apply {
                packageName = pkg
                name = serviceName.className
                nonLocalizedLabel = label
                exported = true
            }
        )
        pm.addIntentFilterForService(
            serviceName,
            IntentFilter(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        )
        EnginePicker.invalidateCache()
    }

    private fun fakeVoice(tag: String): Voice = Voice(
        "voice-$tag",
        Locale.forLanguageTag(tag),
        Voice.QUALITY_HIGH,
        Voice.LATENCY_NORMAL,
        false,
        emptySet()
    )

    @Test
    fun onGetVoices_andOnIsLanguageAvailable_useCacheOnly_zeroBinding() {
        val existingEngines = listOf(
            "com.ext.eng1" to "fr-FR",
            "com.ext.eng2" to "de-DE",
            "com.ext.eng3" to "es-ES"
        )
        existingEngines.forEachIndexed { idx, (pkg, _) ->
            registerFakeTtsEngine(pkg, "Engine $idx")
        }

        val controller = Robolectric.buildService(
            NateqTtsService::class.java
        ).create()
        val service = controller.get()
        val catalogField = NateqTtsService::class.java
            .getDeclaredField("catalog")
            .apply { isAccessible = true }
        val catalog = catalogField.get(service) as VoiceCatalog

        // قياس «قبل»: محاكاة اكتشاف شامل يربط المحركات الثلاثة (200ms لكل محرك)
        VoiceCatalog.testSingleEngineProber = { _, pkg ->
            delay(180L)
            val tag = existingEngines.first { it.first == pkg }.second
            listOf(fakeVoice(tag))
        }
        VoiceCatalog.totalExternalProbeCalls.set(0)
        val beforeStartNs = System.nanoTime()
        runBlocking {
            val res = VoiceCatalog.discoverAllLanguagesAcrossEngines(context)
            catalog.applyDiscovery(res.languages)
        }
        val beforeMs = (System.nanoTime() - beforeStartNs) / 1_000_000.0
        val beforeProbes = VoiceCatalog.totalExternalProbeCalls.get()
        assertEquals(3, beforeProbes)

        // محاكاة انتهاء صلاحية أكثر من ساعة (> 1h) وحتى أكثر من 24h
        val aged23h = System.currentTimeMillis() - (23L * 60L * 60L * 1000L)
        catalog.applyDiscovery(catalog.currentDiscoverySnapshot(), aged23h)
        assertFalse(catalog.needsRefresh(NateqTtsService.DISCOVERY_TTL_MS))

        val expired25h = System.currentTimeMillis() - (25L * 60L * 60L * 1000L)
        catalog.applyDiscovery(catalog.currentDiscoverySnapshot(), expired25h)
        assertTrue(catalog.needsRefresh(NateqTtsService.DISCOVERY_TTL_MS))

        // قياس «بعد»: onGetVoices وonIsLanguageAvailable لا تربطان أي محرك
        val loggedTimings = mutableListOf<String>()
        service.onGetVoicesLogPrinter = { line -> loggedTimings.add(line) }
        VoiceCatalog.totalExternalProbeCalls.set(0)

        val voices = service.onGetVoices()
        val afterMs = service.lastOnGetVoicesDurationNs / 1_000_000.0
        val frAvail = service.queryLanguageAvailabilityForTesting(
            "fr",
            "FR",
            ""
        )

        assertEquals(0, VoiceCatalog.totalExternalProbeCalls.get())
        assertEquals(TextToSpeech.LANG_AVAILABLE, frAvail)
        assertTrue(voices.any { it.locale?.language == "fr" })
        assertEquals(1, loggedTimings.size)
        assertTrue(loggedTimings.first().contains("[onGetVoicesTiming]"))
        println(
            "Benchmark onGetVoices | beforeFullBindMs=$beforeMs " +
                "(probes=$beforeProbes) | afterCacheOnlyMs=$afterMs (probes=0)"
        )
        assertTrue(afterMs < beforeMs)
    }

    @Test
    fun packageBroadcasts_invalidateOnlyTtsEngines_andSurfaceNewEngineLive() {
        val extExisting = "com.existing.tts"
        val extNew = "com.brandnew.tts"
        registerFakeTtsEngine(extExisting, "Existing TTS")

        val controller = Robolectric.buildService(
            NateqTtsService::class.java
        ).create()
        val service = controller.get()
        val catalogField = NateqTtsService::class.java
            .getDeclaredField("catalog")
            .apply { isAccessible = true }
        val catalog = catalogField.get(service) as VoiceCatalog

        val initialTime = System.currentTimeMillis()
        catalog.applyDiscovery(
            mapOf(
                "fr" to listOf(
                    EngineWithVoices(
                        extExisting,
                        "Existing TTS",
                        listOf(fakeVoice("fr-FR"))
                    )
                )
            ),
            initialTime
        )
        VoiceCatalog.cacheEngineVoices(
            extExisting,
            listOf(fakeVoice("fr-FR")),
            context
        )

        val probedPackages = java.util.Collections.synchronizedList(
            mutableListOf<String>()
        )
        VoiceCatalog.testSingleEngineProber = { _, pkg ->
            probedPackages.add(pkg)
            when (pkg) {
                extNew -> listOf(fakeVoice("ja-JP"))
                extExisting -> listOf(fakeVoice("fr-FR"))
                else -> emptyList()
            }
        }
        VoiceCatalog.totalExternalProbeCalls.set(0)

        // بث لتطبيق عادي (ليس محرك نطق): لا يُبطِل الكتالوج ولا يسبر أي محرك
        service.handlePackageBroadcastForTesting(
            context,
            Intent(
                Intent.ACTION_PACKAGE_ADDED,
                Uri.parse("package:com.random.notesapp")
            )
        )
        assertFalse(catalog.needsRefresh(NateqTtsService.DISCOVERY_TTL_MS))
        assertEquals(0, VoiceCatalog.totalExternalProbeCalls.get())

        // تثبيت محرك نطق جديد أثناء تشغيل التطبيق دون إعادة تشغيله
        registerFakeTtsEngine(extNew, "Brand New TTS")
        service.handlePackageBroadcastForTesting(
            context,
            Intent(
                Intent.ACTION_PACKAGE_ADDED,
                Uri.parse("package:$extNew")
            )
        )
        runBlocking {
            service.getDiscoveryJobForTesting()?.join()
        }

        // سُبر المحرك الجديد وحده فقط (لا إعادة ربط للمحرك القديم)
        assertEquals(listOf(extNew), probedPackages)
        assertEquals(1, VoiceCatalog.totalExternalProbeCalls.get())
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            service.queryLanguageAvailabilityForTesting("ja", "JP", "")
        )
        assertTrue(service.onGetVoices().any { it.locale?.language == "ja" })
        assertTrue(service.onGetVoices().any { it.locale?.language == "fr" })

        // تحديث المحرك نفسه عبر ACTION_PACKAGE_REPLACED
        VoiceCatalog.testSingleEngineProber = { _, pkg ->
            probedPackages.add("$pkg#replaced")
            listOf(fakeVoice("ja-JP"), fakeVoice("ko-KR"))
        }
        service.handlePackageBroadcastForTesting(
            context,
            Intent(
                Intent.ACTION_PACKAGE_REPLACED,
                Uri.parse("package:$extNew")
            )
        )
        runBlocking {
            service.getDiscoveryJobForTesting()?.join()
        }
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            service.queryLanguageAvailabilityForTesting("ko", "KR", "")
        )

        // إزالة المحرك عبر ACTION_PACKAGE_REMOVED يزيله فوراً دون أي ربط
        val probesBeforeRemove = VoiceCatalog.totalExternalProbeCalls.get()
        service.handlePackageBroadcastForTesting(
            context,
            Intent(
                Intent.ACTION_PACKAGE_REMOVED,
                Uri.parse("package:$extNew")
            )
        )
        assertEquals(
            probesBeforeRemove,
            VoiceCatalog.totalExternalProbeCalls.get()
        )
        assertEquals(
            TextToSpeech.LANG_NOT_SUPPORTED,
            service.queryLanguageAvailabilityForTesting("ja", "JP", "")
        )
        assertFalse(service.onGetVoices().any { it.locale?.language == "ja" })
    }
}
