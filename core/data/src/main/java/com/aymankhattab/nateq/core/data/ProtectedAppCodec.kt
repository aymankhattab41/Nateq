package com.aymankhattab.nateq.core.data

import com.aymankhattab.nateq.util.NateqJson
import com.aymankhattab.nateq.util.optArray
import com.aymankhattab.nateq.util.optMember
import com.aymankhattab.nateq.util.optObject
import com.aymankhattab.nateq.util.optString
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * تحويل قائمة التطبيقات المحمية إلى/من تمثيل JSON المخزَّن في الإعدادات.
 * فُصلت من [SettingsRepository] بلا تغيير سلوك: الترميز مطابقٌ حرفياً
 * (`packageName`/`label`/`mode`) وفكُّ الترميز يحتفظ بالقيم الافتراضية
 * ونفس مسار ابتلاع الاستثناء وإرجاع قائمة فارغة.
 */

/** يبني نص JSON المخزَّن لقائمة التطبيقات المحمية. */
internal fun encodeProtectedApps(apps: List<ProtectedApp>): String {
    val arr = JsonArray()
    for (app in apps) {
        val obj = JsonObject()
        obj.addProperty("packageName", app.packageName)
        obj.addProperty("label", app.label)
        obj.addProperty("mode", app.mode)
        arr.add(obj)
    }
    return NateqJson.toJson(arr)
}

/** يفكّ نص JSON المخزَّن؛ أي خلل في الشكل يُنتج قائمة فارغة (كالسابق). */
internal fun decodeProtectedApps(raw: String): List<ProtectedApp> {
    // جسم كتلي لا تعبيري: الإرجاع المبكر مطلوب لرفض أي عنصر فاسد
    // صراحةً بدل إكمال الحلقة وإخفاء الخلل (الفشل مغلق).
    return try {
        val arr = NateqJson.parseElement(raw)?.optArray()
            ?: return emptyList()
        val list = mutableListOf<ProtectedApp>()
        for (i in 0 until arr.size()) {
            val obj = arr.get(i).optObject() ?: return emptyList()
            // `getString` السابق يرفض الأنواع غير النصية: حافظ عليه صارماً
            val pkg = obj.optMember("packageName") ?: return emptyList()
            if (!pkg.isJsonPrimitive || !pkg.asJsonPrimitive.isString) {
                return emptyList()
            }
            val packageName = obj.optString("packageName")
            if (packageName.isEmpty()) return emptyList()
            list.add(
                ProtectedApp(
                    packageName = packageName,
                    label = obj.optString("label", packageName),
                    mode = obj.optString(
                        "mode",
                        ProtectedApp.MODE_FULL_DISABLE
                    )
                )
            )
        }
        list
    } catch (_: Exception) {
        emptyList()
    }
}
