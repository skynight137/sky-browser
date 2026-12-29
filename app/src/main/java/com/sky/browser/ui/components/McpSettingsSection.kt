package com.sky.browser.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sky.browser.data.model.BrowserProfile
import com.sky.browser.mcp.McpOcr
import com.sky.browser.mcp.McpRegistry
import com.sky.browser.mcp.McpService
import com.sky.browser.mcp.McpSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Settings > MCP server, split across several LazyColumn items.
 *
 * Previously the whole section (intro + token + opt-ins + profile scope +
 * MCP log) was ONE giant LazyColumn item. LazyColumn prefetches the next
 * item while the previous section is on screen, so composing/measuring that
 * multi-screen-tall card happened on the scroll path; worse, the MCP log
 * lived inside the same item, so every MCP request invalidated the whole
 * card's measure. Now each block is its own item and the log block is
 * fixed-height with a 10-line cap, so a request only remeasures that block.
 *
 * State is collected once in [rememberMcpSettingsHolder] (log stripped,
 * so per-request log emissions never recompose Settings); each item reads
 * only the snapshot state it renders.
 */
class McpSettingsHolder internal constructor(
    val context: Context,
    val state: State<McpSettings.State>,
    val profiles: State<List<BrowserProfile>>
) {
    var token by mutableStateOf<String?>(null)
    var showQr by mutableStateOf(false)
    var endpoint by mutableStateOf("http://<device-ip>:8931/mcp")
    var requestNotificationPermission: () -> Unit = {}

    /** Single toggle path for the MCP section. */
    fun setMcpEnabled(enabled: Boolean) {
        McpSettings.setEnabled(enabled)
        if (enabled) {
            requestNotificationPermission()
            McpService.start(context)
        } else {
            McpService.stop(context)
        }
    }

    fun copy(label: String, value: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
    }
}

@Composable
fun rememberMcpSettingsHolder(): McpSettingsHolder {
    val context = LocalContext.current
    LaunchedEffect(Unit) { McpSettings.init(context) }
    val state = remember {
        McpSettings.state.map { it.copy(log = emptyList()) }.distinctUntilChanged()
    }.collectAsState(initial = McpSettings.State())
    val profilesFlow = remember { McpRegistry.viewModel()?.profiles }
    val profiles: State<List<BrowserProfile>> =
        profilesFlow?.collectAsState(initial = emptyList())
            ?: remember { mutableStateOf(emptyList()) }
    val holder = remember(context, state, profiles) {
        McpSettingsHolder(context, state, profiles)
    }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    holder.requestNotificationPermission = {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val enabled = state.value.enabled
    val running = state.value.running
    LaunchedEffect(enabled, running, state.value.port) {
        holder.endpoint = withContext(Dispatchers.IO) { McpSettings.endpointDisplay() }
    }
    LaunchedEffect(enabled) {
        if (enabled && holder.token == null) {
            holder.token = withContext(Dispatchers.IO) { McpSettings.token() }
        }
    }
    return holder
}

/** Emits the MCP blocks as separate LazyColumn items. [enabled] is read by the caller so item count tracks the toggle. */
fun LazyListScope.mcpSettingsItems(holder: McpSettingsHolder, enabled: Boolean) {
    item(key = "mcp_intro") { McpIntroCard(holder) }
    if (enabled) {
        item(key = "mcp_token") { McpTokenCard(holder) }
        item(key = "mcp_optins") { McpOptInsCard(holder) }
        item(key = "mcp_ocr") { McpOcrCard() }
        item(key = "mcp_log") { McpLogCard() }
        // Profile scope last: with many profiles its list is long and
        // must not bury OCR and the main controls above it (Xi, v92).
        item(key = "mcp_scope") { McpScopeCard(holder) }
    }
}

@Composable
private fun McpCard(title: String, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            title,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.9.sp,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
        )
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.85f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) { content() }
        }
    }
}

@Composable
private fun McpIntroCard(holder: McpSettingsHolder) {
    val state = holder.state.value
    McpCard("MCP SERVER") {
        Text(
            "Let an MCP client drive this browser over LAN/Tailscale. " +
                "Off by default; every request needs the pairing token.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "Threat model: token holder = session holder. Anyone with the token can read pages and " +
                "drive tabs in scoped profiles; with the opt-ins below they can also run JavaScript and " +
                "read/write cookies (login sessions). Never port-forward this to the public internet.",
            fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.error
        )
        ToggleRow(
            title = "MCP server",
            subtitle = if (state.running) "Running at ${holder.endpoint}"
            else "Stopped — no listener. Port ${McpSettings.port()}${McpSettings.PATH}",
            checked = state.enabled,
            onChange = { holder.setMcpEnabled(it) }
        )
        Spacer(Modifier.height(8.dp))
        Text("Port", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "Default ${McpSettings.DEFAULT_PORT}. Range " +
                "${McpSettings.MIN_PORT}–${McpSettings.MAX_PORT}. " +
                "Applying restarts the server on the new port.",
            fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        var portText by remember(state.port) { mutableStateOf(state.port.toString()) }
        var portError by remember { mutableStateOf<String?>(null) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter { c -> c.isDigit() }.take(5) },
                singleLine = true,
                isError = portError != null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(140.dp)
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                val parsed = McpSettings.validPort(portText)
                if (parsed == null) {
                    portError = "Port must be ${McpSettings.MIN_PORT}–${McpSettings.MAX_PORT}"
                } else {
                    portError = null
                    if (parsed != state.port && McpSettings.setPort(parsed)) {
                        if (state.enabled) McpService.restart(holder.context)
                        Toast.makeText(
                            holder.context,
                            "MCP port set to $parsed" +
                                if (state.enabled) " — server restarting" else "",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }) { Text("Apply port") }
        }
        portError?.let {
            Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error)
        }
    }
}


