package com.aymankhattab.nateq.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.aymankhattab.nateq.core.audio.enginehost.EngineHostClient
import com.aymankhattab.nateq.core.audio.enginehost.HostCrashDiagnostics
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
import com.aymankhattab.nateq.core.audio.providers.EnginePicker
import com.aymankhattab.nateq.core.audio.providers.EngineStatusRegistry
import com.aymankhattab.nateq.core.audio.providers.DownloadError
import com.aymankhattab.nateq.core.audio.providers.DownloadHttpHelper
import com.aymankhattab.nateq.core.audio.providers.DownloadLog
import com.aymankhattab.nateq.core.audio.providers.EmbeddedStorage
import com.aymankhattab.nateq.core.audio.providers.AcapelaEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaModuleProvider
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceDiagnostics
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceManifest
import com.aymankhattab.nateq.core.audio.providers.AcapelaVoiceRepository
import com.aymankhattab.nateq.core.audio.providers.MicrosoftCatalogItem
import com.aymankhattab.nateq.core.audio.providers.MicrosoftDownloader
import com.aymankhattab.nateq.core.audio.providers.MicrosoftEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.MicrosoftModelCatalog
import com.aymankhattab.nateq.core.audio.providers.MicrosoftStagesLog
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerCatalogItem
import com.aymankhattab.nateq.core.audio.providers.VocalizerDownloader
import com.aymankhattab.nateq.core.audio.providers.VocalizerEmbeddedVoiceProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerModelCatalog
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleProvider
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleRecovery
import com.aymankhattab.nateq.core.audio.providers.VoiceDownloadManager
import com.aymankhattab.nateq.core.data.SettingsRepository
import com.aymankhattab.nateq.feature.settings.R
import com.aymankhattab.nateq.util.LanguageCode
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.aymankhattab.nateq.core.common.AppDispatchers
import java.io.File
import java.util.Locale

/**
 * ضابط شاشة تنزيل وإدارة أصوات ومحركات
 * Vocalizer Expressive 2 و Vocalizer المدمجة.
 */
