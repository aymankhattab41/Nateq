package com.aymankhattab.nateq.core.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri

/**
 * مزوّد إشعارات داخلي (غير مُصدَّر) بين عمليتَي التطبيق (main و :tts):
 * عند كل كتابةٍ في الإعدادات تُرسل [SettingsRepository] عبر
 * [Context.getContentResolver] إشعار [ContentResolver.notifyChange] على
 * سلطانٍ موحّد فيستيقظ [ContentObserver] العملية الأخرى ويسترجع الإعدادات
 * من القرص فوراً — بلا انتظار دورة (متعلقة بعدم ظهور التغيير إلا لاحق).
 *
 * إضافةً إلى دور الإشعار العام، يوفّر المزوّد مساراً فرعياً `speaking`
 * لقفل النطق العابر بين العمليتين: محرك التخليق (process :tts) يرفع العلم
 * عبر تحديث هذا المسار في بداية التخليق ويخفضه في نهايته، ومتحدثُ الإعلانات
 * (العملية الرئيسية) يقرؤه قبل النطق ويؤجّل إعلانَه حتى يهدأ القارئ، مع
 * اشتراك [ContentObserver] على ذات المسار لتلقّي انخفاضه فوراً. القيمة
 * تخزن في الذاكرة (بلا ديمومة ضرورية — مهلة المعلّقين القصوى 5 ثوانٍ ثم
 * نطق على أي حال).
 *
 * أرجاع الدوال الموروثة كلها «خاملة» ما عدا [update] و[query] على المسار
 * الفرعي `speaking` — الغرض هو الاشتراك والإبلاغ لا تخزين بيانات دائمة.
 *
 * فئة عامة (public) وليست internal: [AnnouncementSpeaker] (وحدة core:audio
 * المنفصلة) يستورد [speakingUri] في الإنتاج، وفئة internal لا تُرَى عبر
 * الوحدات — إبقاؤها خاصةً يتعارض مع بنية الوحدات. أمنياً يبقى المزوّد غير
 * مُصدَّر (exported=false) داخل التطبيق.
 */
class SettingsChangeProvider : ContentProvider() {

    // علم «نطق جارٍ» (1) / «هادئ» (0) — يُتشارَك عبر العمليتين بالتركيز على
    // [ContentResolver.notifyChange] لكل تحديث فيستيقظ المراقبون فوراً.
    @Volatile
    private var speakingFlag = 0

    @Volatile
    private var speakingTimestamp = 0L

    override fun onCreate(): Boolean = true

    override fun call(
        method: String,
        arg: String?,
        extras: android.os.Bundle?
    ): android.os.Bundle? {
        val appCtx = context?.applicationContext ?: context ?: return null
        return when (method) {
            SettingsAuthority.METHOD_APPLY_CHANGES -> {
                if (extras != null) {
                    SettingsAuthority.applyFromIpc(appCtx, extras)
                } else null
            }
            SettingsAuthority.METHOD_GET_SNAPSHOT -> {
                SettingsAuthority.getSnapshotBundle(appCtx)
            }
            SettingsAuthority.METHOD_GET_CHANGES -> {
                SettingsAuthority.getChangesBundle(
                    extras?.getLong(
                        SettingsAuthority.EXTRA_SINCE_REVISION,
                        0L
                    ) ?: 0L
                )
            }
            else -> super.call(method, arg, extras)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?
    ): Cursor? {
        if (uri.lastPathSegment != SPEAKING_PATH) return null
        val now = android.os.SystemClock.elapsedRealtime()
        val currentFlag = if (speakingFlag > 0 &&
            (now - speakingTimestamp) > SPEAKING_TTL_MS
        ) {
            speakingFlag = 0
            speakingTimestamp = 0L
            0
        } else {
            speakingFlag
        }
        return MatrixCursor(
            arrayOf(SPEAKING_COLUMN, TIMESTAMP_COLUMN)
        ).apply {
            addRow(arrayOf<Any>(currentFlag, speakingTimestamp))
        }
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        update(uri, values, null, null).takeIf { it > 0 }?.let { uri }

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<String>?
    ): Int {
        if (uri.lastPathSegment != SPEAKING_PATH) return 0
        speakingFlag = 0
        speakingTimestamp = 0L
        publishSpeaking()
        return 1
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?
    ): Int {
        if (uri.lastPathSegment != SPEAKING_PATH) return 0
        val raw = values?.getAsInteger(SPEAKING_COLUMN) ?: return 0
        speakingFlag = if (raw > 0) 1 else 0
        val customTs = values.getAsLong(TIMESTAMP_COLUMN)
        speakingTimestamp = if (speakingFlag > 0) {
            if (customTs != null && customTs > 0L) {
                customTs
            } else {
                android.os.SystemClock.elapsedRealtime()
            }
        } else {
            0L
        }
        publishSpeaking()
        return 1
    }

    /** إشعار المراقبين باسم المسار الفرعي نفسه (لا الجذر) — فيستيقظ
     *  [ContentObserver] المعلّقين على قفل النطق دون القراء الآخرين. */
    private fun publishSpeaking() {
        context?.contentResolver?.notifyChange(
            speakingUri(), null
        )
    }

    companion object {
        /** سلطان الإشعار الموحد المُعلن في Manifest الوحدة. */
        const val AUTHORITY = "com.aymankhattab.nateq.settings"

        private const val SPEAKING_PATH = "speaking"
        const val SPEAKING_COLUMN = "speaking"
        const val TIMESTAMP_COLUMN = "timestamp"
        /** بند 28: مهلة حياة قصيرة لعلم النطق لتفادي تعليق الإعلانات (2.5s). */
        const val SPEAKING_TTL_MS = 2500L
        private const val UNLABELED_PATH = "unlabeled_elements"

        fun uri(): Uri = Uri.parse("content://$AUTHORITY")

        /** المسار الفرعي لقفل النطق العابر — يُحدَّث عبر [SpeechLock]. */
        fun speakingUri(): Uri = Uri.withAppendedPath(uri(), SPEAKING_PATH)

        /** المسار الفرعي لتزامن تسميات العناصر ولقطة التركيز (البند 21). */
        fun unlabeledUri(): Uri = Uri.withAppendedPath(uri(), UNLABELED_PATH)
    }
}