@Composable
private fun McpOcrCard() {
    val context = LocalContext.current
    var status by remember {
        mutableStateOf<McpOcr.ModelStatus?>(null)
    }
    var progress by remember { mutableStateOf<String?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var lastAttempt by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        McpOcr.modelStatus(context) { status = it }
        // Belt and braces (Xi, VSekat): never sit on "Checking…"
        // forever if the status callback never arrives.
        kotlinx.coroutines.delay(10_000)
        if (status == null) {
            status = McpOcr.ModelStatus(
                McpOcr.ModelState.ERROR,
                "OCR unavailable: Play services could not be reached " +
                    "in this space/device (status check timed out). " +
                    "Use OCR in the main Sky app (outside a virtual space)."
            )
        }
    }
    McpCard("OCR MODEL") {
        Text(
            "ocr_screenshot reads text from captures on-device (ML Kit Latin). " +
                "The model is delivered by Play services, downloaded once; " +
                "without it the tool reports unavailable.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        Text(
            when {
                downloading -> progress ?: "Downloading model…"
                status == null -> "Checking OCR model…"
                lastAttempt != null -> lastAttempt!!
                else -> status!!.detail
            },
            fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            color = when {
                downloading -> MaterialTheme.colorScheme.primary
                status?.state == McpOcr.ModelState.AVAILABLE ->
                    MaterialTheme.colorScheme.primary
                status?.state == McpOcr.ModelState.ERROR ->
                    MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurface
            }
        )
        if (status?.state != McpOcr.ModelState.AVAILABLE &&
            status?.state != McpOcr.ModelState.UNAVAILABLE_BUILD
        ) {
            Spacer(Modifier.height(8.dp))
            Button(
                enabled = !downloading,
                onClick = {
                    downloading = true
                    lastAttempt = null
                    progress = "Requesting model from Play services…"
                    McpOcr.downloadModel(
                        context,
                        onProgress = { progress = it },
                        onResult = { result ->
                            downloading = false
                            progress = null
                            status = result
                            // Instant failure must still look like a response
                            // (Xi: button seemed dead when error text was
                            // identical to the pre-click status).
                            lastAttempt = if (
                                result.state == McpOcr.ModelState.AVAILABLE
                            ) {
                                result.detail
                            } else {
                                "Download attempt finished: " + result.detail
                            }
                        }
                    )
                }
            ) { Text(if (downloading) "Downloading…" else "Download OCR model") }
        }
    }
}

