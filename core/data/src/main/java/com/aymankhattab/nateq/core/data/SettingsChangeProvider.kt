package com.aymankhattab.nateq.core.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri

/**
 * مزوّد إشعارات داخلي (غير مُصدَّر) بين عمليتَي التطبيق (main و :tts):
 * عند كل كتابةٍ في الإعدادات تُرسل [SettingsRepository] عبر
 * [Context.getContentResolver] إشعار [ContentResolver.notifyChange] على
 * سلطانٍ موحّد فيستيقظ [ContentObserver] العملية الأخرى ويسترجع الإعدادات
 * من القرص فوراً — بلا انتظار دورة (متعلقة بعدم ظهور التغيير إلا لاحق).
 *
 * **بند 14:** لا يحمل المزوّد أي حالةِ نطقٍ عابرة بين العمليتين بعد الآن؛
 * التنسيق بين القارئ والإعلان صار عبر AudioFocus الذي يديره النظام،
 * فحُذف مسار `speaking` ونبضة القلب كلّياً (لا قراءة ولا كتابة على
 * ContentProvider في مسار الكلام).
 *
 * الدوال الموروثة كلها «خاملة»: الغرض إشعاراتُ التغيير لا تخزين بيانات.
 *
 * فئة عامة (public) وليست internal: تُسجَّل في Manifest الوحدة ويصلها
 * النظام عبر السلطان المعلن. أمنياً يبقى المزوّد غير مُصدَّر
 * (exported=false) داخل التطبيق.
 */
class SettingsChangeProvider : ContentProvider() {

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
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<String>?
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?
    ): Int = 0

    companion object {
        /** سلطان الإشعار الموحد المُعلن في Manifest الوحدة. */
        const val AUTHORITY = "com.aymankhattab.nateq.settings"

        private const val UNLABELED_PATH = "unlabeled_elements"

        fun uri(): Uri = Uri.parse("content://$AUTHORITY")

        /** المسار الفرعي لتزامن تسميات العناصر ولقطة التركيز (البند 21). */
        fun unlabeledUri(): Uri = Uri.withAppendedPath(uri(), UNLABELED_PATH)
    }
}
