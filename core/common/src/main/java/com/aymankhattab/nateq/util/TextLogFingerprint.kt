package com.aymankhattab.nateq.util

import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.CRC32

/**
 * وصف آمن لأي نص منطوق قبل كتابته في السجل.
 *
 * الافتراضي لا يُخرج أي حرف من النص: طولُه وعدد بايتاته وبصمة CRC32
 * تكفي لربط السجل بالطلب من دون كشف المحتوى. النص الكامل لا يُضاف إلا
 * صراحةً وبمفتاح تشخيص مفعل من المستخدم ([includeFull]).
 */
object TextLogFingerprint {

    fun describe(text: String, includeFull: Boolean = false): String {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val crc = CRC32()
        crc.update(bytes)
        val hash = String.format(Locale.US, "%08x", crc.value)
        val base = "len=${text.length} bytes=${bytes.size} sha=$hash"
        return if (includeFull) "$base text=$text" else base
    }
}
