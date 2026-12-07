package com.aymankhattab.nateq.core.audio.enginehost

import android.content.Context
import com.aymankhattab.nateq.core.audio.providers.DynamicModuleStorage
import com.aymankhattab.nateq.core.audio.providers.VocalizerModuleStorage
import java.io.File
import java.io.IOException

/**
 * ع٣٨-3: فحص وتسجيل أصول assets/vocalizer/ وقيمة noCompress
 * عند بدء المضيف أو من مجلد الوحدة الديناميكية.
 */
object VocalizerAssetInspector {

    /**
     * ملفات .xmf السبعة الأساسية المتوقعة من SmartVoice (ع٣٧-3).
     */
    val EXPECTED_XMF_FILES = listOf(
        "clm.xmf",
        "lid.xmf",
        "rex_rur.xmf",
        "synth_med_fxd_bet3f22.xmf",
        "sysdct.xmf",
        "userdct_hei.xmf",
        "userdct_rur.xmf"
    )

    /**
     * فحص وتسجيل محتوى assets/vocalizer/ وأحجامه والتحقق من فتح
     * كل ملف عبر openFd (عدم الانضغاط) أو من تخزين الوحدة المحلي.
     */
    fun inspectAndLogAssets(
        context: Context,
        engineId: String = HostProtocol.ENGINE_VOCALIZER
    ) {
        val am = context.assets
        val assetList = runCatching {
            am.list("vocalizer")?.toList()
        }.getOrNull().orEmpty()

        val assetsRoot = DynamicModuleStorage.assetsDir(
            context,
            VocalizerModuleStorage.SPEC
        )
        val localDir = File(assetsRoot, "vocalizer")
        val localList = localDir.list()?.toList().orEmpty()
        val combined = (assetList + localList).distinct()

        HostLog.i(
            engineId,
            "=== فحص أصول vocalizer (${combined.size} ملف) ==="
        )

        for (file in assetList) {
            val path = "vocalizer/$file"
            try {
                val afd = am.openFd(path)
                val len = afd.length
                afd.close()
                HostLog.i(
                    engineId,
                    "أصل: $file، الحجم=$len بايت، غير مضغوط (openFd نجح)"
                )
            } catch (e: IOException) {
                HostLog.w(
                    engineId,
                    "أصل: $file: فشل openFd (${e.message}) - يبدو مضغوطاً!"
                )
            }
        }

        val missing = EXPECTED_XMF_FILES.filter { it !in combined }
        if (missing.isEmpty()) {
            HostLog.i(
                engineId,
                "جميع ملفات .xmf السبعة الأساسية موجودة"
            )
        } else {
            val missingStr = missing.joinToString(", ")
            HostLog.w(
                engineId,
                "ملفات .xmf مفقودة من الأصول: $missingStr"
            )
        }
    }
}
