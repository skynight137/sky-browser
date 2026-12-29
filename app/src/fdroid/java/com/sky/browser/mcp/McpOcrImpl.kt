package com.sky.browser.mcp

import android.graphics.Bitmap

/**
 * F-Droid stub: ML Kit is proprietary, so ocr_screenshot reports
 * unavailable in this build instead of shipping it.
 */
object McpOcrImpl {

    fun engineName(): String = "unavailable-fdroid"

    fun recognize(bitmap: Bitmap): String? = null
}
