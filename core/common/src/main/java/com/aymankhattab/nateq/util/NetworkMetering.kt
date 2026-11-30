package com.aymankhattab.nateq.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * كشف ما إذا كانت الشبكة الحالية مدفوعة (بيانات الهاتف).
 * يخدم قرار «تنزيل التحديث عبر Wi-Fi افتراضياً».
 *
 * الفشل مغلق: كل حالة شك تُعدّ شبكة مدفوعة:
 * غياب المدير، غياب شبكة نشطة، غياب قدرات، أو استثناء.
 * ولا يُعيد false إلا تأكيد عدم القياس:
 * [NetworkCapabilities.NET_CAPABILITY_NOT_METERED].
 */
object NetworkMetering {

    /** هل الشبكة النشطة مدفوعة (مقيَّدة البيانات)؟ */
    fun isMetered(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return true
        return try {
            val network = cm.activeNetwork ?: return true
            val caps = cm.getNetworkCapabilities(network) ?: return true
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } catch (t: Throwable) {
            true
        }
    }
}
