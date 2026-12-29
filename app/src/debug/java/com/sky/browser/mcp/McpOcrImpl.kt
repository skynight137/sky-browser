package com.sky.browser.mcp

import android.content.Context
import android.graphics.Bitmap
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate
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
            null
        } finally {
            recognizer?.close()
        }
    }

    fun modelStatus(
        context: Context,
        onResult: (McpOcr.ModelStatus) -> Unit
    ) {
        try {
            val client = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            ModuleInstall.getClient(context).areModulesAvailable(client)
                .addOnSuccessListener { response ->
                    client.close()
                    onResult(
                        if (response.areModulesAvailable()) {
                            McpOcr.ModelStatus(
                                McpOcr.ModelState.AVAILABLE,
                                "Model available (ML Kit Latin, on-device)."
                            )
                        } else {
                            McpOcr.ModelStatus(
                                McpOcr.ModelState.NOT_DOWNLOADED,
                                "Model not downloaded yet. Tap Download OCR model " +
                                    "(Play services, one-time, needs internet)."
                            )
                        }
                    )
                }
                .addOnFailureListener { e ->
                    client.close()
                    onResult(
                        McpOcr.ModelStatus(
                            McpOcr.ModelState.ERROR,
"OCR model is not available in this space/device yet: " +
                                "Play services could not be reached here. " +
                                "Try Download again with internet, or use OCR in " +
                                "the main Sky app (outside a virtual space)."
                        )
                    )
                }
        } catch (t: Throwable) {
            onResult(
                McpOcr.ModelStatus(
                    McpOcr.ModelState.ERROR,
                    "OCR model is not available in this space/device yet: " +
                        "Play services could not be reached here. Try Download " +
                        "again with internet, or use OCR in the main Sky app " +
                        "(outside a virtual space)."
                )
            )
        }
    }

    fun downloadModel(
        context: Context,
        onProgress: (String) -> Unit,
        onResult: (McpOcr.ModelStatus) -> Unit
    ) {
        try {
            val client = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val listener = object : InstallStatusListener {
                override fun onInstallStatusUpdated(update: ModuleInstallStatusUpdate) {
                    val progress = update.progressInfo
                    when (update.installState) {
                        ModuleInstallStatusUpdate.InstallState.STATE_PENDING ->
                            onProgress("Download pending…")
                        ModuleInstallStatusUpdate.InstallState.STATE_DOWNLOADING -> {
                            val done = progress?.bytesDownloaded ?: 0
                            val total = progress?.totalBytesToDownload ?: 0
                            onProgress(
                                if (total > 0) {
                                    "Downloading model… ${done * 100 / total}% " +
                                        "($done/$total bytes)"
                                } else {
                                    "Downloading model…"
                                }
                            )
                        }
                        ModuleInstallStatusUpdate.InstallState.STATE_DOWNLOAD_PAUSED ->
                            onProgress("Download paused (network?). It resumes automatically.")
                        ModuleInstallStatusUpdate.InstallState.STATE_INSTALLING ->
                            onProgress("Installing model…")
                        ModuleInstallStatusUpdate.InstallState.STATE_COMPLETED -> {
                            finish(
                                McpOcr.ModelStatus(
                                    McpOcr.ModelState.AVAILABLE,
                                    "Model available (ML Kit Latin, on-device)."
                                )
                            )
                        }
                        ModuleInstallStatusUpdate.InstallState.STATE_FAILED -> {
                            finish(
                                McpOcr.ModelStatus(
                                    McpOcr.ModelState.ERROR,
                                    "Model download did not finish. Play services " +
                                        "could not deliver the model in this " +
                                        "space/device. Check internet, retry, or " +
                                        "use OCR in the main Sky app."
                                )
                            )
                        }
                        ModuleInstallStatusUpdate.InstallState.STATE_CANCELED -> {
                            finish(
                                McpOcr.ModelStatus(
                                    McpOcr.ModelState.NOT_DOWNLOADED,
                                    "Model download canceled. Tap Download to retry."
                                )
                            )
                        }
                    }
                }
            }
            val request = ModuleInstallRequest.newBuilder()
                .addApi(client)
                .setListener(listener)
                .build()
            onProgress("Requesting model from Play services…")
            var finished = false
            fun finish(status: McpOcr.ModelStatus) {
                if (finished) return
                finished = true
                runCatching { client.close() }
                onResult(status)
            }
            // Watchdog: Play services sometimes never calls back (Xi:
            // Download button looked dead). After 25s re-check status and
            // always surface a visible result.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (!finished) {
                    onProgress("Still waiting for Play services… checking model status")
                    modelStatus(context) { st ->
                        finish(
                            if (st.state == McpOcr.ModelState.AVAILABLE) st
                            else McpOcr.ModelStatus(
                                McpOcr.ModelState.ERROR,
                                "Download did not respond. Play services could " +
                                    "not deliver the model in this space/device. " +
                                    "Check internet, retry, or use OCR in the " +
                                    "main Sky app (outside a virtual space)."
                            )
                        )
                    }
                }
            }, 25_000)
            ModuleInstall.getClient(context).installModules(request)
                .addOnSuccessListener { response ->
                    onProgress(
                        if (response.areModulesAlreadyAvailable()) {
                            "Model already available"
                        } else {
                            "Download requested from Play services…"
                        }
                    )
                    if (response.areModulesAlreadyAvailable()) {
                        finish(
                            McpOcr.ModelStatus(
                                McpOcr.ModelState.AVAILABLE,
                                "Model available (ML Kit Latin, on-device)."
                            )
                        )
                    }
                }
                .addOnFailureListener { e ->
                    finish(
                        McpOcr.ModelStatus(
                            McpOcr.ModelState.ERROR,
                            "Model download did not finish. Play services " +
                                "could not be reached in this space/device. " +
                                "Check internet, retry, or use OCR in the " +
                                "main Sky app (outside a virtual space)."
                        )
                    )
                }
        } catch (t: Throwable) {
            onResult(
                McpOcr.ModelStatus(
                    McpOcr.ModelState.ERROR,
                    "OCR model is not available in this space/device yet: " +
                        "Play services could not be reached here. Try Download " +
                        "again with internet, or use OCR in the main Sky app " +
                        "(outside a virtual space)."
                )
            )
        }
    }
}
