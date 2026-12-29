package com.sky.browser.mcp

import android.content.Context
import android.graphics.Bitmap

/** F-Droid stub: ML Kit is proprietary, OCR reports unavailable. */
object McpOcrImpl {

    fun engineName(): String = "unavailable-fdroid"

    fun recognize(bitmap: Bitmap): String? = null

    fun modelStatus(context: Context, onResult: (McpOcr.ModelStatus) -> Unit) {
        onResult(
            McpOcr.ModelStatus(
                McpOcr.ModelState.UNAVAILABLE_BUILD,
                "OCR is not included in the F-Droid build (ML Kit is " +
                    "proprietary). Use the regular Sky build for ocr_screenshot."
            )
        )
    }

    fun downloadModel(
        context: Context,
        onProgress: (String) -> Unit,
        onResult: (McpOcr.ModelStatus) -> Unit
    ) = modelStatus(context, onResult)
}
