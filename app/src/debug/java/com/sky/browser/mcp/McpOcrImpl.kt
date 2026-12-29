package com.sky.browser.mcp

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit

/**
 * ML Kit unbundled Latin text recognition: model is
 * delivered by Play services (downloaded once), APK stays light;
 * recognition itself is on-device.
 * Release/debug only: ML Kit is proprietary, so the fdroid build
 * type ships a stub instead (see src/fdroid).
 */
object McpOcrImpl {

    fun engineName(): String = "mlkit-latin-unbundled"

    fun recognize(bitmap: Bitmap): String? {
        var recognizer: com.google.mlkit.vision.text.TextRecognizer? = null
        return try {
            recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val image = InputImage.fromBitmap(bitmap, 0)
            val result = Tasks.await(recognizer!!.process(image), 30, TimeUnit.SECONDS)
            result.text
        } catch (t: Throwable) {
            // No Play services / model not downloaded yet (e.g. redroid
            // emulator): report unavailable honestly, never crash.
            null
        } finally {
            recognizer?.close()
        }
    }
}
