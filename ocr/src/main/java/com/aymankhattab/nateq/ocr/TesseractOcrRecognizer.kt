package com.aymankhattab.nateq.ocr

import android.graphics.Bitmap
import com.aymankhattab.nateq.core.audio.accessibility.OcrRecognizer
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/**
 * منفّذ التعرّف الضوئي الفعلي الموجود داخل وحدة `:ocr` الديناميكية.
 */
class TesseractOcrRecognizer : OcrRecognizer {
    override fun recognizeText(
        bitmap: Bitmap,
        dataDir: File,
        language: String
    ): String? {
        val api = TessBaseAPI()
        return try {
            if (!api.init(dataDir.absolutePath, language)) {
                return null
            }
            api.setImage(bitmap)
            api.utF8Text?.trim()
        } finally {
            runCatching { api.recycle() }
        }
    }
}
