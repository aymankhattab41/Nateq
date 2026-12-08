package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import com.aymankhattab.nateq.util.LocaleUtils

/**
 * كتالوج أصوات مايكروسوفت العصبية المدمجة (Microsoft Neural Embedded Voices).
 * يقرأ قائمة الأصوات من ملف JSON المرفق بالأصول ويتيح البحث والتحقق من التثبيت.
 */
object MicrosoftModelCatalog {

    private const val TAG = "MsModelCatalog"
    private const val ASSET_PATH = "microsoft/microsoft-voices.json"

    data class VoiceFileSizeMismatch(
        val voiceDirName: String,
        val fileName: String,
        val expectedBytes: Long,
        val actualBytes: Long
    )

    @Volatile
    private var cachedItems: List<MicrosoftCatalogItem>? = null

    private val AR_COUNTRIES = mapOf(
        "EG" to "مصر",
        "SA" to "السعودية",
        "AE" to "الإمارات",
        "DZ" to "الجزائر",
        "IQ" to "العراق",
        "JO" to "الأردن",
        "KW" to "الكويت",
        "LB" to "لبنان",
        "LY" to "ليبيا",
        "MA" to "المغرب",
        "OM" to "عمان",
        "QA" to "قطر",
        "SY" to "سوريا",
        "TN" to "تونس",
        "YE" to "اليمن",
        "BH" to "البحرين"
    )

    private val AR_NAMES = mapOf(
        "Salma" to "سلمى",
        "Shakir" to "شاكر",
        "Hamed" to "حامد",
        "Zariyah" to "زارية",
        "Fatima" to "فاطمة",
        "Hamdan" to "حمدان",
        "Amina" to "أمينة",
        "Ismael" to "إسماعيل",
        "Bassel" to "باسل",
        "Rana" to "رنا",
        "Sana" to "سناء",
        "Taim" to "تيم",
        "Fahed" to "فهد",
        "Noura" to "نورة",
        "Layla" to "ليلى",
        "Rami" to "رامي",
        "Iman" to "إيمان",
        "Omar" to "عمر",
        "Jamal" to "جمال",
        "Mouna" to "منى",
        "Abdullah" to "عبد الله",
        "Aysha" to "عائشة",
        "Amal" to "أمل",
        "Moaz" to "معاذ",
        "Amany" to "أماني",
        "Laith" to "ليث",
        "Hedi" to "الهادي",
        "Reem" to "ريم",
        "Maryam" to "مريم",
        "Saleh" to "صالح",
        "Ali" to "علي",
        "Laila" to "ليلى"
    )

    fun getItems(context: Context): List<MicrosoftCatalogItem> {
        cachedItems?.let { return it }
        synchronized(this) {
            cachedItems?.let { return it }
            val loaded = loadFromAssets(context)
            cachedItems = loaded
            return loaded
        }
    }

    private fun loadFromAssets(context: Context): List<MicrosoftCatalogItem> {
        return try {
            val stream: InputStream = runCatching {
                context.assets.open(ASSET_PATH)
            }.getOrNull() ?: javaClass.classLoader
                ?.getResourceAsStream("assets/$ASSET_PATH")
                ?: return emptyList()

            val jsonText = stream.use {
                String(it.readBytes(), StandardCharsets.UTF_8)
            }
            parseJson(jsonText)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load Microsoft voices catalog", t)
            emptyList()
        }
    }