@Composable
private fun McpTokenCard(holder: McpSettingsHolder) {
    val currentToken = holder.token ?: "…"
    McpCard("MCP PAIRING") {
        Text("Endpoint", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Text(holder.endpoint, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(6.dp))
        Text("Pairing token", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        // Xi: the key is never shown in Settings, not even masked.
        // Copy / QR pairing are the only ways it leaves the app.
        Text(
            "Hidden — use Copy token or QR pairing.",
            fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(6.dp))
        Row {
            Button(onClick = { holder.copy("MCP token", currentToken) }) { Text("Copy token") }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                holder.copy("MCP config", McpSettings.clientConfigSnippet().replace("<TOKEN>", currentToken))
            }) { Text("Copy client config") }
        }
        Spacer(Modifier.height(6.dp))
        Row {
            OutlinedButton(onClick = { holder.showQr = !holder.showQr }) {
                Text(if (holder.showQr) "Hide QR" else "Show QR")
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                holder.token = McpSettings.regenerateToken()
                Toast.makeText(holder.context, "Token regenerated — old token is dead", Toast.LENGTH_SHORT).show()
            }) { Text("Regenerate token") }
        }
        if (holder.showQr) {
            val qrText = remember(currentToken, holder.endpoint) { "${holder.endpoint}#token=$currentToken" }
            val bitmap = remember(qrText) { QrCodeGenerator.generateBitmap(qrText, 512) }
            if (bitmap != null) {
                Spacer(Modifier.height(8.dp))
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "MCP pairing QR (endpoint + token)",
                    modifier = Modifier.size(180.dp)
                )
                Text(
                    "QR contains endpoint + token. Anyone who scans it controls this browser.",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun McpOptInsCard(holder: McpSettingsHolder) {
    val state = holder.state.value
    McpCard("MCP DANGEROUS TOOLS") {
        ToggleRow(
            title = "Allow evaluate_js",
            subtitle = "Arbitrary JavaScript in scoped tabs.",
            checked = state.allowEvaluateJs,
            onChange = { McpSettings.setAllowEvaluateJs(it) }
        )
        ToggleRow(
            title = "Allow cookie tools",
            subtitle = "get_cookies / set_cookies incl. HttpOnly values, per scoped profile.",
            checked = state.allowCookies,
            onChange = { McpSettings.setAllowCookies(it) }
        )
        ToggleRow(
            title = "Allow private tabs",
            subtitle = "Off = private tabs and the private profile are invisible to MCP.",
            checked = state.allowPrivateTabs,
            onChange = { McpSettings.setAllowPrivateTabs(it) }
        )
    }
}

@Composable
private fun McpScopeCard(holder: McpSettingsHolder) {
    val state = holder.state.value
    val profiles = holder.profiles.value
    var query by remember { mutableStateOf("") }
    val allIds = profiles.map { it.id }.toSet()
    val selected = state.allowedProfileIds ?: allIds
    val currentProfileIdFlow = remember { McpRegistry.viewModel()?.currentProfileId }
    val currentProfileId by (currentProfileIdFlow?.collectAsState()
        ?: remember { mutableStateOf<String?>(null) })
    fun applySelection(next: Set<String>) {
        McpSettings.setAllowedProfileIds(
            if (next.containsAll(allIds)) null else next
        )
    }
    // Filter ONLY by visible name/group: matching the opaque profile id
    // made almost every profile "match" a short query (hex ids), so search
    // looked like mere reordering instead of filtering (Xi v82).
    val needle = query.trim()
    val visible = profiles
        .filter {
            needle.isEmpty() ||
                if (needle.all { c -> c.isDigit() }) {
                    it.displayName.trim() == needle ||
                        it.displayName.trim().startsWith(needle)
                } else {
                    it.displayName.contains(needle, ignoreCase = true) ||
                        it.groupName.contains(needle, ignoreCase = true)
                }
        }
        .sortedWith(
            compareByDescending<BrowserProfile> { it.pinned }
                .thenBy { it.displayName.lowercase() }
        )
    McpCard("MCP PROFILE SCOPE") {
        Text(
            "Unchecked profiles are invisible to MCP. Device-auth locked profiles stay locked.",
            fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search profiles…", fontSize = 13.sp) },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "${selected.intersect(allIds).size} of ${profiles.size} profiles in scope" +
                if (needle.isNotEmpty()) " · showing ${visible.size}" else "",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(modifier = Modifier.fillMaxWidth()) {
            androidx.compose.material3.TextButton(
                onClick = { applySelection(allIds) }
            ) { Text("Select all", fontSize = 12.sp) }
            androidx.compose.material3.TextButton(
                onClick = { applySelection(emptySet()) }
            ) { Text("None", fontSize = 12.sp) }
            androidx.compose.material3.TextButton(
                onClick = { applySelection(allIds - selected) }
            ) { Text("Invert", fontSize = 12.sp) }
            androidx.compose.material3.TextButton(
                enabled = currentProfileId != null,
                onClick = {
                    currentProfileId?.let { applySelection(setOf(it)) }
                }
            ) { Text("Only active", fontSize = 12.sp) }
        }
        if (visible.isEmpty()) {
            Text(
                "No profiles match the search.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        visible.forEach { profile ->
            val inScope = if (profile.id == "private_session") state.allowPrivateTabs
            else (state.allowedProfileIds?.contains(profile.id) ?: true)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Checkbox(
                    checked = inScope,
                    onCheckedChange = { checked ->
                        val next = if (checked) selected + profile.id
                        else selected - profile.id
                        applySelection(next)
                    }
                )
                Text(
                    buildString {
                        if (profile.pinned) append("📌 ")
                        append(profile.displayName)
                        if (profile.groupName.isNotBlank()) {
                            append(" · ${profile.groupName}")
                        }
                        if (profile.id == currentProfileId) append(" (active)")
                        append(" (${profile.id})")
                    },
                    fontSize = 13.sp
                )
            }
        }
    }
}

/**
 * MCP log is NOT rendered in Settings (Xi: export file only, cheaper).
 * This card only offers SAF export + clear; no log flow is collected
 * here, so MCP requests never recompose or remeasure Settings.
 */
@Composable
private fun McpLogCard() {
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(McpSettings.logExportText().toByteArray(Charsets.UTF_8))
                        } ?: error("no output stream")
                    }.isSuccess
                }
                Toast.makeText(
                    context,
                    if (ok) "MCP log exported" else "MCP log export failed",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
    McpCard("MCP LOG") {
        Text(
            "Minimal tool-call records (tool, result, duration, domain, title, "
                + "failure reason) stored on device only, also included in "
                + "diagnostics export. No URLs, scripts, or cookies.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        Row {
            Button(onClick = { exportLauncher.launch("sky-mcp-log.txt") }) {
                Text("Export MCP log")
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                McpSettings.clearLog()
                Toast.makeText(context, "MCP log cleared", Toast.LENGTH_SHORT).show()
            }) { Text("Clear") }
        }
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
