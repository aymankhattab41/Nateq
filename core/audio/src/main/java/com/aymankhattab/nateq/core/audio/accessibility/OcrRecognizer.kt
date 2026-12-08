package com.aymankhattab.nateq.core.audio.accessibility

import android.graphics.Bitmap
import java.io.File

/**
 * واجهة خفيفة في الحزمة الأساسية لتنفيذ التعرّف الضوئي عبر وحدة `:ocr`.
 */
interface OcrRecognizer {
    fun recognizeText(bitmap: Bitmap, dataDir: File, language: String): String?
}