    fun parseJson(jsonText: String): List<MicrosoftCatalogItem> {
        val array = JSONArray(jsonText)
        val list = ArrayList<MicrosoftCatalogItem>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val item = parseItem(obj)
            if (item != null) list.add(item)
        }
        return list
    }

    private fun parseItem(obj: JSONObject): MicrosoftCatalogItem? {
        val id = obj.optString("id", "")
        if (id.isBlank()) return null
        val name = obj.optString("name", "")
        val langTag = obj.optString("language", "")
        val locale = Locale.forLanguageTag(langTag)
        val langCategory = locale.language.lowercase()
        val gender = obj.optString("gender", "Female")
        val modelName = obj.optString("modelName", "")
        val voiceUrl = obj.optString("voiceUrl", "")
        val sampleUrl = obj.optString("sampleUrl", "").takeIf {
            it.isNotBlank()
        }
        val sizeBytes = obj.optLong("archiveSize", 0L)
        val sha256 = obj.optString("archiveSha256", "")

        val filesArr = obj.optJSONArray("files")
        val firstFile = filesArr?.optJSONObject(0)?.optString("path", "")
        val topDir = firstFile?.split('/')?.firstOrNull()
            ?.takeIf { it.isNotBlank() } ?: name
        val expectedFiles = if (filesArr != null) {
            buildList {
                for (j in 0 until filesArr.length()) {
                    val fObj = filesArr.optJSONObject(j) ?: continue
                    val rawPath = fObj.optString("path", "")
                    val fSize = fObj.optLong("size", -1L)
                    if (rawPath.isNotBlank() && fSize >= 0L) {
                        val rel = rawPath.substringAfter('/', rawPath)
                        add(MicrosoftCatalogFileSpec(rel, fSize))
                    }
                }
            }
        } else {
            emptyList()
        }

        val country = locale.country.uppercase()
        val arCountry = AR_COUNTRIES[country] ?: locale.displayCountry
        val arName = AR_NAMES[name] ?: name

        val displayNameAr = "$arName ($arCountry)"
        val countryLabel = locale.displayCountry.ifBlank { country }
        val displayNameEn = "$name ($countryLabel)"

        return MicrosoftCatalogItem(
            id = id,
            voiceName = name,
            displayNameAr = displayNameAr,
            displayNameEn = displayNameEn,
            locale = locale,
            languageCategory = langCategory,
            gender = gender,
            modelName = modelName,
            downloadUrl = voiceUrl,
            sampleUrl = sampleUrl,
            sizeBytes = sizeBytes,
            archiveSha256 = sha256,
            topDirName = topDir,
            quality = "Neural",
            expectedFiles = expectedFiles
        )
    }

    fun isVoiceInstalled(
        baseDir: File,
        item: MicrosoftCatalogItem
    ): Boolean = findInstalledVoiceDir(baseDir, item) != null

    fun findInstalledVoiceDir(
        baseDir: File,
        item: MicrosoftCatalogItem
    ): File? {
        if (!baseDir.exists() || !baseDir.isDirectory) return null
        val dir = File(baseDir, item.topDirName)
        if (File(dir, item.indicatorFileName).exists()) return dir
        val altDir = File(baseDir, item.id)
        if (File(altDir, item.indicatorFileName).exists()) return altDir
        val nameDir = File(baseDir, item.voiceName)
        if (File(nameDir, item.indicatorFileName).exists()) return nameDir

        val allDirs = MicrosoftVoiceManifest.completeVoiceDirs(baseDir)
        return allDirs.firstOrNull { d ->
            d.name.equals(item.topDirName, ignoreCase = true) ||
                d.name.equals(item.id, ignoreCase = true) ||
                d.name.equals(item.voiceName, ignoreCase = true) ||
                d.name.contains(item.topDirName, ignoreCase = true) ||
                d.name.startsWith(
                    "${item.voiceName}-",
                    ignoreCase = true
                )
        }
    }

    fun findItemByNameOrModel(
        context: Context,
        query: String
    ): MicrosoftCatalogItem? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val items = getItems(context)
        val exact = items.firstOrNull {
            it.id.equals(q, ignoreCase = true) ||
                it.modelName.equals(q, ignoreCase = true) ||
                it.topDirName.equals(q, ignoreCase = true) ||
                it.voiceName.equals(q, ignoreCase = true) ||
                it.displayNameAr.equals(q, ignoreCase = true) ||
                it.displayNameEn.equals(q, ignoreCase = true)
        }
        if (exact != null) return exact

        val queryTag = LocaleUtils.toBcp47Tag(q, fallbackToRaw = false)
        if (queryTag != null) {
            val matchingTag = items.firstOrNull { item ->
                val itemTag = item.locale.toLanguageTag()
                val langOnly = queryTag.substringBefore('-')
                val tagMatches =
                    itemTag.equals(queryTag, ignoreCase = true) ||
                    item.locale.language.equals(langOnly, ignoreCase = true)
                val nameMatches =
                    q.contains(item.voiceName, ignoreCase = true) ||
                    item.modelName.contains(item.voiceName, ignoreCase = true)
                tagMatches && nameMatches
            }
            if (matchingTag != null) return matchingTag
        }

        val modelMatch = items.firstOrNull {
            it.modelName.contains(q, ignoreCase = true) ||
                q.contains(it.topDirName, ignoreCase = true)
        }
        if (modelMatch != null) return modelMatch

        return items.firstOrNull {
            it.voiceName.length >= 3 &&
                q.contains(it.voiceName, ignoreCase = true)
        }
    }

    /**
     * مقارنة أحجام ملفات مجلد صوت مايكروسوفت بالكتالوج
     * (`microsoft-voices.json`) قبل التهيئة دون حذف أو كتابة (البند 6).
     */
    fun compareVoiceFilesWithCatalog(
        context: Context,
        baseDirOverride: File? = null,
        saveReport: Boolean = false
    ): List<VoiceFileSizeMismatch> {
        val base = baseDirOverride ?: MicrosoftDownloader.getMicrosoftBaseDir(
            context
        )
        if (!base.exists() || !base.isDirectory) return emptyList()
        val catalogItems = getItems(context)
        if (catalogItems.isEmpty()) return emptyList()

        val candidateDirs = collectCandidateVoiceDirs(base)
        if (candidateDirs.isEmpty()) return emptyList()

        val mismatches = mutableListOf<VoiceFileSizeMismatch>()
        for (dir in candidateDirs) {
            val matched = matchCatalogItemForDir(dir, catalogItems) ?: continue
            for (spec in matched.expectedFiles) {
                val diskFile = resolveExpectedVoiceFile(dir, spec.relativePath)
                val actual = if (diskFile != null && diskFile.isFile) {
                    diskFile.length()
                } else {
                    0L
                }
                if (diskFile == null || !diskFile.isFile ||
                    actual != spec.sizeBytes
                ) {
                    mismatches.add(
                        VoiceFileSizeMismatch(
                            voiceDirName = dir.name,
                            fileName = spec.relativePath,
                            expectedBytes = spec.sizeBytes,
                            actualBytes = actual
                        )
                    )
                }
            }
        }
        if (saveReport && mismatches.isNotEmpty()) {
            val text = formatCatalogSizeMismatches(mismatches)
            Log.w(TAG, text)
            runCatching {
                com.aymankhattab.nateq.core.audio.enginehost.HostLog.w(
                    com.aymankhattab.nateq.core.audio.enginehost.HostProtocol
                        .ENGINE_MICROSOFT,
                    text
                )
            }
        }
        return mismatches
    }

    fun formatCatalogSizeMismatches(
        mismatches: List<VoiceFileSizeMismatch>
    ): String {
        if (mismatches.isEmpty()) return ""
        return buildString {
            appendLine("--- فروق أحجام ملفات Microsoft عن الكتالوج ---")
            for (m in mismatches) {
                val actualLabel = if (m.actualBytes <= 0L) {
                    "0 بايت (غير موجود)"
                } else {
                    "${m.actualBytes} بايت"
                }
                appendLine(
                    "• [${m.voiceDirName}] اسم الملف: ${m.fileName} | " +
                        "المتوقع: ${m.expectedBytes} بايت | " +
                        "الموجود: $actualLabel"
                )
            }
        }.trimEnd()
    }

    fun verifyInstalledVoiceSizesReport(
        context: Context,
        baseDirOverride: File? = null
    ): String {
        val base = baseDirOverride ?: MicrosoftDownloader.getMicrosoftBaseDir(
            context
        )
        if (!base.exists() || !base.isDirectory) return ""
        val dirs = collectCandidateVoiceDirs(base)
        if (dirs.isEmpty()) return ""
        val mismatches = compareVoiceFilesWithCatalog(
            context = context,
            baseDirOverride = base,
            saveReport = false
        )
        if (mismatches.isEmpty()) {
            return "--- مطابقة أحجام ملفات Microsoft بالكتالوج ---\n" +
                "كل الملفات مطابقة للأحجام المتوقعة في الكتالوج " +
                "(${dirs.size} صوت)."
        }
        return formatCatalogSizeMismatches(mismatches)
    }

    private fun collectCandidateVoiceDirs(base: File): List<File> {
        val complete = MicrosoftVoiceManifest.completeVoiceDirs(base)
        val subDirs = base.listFiles { f -> f.isDirectory }
            ?.filter { dir ->
                dir.listFiles()?.any { it.isFile } == true
            }.orEmpty()
        val byCanon = linkedMapOf<String, File>()
        for (dir in complete + subDirs) {
            val canon = runCatching { dir.canonicalPath }
                .getOrDefault(dir.absolutePath)
            byCanon.putIfAbsent(canon, dir)
        }
        return byCanon.values.toList()
    }

    private fun matchCatalogItemForDir(
        dir: File,
        items: List<MicrosoftCatalogItem>
    ): MicrosoftCatalogItem? {
        val dName = dir.name
        return items.firstOrNull {
            it.topDirName.equals(dName, ignoreCase = true) ||
                it.id.equals(dName, ignoreCase = true) ||
                it.voiceName.equals(dName, ignoreCase = true)
        } ?: items.firstOrNull {
            dName.contains(it.topDirName, ignoreCase = true) ||
                dName.startsWith("${it.voiceName}-", ignoreCase = true)
        }
    }

    private fun resolveExpectedVoiceFile(
        voiceDir: File,
        relPath: String
    ): File? {
        val direct = File(voiceDir, relPath)
        if (direct.isFile) return direct
        val targetName = File(relPath).name
        return voiceDir.listFiles()?.firstOrNull { f ->
            f.isFile && f.name.equals(targetName, ignoreCase = true)
        }
    }
}
