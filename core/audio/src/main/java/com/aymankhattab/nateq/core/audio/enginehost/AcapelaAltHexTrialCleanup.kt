package com.aymankhattab.nateq.core.audio.enginehost

import java.io.File

/**
 * بند 1.6.188: سجلّ آمن لملفات الترخيص السداسية التي تنسخها تجربة المرشح
 * البديل. الهدف أن يبقى مجلد الصوت كما كان قبل التجربة عند الفشل، وبأن
 * يبقى ملف الترخيص الفائز وحده عند النجاح — دون لمس أي ملف أصلي.
 *
 * المنطق هنا نقي (File فقط، بلا Android) ليُختبر على JVM مباشرة.
 */
internal object AcapelaAltHexTrialCleanup {

    /** ملف نُسخ فعلياً أثناء التجربة؛ المصدر للعلم فقط ولا يُعاد كتابته. */
    data class AddedFile(
        val target: File,
        val source: File
    )

    /**
     * يُنسخ المرشح إلى مجلد الصوت إن كان غائباً عنه، ويُسجَّل في [added].
     * لا يُلمس ملف موجود مسبقاً (حتى لو كان هو الملف الفائز لاحقاً).
     */
    fun copyCandidate(
        voiceDir: File,
        candidate: File,
        added: MutableList<AddedFile>
    ): Boolean {
        val target = File(voiceDir, candidate.name)
        if (target.exists()) return false
        val copied = runCatching {
            candidate.copyTo(target, overwrite = false)
        }.getOrNull() ?: return false
        added.add(AddedFile(target = copied, source = candidate))
        return true
    }

    /**
     * يُبقي [winnerName] (الملف الذي استخدمته التجربة الناجحة) ويحذف بقية
     * ما أضفناه. الملفات التي كانت في مجلد الصوت قبل التجربة لا تُمسّ لأنها
     * غير مسجّلة في [added] أصلاً.
     */
    fun keepWinner(
        winnerName: String,
        added: List<AddedFile>
    ) {
        added.forEach { entry ->
            if (entry.target.name != winnerName) {
                runCatching {
                    if (entry.target.exists()) entry.target.delete()
                }
            }
        }
    }

    /** حذف ما أضفناه فقط — إعادة المجلد إلى حالته الأصلية عند الفشل. */
    fun restoreAll(added: List<AddedFile>) {
        added.forEach { entry ->
            runCatching {
                if (entry.target.exists()) entry.target.delete()
            }
        }
    }
}