internal class EmbeddedEngineDownloaderController(
    private val fragment: VoiceSelectionFragment,
    private val settings: SettingsRepository,
    private val preview: VoicePreviewHelper
) {

    var onStatusChanged: () -> Unit = {}

    private var activeEngine = "vocalizer"

    /** يمنع تكرار إضافة المستمع ويكفل إزالته عند التدمير. */
    private var listenerAttached = false

    /** رسم Acapela الجاري — يُلغى عند طلب رسم أحدث فلا تتكرر البطاقات. */
    private var acapelaRenderJob: Job? = null
    private var acapelaRenderGeneration = 0

    /** ملء ذاكرة تعداد Acapela في الخلفية (طلب واحد في كل مرة). */
    private var acapelaWarmJob: Job? = null

    private enum class NavLevel { LANGUAGES, VOICES, QUALITIES }
    private var navLevel = NavLevel.LANGUAGES
    private var selectedLocale: Locale? = null
    private var selectedVoiceKey: String? = null

    private val downloadListener =
        VoiceDownloadManager.DownloadListener { voiceId, state ->
            fragment.activity?.runOnUiThread {
                val root = fragment.view ?: return@runOnUiThread
                when (state) {
                    is VoiceDownloadManager.DownloadState.Downloading -> {
                        updateProgressUi(root, voiceId, state.percent)
                    }
                    is VoiceDownloadManager.DownloadState.Success -> {
                        Toast.makeText(
                            fragment.requireContext(),
                            R.string.embedded_download_success,
                            Toast.LENGTH_SHORT
                        ).show()
                        onStatusChanged()
                        renderVoicesList(root)
                        notifyCatalogChanged()
                    }
                    is VoiceDownloadManager.DownloadState.Error -> {
                        val err = state.error
                        val details = err.details.ifBlank {
                            err.message ?: err.code
                        }
                        val displayMsg = "[${err.code}] $details"
                        Toast.makeText(
                            fragment.requireContext(),
                            fragment.getString(
                                R.string.embedded_download_error,
                                displayMsg
                            ),
                            Toast.LENGTH_LONG
                        ).show()
                        renderVoicesList(root)
                    }
                    is VoiceDownloadManager.DownloadState.Cancelled -> {
                        Toast.makeText(
                            fragment.requireContext(),
                            R.string.embedded_download_cancelled,
                            Toast.LENGTH_SHORT
                        ).show()
                        renderVoicesList(root)
                    }
                    VoiceDownloadManager.DownloadState.Idle -> {
                        renderVoicesList(root)
                    }
                }
            }
        }

    fun setup(root: View) {
        if (!listenerAttached) {
            VoiceDownloadManager.addListener(downloadListener)
            listenerAttached = true
        }

        // ع٢٩-8 بند 2: تهيئة قائمة حالة المحركات الثلاثة
        // (دائماً ظاهرة)
        renderEngineStatusList(root)

        val engineToggle = root.findViewById<MaterialButtonToggleGroup>(
            R.id.toggle_group_engine_filter
        )

        engineToggle?.check(
            when (activeEngine) {
                "microsoft" -> R.id.btn_engine_microsoft
                "acapela" -> R.id.btn_engine_acapela
                else -> R.id.btn_engine_vocalizer
            }
        )
        engineToggle?.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                activeEngine = when (checkedId) {
                    R.id.btn_engine_microsoft -> "microsoft"
                    R.id.btn_engine_acapela -> "acapela"
                    else -> "vocalizer"
                }
                navLevel = NavLevel.LANGUAGES
                selectedLocale = null
                selectedVoiceKey = null
                renderVoicesList(root)
            }
        }

        val btnImportZip = root.findViewById<MaterialButton>(
            R.id.btn_import_acapela_voice
        )
        btnImportZip?.setOnClickListener {
            fragment.openAcapelaZipLauncher.launch(
                arrayOf(
                    "application/zip",
                    "application/x-zip-compressed",
                    "*/*"
                )
            )
        }

        renderVoicesList(root)
        warmAcapelaCache()
        VocalizerModuleRecovery.consumePendingNotice()?.let { msg ->
            Toast.makeText(root.context, msg, Toast.LENGTH_LONG).show()
        }
    }

    fun refresh(root: View) {
        warmAcapelaCache()
        renderVoicesList(root)
    }

    /** يفصل مستمع التنزيل عند تدمير الواجهة (منع تسريب الفصيل). */
    fun detach() {
        if (listenerAttached) {
            VoiceDownloadManager.removeListener(downloadListener)
            listenerAttached = false
        }
        acapelaRenderJob?.cancel()
        acapelaWarmJob?.cancel()
    }

    private var cachedSummaryText: String? = null
    private var lastSummaryStorageVersion: Int = -1
    private var lastSummaryTimestampMs: Long = 0L

    /**
     * بناء نص ملخص حالة الأصوات المثبتة للبطاقة مع كاش
     * يمنع الفحص المتكرر (ع٣٢-2).
     */
    fun buildStatusSummary(): String {
        val now = android.os.SystemClock.uptimeMillis()
        val curVersion = EmbeddedStorage.version
        if (cachedSummaryText != null &&
            curVersion == lastSummaryStorageVersion &&
            (now - lastSummaryTimestampMs) < 10000L
        ) {
            return cachedSummaryText!!
        }
        val ctx = fragment.context ?: return ""

        val vocDir = VocalizerDownloader.getVocalizerBaseDir(ctx)
        val vocCount = VocalizerModelCatalog.ITEMS.count { item ->
            VocalizerModelCatalog.isVoiceInstalled(vocDir, item)
        }
        val msDir = MicrosoftDownloader.getMicrosoftBaseDir(ctx)
        val msItems = MicrosoftModelCatalog.getItems(ctx)
        val msCount = msItems.count { item ->
            MicrosoftModelCatalog.isVoiceInstalled(msDir, item)
        }

        val acSnapshot = AcapelaVoiceRepository.getSnapshot()
        val isAcLoading = !acSnapshot.isLoaded
        if (isAcLoading) {
            warmAcapelaCache()
        }
        val acCount = acSnapshot.voices.size
        val total = vocCount + msCount + acCount
        val isAr = LanguageCode.isArabic(Locale.getDefault().language)
        val result = if (isAcLoading && total == 0) {
            if (isAr) {
                "جاري فحص الأصوات..."
            } else {
                "Checking installed voices..."
            }
        } else if (total > 0) {
            if (isAr) {
                "$total أصوات مثبتة"
            } else {
                "$total voices installed"
            }
        } else {
            if (isAr) {
                "لا توجد أصوات مثبتة"
            } else {
                "No voices installed"
            }
        }
        cachedSummaryText = result
        lastSummaryStorageVersion = curVersion
        lastSummaryTimestampMs = now
        return result
    }

    private fun renderVoicesList(root: View) {
        val container = root.findViewById<LinearLayout>(
            R.id.ll_embedded_voices_list
        ) ?: return
        val emptyView = root.findViewById<TextView>(
            R.id.tv_embedded_empty
        )

        container.removeAllViews()

        val isAcapela = activeEngine == "acapela"
        root.findViewById<MaterialButton>(
            R.id.btn_import_acapela_voice
        )?.visibility = if (isAcapela) View.VISIBLE else View.GONE

        val btnInstallModule = root.findViewById<MaterialButton>(
            R.id.btn_install_neural_module
        )
        val needNeuralModule = activeEngine == "microsoft" &&
            !NeuralEngineProvider.isAvailable(container.context)
        val needVocalizerModule = activeEngine == "vocalizer" &&
            !VocalizerModuleProvider.isAvailable(container.context)
        val needAcapelaModule = isAcapela &&
            !AcapelaModuleProvider.isAvailable(container.context) &&
            EmbeddedStorage.inventory(
                container.context,
                EmbeddedStorage.Engine.ACAPELA
            ).isCompleteVoicePresent
        btnInstallModule?.visibility =
            if (needNeuralModule || needVocalizerModule || needAcapelaModule) {
                View.VISIBLE
            } else {
                View.GONE
            }
        if (needNeuralModule) {
            btnInstallModule?.setText(
                R.string.neural_module_not_installed_tap_to_download
            )
            btnInstallModule?.setOnClickListener {
                NeuralModulePromptHelper.startInstallWithProgress(
                    container.context,
                    fragment.activity
                ) { refreshAfterModuleInstall() }
            }
        } else if (needVocalizerModule) {
            btnInstallModule?.setText(
                R.string.vocalizer_module_not_installed_tap_to_download
            )
            btnInstallModule?.setOnClickListener {
                NeuralModulePromptHelper.startVocalizerInstallWithProgress(
                    container.context,
                    fragment.activity
                ) { refreshAfterModuleInstall() }
            }
        } else if (needAcapelaModule) {
            btnInstallModule?.setText(
                R.string.acapela_module_not_installed_tap_to_download
            )
            btnInstallModule?.setOnClickListener {
                NeuralModulePromptHelper.startAcapelaInstallWithProgress(
                    container.context,
                    fragment.activity
                ) { refreshAfterModuleInstall() }
            }
        }

        when (activeEngine) {
            "microsoft" -> renderMicrosoftNav(container, emptyView)
            "acapela" -> renderAcapelaVoices(container, emptyView)
            else -> renderVocalizerNav(container, emptyView)
        }
        renderNavHeader(root)
    }

    private fun renderAcapelaVoices(
        container: LinearLayout,
        emptyView: TextView?
    ) {
        val ctx = fragment.context ?: return
        // قراءة المانيفست على IO: كانت تُنفَّذ على الخيط الرئيسي عند كل
        // تحديث (Skipped frames أثناء النطق). أي طلب أحدث يُلغي السابق
        // فيمنع ازدواج البطاقات، والتخزين المؤقت يجعل التكرار بلا قراءة.
        acapelaRenderJob?.cancel()
        val generation = ++acapelaRenderGeneration
        acapelaRenderJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val voices = withContext(AppDispatchers.io) {
                AcapelaVoiceRepository.getOrRefreshSnapshot(ctx).voices
            }
            if (generation != acapelaRenderGeneration) return@launch
            if (!fragment.isAdded) return@launch
            paintAcapelaVoices(container, emptyView, voices)
            // صار التخزين دافئاً: يُحدَّث ملخص البطاقة بلا قراءة إضافية.
            onStatusChanged()
        }
    }

    /** يرسم بطاقات Acapela بعد قراءة أصواتها على الخيط الخلفي. */
    private fun paintAcapelaVoices(
        container: LinearLayout,
        emptyView: TextView?,
        voices: List<AcapelaVoiceManifest.VoiceInfo>
    ) {
        val ctx = fragment.context ?: return
        container.removeAllViews()
        if (voices.isEmpty()) {
            emptyView?.text = ctx.getString(R.string.acapela_no_voices_found)
            emptyView?.visibility = View.VISIBLE
            return
        }
        emptyView?.visibility = View.GONE
        val inflater = LayoutInflater.from(ctx)
        for (voice in voices) {
            val itemView = inflater.inflate(
                R.layout.item_embedded_voice,
                container,
                false
            )
            bindAcapelaCard(itemView, voice)
            container.addView(itemView)
        }
    }

    /**
     * يملأ ذاكرة تعداد Acapela على IO ثم يُحدّث ملخص البطاقة.
     *
     * لا يتكرر ما دام طلب سابق جارياً، فاستدعاؤه من ملخص الحالة (كل
     * تحديث واجهة) لا يُنشئ قراءات متوازية.
     */
    private fun warmAcapelaCache() {
        val ctx = fragment.context ?: return
        if (acapelaWarmJob?.isActive == true) return
        if (fragment.view == null) return
        acapelaWarmJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            withContext(AppDispatchers.io) {
                AcapelaVoiceRepository.getOrRefreshSnapshot(ctx)
            }
            if (fragment.isAdded) {
                onStatusChanged()
            }
        }
    }

    private fun bindAcapelaCard(
        view: View,
        voice: AcapelaVoiceManifest.VoiceInfo
    ) {
        val ctx = fragment.requireContext()
        val tvTitle = view.findViewById<TextView>(R.id.tv_voice_title)
        val tvSubtitle = view.findViewById<TextView>(R.id.tv_voice_subtitle)
        val badge = view.findViewById<TextView>(R.id.tv_voice_status_badge)
        val btnDownload = view.findViewById<MaterialButton>(
            R.id.btn_voice_download
        )
        val btnTestConn = view.findViewById<MaterialButton>(
            R.id.btn_voice_test_connection
        )
        val btnPreview = view.findViewById<MaterialButton>(
            R.id.btn_voice_preview
        )
        val btnDelete = view.findViewById<MaterialButton>(
            R.id.btn_voice_delete
        )

        tvTitle.text = voice.displayName
        val langKnown = voice.languageKnown &&
            voice.locale.language.isNotBlank()
        val langName = if (langKnown) {
            voice.locale.displayLanguage
        } else {
            "تحذير: لغة مجهولة"
        }
        tvSubtitle.text = "$langName • ${voice.sampleRate} Hz"

        badge.visibility = View.VISIBLE
        val isFallback = com.aymankhattab.nateq.core.audio.engine
            .SpeechFallbackTracker.isAcapelaFallbackActive()
        if (!langKnown) {
            badge.text = "لغة مجهولة — لن يُوجَّه"
        } else if (isFallback) {
            badge.text = "تعثّر (صوت بديل)"
        }
        btnDownload.visibility = View.GONE
        btnTestConn.visibility = View.GONE
        btnPreview.visibility = View.VISIBLE
        btnDelete.visibility = View.VISIBLE

        btnPreview.setOnClickListener {
            if (!AcapelaModuleProvider.isAvailable(ctx)) {
                NeuralModulePromptHelper.promptOrInstallAcapela(
                    ctx,
                    fragment.activity
                ) {
                    refreshAfterModuleInstall()
                    btnPreview.performClick()
                }
                return@setOnClickListener
            }
            val sample = if (LanguageCode.isArabic(voice.locale.language)) {
                "أهلاً بك، هذه معاينة لصوت ${voice.voiceName} عبر محرك أكابيلا"
            } else {
                "Hello, this is a voice preview for ${voice.voiceName}"
            }
            val params = PreviewParams(
                enginePkg = AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                voiceName = voice.voiceName,
                languageTag = voice.locale.toLanguageTag(),
                speechRate = 1.0f,
                pitch = 1.0f,
                volume = 1.0f,
                sampleText = sample
            )
            preview.play(params)
        }

        btnDelete.setOnClickListener {
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.acapela_delete_voice_confirm_title)
                .setMessage(
                    ctx.getString(
                        R.string.acapela_delete_voice_confirm_msg,
                        voice.displayName
                    )
                )
                .setPositiveButton(R.string.embedded_delete_btn) { _, _ ->
                    voice.dir.deleteRecursively()
                    EmbeddedStorage.bumpVersion()
                    EnginePicker.invalidateAfterStorageChange()
                    fragment.view?.let { root ->
                        renderVoicesList(root)
                        renderEngineStatusList(root)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /** توزيع المستوى الحالي في الهرم: لغة ← صوت ← جودة. */
    private fun renderVocalizerNav(
        container: LinearLayout,
        emptyView: TextView?
    ) {
        when (navLevel) {
            NavLevel.LANGUAGES -> renderLanguages(container, emptyView)
            NavLevel.VOICES -> renderVoices(container, emptyView)
            NavLevel.QUALITIES -> renderQualities(container, emptyView)
        }
    }

    /** المستوى ١: اللغات، وكل صفٍّ له أيقونة تفتح أصواتها. */
    private fun renderLanguages(
        container: LinearLayout,
        emptyView: TextView?
    ) {
        val locales = EmbeddedVoiceTree.vocalizerLanguages()
        if (locales.isEmpty()) {
            emptyView?.visibility = View.VISIBLE
            return
        }
        emptyView?.visibility = View.GONE

        val inflater = LayoutInflater.from(fragment.requireContext())
        for (locale in locales) {
            val itemView = inflater.inflate(
                R.layout.item_embedded_language,
                container,
                false
            )
            val title = languageTitle(locale)
            val tag = locale.toLanguageTag()
            itemView.findViewById<TextView>(
                R.id.tv_language_title
            ).text = title
            itemView.findViewById<TextView>(
                R.id.tv_language_tag
            ).text = tag
            itemView.contentDescription = "$title، $tag"
            itemView.setOnClickListener {
                selectedLocale = locale
                selectedVoiceKey = null
                navLevel = NavLevel.VOICES
                fragment.view?.let { renderVoicesList(it) }
            }
            container.addView(itemView)
        }
    }

    /** المستوى ٢: أصوات اللغة، وكل صوتٍ له أيقونة تفتح جوداته. */
    private fun renderVoices(
        container: LinearLayout,
        emptyView: TextView?
    ) {
        val locale = selectedLocale ?: return
        val voices = EmbeddedVoiceTree.vocalizerVoices(locale)
        if (voices.isEmpty()) {
            emptyView?.visibility = View.VISIBLE
            return
        }
        emptyView?.visibility = View.GONE

        val ctx = fragment.requireContext()
        val isAr = LanguageCode.isArabic(Locale.getDefault().language)
        val baseDir = VocalizerDownloader.getVocalizerBaseDir(ctx)
        val inflater = LayoutInflater.from(ctx)
        for (node in voices) {
            val installed = node.variants.count {
                VocalizerModelCatalog.isVoiceInstalled(baseDir, it)
            }
            val itemView = inflater.inflate(
                R.layout.item_embedded_voice_group,
                container,
                false
            )
            val groupTitle = if (isAr) node.titleAr else node.titleEn
            val groupSub = fragment.getString(
                R.string.embedded_voice_installed_count,
                installed,
                node.variants.size
            )
            itemView.findViewById<TextView>(
                R.id.tv_voice_group_title
            ).text = groupTitle
            itemView.findViewById<TextView>(
                R.id.tv_voice_group_subtitle
            ).text = groupSub
            itemView.contentDescription = "$groupTitle، $groupSub"
            itemView.setOnClickListener {
                selectedVoiceKey = node.key
                navLevel = NavLevel.QUALITIES
                fragment.view?.let { renderVoicesList(it) }
            }
            container.addView(itemView)
        }
    }

    /** المستوى ٣: جودات الصوت المختار (مضغوط/عالية) كبطاقات تنزيل. */
    private fun renderQualities(
        container: LinearLayout,
        emptyView: TextView?
    ) {
        val locale = selectedLocale ?: return
        val key = selectedVoiceKey ?: return
        val node = EmbeddedVoiceTree.vocalizerVoices(locale)
            .firstOrNull { it.key == key }
        if (node == null || node.variants.isEmpty()) {
            emptyView?.visibility = View.VISIBLE
            return
        }
        emptyView?.visibility = View.GONE

        val inflater = LayoutInflater.from(fragment.requireContext())
        for (item in node.variants) {
            val itemView = inflater.inflate(
                R.layout.item_embedded_voice,
                container,
                false
            )
            bindVocalizerCard(itemView, item)
            container.addView(itemView)
        }
    }

    /** شريط التنقّل: زر رجوع + مسار المستوى الحالي. */
    private fun renderNavHeader(root: View) {
        val header = root.findViewById<LinearLayout>(
            R.id.ll_embedded_nav_header
        ) ?: return
        val breadcrumb = root.findViewById<TextView>(
            R.id.tv_embedded_nav_breadcrumb
        )
        val back = root.findViewById<MaterialButton>(
            R.id.btn_embedded_nav_back
        )
        back?.setOnClickListener { navigateUp() }

        when (navLevel) {
            NavLevel.LANGUAGES -> {
                header.visibility = View.GONE
            }
            NavLevel.VOICES -> {
                header.visibility = View.VISIBLE
                breadcrumb?.text = languageTitle(selectedLocale)
            }
            NavLevel.QUALITIES -> {
                header.visibility = View.VISIBLE
                val voiceTitle = selectedVoiceTitle()
                breadcrumb?.text = if (voiceTitle != null) {
                    fragment.getString(
                        R.string.embedded_nav_breadcrumb,
                        languageTitle(selectedLocale),
                        voiceTitle
                    )
                } else {
                    languageTitle(selectedLocale)
                }
            }
        }
    }

    private fun languageTitle(locale: Locale?): String {
        if (locale == null) return ""
        return locale.getDisplayLanguage(Locale.getDefault())
    }

    private fun selectedVoiceTitle(): String? {
        val locale = selectedLocale ?: return null
        val key = selectedVoiceKey ?: return null
        val isAr = LanguageCode.isArabic(Locale.getDefault().language)
        return if (activeEngine == "microsoft") {
            val ctx = fragment.requireContext()
            val items = MicrosoftModelCatalog.getItems(ctx)
            val node = EmbeddedVoiceTree.microsoftVoices(items, locale)
                .firstOrNull { it.key == key } ?: return null
            if (isAr) node.titleAr else node.titleEn
        } else {
            val node = EmbeddedVoiceTree.vocalizerVoices(locale)
                .firstOrNull { it.key == key } ?: return null
            if (isAr) node.titleAr else node.titleEn
        }
    }

    /** الرجوع درجةً واحدة في الهرم. */
    private fun navigateUp() {
        when (navLevel) {
            NavLevel.QUALITIES -> {
                navLevel = NavLevel.VOICES
                selectedVoiceKey = null
            }
            NavLevel.VOICES -> {
                navLevel = NavLevel.LANGUAGES
                selectedLocale = null
            }
            NavLevel.LANGUAGES -> return
        }
        fragment.view?.let { renderVoicesList(it) }
    }


    private fun bindVocalizerCard(view: View, item: VocalizerCatalogItem) {
        val ctx = fragment.requireContext()
        val isAr = LanguageCode.isArabic(Locale.getDefault().language)

        val tvTitle = view.findViewById<TextView>(R.id.tv_voice_title)
        val tvSubtitle = view.findViewById<TextView>(R.id.tv_voice_subtitle)
        val badge = view.findViewById<TextView>(R.id.tv_voice_status_badge)
        val btnDownload = view.findViewById<MaterialButton>(
            R.id.btn_voice_download
        )
        val btnTestConn = view.findViewById<MaterialButton>(
            R.id.btn_voice_test_connection
        )
        val btnPreview = view.findViewById<MaterialButton>(
            R.id.btn_voice_preview
        )
        val btnDelete = view.findViewById<MaterialButton>(
            R.id.btn_voice_delete
        )
        val llProgress = view.findViewById<LinearLayout>(
            R.id.ll_download_progress
        )
        val pbDownload = view.findViewById<ProgressBar>(R.id.pb_download)
        val tvProgress = view.findViewById<TextView>(
            R.id.tv_download_progress_text
        )
        val btnCancel = view.findViewById<MaterialButton>(
            R.id.btn_voice_cancel
        )

        tvTitle.text = if (isAr) item.displayNameAr else item.displayNameEn
        val langTag = item.locale.toLanguageTag()

        val baseDir = VocalizerDownloader.getVocalizerBaseDir(ctx)
        val isInstalled = VocalizerModelCatalog.isVoiceInstalled(baseDir, item)
        val isDownloading = VoiceDownloadManager.isDownloading(item.id)
        val downloadState = VoiceDownloadManager.getState(item.id)
        var partialBytes = VoiceDownloadManager.getPartialBytes(ctx, item.id)
        val expectedBytes = item.sizeMb.toLong() * 1024L * 1024L
        // ملفُّ الجزء الناقص لا يجوز أن يتجاوز حجم الصوت المتوقع بفارق
        // كبير؛ فإن حدث فهو تالفٌ أو من صوت آخر فيُطرح فوراً.
        if (partialBytes > expectedBytes + expectedBytes / 2) {
            VoiceDownloadManager.deletePartial(ctx, item.id)
            partialBytes = 0L
        }

        if (isDownloading) {
            badge.visibility = View.GONE
            btnDownload.visibility = View.GONE
            btnTestConn?.visibility = View.GONE
            btnPreview.visibility = View.GONE
            btnDelete.visibility = View.GONE
            llProgress.visibility = View.VISIBLE
            val pct = when (downloadState) {
                is VoiceDownloadManager.DownloadState.Downloading -> {
                    downloadState.percent
                }
                else -> 0
            }
            pbDownload.progress = pct
            tvProgress.text = fragment.getString(
                R.string.embedded_downloading,
                pct
            )
            btnCancel?.setOnClickListener {
                VoiceDownloadManager.cancelDownload(ctx, item.id)
            }
        } else if (isInstalled) {
            tvSubtitle.text =
                "Vocalizer • $langTag • ${item.sizeMb} MB • " +
                item.quality
            badge.visibility = View.VISIBLE
            btnDownload.visibility = View.GONE
            btnTestConn?.visibility = View.GONE
            btnPreview.visibility = View.VISIBLE
            btnDelete.visibility = View.VISIBLE
            llProgress.visibility = View.GONE

            btnPreview.setOnClickListener {
                previewVocalizerVoice(item)
            }

            btnDelete.setOnClickListener {
                confirmDeleteVocalizerVoice(item)
            }
        } else {
            badge.visibility = View.GONE
            btnDownload.visibility = View.VISIBLE
            btnTestConn?.visibility = View.VISIBLE
            btnPreview.visibility = View.GONE
            btnDelete.visibility = View.GONE
            llProgress.visibility = View.GONE

            if (partialBytes > 0) {
                btnDownload.text = fragment.getString(
                    R.string.embedded_resume_download_btn
                )
                val hint = fragment.getString(
                    R.string.embedded_partial_download_hint,
                    formatSize(partialBytes)
                )
                tvSubtitle.text =
                    "Vocalizer • $langTag • ${item.sizeMb} MB • $hint"
            } else {
                btnDownload.text = fragment.getString(
                    R.string.embedded_download_btn
                )
                tvSubtitle.text =
                    "Vocalizer • $langTag • ${item.sizeMb} MB • " +
                    item.quality
            }

            btnTestConn?.setOnClickListener {
                testVoiceConnection(item.voiceName, item.downloadUrl)
            }

            btnDownload.setOnClickListener {
                confirmAndStartVocalizerDownload(item)
            }
        }
    }

    private fun testVoiceConnection(voiceName: String, url: String) {
        val ctx = fragment.requireContext()
        Toast.makeText(
            ctx,
            R.string.testing_connection,
            Toast.LENGTH_SHORT
        ).show()

        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val result = DownloadHttpHelper.testConnection(url)
            if (result.isSuccess) {
                val data = result.getOrThrow()
                val sizeStr = formatSize(data.contentLength)
                val msg = ctx.getString(
                    R.string.embedded_test_connection_result,
                    data.finalUrl,
                    data.responseCode,
                    sizeStr,
                    data.contentType
                )
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.embedded_test_connection_title)
                    .setMessage(msg)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } else {
                val ex = result.exceptionOrNull()
                val (code, details) = if (ex is DownloadError) {
                    ex.code to (ex.details.ifBlank { ex.message ?: ex.code })
                } else {
                    "NETWORK" to (ex?.message ?: "Unknown error")
                }
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.embedded_test_connection_failed)
                    .setMessage("[$code]\n$details")
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    /** تنبيه حالة مدعوم على 32-بت — نصّ داخلي بلا تعديل strings.xml. */
    private fun vocalizer32BitNote(): String {
        val isArabicUi = LanguageCode.isArabic(Locale.getDefault().language)
        return if (isArabicUi) {
            "متاح على 32-بت (armeabi-v7a)"
        } else {
            "Available on 32-bit (armeabi-v7a)"
        }
    }

    private fun refreshAfterModuleInstall() {
        onStatusChanged()
        fragment.view?.let { v ->
            renderEngineStatusList(v)
            renderVoicesList(v)
        }
        notifyCatalogChanged()
    }

    private fun confirmAndStartVocalizerDownload(
        item: VocalizerCatalogItem
    ) {
        val ctx = fragment.requireContext()
        if (!VocalizerModuleProvider.isAvailable(ctx)) {
            NeuralModulePromptHelper.promptOrInstallVocalizer(
                ctx,
                fragment.activity
            ) {
                refreshAfterModuleInstall()
                confirmAndStartVocalizerDownload(item)
            }
            return
        }
        // ع٤٢-2: المكتبة الأصلية مبنية أيضاً لـ armeabi-v7a، فلم يعد
        // هناك حظر على 32-بت. يُمنع فقط جهازٌ بلا أي معمارية ARM مدعومة.
        if (!VocalizerAbiEligibility.isDownloadAllowed(
                Build.SUPPORTED_ABIS.toList()
            )
        ) {
            val isArabicUi = LanguageCode.isArabic(
                Locale.getDefault().language
            )
            val note = if (isArabicUi) {
                "هذا الجهاز لا يدعم معمارية ARM المطلوبة لمحرك Vocalizer."
            } else {
                "This device does not support the ARM architecture " +
                    "required by the Vocalizer engine."
            }
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.embedded_engine_vocalizer)
                .setMessage(note)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val isAr = LanguageCode.isArabic(Locale.getDefault().language)
        val voiceTitle = if (isAr) item.displayNameAr else item.displayNameEn
        val engineLabel = ctx.getString(R.string.embedded_engine_vocalizer)
        val sizeLabel = "${item.sizeMb} MB"
        val specs = "${item.quality} (${item.voiceName})"

        val msg = ctx.getString(
            R.string.embedded_download_confirm_msg,
            voiceTitle,
            engineLabel,
            sizeLabel,
            specs
        )

        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.embedded_download_confirm_title)
            .setMessage(msg)
            .setPositiveButton(
                R.string.embedded_download_confirm_btn
            ) { _, _ ->
                startVocalizerDownload(item)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startVocalizerDownload(item: VocalizerCatalogItem) {
        val ctx = fragment.requireContext()
        val root = fragment.view ?: return
        VoiceDownloadManager.startVocalizerDownload(ctx, item)
        renderVoicesList(root)
    }

    private fun updateProgressUi(
        root: View,
        itemId: String,
        percent: Int
    ) {
        val container = root.findViewById<LinearLayout>(
            R.id.ll_embedded_voices_list
        ) ?: return
        val count = container.childCount
        val ctx = root.context
        val vocMatch = VocalizerModelCatalog.ITEMS.firstOrNull {
            it.id == itemId
        }
        val msMatch = if (vocMatch == null) {
            MicrosoftModelCatalog.getItems(ctx).firstOrNull {
                it.id == itemId
            }
        } else null

        val isAr = LanguageCode.isArabic(Locale.getDefault().language)
        val matchingTitle = if (vocMatch != null) {
            if (isAr) vocMatch.displayNameAr else vocMatch.displayNameEn
        } else if (msMatch != null) {
            if (isAr) msMatch.displayNameAr else msMatch.displayNameEn
        } else null

        for (i in 0 until count) {
            val child = container.getChildAt(i)
            val tvTitle = child.findViewById<TextView>(R.id.tv_voice_title)
            if (matchingTitle != null && tvTitle?.text == matchingTitle) {
                val pb = child.findViewById<ProgressBar>(R.id.pb_download)
                val tvProg = child.findViewById<TextView>(
                    R.id.tv_download_progress_text
                )
                pb?.progress = percent
                tvProg?.text = fragment.getString(
                    R.string.embedded_downloading,
                    percent
                )
                break
            }
        }
    }

    private fun previewVocalizerVoice(item: VocalizerCatalogItem) {
        val ctx = fragment.requireContext()
        if (!VocalizerModuleProvider.isAvailable(ctx)) {
            NeuralModulePromptHelper.promptOrInstallVocalizer(
                ctx,
                fragment.activity
            ) {
                refreshAfterModuleInstall()
                previewVocalizerVoice(item)
            }
            return
        }
        val sampleText = if (LanguageCode.isArabic(item.locale.language)) {
            "مرحباً بك، هذا نموذج صوت تجريبي " +
                "لمحرك فوكالايزر المدمج."
        } else {
            "Hello, this is a sample preview of the embedded Vocalizer voice."
        }
        val params = PreviewParams(
            enginePkg = VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
            voiceName = item.voiceName,
            languageTag = item.locale.toLanguageTag(),
            speechRate = 1.0f,
            pitch = 1.0f,
            volume = 1.0f,
            sampleText = sampleText
        )
        preview.play(params)
    }

    private fun confirmDeleteVocalizerVoice(item: VocalizerCatalogItem) {
        val ctx = fragment.requireContext()
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.embedded_delete_btn)
            .setMessage(R.string.embedded_delete_confirm)
            .setPositiveButton(R.string.embedded_delete_btn) { _, _ ->
                val deleted = VocalizerDownloader.deleteVoice(ctx, item)
                VoiceDownloadManager.deletePartial(ctx, item.id)
                if (deleted) {
                    Toast.makeText(
                        ctx,
                        R.string.embedded_delete_success,
                        Toast.LENGTH_SHORT
                    ).show()
                    onStatusChanged()
                    fragment.view?.let { renderVoicesList(it) }
                    notifyCatalogChanged()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun renderMicrosoftNav(
        container: LinearLayout,
        emptyView: TextView?
    ) {
        when (navLevel) {
            NavLevel.LANGUAGES -> renderMicrosoftLanguages(
                container, emptyView
            )
            NavLevel.VOICES -> renderMicrosoftVoices(container, emptyView)
            NavLevel.QUALITIES -> renderMicrosoftQualities(
                container, emptyView
            )
        }
    }

    private fun renderMicrosoftLanguages(
        container: LinearLayout,
        emptyView: TextView?
    ) {
        val ctx = fragment.requireContext()
        val items = MicrosoftModelCatalog.getItems(ctx)
        val locales = EmbeddedVoiceTree.microsoftLanguages(items)
        if (locales.isEmpty()) {
            emptyView?.visibility = View.VISIBLE
            return
        }
        emptyView?.visibility = View.GONE

        val inflater = LayoutInflater.from(ctx)
        for (locale in locales) {
            val itemView = inflater.inflate(
                R.layout.item_embedded_language,
                container,
                false
            )
            val title = languageTitle(locale)
            val tag = locale.toLanguageTag()
            itemView.findViewById<TextView>(
                R.id.tv_language_title
            ).text = title
            itemView.findViewById<TextView>(
                R.id.tv_language_tag
            ).text = tag
            itemView.contentDescription = "$title، $tag"
            itemView.setOnClickListener {
                selectedLocale = locale
                selectedVoiceKey = null
                navLevel = NavLevel.VOICES
                fragment.view?.let { renderVoicesList(it) }
            }
            container.addView(itemView)
        }
    }

    private fun renderMicrosoftVoices(
        container: LinearLayout,
        emptyView: TextView?
    ) {
        val locale = selectedLocale ?: return
        val ctx = fragment.requireContext()
        val items = MicrosoftModelCatalog.getItems(ctx)
        val voices = EmbeddedVoiceTree.microsoftVoices(items, locale)
        if (voices.isEmpty()) {
            emptyView?.visibility = View.VISIBLE
            return
        }
        emptyView?.visibility = View.GONE

        val isAr = LanguageCode.isArabic(Locale.getDefault().language)
        val baseDir = MicrosoftDownloader.getMicrosoftBaseDir(ctx)
        val inflater = LayoutInflater.from(ctx)
        for (node in voices) {
            val installed = node.variants.count {
                MicrosoftModelCatalog.isVoiceInstalled(baseDir, it)
            }
            val itemView = inflater.inflate(
                R.layout.item_embedded_voice_group,
                container,
                false
            )
            val groupTitle = if (isAr) node.titleAr else node.titleEn
            val groupSub = fragment.getString(
                R.string.embedded_voice_installed_count,
                installed,
                node.variants.size
            )
            itemView.findViewById<TextView>(
                R.id.tv_voice_group_title
            ).text = groupTitle
            itemView.findViewById<TextView>(
                R.id.tv_voice_group_subtitle
            ).text = groupSub
            itemView.contentDescription = "$groupTitle، $groupSub"
            itemView.setOnClickListener {
                selectedVoiceKey = node.key
                navLevel = NavLevel.QUALITIES
                fragment.view?.let { renderVoicesList(it) }
            }
            container.addView(itemView)
        }
    }

    private fun renderMicrosoftQualities(
        container: LinearLayout,
        emptyView: TextView?
    ) {
        val locale = selectedLocale ?: return
        val key = selectedVoiceKey ?: return
        val ctx = fragment.requireContext()
        val items = MicrosoftModelCatalog.getItems(ctx)
        val node = EmbeddedVoiceTree.microsoftVoices(items, locale)
            .firstOrNull { it.key == key }
        if (node == null || node.variants.isEmpty()) {
            emptyView?.visibility = View.VISIBLE
            return
        }
        emptyView?.visibility = View.GONE

        val inflater = LayoutInflater.from(ctx)
        for (item in node.variants) {
            val itemView = inflater.inflate(
                R.layout.item_embedded_voice,
                container,
                false
            )
            bindMicrosoftCard(itemView, item)
            container.addView(itemView)
        }
    }

    private fun bindMicrosoftCard(
        view: View,
        item: MicrosoftCatalogItem
    ) {
        val ctx = fragment.requireContext()
        val isAr = LanguageCode.isArabic(Locale.getDefault().language)

        val tvTitle = view.findViewById<TextView>(R.id.tv_voice_title)
        val tvSubtitle = view.findViewById<TextView>(R.id.tv_voice_subtitle)
        val badge = view.findViewById<TextView>(R.id.tv_voice_status_badge)
        val btnDownload = view.findViewById<MaterialButton>(
            R.id.btn_voice_download
        )
        val btnTestConn = view.findViewById<MaterialButton>(
            R.id.btn_voice_test_connection
        )
        val btnPreview = view.findViewById<MaterialButton>(
            R.id.btn_voice_preview
        )
        val btnDelete = view.findViewById<MaterialButton>(
            R.id.btn_voice_delete
        )
        val llProgress = view.findViewById<LinearLayout>(
            R.id.ll_download_progress
        )
        val pbDownload = view.findViewById<ProgressBar>(R.id.pb_download)
        val tvProgress = view.findViewById<TextView>(
            R.id.tv_download_progress_text
        )
        val btnCancel = view.findViewById<MaterialButton>(
            R.id.btn_voice_cancel
        )

        tvTitle.text = if (isAr) item.displayNameAr else item.displayNameEn
        val langTag = item.locale.toLanguageTag()

        val baseDir = MicrosoftDownloader.getMicrosoftBaseDir(ctx)
        val isInstalled = MicrosoftModelCatalog
            .isVoiceInstalled(baseDir, item)
        val isDownloading = VoiceDownloadManager.isDownloading(item.id)
        val downloadState = VoiceDownloadManager.getState(item.id)
        var partialBytes = VoiceDownloadManager.getPartialBytes(
            ctx, item.id
        )
        val expectedBytes = item.sizeBytes
        if (expectedBytes > 0 &&
            partialBytes > expectedBytes + expectedBytes / 2
        ) {
            VoiceDownloadManager.deletePartial(ctx, item.id)
            partialBytes = 0L
        }

        if (isDownloading) {
            badge.visibility = View.GONE
            btnDownload.visibility = View.GONE
            btnTestConn?.visibility = View.GONE
            btnPreview.visibility = View.GONE
            btnDelete.visibility = View.GONE
            llProgress.visibility = View.VISIBLE
            val pct = when (downloadState) {
                is VoiceDownloadManager.DownloadState.Downloading -> {
                    downloadState.percent
                }
                else -> 0
            }
            pbDownload.progress = pct
            tvProgress.text = fragment.getString(
                R.string.embedded_downloading,
                pct
            )
            btnCancel?.setOnClickListener {
                VoiceDownloadManager.cancelDownload(ctx, item.id)
            }
        } else if (isInstalled) {
            tvSubtitle.text =
                "Microsoft Neural • $langTag • ${item.sizeMb} MB • " +
                item.quality
            badge.visibility = View.VISIBLE
            btnDownload.visibility = View.GONE
            btnTestConn?.visibility = View.GONE
            btnPreview.visibility = View.VISIBLE
            btnDelete.visibility = View.VISIBLE
            llProgress.visibility = View.GONE

            btnPreview.setOnClickListener {
                previewMicrosoftVoice(item)
            }

            btnDelete.setOnClickListener {
                confirmDeleteMicrosoftVoice(item)
            }
        } else {
            badge.visibility = View.GONE
            btnDownload.visibility = View.VISIBLE
            btnTestConn?.visibility = View.VISIBLE
            btnPreview.visibility = View.GONE
            btnDelete.visibility = View.GONE
            llProgress.visibility = View.GONE

            if (partialBytes > 0) {
                btnDownload.text = fragment.getString(
                    R.string.embedded_resume_download_btn
                )
                val hint = fragment.getString(
                    R.string.embedded_partial_download_hint,
                    formatSize(partialBytes)
                )
                tvSubtitle.text =
                    "Microsoft Neural • $langTag • ${item.sizeMb} MB • $hint"
            } else {
                btnDownload.text = fragment.getString(
                    R.string.embedded_download_btn
                )
                tvSubtitle.text =
                    "Microsoft Neural • $langTag • ${item.sizeMb} MB • " +
                    item.quality
            }

            btnTestConn?.setOnClickListener {
                testVoiceConnection(item.voiceName, item.downloadUrl)
            }

            btnDownload.setOnClickListener {
                confirmAndStartMicrosoftDownload(item)
            }
        }
    }

    private fun confirmAndStartMicrosoftDownload(
        item: MicrosoftCatalogItem
    ) {
        val ctx = fragment.requireContext()
        if (!NeuralEngineProvider.isAvailable(ctx)) {
            NeuralModulePromptHelper.promptOrInstall(ctx, fragment.activity) {
                refreshAfterModuleInstall()
            }
            return
        }
        val isAr = LanguageCode.isArabic(Locale.getDefault().language)
        val voiceTitle = if (isAr) item.displayNameAr else item.displayNameEn
        val engineLabel = ctx.getString(R.string.embedded_engine_microsoft)
        val sizeLabel = "${item.sizeMb} MB"
        val specs = "${item.modelName} (${item.gender})"

        val msg = ctx.getString(
            R.string.embedded_download_confirm_msg,
            voiceTitle,
            engineLabel,
            sizeLabel,
            specs
        )

        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.embedded_download_confirm_title)
            .setMessage(msg)
            .setPositiveButton(
                R.string.embedded_download_confirm_btn
            ) { _, _ ->
                startMicrosoftDownload(item)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startMicrosoftDownload(item: MicrosoftCatalogItem) {
        val ctx = fragment.requireContext()
        val root = fragment.view ?: return
        VoiceDownloadManager.startMicrosoftDownload(ctx, item)
        renderVoicesList(root)
    }

    private fun previewMicrosoftVoice(item: MicrosoftCatalogItem) {
        val ctx = fragment.requireContext()
        if (!NeuralEngineProvider.isAvailable(ctx)) {
            NeuralModulePromptHelper.promptOrInstall(ctx, fragment.activity) {
                refreshAfterModuleInstall()
            }
            return
        }
        val sampleText = if (LanguageCode.isArabic(item.locale.language)) {
            "مرحباً بك، هذا نموذج صوت تجريبي " +
                "لمحرك مايكروسوفت المدمج."
        } else {
            "Hello, this is a sample preview of the embedded Microsoft voice."
        }
        val params = PreviewParams(
            enginePkg = MicrosoftEmbeddedVoiceProvider.PROVIDER_ID,
            voiceName = item.voiceName,
            languageTag = item.locale.toLanguageTag(),
            speechRate = 1.0f,
            pitch = 1.0f,
            volume = 1.0f,
            sampleText = sampleText
        )
        preview.play(params)
    }

    private fun confirmDeleteMicrosoftVoice(
        item: MicrosoftCatalogItem
    ) {
        val ctx = fragment.requireContext()
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.embedded_delete_btn)
            .setMessage(R.string.embedded_delete_confirm)
            .setPositiveButton(R.string.embedded_delete_btn) { _, _ ->
                val deleted = MicrosoftDownloader.deleteVoice(ctx, item)
                VoiceDownloadManager.deletePartial(ctx, item.id)
                if (deleted) {
                    Toast.makeText(
                        ctx,
                        R.string.embedded_delete_success,
                        Toast.LENGTH_SHORT
                    ).show()
                    onStatusChanged()
                    fragment.view?.let { renderVoicesList(it) }
                    notifyCatalogChanged()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ===== ع٢٩-8 بند 2: قائمة حالة المحركات
    // + حوار التفاصيل =====

    private fun renderEngineStatusList(root: View) {
        val container = root.findViewById<LinearLayout>(
            R.id.ll_engine_status_list
        ) ?: return
        val ctx = fragment.requireContext()

        // نضمن فحص المحركات لملء السجل
        // قبل البناء
        EnginePicker.installedEngines(ctx)

        container.removeAllViews()
        val engines = listOf(
            EngineEntry(
                id = VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
                name = ctx.getString(R.string.embedded_engine_vocalizer),
                storageEngine = EmbeddedStorage.Engine.VOCALIZER
            ),
            EngineEntry(
                id = MicrosoftEmbeddedVoiceProvider.PROVIDER_ID,
                name = ctx.getString(R.string.embedded_engine_microsoft),
                storageEngine = EmbeddedStorage.Engine.MICROSOFT
            ),
            EngineEntry(
                id = AcapelaEmbeddedVoiceProvider.PROVIDER_ID,
                name = ctx.getString(R.string.embedded_engine_acapela),
                storageEngine = EmbeddedStorage.Engine.ACAPELA
            )
        )

        val inflater = LayoutInflater.from(ctx)
        for (entry in engines) {
            val status = EngineStatusRegistry.statusOf(entry.id)
            val view = inflater.inflate(
                R.layout.item_engine_status,
                container,
                false
            )
            val tvName = view.findViewById<TextView>(R.id.tv_engine_name)
            val tvBadge = view.findViewById<TextView>(
                R.id.tv_engine_state_badge
            )
            tvName.text = entry.name
            val msMissingModule =
                entry.id == MicrosoftEmbeddedVoiceProvider.PROVIDER_ID &&
                    !NeuralEngineProvider.isAvailable(ctx)
            val vocMissingModule =
                entry.id == VocalizerEmbeddedVoiceProvider.PROVIDER_ID &&
                    !VocalizerModuleProvider.isAvailable(ctx)
            val acaMissingModule =
                entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID &&
                    !AcapelaModuleProvider.isAvailable(ctx)
            val baseLabel = if (msMissingModule) {
                ctx.getString(
                    R.string.neural_module_not_installed_tap_to_download
                )
            } else if (vocMissingModule) {
                ctx.getString(
                    R.string.vocalizer_module_not_installed_tap_to_download
                )
            } else if (acaMissingModule) {
                AcapelaModuleProvider.unavailableReasonAr(ctx)
            } else if (
                entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID &&
                status?.state == EngineStatusRegistry.State.NOT_INSTALLED
            ) {
                ctx.getString(R.string.engine_state_awaiting_voices)
            } else if (
                entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID &&
                com.aymankhattab.nateq.core.audio.engine
                    .SpeechFallbackTracker.isAcapelaFallbackActive()
            ) {
                "تعثّر (صوت بديل)"
            } else {
                status?.state?.let {
                    EngineStatusRegistry.labelAr(it)
                } ?: ctx.getString(R.string.engine_state_unknown)
            }
            // ع٤٢-2: على 32-بت تُعرض الحالة الحقيقية بدل رسالة
            // «غير مدعوم» القديمة، مع تنبيه داخلي يؤكد التوافق.
            val stateLabel = if (
                entry.id == VocalizerEmbeddedVoiceProvider.PROVIDER_ID &&
                VocalizerAbiEligibility.is32BitOnly(
                    Build.SUPPORTED_ABIS.toList()
                )
            ) {
                "$baseLabel • ${vocalizer32BitNote()}"
            } else {
                baseLabel
            }
            tvBadge.text = stateLabel
            view.contentDescription = "${entry.name}، $stateLabel"
            view.setOnClickListener {
                if (msMissingModule) {
                    NeuralModulePromptHelper.promptOrInstall(
                        ctx,
                        fragment.activity
                    ) { refreshAfterModuleInstall() }
                } else if (vocMissingModule) {
                    NeuralModulePromptHelper.promptOrInstallVocalizer(
                        ctx,
                        fragment.activity
                    ) { refreshAfterModuleInstall() }
                } else if (acaMissingModule &&
                    EmbeddedStorage.inventory(
                        ctx,
                        EmbeddedStorage.Engine.ACAPELA
                    ).isCompleteVoicePresent
                ) {
                    NeuralModulePromptHelper.promptOrInstallAcapela(
                        ctx,
                        fragment.activity
                    ) { refreshAfterModuleInstall() }
                } else {
                    showEngineDetailsDialog(entry)
                }
            }
            container.addView(view)
        }
    }

    private data class EngineEntry(
        val id: String,
        val name: String,
        val storageEngine: EmbeddedStorage.Engine
    )

    private fun resolveEngineDataDir(
        ctx: Context,
        engineId: String
    ): File? {
        return when (HostProtocol.normalizeEngineId(engineId)) {
            HostProtocol.ENGINE_VOCALIZER ->
                VocalizerEmbeddedVoiceProvider.resolveDataDir(ctx)
            HostProtocol.ENGINE_MICROSOFT ->
                MicrosoftEmbeddedVoiceProvider.resolveDataDir(ctx)
            HostProtocol.ENGINE_ACAPELA ->
                AcapelaEmbeddedVoiceProvider.resolveDataDir(ctx)
            else -> null
        }
    }

    private fun showEngineDetailsDialog(entry: EngineEntry) {
        val ctx = fragment.requireContext()
        val dialogView = LayoutInflater.from(ctx).inflate(
            R.layout.dialog_engine_details,
            null
        )

        MaterialAlertDialogBuilder(ctx)
            .setView(dialogView)
            .setPositiveButton(android.R.string.ok, null)
            .show()

        // ع٣١-2: حساب الجرد الحي وتحديث الحالة
        val dataDir = resolveEngineDataDir(ctx, entry.id)
        if (dataDir != null) {
            EngineStatusRegistry.noteFilesPresent(entry.id)
        } else {
            EngineStatusRegistry.noteFilesAbsent(entry.id)
        }

        val status = EngineStatusRegistry.statusOf(entry.id)

        renderDialogContent(dialogView, entry, status, "")

        // جلب سجل المضيف فوراً
        fragment.lifecycleScope.launch {
            val log = EngineHostClient.getLog(ctx, entry.id, maxLines = 100)
            renderDialogContent(
                dialogView,
                entry,
                EngineStatusRegistry.statusOf(entry.id),
                log
            )
        }

        // إن كانت الحالة غير READY وفيها صوت مكتمل، نشغل init تلقائياً
        if (status?.state != EngineStatusRegistry.State.READY &&
            dataDir != null
        ) {
            EngineStatusRegistry.noteInitPending(entry.id)
            fragment.view?.let { renderEngineStatusList(it) }
            renderDialogContent(
                dialogView,
                entry,
                EngineStatusRegistry.statusOf(entry.id),
                ""
            )

            fragment.lifecycleScope.launch {
                val result = EngineHostClient.init(
                    ctx,
                    entry.id,
                    dataDir.absolutePath,
                    force = false
                )
                if (result.ok) {
                    EngineStatusRegistry.noteReady(entry.id)
                } else {
                    EngineStatusRegistry.noteFailure(
                        entry.id,
                        result.code,
                        result.message
                    )
                }
                fragment.view?.let { renderEngineStatusList(it) }
                val updatedStatus = EngineStatusRegistry.statusOf(entry.id)
                val updatedLog = EngineHostClient.getLog(
                    ctx,
                    entry.id,
                    maxLines = 100
                )
                renderDialogContent(
                    dialogView,
                    entry,
                    updatedStatus,
                    updatedLog
                )
            }
        }

        val btnRetry = dialogView.findViewById<MaterialButton>(
            R.id.btn_retry_init
        )
        btnRetry.setOnClickListener {
            fragment.lifecycleScope.launch {
                val resolvedDir = resolveEngineDataDir(ctx, entry.id)
                if (resolvedDir == null) {
                    EngineStatusRegistry.record(
                        entry.id,
                        EngineStatusRegistry.State.NOT_INSTALLED,
                        code = "NOT_INSTALLED",
                        message = ctx.getString(
                            R.string.engine_no_installed_voices_for_init
                        )
                    )
                    fragment.view?.let { renderEngineStatusList(it) }
                    val updatedStatus = EngineStatusRegistry.statusOf(entry.id)
                    val updatedLog = EngineHostClient.getLog(
                        ctx,
                        entry.id,
                        maxLines = 100
                    )
                    renderDialogContent(
                        dialogView,
                        entry,
                        updatedStatus,
                        updatedLog
                    )
                    return@launch
                }

                EngineStatusRegistry.noteInitPending(entry.id)
                fragment.view?.let { renderEngineStatusList(it) }
                renderDialogContent(
                    dialogView,
                    entry,
                    EngineStatusRegistry.statusOf(entry.id),
                    ""
                )

                val result = EngineHostClient.init(
                    ctx,
                    entry.id,
                    resolvedDir.absolutePath,
                    force = true
                )
                if (result.ok) {
                    EngineStatusRegistry.noteReady(entry.id)
                    Toast.makeText(
                        ctx,
                        ctx.getString(
                            R.string.engine_retry_success,
                            entry.name
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    EngineStatusRegistry.noteFailure(
                        entry.id,
                        result.code,
                        result.message
                    )
                    Toast.makeText(
                        ctx,
                        ctx.getString(
                            R.string.engine_retry_failed,
                            result.code ?: "",
                            result.message ?: ""
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
                fragment.view?.let { renderEngineStatusList(it) }
                val updatedStatus = EngineStatusRegistry.statusOf(entry.id)
                val updatedLog = EngineHostClient.getLog(
                    ctx,
                    entry.id,
                    maxLines = 100
                )
                renderDialogContent(
                    dialogView,
                    entry,
                    updatedStatus,
                    updatedLog
                )
            }
        }

        val btnCopy = dialogView.findViewById<MaterialButton>(
            R.id.btn_copy_diagnostics
        )
        btnCopy.setOnClickListener {
            fragment.lifecycleScope.launch {
                val currentStatus = EngineStatusRegistry.statusOf(entry.id)
                val log = EngineHostClient.getLog(
                    ctx,
                    entry.id,
                    maxLines = 100
                )
                val diagText = buildDiagnostics(
                    ctx,
                    entry,
                    currentStatus,
                    log
                )
                copyDiagnosticsToClipboard(ctx, entry.id, diagText)
            }
        }
        // [بناء 10729] زر مشاركة ملف التشخيص يظهر في حوار Acapela فقط.
        val btnShareDiagnostic = dialogView.findViewById<MaterialButton>(
            R.id.btn_share_acapela_diagnostic
        )
        if (entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID) {
            btnShareDiagnostic.visibility = View.VISIBLE
            btnShareDiagnostic.setOnClickListener {
                shareAcapelaDiagnosticFile(ctx)
            }
        }

        val btnDeleteAll = dialogView.findViewById<MaterialButton>(
            R.id.btn_delete_engine_data
        )
        btnDeleteAll.setOnClickListener {
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.engine_delete_data_confirm_title)
                .setMessage(
                    ctx.getString(
                        R.string.engine_delete_data_confirm_msg,
                        entry.name
                    )
                )
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.embedded_delete_btn) { _, _ ->
                    val base = EmbeddedStorage.baseDir(
                        ctx,
                        entry.storageEngine
                    )
                    if (base.exists()) base.deleteRecursively()
                    val statusFile = EngineStatusRegistry.statusFile(
                        ctx.filesDir,
                        entry.id
                    )
                    if (statusFile.exists()) statusFile.delete()
                    EngineStatusRegistry.record(
                        entry.id,
                        EngineStatusRegistry.State.NOT_INSTALLED
                    )

                    EmbeddedStorage.bumpVersion()
                    EnginePicker.invalidateAfterStorageChange()
                    fragment.view?.let { renderEngineStatusList(it) }

                    val updatedStatus = EngineStatusRegistry.statusOf(
                        ctx,
                        entry.id
                    )
                    renderDialogContent(dialogView, entry, updatedStatus, "")
                    Toast.makeText(
                        ctx,
                        R.string.engine_data_deleted,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .show()
        }
    }

    private fun renderDialogContent(
        dialogView: View,
        entry: EngineEntry,
        status: EngineStatusRegistry.EngineStatus?,
        hostLog: String
    ) {
        val ctx = dialogView.context
        val baseLabel = if (
            entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID &&
            status?.state == EngineStatusRegistry.State.NOT_INSTALLED
        ) {
            ctx.getString(R.string.engine_state_awaiting_voices)
        } else {
            status?.state?.let {
                EngineStatusRegistry.labelAr(it)
            } ?: ctx.getString(R.string.engine_state_unknown)
        }
        // ع٤٢-2: النصّ القديم كان يزعم أن 32-بت غير مدعومة.
        val stateLabel = if (
            entry.id == VocalizerEmbeddedVoiceProvider.PROVIDER_ID &&
            VocalizerAbiEligibility.is32BitOnly(
                Build.SUPPORTED_ABIS.toList()
            )
        ) {
            "$baseLabel • ${vocalizer32BitNote()}"
        } else {
            baseLabel
        }

        val code = status?.code ?: ctx.getString(R.string.no_code)

        val rawError = when {
            entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID &&
                !AcapelaModuleProvider.isAvailable(ctx) ->
                AcapelaModuleProvider.unavailableReasonAr(ctx)
            entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID &&
                status?.state == EngineStatusRegistry.State.NOT_INSTALLED ->
                ctx.getString(R.string.acapela_engine_details_ready_note)
            status?.lastError != null -> status.lastError
            status?.state == EngineStatusRegistry.State.READY ->
                ctx.getString(R.string.engine_no_errors)
            status?.state == EngineStatusRegistry.State.VOICES_PRESENT ->
                ctx.getString(R.string.engine_not_attempted)
            else -> ctx.getString(R.string.no_failure_recorded)
        }

        val downloadErrors = DownloadLog.getAllErrorsForEngine(entry.id)
        val downloadErrorsText = if (downloadErrors.isNotEmpty()) {
            val title = ctx.getString(
                R.string.embedded_download_errors_title
            )
            val lines = downloadErrors.joinToString("\n") {
                "• ${it.voiceId}: [${it.errorCode}] ${it.errorMessage}"
            }
            "$title\n$lines"
        } else {
            null
        }

        val speakFailureText = status?.lastSpeakFailure?.let { sf ->
            val timeStr = SimpleDateFormat(
                "HH:mm:ss",
                Locale.getDefault()
            ).format(Date(sf.timestamp))
            val msg = if (!sf.message.isNullOrBlank()) " ${sf.message}" else ""
            "آخر فشل نطق: [${sf.code}]$msg — $timeStr"
        }

        val baseError = if (downloadErrorsText != null) {
            if (status?.lastError != null) {
                "$rawError\n\n$downloadErrorsText"
            } else {
                downloadErrorsText
            }
        } else {
            rawError
        }

        val fullErrorDisplay = if (speakFailureText != null) {
            if (!baseError.isNullOrBlank() &&
                baseError != ctx.getString(R.string.no_failure_recorded)
            ) {
                "$baseError\n$speakFailureText"
            } else {
                speakFailureText
            }
        } else {
            baseError
        }

        val searchDirs = EmbeddedStorage.allSearchDirs(
            ctx,
            entry.storageEngine
        )
        val paths = searchDirs.map { it.absolutePath }.joinToString("\n")
        val inv = EmbeddedStorage.inventory(ctx, entry.storageEngine)
        val sizeText = formatSize(inv.totalSize)

        dialogView.findViewById<TextView>(
            R.id.tv_detail_engine_name
        ).text = entry.name
        dialogView.findViewById<TextView>(
            R.id.tv_detail_state
        ).text = ctx.getString(R.string.engine_detail_state, stateLabel)
        dialogView.findViewById<TextView>(
            R.id.tv_detail_code
        ).text = ctx.getString(R.string.engine_detail_code, code)
        dialogView.findViewById<TextView>(
            R.id.tv_detail_error
        ).text = ctx.getString(R.string.engine_detail_error, fullErrorDisplay)
        dialogView.findViewById<TextView>(
            R.id.tv_detail_paths
        ).text = ctx.getString(R.string.engine_detail_paths, paths)
        dialogView.findViewById<TextView>(
            R.id.tv_detail_size
        ).text = ctx.getString(R.string.engine_detail_size, sizeText)

        // ع٣١-4: عرض قائمة الملفات وتمييز غير المعروف منها
        val tvFilesTitle = dialogView.findViewById<TextView>(
            R.id.tv_detail_files_title
        )
        val llFilesContainer = dialogView.findViewById<LinearLayout>(
            R.id.ll_detail_files_container
        )
        llFilesContainer.removeAllViews()

        if (inv.files.isNotEmpty()) {
            tvFilesTitle.visibility = View.VISIBLE
            tvFilesTitle.text = ctx.getString(
                R.string.engine_detail_files_title,
                inv.files.size
            )
            llFilesContainer.visibility = View.VISIBLE

            val displayFiles = inv.files.take(30)
            for (fileItem in displayFiles) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 4, 0, 4)
                    }
                }
                val tvFile = TextView(ctx).apply {
                    val sizeStr = formatSize(fileItem.size)
                    val label = if (!fileItem.isRecognized) {
                        "• ${fileItem.name} ($sizeStr) — " +
                            ctx.getString(R.string.engine_detail_file_unknown)
                    } else {
                        "• ${fileItem.name} ($sizeStr)"
                    }
                    text = label
                    setTextAppearance(
                        com.google.android.material.R.style
                            .TextAppearance_MaterialComponents_Caption
                    )
                    if (!fileItem.isRecognized) {
                        setTextColor(
                            androidx.core.content.ContextCompat.getColor(
                                ctx,
                                android.R.color.holo_red_dark
                            )
                        )
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                }
                row.addView(tvFile)

                val btnDel = MaterialButton(ctx).apply {
                    text = ctx.getString(R.string.engine_detail_file_delete)
                    textSize = 12f
                    setTextColor(
                        androidx.core.content.ContextCompat.getColor(
                            ctx,
                            android.R.color.holo_red_dark
                        )
                    )
                    setPadding(12, 0, 12, 0)
                    minHeight = 0
                    minimumHeight = 0
                    setOnClickListener {
                        val msg: CharSequence = ctx.getString(
                            R.string.engine_delete_file_confirm,
                            fileItem.name
                        )
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle(
                                R.string.engine_delete_data_confirm_title
                            )
                            .setMessage(msg)
                            .setNegativeButton(
                                android.R.string.cancel,
                                null
                            )
                            .setPositiveButton(
                                R.string.embedded_delete_btn
                            ) { _, _ ->
                                fileItem.file.delete()
                                EmbeddedStorage.bumpVersion()
                                EnginePicker.invalidateAfterStorageChange()
                                fragment.view?.let {
                                    renderEngineStatusList(it)
                                }
                                val updatedStatus =
                                    EngineStatusRegistry.statusOf(
                                        ctx,
                                        entry.id
                                    )
                                renderDialogContent(
                                    dialogView,
                                    entry,
                                    updatedStatus,
                                    hostLog
                                )
                                Toast.makeText(
                                    ctx,
                                    R.string.engine_file_deleted,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            .show()
                    }
                }
                row.addView(btnDel)
                llFilesContainer.addView(row)
            }

            if (inv.files.size > 30) {
                val tvMore = TextView(ctx).apply {
                    text = ctx.getString(
                        R.string.engine_more_files_format,
                        inv.files.size - 30
                    )
                    setTextAppearance(
                        com.google.android.material.R.style
                            .TextAppearance_MaterialComponents_Caption
                    )
                }
                llFilesContainer.addView(tvMore)
            }
        } else {
            tvFilesTitle.visibility = View.GONE
            llFilesContainer.visibility = View.GONE
        }

        val tvLogTitle = dialogView.findViewById<TextView>(
            R.id.tv_detail_host_log_title
        )
        val tvLog = dialogView.findViewById<TextView>(
            R.id.tv_detail_host_log
        )
        val isMicrosoft =
            entry.id == MicrosoftEmbeddedVoiceProvider.PROVIDER_ID
        val effectiveLog = if (isMicrosoft) {
            val msExtra = buildMicrosoftExtraDiagnostics(ctx)
            if (hostLog.isNotBlank()) "$hostLog\n\n$msExtra" else msExtra
        } else {
            hostLog
        }
        if (effectiveLog.isNotBlank()) {
            tvLogTitle.visibility = View.VISIBLE
            tvLog.visibility = View.VISIBLE
            tvLog.maxLines = if (isMicrosoft) Int.MAX_VALUE else 15
            tvLog.text = effectiveLog
        } else {
            tvLogTitle.visibility = View.GONE
            tvLog.visibility = View.GONE
        }
    }

    private fun buildDiagnostics(
        ctx: Context,
        entry: EngineEntry,
        status: EngineStatusRegistry.EngineStatus?,
        hostLog: String
    ): String {
        val stateLabel = if (
            entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID &&
            status?.state == EngineStatusRegistry.State.NOT_INSTALLED
        ) {
            ctx.getString(R.string.engine_state_awaiting_voices)
        } else {
            status?.state?.let {
                EngineStatusRegistry.labelAr(it)
            } ?: ctx.getString(R.string.engine_state_unknown)
        }

        val code = status?.code ?: ctx.getString(R.string.no_code)

        val rawError = when {
            entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID &&
                !AcapelaModuleProvider.isAvailable(ctx) ->
                AcapelaModuleProvider.unavailableReasonAr(ctx)
            entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID &&
                status?.state == EngineStatusRegistry.State.NOT_INSTALLED ->
                ctx.getString(R.string.acapela_engine_details_ready_note)
            status?.lastError != null -> status.lastError
            status?.state == EngineStatusRegistry.State.READY ->
                ctx.getString(R.string.engine_no_errors)
            status?.state == EngineStatusRegistry.State.VOICES_PRESENT ->
                ctx.getString(R.string.engine_not_attempted)
            else -> ctx.getString(R.string.no_failure_recorded)
        }

        val downloadErrors = DownloadLog.getAllErrorsForEngine(entry.id)
        val downloadErrorsText = if (downloadErrors.isNotEmpty()) {
            val title = ctx.getString(
                R.string.embedded_download_errors_title
            )
            val lines = downloadErrors.joinToString("\n") {
                "• ${it.voiceId}: [${it.errorCode}] ${it.errorMessage}"
            }
            "$title\n$lines"
        } else {
            null
        }

        val speakFailureText = status?.lastSpeakFailure?.let { sf ->
            val timeStr = SimpleDateFormat(
                "HH:mm:ss",
                Locale.getDefault()
            ).format(Date(sf.timestamp))
            val msg = if (!sf.message.isNullOrBlank()) " ${sf.message}" else ""
            "آخر فشل نطق: [${sf.code}]$msg — $timeStr"
        }

        val baseError = if (downloadErrorsText != null) {
            if (status?.lastError != null) {
                "$rawError\n\n$downloadErrorsText"
            } else {
                downloadErrorsText
            }
        } else {
            rawError
        }

        val fullErrorDisplay = if (speakFailureText != null) {
            if (!baseError.isNullOrBlank() &&
                baseError != ctx.getString(R.string.no_failure_recorded)
            ) {
                "$baseError\n$speakFailureText"
            } else {
                speakFailureText
            }
        } else {
            baseError
        }

        val searchDirs = EmbeddedStorage.allSearchDirs(
            ctx,
            entry.storageEngine
        )
        val paths = searchDirs.map { it.absolutePath }.joinToString("\n")
        val inv = EmbeddedStorage.inventory(ctx, entry.storageEngine)
        val sizeText = formatSize(inv.totalSize)

        val filesSummary = if (inv.files.isNotEmpty()) {
            val list = inv.files.joinToString("\n") { f ->
                val flag = if (f.isRecognized) "" else " [غير معروف]"
                "  - ${f.name} (${formatSize(f.size)})$flag"
            }
            "\nالملفات المثبتة (${inv.files.size}):\n$list"
        } else {
            "\nالملفات المثبتة: لا توجد"
        }

        val baseDiag = "محرك: ${entry.name} (${entry.id})\n" +
            "الحالة: $stateLabel\n" +
            "الرمز: $code\n" +
            "الخطأ/الحالة: $fullErrorDisplay\n" +
            "المسارات:\n$paths\n" +
            "الحجم الكلي: $sizeText" +
            filesSummary

        val acapelaFiles = if (
            entry.id == AcapelaEmbeddedVoiceProvider.PROVIDER_ID
        ) {
            val tree = resolveEngineDataDir(ctx, entry.id)?.let { dir ->
                AcapelaVoiceDiagnostics.scanRoot(dir)
            }.orEmpty()
            val nuulReport =
                AcapelaVoiceDiagnostics.formatSalmaNuulFileSizeReport(ctx)
            val crashLast = HostCrashDiagnostics.readLastCrashText(ctx)
            buildString {
                if (tree.isNotBlank()) {
                    append("\n\n--- تشخيص ملفات Acapela ---\n$tree")
                }
                val loadedLine =
                    AcapelaModuleProvider.formatLoadedLibrariesLine(ctx)
                val nuulName = AcapelaVoiceDiagnostics.SALMA_NUUL_FILE_NAME
                append("\n\n$loadedLine")
                append("\n--- فحص $nuulName ---\n")
                append(nuulReport)
                if (crashLast.isNotBlank()) {
                    append("\n\n$crashLast")
                }
            }
        } else {
            ""
        }

        val microsoftExtra = if (
            entry.id == MicrosoftEmbeddedVoiceProvider.PROVIDER_ID
        ) {
            "\n\n" + buildMicrosoftExtraDiagnostics(ctx)
        } else {
            ""
        }

        val fullDiag = baseDiag + acapelaFiles + microsoftExtra

        return if (hostLog.isNotBlank()) {
            "$fullDiag\n\n--- سجل المضيف (:engine_host) ---\n$hostLog"
        } else {
            fullDiag
        }
    }

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var size = 0L
        dir.walk().forEach { file ->
            if (file.isFile) size += file.length()
        }
        return size
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024
        if (kb < 1024) return "${kb} KB"
        val mb = kb / 1024
        if (mb < 1024) return "${mb} MB"
        val gb = mb / 1024
        return "${gb} GB"
    }

    /**
     * [بناء 10729] مشاركة الملف المستقر لتشخيص Acapela عبر ورقة المشاركة
     * كملف نصي (EXTRA_STREAM) مع منح قراءة مؤقتة عبر FileProvider.
     */
    private fun shareAcapelaDiagnosticFile(ctx: Context) {
        val file = File(
            ctx.cacheDir,
            AcapelaVoiceDiagnostics.ACAPELA_FULL_DIAGNOSTIC_FILE
        )
        if (!file.exists()) {
            Toast.makeText(
                ctx,
                R.string.acapela_diagnostic_not_ready,
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val uri = runCatching {
            FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}.fileprovider",
                file
            )
        }.getOrNull()
        if (uri == null) {
            Toast.makeText(
                ctx,
                R.string.acapela_diagnostic_not_ready,
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(
                Intent.EXTRA_SUBJECT,
                ctx.getString(R.string.acapela_diagnostic_share_subject)
            )
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            fragment.startActivity(
                Intent.createChooser(
                    send,
                    ctx.getString(R.string.share_acapela_diagnostic)
                )
            )
        }.onFailure {
            Toast.makeText(
                ctx,
                R.string.acapela_diagnostic_share_failed,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun copyDiagnosticsToClipboard(
        ctx: Context,
        engineId: String,
        text: String
    ) {
        val clipboard = ctx.getSystemService(
            Context.CLIPBOARD_SERVICE
        ) as ClipboardManager
        val clipData = ClipData.newPlainText(
            "engine_diagnostics_$engineId",
            text
        )
        clipboard.setPrimaryClip(clipData)
        Toast.makeText(
            ctx,
            R.string.copied_to_clipboard,
            Toast.LENGTH_SHORT
        ).show()
    }

    // ===== ع٢٩-8 بند 3: شاشة التخزين =====

    fun showStorageScreen() {
        val ctx = fragment.requireContext()
        val dialogView = LayoutInflater.from(ctx).inflate(
            R.layout.dialog_storage_screen, null
        )
        val container = dialogView.findViewById<LinearLayout>(
            R.id.ll_storage_engine_list
        )

        val engines = listOf(
            StorageEngineEntry(
                id = VocalizerEmbeddedVoiceProvider.PROVIDER_ID,
                name = ctx.getString(R.string.embedded_engine_vocalizer),
                storageEngine = EmbeddedStorage.Engine.VOCALIZER,
                voiceProvider = "vocalizer"
            ),
            StorageEngineEntry(
                id = MicrosoftEmbeddedVoiceProvider.PROVIDER_ID,
                name = ctx.getString(R.string.embedded_engine_microsoft),
                storageEngine = EmbeddedStorage.Engine.MICROSOFT,
                voiceProvider = "microsoft"
            )
        )

        val inflater = LayoutInflater.from(ctx)
        for (entry in engines) {
            val searchDirs = EmbeddedStorage.allSearchDirs(
                ctx,
                entry.storageEngine
            )
            val paths = searchDirs.map { it.absolutePath }.joinToString("\n")
            val totalSize = searchDirs.sumOf { dirSize(it) }
            val sizeText = formatSize(totalSize)

            val installedVoices = getInstalledVoices(ctx, entry)
            val voiceCount = installedVoices.size

            val engineView = inflater.inflate(
                R.layout.item_storage_engine,
                container,
                false
            )
            engineView.findViewById<TextView>(
                R.id.tv_storage_engine_name
            ).text = entry.name
            engineView.findViewById<TextView>(
                R.id.tv_storage_engine_paths
            ).text = ctx.getString(R.string.storage_engine_paths, paths)
            engineView.findViewById<TextView>(
                R.id.tv_storage_engine_size
            ).text = ctx.getString(R.string.storage_engine_size, sizeText)
            engineView.findViewById<TextView>(
                R.id.tv_storage_voice_count
            ).text = ctx.getString(R.string.voice_count_format, voiceCount)

            val voicesContainer = engineView.findViewById<LinearLayout>(
                R.id.ll_storage_voices
            )
            if (installedVoices.isEmpty()) {
                val emptyTv = TextView(ctx)
                emptyTv.text = ctx.getString(R.string.no_voices_installed)
                emptyTv.setTextAppearance(android.R.style.TextAppearance_Small)
                emptyTv.setTextColor(ctx.getColor(android.R.color.darker_gray))
                emptyTv.setPadding(16, 8, 16, 8)
                voicesContainer.addView(emptyTv)
            } else {
                for (voice in installedVoices) {
                    val voiceView = inflater.inflate(
                        R.layout.item_storage_voice,
                        voicesContainer,
                        false
                    )
                    voiceView.findViewById<TextView>(
                        R.id.tv_storage_voice_name
                    ).text = voice.name
                    voiceView.findViewById<TextView>(
                        R.id.tv_storage_voice_size
                    ).text = ctx.getString(
                        R.string.voice_size_format,
                        voice.name,
                        formatSize(voice.size)
                    )
                    voiceView.findViewById<MaterialButton>(
                        R.id.btn_storage_voice_delete
                    ).setOnClickListener {
                        confirmDeleteStorageVoice(
                            ctx,
                            entry,
                            voice,
                            dialogView
                        )
                    }
                    voicesContainer.addView(voiceView)
                }
            }

            val btnMigrate = engineView.findViewById<MaterialButton>(
                R.id.btn_storage_migrate
            )
            btnMigrate.setOnClickListener {
                startMigration(ctx, entry.storageEngine, btnMigrate)
            }

            val copyPathsBtn = engineView.findViewById<MaterialButton>(
                R.id.btn_storage_copy_paths
            )
            copyPathsBtn.setOnClickListener {
                copyDiagnosticsToClipboard(ctx, entry.id, paths)
            }

            container.addView(engineView)
        }


        MaterialAlertDialogBuilder(ctx)
            .setView(dialogView)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private data class StorageEngineEntry(
        val id: String,
        val name: String,
        val storageEngine: EmbeddedStorage.Engine,
        val voiceProvider: String
    )

    private data class VoiceInfo(
        val name: String,
        val size: Long
    )

    private fun getInstalledVoices(
        ctx: Context,
        entry: StorageEngineEntry
    ): List<VoiceInfo> {
        return when (entry.voiceProvider) {
            "vocalizer" -> {
                val baseDir = VocalizerDownloader.getVocalizerBaseDir(ctx)
                VocalizerModelCatalog.ITEMS
                    .filter {
                        VocalizerModelCatalog.isVoiceInstalled(baseDir, it)
                    }
                    .map {
                        VoiceInfo(
                            it.displayNameEn,
                            it.sizeMb.toLong() * 1024 * 1024
                        )
                    }
            }
            "microsoft" -> {
                val baseDir = MicrosoftDownloader.getMicrosoftBaseDir(ctx)
                val items = MicrosoftModelCatalog.getItems(ctx)
                items
                    .filter {
                        MicrosoftModelCatalog.isVoiceInstalled(baseDir, it)
                    }
                    .map {
                        VoiceInfo(
                            it.displayNameEn,
                            it.sizeBytes
                        )
                    }
            }
            else -> emptyList()
        }
    }

    private fun confirmDeleteStorageVoice(
        ctx: Context,
        entry: StorageEngineEntry,
        voice: VoiceInfo,
        dialogView: View
    ) {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.embedded_delete_btn)
            .setMessage(
                ctx.getString(
                    R.string.storage_voice_delete_confirm,
                    voice.name
                )
            )
            .setPositiveButton(R.string.embedded_delete_btn) { _, _ ->
                when (entry.voiceProvider) {
                    "vocalizer" -> {
                        val item = VocalizerModelCatalog.ITEMS
                            .firstOrNull { it.displayNameEn == voice.name }
                        item?.let {
                            VocalizerDownloader.deleteVoice(ctx, it)
                        }
                    }
                    "microsoft" -> {
                        val items = MicrosoftModelCatalog.getItems(ctx)
                        val item = items
                            .firstOrNull { it.displayNameEn == voice.name }
                        item?.let {
                            MicrosoftDownloader.deleteVoice(ctx, it)
                        }
                    }
                }
                Toast.makeText(
                    ctx,
                    R.string.embedded_delete_success,
                    Toast.LENGTH_SHORT
                ).show()
                onStatusChanged()
                notifyCatalogChanged()
                // إعادة بناء الحوار
                (dialogView.parent as? android.view.ViewGroup)?.let {
                    it.removeAllViews()
                }
                fragment.view?.let { showStorageScreen() }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startMigration(
        ctx: Context,
        engine: EmbeddedStorage.Engine,
        btn: MaterialButton
    ) {
        btn.isEnabled = false
        btn.text = ctx.getString(R.string.storage_migration_progress, 0, 0)

        EmbeddedStorage.setMigrationListener { _, done, total ->
            fragment.activity?.runOnUiThread {
                btn.text = ctx.getString(
                    R.string.storage_migration_progress,
                    done,
                    total
                )
            }
        }
        fragment.lifecycleScope.launch(Dispatchers.IO) {
            val moved = EmbeddedStorage.migrateExternalToInternal(
                ctx,
                engine
            ) { _, _ -> }
            fragment.activity?.runOnUiThread {
                EmbeddedStorage.setMigrationListener(null)
                btn.isEnabled = true
                if (moved > 0) {
                    Toast.makeText(
                        ctx,
                        ctx.getString(R.string.storage_migration_done, moved),
                        Toast.LENGTH_SHORT
                    ).show()
                    onStatusChanged()
                    fragment.view?.let { showStorageScreen() }
                } else {
                    Toast.makeText(
                        ctx,
                        R.string.already_migrated,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun notifyCatalogChanged() {
        (fragment as? VoiceSelectionFragment)?.let { vsf ->
            vsf.refreshCategoryEngines()
            vsf.refreshVoiceCatalogDiscovery()
        }
    }
}

/**
 * ع٤٢-2: قرار أهلية تنزيل محرك Vocalizer حسب معمارية الجهاز.
 * المكتبة الأصلية libNuanceVocalizer.so مبنية لكلٍّ من arm64-v8a
 * وarmeabi-v7a، فأُزيل الحظر القديم على أجهزة 32-بت بالكامل.
 */
internal object VocalizerAbiEligibility {
    const val ABI_ARM64 = "arm64-v8a"
    const val ABI_ARM32 = "armeabi-v7a"

    private val SUPPORTED_ABIS = setOf(ABI_ARM64, ABI_ARM32)

    /**
     * يسمح التنزيل متى وُجدت معمارية ARM مدعومة — بما فيها 32-بت.
     * الحارس VocalizerAbiEligibilityTest يثبت قبول الحالة التي
     * كانت مرفوضة سابقاً رغم وجود مكتبة armeabi-v7a.
     */
    fun isDownloadAllowed(deviceAbis: Collection<String>): Boolean {
        return deviceAbis.any { it in SUPPORTED_ABIS }
    }

    /** صحيح للجهاز 32-بت ARM فقط (بلا دعم arm64-v8a إلى جانبه). */
    fun is32BitOnly(deviceAbis: Collection<String>): Boolean {
        return ABI_ARM32 in deviceAbis && ABI_ARM64 !in deviceAbis
    }
}

internal fun buildMicrosoftExtraDiagnostics(ctx: Context): String {
    val sizeReport = MicrosoftModelCatalog.verifyInstalledVoiceSizesReport(ctx)
    val loadOrderLine = MicrosoftStagesLog.readLatestLoadedLibsOrderLine(ctx)
    val allCrashReports = HostCrashDiagnostics.readAllHostCrashFilesText(ctx)
    val stagesTail = MicrosoftStagesLog.readTailLines(ctx, 100)
    return buildString {
        if (loadOrderLine.isNotBlank()) {
            appendLine("--- ترتيب تحميل مكتبات Microsoft ---")
            appendLine(loadOrderLine)
            appendLine()
        }
        if (sizeReport.isNotBlank()) {
            appendLine(sizeReport)
            appendLine()
        }
        appendLine("--- تقارير انهيار المضيف (files/host_crash/*.txt) ---")
        if (allCrashReports.isNotBlank()) {
            appendLine(allCrashReports)
        } else {
            appendLine("(لا توجد ملفات انهيار مسجّلة في files/host_crash)")
        }
        appendLine()
        appendLine(
            "--- آخر 100 سطر من مراحل Microsoft " +
                "(files/Microsoft/ms_stages.txt) ---"
        )
        if (stagesTail.isNotBlank()) {
            appendLine(stagesTail)
        } else {
            appendLine("(ملف ms_stages.txt غير موجود أو فارغ)")
        }
    }.trimEnd()
}
