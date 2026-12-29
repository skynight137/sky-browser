package com.sky.browser.mcp

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit

/**
 * ML Kit bundled Latin text recognition (on-device, no network).
 * Release/debug only: ML Kit is proprietary, so the fdroid build
 * type ships a stub instead (see src/fdroid).
 */
object McpOcrImpl {

    fun engineName(): String = "mlkit-latin-bundled"

    fun recognize(bitmap: Bitmap): String? {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val result = Tasks.await(recognizer.process(image), 30, TimeUnit.SECONDS)
            result.text
        } finally {
            recognizer.close()
        }
    }
}
