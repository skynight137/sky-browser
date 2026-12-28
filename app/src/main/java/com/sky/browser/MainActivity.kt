package com.sky.browser

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sky.browser.browser.BrowserViewModel
import com.sky.browser.media.MediaSessionManager
import com.sky.browser.ui.BrowserScreen
import com.sky.browser.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {

    private val viewModel: BrowserViewModel by viewModels()
    private var notificationPermissionRequested = false

    // MCP voice_search: system speech recognizer UI; transcript (or an
    // error string) returns through McpRegistry.voiceCallback.
    private val voiceSearchLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = com.sky.browser.mcp.McpRegistry.voiceCallback
        com.sky.browser.mcp.McpRegistry.voiceCallback = null
        val transcript = result.data
            ?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()?.trim()
        if (result.resultCode == RESULT_OK && !transcript.isNullOrBlank()) {
            callback?.invoke(transcript, null)
        } else {
            callback?.invoke(null, "cancelled or no speech recognized")
        }
    }

    fun launchVoiceSearch(language: String?, prompt: String?): Boolean {
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH
            )
            if (!language.isNullOrBlank()) {
                putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, language)
            }
            putExtra(
                android.speech.RecognizerIntent.EXTRA_PROMPT,
                prompt?.takeIf { it.isNotBlank() } ?: "Speak to search"
            )
            putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        return runCatching { voiceSearchLauncher.launch(intent); true }.getOrDefault(false)
    }

    // MCP qr_scan camera source: system camera app captures one photo
    // (full-res via FileProvider cache file); bitmap returns through
    // McpRegistry.qrCallback for ZXing decode in the tool.
    private var qrCaptureFile: java.io.File? = null

    private val qrCameraLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = com.sky.browser.mcp.McpRegistry.qrCallback
        com.sky.browser.mcp.McpRegistry.qrCallback = null
        val file = qrCaptureFile
        qrCaptureFile = null
        val bitmap = if (result.resultCode == RESULT_OK) {
            file?.takeIf { it.exists() && it.length() > 0 }?.let {
                android.graphics.BitmapFactory.decodeFile(it.absolutePath)
            } ?: @Suppress("DEPRECATION")
            (result.data?.extras?.get("data") as? android.graphics.Bitmap)
        } else null
        runCatching { file?.delete() }
        if (bitmap != null) callback?.invoke(bitmap, null)
        else callback?.invoke(null, "cancelled or no photo captured")
    }

    fun launchQrCamera(): Boolean {
        val dir = java.io.File(cacheDir, "updates").apply { mkdirs() }
        val file = java.io.File(dir, "sky-qr-capture.jpg")
        qrCaptureFile = file
        val uri = androidx.core.content.FileProvider.getUriForFile(
            this, "$packageName.fileprovider", file
        )
        val intent = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
            addFlags(
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        return runCatching { qrCameraLauncher.launch(intent); true }.getOrDefault(false)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // No action needed; notification is posted only when media actively begins playing
    }

    // Web permission (camera/mic/location) runtime requests, serialized:
    // one system dialog at a time, queued callbacks each receive the set
    // of Android permissions granted for their request.
    private data class PendingWebPermission(
        val permissions: List<String>,
        val onResult: (Set<String>) -> Unit
    )

    private val pendingWebPermissions = ArrayDeque<PendingWebPermission>()
    private var webPermissionInFlight: PendingWebPermission? = null

    private val webPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val finished = webPermissionInFlight
        webPermissionInFlight = null
        if (finished != null) {
            val granted = finished.permissions.filter { permission ->
                result[permission] == true ||
                    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
            }.toSet()
            finished.onResult(granted)
        }
        launchNextWebPermission()
    }

    /**
     * Ensure the app holds [permissions], asking the user when missing.
     * [onResult] receives the subset actually granted. Already-granted
     * permissions return immediately without a dialog.
     */
    fun requestWebPermissions(permissions: List<String>, onResult: (Set<String>) -> Unit) {
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            onResult(permissions.toSet())
            return
        }
        pendingWebPermissions.addLast(PendingWebPermission(permissions, onResult))
        launchNextWebPermission()
    }

    private fun launchNextWebPermission() {
        if (webPermissionInFlight != null) return
        val next = pendingWebPermissions.removeFirstOrNull() ?: return
        val missing = next.permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            next.onResult(next.permissions.toSet())
            launchNextWebPermission()
            return
        }
        webPermissionInFlight = next
        webPermissionLauncher.launch(missing.toTypedArray())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.sky.browser.mcp.McpRegistry.registerViewModel(viewModel)
        com.sky.browser.mcp.McpRegistry.registerActivity(this)
        com.sky.browser.mcp.McpService.sync(this)
        com.sky.browser.foreground.KeepRunForegroundService.sync(this)
        com.sky.browser.update.UpdateManager.init(this)
        com.sky.browser.update.UpdateManager.autoUpdateOnLaunch(this)
        enableEdgeToEdge()
        enableHighRefreshRate()

        handleIntent(intent)

        setContent {
            val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
            val useMaterialYou by viewModel.useMaterialYou.collectAsStateWithLifecycle()
            val isPrivateMode by viewModel.isPrivateMode.collectAsStateWithLifecycle()
            val playbackState by MediaSessionManager.playbackState.collectAsStateWithLifecycle()

            LaunchedEffect(playbackState) {
                if (playbackState == com.sky.browser.media.BrowserPlaybackState.PLAYING ||
                    playbackState == com.sky.browser.media.BrowserPlaybackState.BUFFERING
                ) {
                    requestNotificationPermissionIfNeeded()
                }
            }

            MyApplicationTheme(
                themeMode = themeMode,
                useMaterialYou = useMaterialYou,
                isPrivateMode = isPrivateMode
            ) {
                BrowserScreen(
                    viewModel = viewModel,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !notificationPermissionRequested &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionRequested = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun enableHighRefreshRate() {
        if (com.sky.browser.browser.DeviceUtils.isEmulator) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val currentDisplay = display
                val maxRefresh = currentDisplay?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 0f
                if (maxRefresh > 60f) {
                    val params = window.attributes
                    params.preferredRefreshRate = maxRefresh
                    window.attributes = params
                }
            } else {
                @Suppress("DEPRECATION")
                val currentDisplay = windowManager.defaultDisplay
                val maxRefresh = currentDisplay?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 0f
                if (maxRefresh > 60f) {
                    val params = window.attributes
                    params.preferredRefreshRate = maxRefresh
                    window.attributes = params
                }
            }
        } catch (e: Throwable) {
            // Safe fallback if display mode adjustment is restricted by system
        }
    }

    override fun onResume() {
        super.onResume()
        com.sky.browser.mcp.McpRegistry.setActivityResumed(true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        com.sky.browser.mcp.McpRegistry.setWindowFocused(hasFocus)
    }

    override fun onPause() {
        com.sky.browser.mcp.McpRegistry.setActivityResumed(false)
        // Capture the page frame while the window/compositor is still
        // alive; after backgrounding Chromium pauses it and offscreen
        // draws come back blank on real devices.
        com.sky.browser.foreground.KeepRunForegroundService.poke(this)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val action = intent?.action
        val data = intent?.dataString
        when (action) {
            Intent.ACTION_VIEW -> if (!data.isNullOrBlank()) {
                viewModel.openExternalUrl(data)
                intent.data = null
            }
            Intent.ACTION_SEND -> {
                val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                if (!shared.isNullOrBlank()) {
                    // Shared text often wraps the link in prose; prefer the first URL.
                    val url = Regex("https?://\\S+").find(shared)?.value?.trimEnd('.', ',', ')', ']')
                    viewModel.openExternalUrl(url ?: shared)
                    intent.removeExtra(Intent.EXTRA_TEXT)
                }
            }
            Intent.ACTION_WEB_SEARCH -> {
                val query = intent.getStringExtra(android.app.SearchManager.QUERY)?.trim()
                if (!query.isNullOrBlank()) {
                    viewModel.openExternalUrl(query)
                    intent.removeExtra(android.app.SearchManager.QUERY)
                }
            }
        }

        // Tapping the media notification / lock screen player should land on the tab that is
        // playing, not on whatever tab happened to be active last.
        val mediaTabId = intent?.getStringExtra(com.sky.browser.media.MediaPlaybackService.EXTRA_MEDIA_TAB_ID)
        if (!mediaTabId.isNullOrBlank()) {
            intent.removeExtra(com.sky.browser.media.MediaPlaybackService.EXTRA_MEDIA_TAB_ID)
            viewModel.openMediaTab(mediaTabId)
        }

        // Tapping an update notification downloads the pending build
        // and opens the system install prompt (manual path; Auto
        // Update installs by itself when it can).
        if (intent?.getBooleanExtra(
                com.sky.browser.update.UpdateManager.EXTRA_UPDATE_ACTION, false
            ) == true
        ) {
            intent.removeExtra(com.sky.browser.update.UpdateManager.EXTRA_UPDATE_ACTION)
            com.sky.browser.update.UpdateManager.downloadAndInstall(this)
        }
    }
}
