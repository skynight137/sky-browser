package com.sky.browser.ui.components

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sky.browser.browser.FingerprintPreset
import kotlinx.coroutines.launch
import com.sky.browser.data.model.BrowserProfile
import com.sky.browser.privacy.ProfileProxyManager
import com.sky.browser.privacy.WebViewProfileManager
import androidx.core.graphics.toColorInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ProfileManagerDialog(
    profiles: List<BrowserProfile>,
    currentProfileId: String,
    onSelectProfile: (String) -> Unit,
    onCreateProfile: (displayName: String, iconName: String, colorHex: String, fingerprintPreset: String) -> Unit,
    onUpdateProfile: (BrowserProfile) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onClearProfileData: (String) -> Unit = {},
    /**
     * Gate for opening the editor: the caller runs device auth first for a
     * locked profile and only then invokes the supplied open action.
     */
    onRequestEditProfile: (BrowserProfile, () -> Unit) -> Unit = { _, open -> open() },
    /** Password-encrypted bundle export incl. cookies; result bytes or error. */
    onExportProfileBundle: (String, CharArray, (ByteArray?, String?) -> Unit) -> Unit =
        { _, _, result -> result(null, "Export unavailable") },
    /** Peek importable profiles (single bundle or archive): index+name list. */
    onPeekImport: (ByteArray, CharArray, (List<Pair<Int, String>>?, String?) -> Unit) -> Unit =
        { _, _, result -> result(null, "Import unavailable") },
    /** Import selected entries; overwrite same-name when true. Result message. */
    onImportArchive: (ByteArray, CharArray, Set<Int>, Boolean, (String?, String?) -> Unit) -> Unit =
        { _, _, _, _, result -> result(null, "Import unavailable") },
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    tabCounts: Map<String, Int> = emptyMap(),
    onBulkExportProfiles: ((List<BrowserProfile>, CharArray, (ByteArray?, Int, String?) -> Unit) -> Unit)? = null,
    onBulkDeleteProfiles: ((List<BrowserProfile>, (String?, String?) -> Unit) -> Unit)? = null
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    var profileQuery by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf("last_used") }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    fun toggleSelected(id: String) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }
    val visibleProfiles = remember(profiles, profileQuery, sortMode, tabCounts) {
        val q = profileQuery.trim()
        // Numeric query (Xi: profiles named 1,2,3): exact/prefix on the
        // visible name only. Never match the opaque hex id, which made
        // "1" match almost every profile and look unfiltered.
        val filtered = if (q.isBlank()) profiles else profiles.filter {
            if (q.all { c -> c.isDigit() }) {
                it.displayName.trim() == q ||
                    it.displayName.trim().startsWith(q)
            } else {
                it.displayName.contains(q, ignoreCase = true) ||
                    it.groupName.contains(q, ignoreCase = true)
            }
        }
        val sorted = when (sortMode) {
            "name" -> filtered.sortedBy { it.displayName.lowercase() }
            "tabs" -> filtered.sortedByDescending { tabCounts[it.id] ?: 0 }
            else -> filtered.sortedByDescending {
                maxOf(it.lastUsedAt, it.createdAt)
            }
        }
        // Pinned first, then group/folder, keeping the chosen sort inside.
        sorted.sortedWith(
            compareByDescending<BrowserProfile> { it.pinned }
                .thenBy { it.groupName.lowercase().ifBlank { "￿" } }
        )
    }
    var profileToEditFingerprint by remember { mutableStateOf<BrowserProfile?>(null) }
    var profileToDelete by remember { mutableStateOf<BrowserProfile?>(null) }
    var profileToExport by remember { mutableStateOf<BrowserProfile?>(null) }
    var bulkExportSelection by remember { mutableStateOf<List<BrowserProfile>?>(null) }
    var bulkDeleteSelection by remember { mutableStateOf<List<BrowserProfile>?>(null) }
    var pendingImportBytes by remember { mutableStateOf<ByteArray?>(null) }
    var bundleBusy by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val ioScope = rememberCoroutineScope()
    var pendingExportBytes by remember { mutableStateOf<ByteArray?>(null) }
    var pendingExportLabel by remember { mutableStateOf<String?>(null) }
    val bundleExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val bytes = pendingExportBytes
        pendingExportBytes = null
        if (uri != null && bytes != null) {
            ioScope.launch {
                val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        // "wt" truncates the SAF-created empty file and
                        // fd.sync() flushes, so providers update the
                        // recorded size (picker showed 0 byte before).
                        val pfd = context.contentResolver.openFileDescriptor(uri, "wt")
                            ?: throw IllegalStateException("Could not open export file")
                        pfd.use { fd ->
                            java.io.FileOutputStream(fd.fileDescriptor).use { out ->
                                out.write(bytes)
                                out.flush()
                                fd.fileDescriptor.sync()
                            }
                        }
                    }
                }
                Toast.makeText(
                    context,
                    result.fold(
                        {
                            (pendingExportLabel
                                ?: "Profile bundle exported (cookies included, password-encrypted)") +
                                " — ${bytes.size} bytes"
                        },
                        { "Export failed: ${it.message}" }
                    ),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
    // Share sheet is the primary export path (Xi): no dependence on the
    // Downloads documents provider, which is absent inside virtual
    // spaces (VSekat: "No content provider ...downloads.documents").
    fun shareExport(bytes: ByteArray, filename: String) {
        ioScope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val dir = java.io.File(context.cacheDir, "exports").apply { mkdirs() }
                    val file = java.io.File(dir, filename)
                    file.writeBytes(bytes)
                    androidx.core.content.FileProvider.getUriForFile(
                        context, "${context.packageName}.fileprovider", file
                    )
                }
            }
            result.onSuccess { uri ->
                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(
                    android.content.Intent.createChooser(intent, "Export profiles (${bytes.size} bytes)")
                )
            }.onFailure {
                Toast.makeText(context, "Export failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
    val bundleImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            ioScope.launch {
                val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        val stream = context.contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("Could not open bundle file")
                        stream.use { input ->
                            val buffer = ByteArray(64 * 1024)
                            val out = java.io.ByteArrayOutputStream()
                            var total = 0
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                total += read
                                if (total > 25 * 1024 * 1024) {
                                    throw IllegalArgumentException("Bundle too large (max 25 MB)")
                                }
                                out.write(buffer, 0, read)
                            }
                            out.toByteArray()
                        }
                    }
                }
                result.onSuccess { pendingImportBytes = it }
                    .onFailure {
                        Toast.makeText(context, "Import failed: ${it.message}", Toast.LENGTH_LONG).show()
                    }
            }
        }
    }
    val modalBottomSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isolationSupported = remember { WebViewProfileManager.isSupported() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = modalBottomSheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Browser Profiles & Identities",
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (isolationSupported) {
                            "Separate cookies, site storage, and device fingerprints"
                        } else {
                            "Separate history and bookmarks; WebView cookies are shared on this device"
                        },
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                FilledTonalButton(
                    onClick = { bundleImportLauncher.launch(arrayOf("*/*")) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("import_profile_bundle_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.FileDownload,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Import", fontSize = 13.sp)
                }
                Spacer(modifier = Modifier.width(8.dp))
                FilledTonalButton(
                    onClick = { showCreateDialog = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("add_profile_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("New", fontSize = 13.sp)
                }
            }

            if (!isolationSupported) {
                Spacer(modifier = Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "This WebView version does not support isolated profiles. " +
                            "Update Android System WebView to get separate cookies and site storage per profile.",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedTextField(
                value = profileQuery,
                onValueChange = { profileQuery = it },
                placeholder = { Text("Search profiles or groups…", fontSize = 13.sp) },
                leadingIcon = {
                    Icon(Icons.Default.Search, contentDescription = "Search profiles")
                },
                trailingIcon = if (profileQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { profileQuery = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear search")
                        }
                    }
                } else null,
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("profile_search_input")
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                listOf(
                    "last_used" to "Last used",
                    "name" to "Name",
                    "tabs" to "Tab count"
                ).forEach { (mode, label) ->
                    FilterChip(
                        selected = sortMode == mode,
                        onClick = { sortMode = mode },
                        label = { Text(label, fontSize = 12.sp) }
                    )
                }
            }
            BulkSelectionBar(
                selectedCount = selectedIds.size,
                onSelectAll = { selectedIds = visibleProfiles.map { it.id }.toSet() },
                onClear = { selectedIds = emptySet() },
                actions = listOfNotNull(
                    onBulkExportProfiles?.let { export ->
                        "Export" to {
                            bulkExportSelection =
                                profiles.filter { it.id in selectedIds }
                        }
                    },
                    onBulkDeleteProfiles?.let {
                        "Delete" to {
                            bulkDeleteSelection =
                                profiles.filter { p -> p.id in selectedIds }
                        }
                    },
                    "Pin" to {
                        profiles.filter { it.id in selectedIds }
                            .forEach { onUpdateProfile(it.copy(pinned = true)) }
                        selectedIds = emptySet()
                    },
                    "Unpin" to {
                        profiles.filter { it.id in selectedIds }
                            .forEach { onUpdateProfile(it.copy(pinned = false)) }
                        selectedIds = emptySet()
                    }
                )
            )
            Spacer(modifier = Modifier.height(8.dp))

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(visibleProfiles, key = { it.id }) { profile ->
                    val groupLabel = profile.groupName.trim()
                    val showGroupHeader = groupLabel.isNotBlank() &&
                        visibleProfiles.getOrNull(
                            visibleProfiles.indexOf(profile) - 1
                        )?.groupName?.trim() != groupLabel
                    if (showGroupHeader) {
                        Text(
                            text = groupLabel.uppercase(),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                        )
                    }
                    val isCurrent = profile.id == currentProfileId
                    val pColor = try {
                        Color(profile.colorHex.toColorInt())
                    } catch (e: Exception) {
                        MaterialTheme.colorScheme.primary
                    }
                    val preset = try {
                        FingerprintPreset.valueOf(profile.fingerprintPreset)
                    } catch (e: Exception) {
                        FingerprintPreset.DEFAULT
                    }

                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isCurrent) pColor.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                        border = androidx.compose.foundation.BorderStroke(
                            if (isCurrent) 1.5.dp else 1.dp,
                            if (isCurrent) pColor else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .combinedClickable(
                                onClick = {
                                    if (selectedIds.isNotEmpty()) {
                                        toggleSelected(profile.id)
                                    } else {
                                        onSelectProfile(profile.id)
                                    }
                                },
                                onLongClick = { toggleSelected(profile.id) }
                            )
                            .testTag("profile_item_${profile.id}")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (selectedIds.isNotEmpty()) {
                                    BulkSelectionMark(selected = profile.id in selectedIds)
                                    Spacer(modifier = Modifier.width(8.dp))
                                }
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(pColor.copy(alpha = 0.2f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = getProfileIcon(profile.iconName),
                                        contentDescription = null,
                                        tint = pColor,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }

                                Spacer(modifier = Modifier.width(12.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = formatProfileName(profile.displayName),
                                            fontSize = if (profile.displayName.length > 20) 13.5.sp else 15.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (profile.requireDeviceAuth) {
                                            Spacer(modifier = Modifier.width(5.dp))
                                            Icon(
                                                imageVector = Icons.Default.Lock,
                                                contentDescription = "Protected by Device Lock",
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(13.dp)
                                            )
                                        }
                                        if (isCurrent) {
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = pColor.copy(alpha = 0.2f)
                                            ) {
                                                Text(
                                                    text = "ACTIVE",
                                                    fontSize = 9.5.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = pColor,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = buildString {
                                            append(preset.displayName)
                                            if (profile.proxyUrl.isNotBlank()) append(" · Proxy")
                                            if (profile.webRtcProtectionEnabled) append(" · WebRTC Shield")
                                            if (!profile.adBlockEnabled) append(" · Ad block off")
                                        },
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = buildString {
                                            append("${tabCounts[profile.id] ?: 0} tabs")
                                            if (profile.groupName.isNotBlank()) {
                                                append(" · ${profile.groupName}")
                                            }
                                            append(
                                                if (profile.lastUsedAt > 0) {
                                                    " · last active " +
                                                        java.text.SimpleDateFormat(
                                                            "MMM d, h:mm a",
                                                            androidx.compose.ui.platform.LocalConfiguration
                                                                .current.locales[0]
                                                        ).format(
                                                            java.util.Date(profile.lastUsedAt)
                                                        )
                                                } else {
                                                    " · never used"
                                                }
                                            )
                                        },
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                IconButton(
                                    onClick = {
                                        onUpdateProfile(
                                            profile.copy(pinned = !profile.pinned)
                                        )
                                    },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = if (profile.pinned) {
                                            Icons.Filled.PushPin
                                        } else {
                                            Icons.Outlined.PushPin
                                        },
                                        contentDescription = if (profile.pinned) {
                                            "Unpin profile"
                                        } else {
                                            "Pin profile"
                                        },
                                        tint = if (profile.pinned) {
                                            pColor
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(18.dp)
                                    )
                                }

                                // Identity edit button
                                IconButton(
                                    onClick = {
                                        // Fresh snapshot at open time (the list
                                        // row may be stale) and auth-gated for
                                        // locked profiles.
                                        val fresh = profiles.firstOrNull { it.id == profile.id }
                                            ?: profile
                                        onRequestEditProfile(fresh) {
                                            profileToEditFingerprint = fresh
                                        }
                                    },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Fingerprint,
                                        contentDescription = "Edit profile, fingerprint, and privacy",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }

                IconButton(
                                    onClick = {
                                        val fresh = profiles.firstOrNull { it.id == profile.id }
                                            ?: profile
                                        onRequestEditProfile(fresh) {
                                            profileToExport = fresh
                                        }
                                    },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.FileUpload,
                                        contentDescription = "Export profile bundle with cookies",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                if (profile.id != "default_personal") {
                                    IconButton(
                                        onClick = { profileToDelete = profile },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Delete,
                                            contentDescription = "Delete Profile",
                                            tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Text(
                text = "Tap the fingerprint icon to edit the profile name, identity, privacy defaults, custom user-agent, or to clear its cookies.",
                fontSize = 10.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp)
            )

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    // Export bundle password dialog
    profileToExport?.let { profile ->
        var password by remember(profile.id) { mutableStateOf("") }
        var confirm by remember(profile.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { if (!bundleBusy) profileToExport = null },
            title = { Text("Export '${profile.displayName}' bundle?") },
            text = {
                Column {
                    Text(
                        "Creates a password-encrypted .skyprofile.zip with this " +
                            "profile's settings, bookmarks, history, tabs, shortcuts " +
                            "and cookies (login sessions). Anyone with the file and " +
                            "password can restore the sessions — keep both safe. " +
                            "Download records/files and the device-auth lock are not included.",
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = password, onValueChange = { password = it },
                        label = { Text("Bundle password (min 8 characters)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("bundle_export_password")
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = confirm, onValueChange = { confirm = it },
                        label = { Text("Confirm password") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("bundle_export_confirm")
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = !bundleBusy && password.length >= 8 && password == confirm,
                    onClick = {
                        bundleBusy = true
                        onExportProfileBundle(profile.id, password.toCharArray()) { bytes, error ->
                            bundleBusy = false
                            profileToExport = null
                            if (bytes != null) {
                                pendingExportBytes = bytes
                                val safeName = profile.displayName
                                    .replace(Regex("[^A-Za-z0-9_-]"), "_")
                                    .ifBlank { "profile" }
                                shareExport(bytes, "sky-$safeName.skyprofile.zip")
                            } else {
                                Toast.makeText(
                                    context, "Export failed: $error", Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                ) { Text(if (bundleBusy) "Exporting…" else "Export bundle") }
            },
            dismissButton = {
                TextButton(onClick = { profileToExport = null }, enabled = !bundleBusy) {
                    Text("Cancel")
                }
            }
        )
    }



    // Bulk delete confirm: count + names, guards explained.
    bulkDeleteSelection?.let { selection ->
        AlertDialog(
            onDismissRequest = { if (!bundleBusy) bulkDeleteSelection = null },
            title = { Text("Delete ${selection.size} profile(s)?") },
            text = {
                Text(
                    selection.joinToString(", ") { it.displayName } +
                        "\n\nAll data and cookies of these profiles are erased. " +
                        "Current, default, locked and the last remaining profile " +
                        "are skipped and reported.",
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(
                    enabled = !bundleBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    ),
                    onClick = {
                        val delete = onBulkDeleteProfiles
                        if (delete == null) {
                            bulkDeleteSelection = null
                        } else {
                            bundleBusy = true
                            delete(selection) { message, error ->
                                bundleBusy = false
                                bulkDeleteSelection = null
                                selectedIds = emptySet()
                                Toast.makeText(
                                    context,
                                    message ?: "Delete failed: $error",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                ) { Text(if (bundleBusy) "Deleting…" else "Delete") }
            },
            dismissButton = {
                TextButton(onClick = { bulkDeleteSelection = null }, enabled = !bundleBusy) {
                    Text("Cancel")
                }
            }
        )
    }

    // Bulk export: ONE encrypted archive incl. cookies (Xi), password once.
    bulkExportSelection?.let { selection ->
        var password by remember(selection.map { it.id }) { mutableStateOf("") }
        var confirm by remember(selection.map { it.id }) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { if (!bundleBusy) bulkExportSelection = null },
            title = { Text("Export ${selection.size} profile(s)?") },
            text = {
                Column {
                    Text(
                        "Creates ONE password-encrypted .skyprofiles.zip archive " +
                            "with every selected profile's settings, bookmarks, " +
                            "history, tabs, shortcuts and cookies (login sessions). " +
                            "Locked profiles are skipped and reported.",
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = password, onValueChange = { password = it },
                        label = { Text("Archive password (min 8 characters)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("bulk_export_password")
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = confirm, onValueChange = { confirm = it },
                        label = { Text("Confirm password") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("bulk_export_confirm")
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = !bundleBusy && password.length >= 8 && password == confirm,
                    onClick = {
                        val export = onBulkExportProfiles
                        if (export == null) {
                            bulkExportSelection = null
                        } else {
                            bundleBusy = true
                            export(selection, password.toCharArray()) { bytes, count, error ->
                                bundleBusy = false
                                bulkExportSelection = null
                                selectedIds = emptySet()
                                if (bytes != null) {
                                    pendingExportBytes = bytes
                                    pendingExportLabel =
                                        "Exported $count profile(s) incl. cookies"
                                    shareExport(
                                        bytes,
                                        "sky-profiles-$count.skyprofiles.zip"
                                    )
                                } else {
                                    Toast.makeText(
                                        context, "Export failed: $error",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }
                ) { Text(if (bundleBusy) "Exporting…" else "Export archive") }
            },
            dismissButton = {
                TextButton(onClick = { bulkExportSelection = null }, enabled = !bundleBusy) {
                    Text("Cancel")
                }
            }
        )
    }

    // Import bundle/archive: password, then pick profiles + overwrite/new.
    pendingImportBytes?.let { bytes ->
        var password by remember(bytes.size) { mutableStateOf("") }
        var entries by remember(bytes.size) {
            mutableStateOf<List<Pair<Int, String>>?>(null)
        }
        var chosen by remember(bytes.size) { mutableStateOf<Set<Int>>(emptySet()) }
        var overwrite by remember(bytes.size) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!bundleBusy) pendingImportBytes = null },
            title = { Text("Import profile bundle?") },
            text = {
                Column {
                    val list = entries
                    if (list == null) {
                        Text(
                            "File size: ${bytes.size} bytes (read from file).",
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            "Enter the bundle/archive password. Profiles import " +
                                "with their cookies; you then pick which ones and " +
                                "whether same-name profiles are overwritten.",
                            fontSize = 13.sp
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedTextField(
                            value = password, onValueChange = { password = it },
                            label = { Text("Bundle password") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                                .testTag("bundle_import_password")
                        )
                    } else {
                        Text(
                            "${list.size} profile(s) in file, cookies included. " +
                                "Imported profiles start unlocked.",
                            fontSize = 13.sp
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        list.forEach { (index, name) ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = index in chosen,
                                    onCheckedChange = {
                                        chosen = if (it) chosen + index else chosen - index
                                    }
                                )
                                Text(name, fontSize = 14.sp)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = overwrite, onCheckedChange = { overwrite = it })
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                "Overwrite same-name profile (else import as new)",
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (entries == null) {
                    Button(
                        enabled = !bundleBusy && password.isNotEmpty(),
                        onClick = {
                            bundleBusy = true
                            onPeekImport(bytes, password.toCharArray()) { list, error ->
                                bundleBusy = false
                                if (list != null) {
                                    entries = list
                                    chosen = list.map { it.first }.toSet()
                                } else {
                                    Toast.makeText(
                                        context, "Import failed: $error",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    ) { Text(if (bundleBusy) "Opening…" else "Open") }
                } else {
                    Button(
                        enabled = !bundleBusy && chosen.isNotEmpty(),
                        onClick = {
                            bundleBusy = true
                            onImportArchive(
                                bytes, password.toCharArray(), chosen, overwrite
                            ) { message, error ->
                                bundleBusy = false
                                pendingImportBytes = null
                                Toast.makeText(
                                    context,
                                    message ?: "Import failed: $error",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    ) { Text(if (bundleBusy) "Importing…" else "Import selected") }
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingImportBytes = null }, enabled = !bundleBusy) {
                    Text("Cancel")
                }
            }
        )
    }

    // Create Profile Dialog
    if (showCreateDialog) {
        CreateProfileDialog(
            onConfirm = { name, icon, color, preset ->
                onCreateProfile(name, icon, color, preset)
                showCreateDialog = false
            },
            onDismiss = { showCreateDialog = false }
        )
    }

    // Edit Profile Identity / Fingerprint Dialog. Keyed by profile id so
    // reopening (or switching the edited profile) always starts from a fresh
    // snapshot instead of remembered state from a previous edit.
    profileToEditFingerprint?.let { profile ->
        androidx.compose.runtime.key(profile.id) {
            EditProfileFingerprintDialog(
                profile = profile,
                onConfirm = { updated ->
                    onUpdateProfile(updated)
                    profileToEditFingerprint = null
                },
                onClearData = {
                    onClearProfileData(profile.id)
                },
                onDismiss = { profileToEditFingerprint = null }
            )
        }
    }

    // Delete Confirmation Dialog
    if (profileToDelete != null) {
        AlertDialog(
            onDismissRequest = { profileToDelete = null },
            title = { Text("Delete Profile?") },
            text = {
                Text(
                    if (isolationSupported) {
                        "Deleting '${profileToDelete?.displayName}' permanently erases its tabs, history, bookmarks, downloads, and its isolated cookies/site storage."
                    } else {
                        "Deleting '${profileToDelete?.displayName}' permanently erases its tabs, history, bookmarks, and downloads. This WebView version shares cookies between profiles."
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        profileToDelete?.let { onDeleteProfile(it.id) }
                        profileToDelete = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete Data & Profile")
                }
            },
            dismissButton = {
                TextButton(onClick = { profileToDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
fun EditProfileFingerprintDialog(
    profile: BrowserProfile,
    onConfirm: (BrowserProfile) -> Unit,
    onClearData: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var displayName by remember { mutableStateOf(profile.displayName) }
    var customUserAgent by remember { mutableStateOf(profile.customUserAgent) }
    var selectedPreset by remember {
        mutableStateOf(
            try {
                FingerprintPreset.valueOf(profile.fingerprintPreset)
            } catch (e: Exception) {
                FingerprintPreset.DEFAULT
            }
        )
    }
    var adBlockEnabled by remember { mutableStateOf(profile.adBlockEnabled) }
    var blockThirdPartyCookies by remember { mutableStateOf(profile.blockThirdPartyCookies) }
    var backgroundPlayEnabled by remember { mutableStateOf(profile.backgroundPlayEnabled) }
    var webRtcProtectionEnabled by remember { mutableStateOf(profile.webRtcProtectionEnabled) }
    var antiFingerprintingEnabled by remember { mutableStateOf(profile.antiFingerprintingEnabled) }
    var authCompatExceptionsEnabled by remember {
        mutableStateOf(profile.authCompatExceptionsEnabled)
    }
    var hardwareNoiseEnabled by remember { mutableStateOf(profile.hardwareNoiseEnabled) }
    var forceTextSelectionEnabled by remember {
        mutableStateOf(profile.forceTextSelectionEnabled)
    }
    var proxyUrl by remember { mutableStateOf(profile.proxyUrl) }
    var selectedIcon by remember { mutableStateOf(profile.iconName) }
    var selectedColor by remember { mutableStateOf(profile.colorHex) }
    var groupName by remember { mutableStateOf(profile.groupName) }
    var pinned by remember { mutableStateOf(profile.pinned) }
    var requireDeviceAuth by remember { mutableStateOf(profile.requireDeviceAuth) }
    var currentSeed by remember(profile.fingerprintSeed) { mutableStateOf(profile.fingerprintSeed) }
    var showClearConfirm by remember { mutableStateOf(false) }
    val isolationSupported = remember { WebViewProfileManager.isSupported() }
    val proxySupported = remember { ProfileProxyManager.isWebViewProxySupported() }
    val isDeviceSecure = remember {
        try {
            val km = context.getSystemService(android.content.Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            km?.isDeviceSecure == true
        } catch (_: Throwable) {
            false
        }
    }
    val isProxyValid = remember(proxyUrl) { ProfileProxyManager.isValidOrBlank(proxyUrl) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Person,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Edit Profile", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                OutlinedTextField(
                    value = displayName,
                    onValueChange = {
                        if (it.length <= 32) {
                            displayName = it.replace("\\s+".toRegex(), " ")
                        }
                    },
                    label = { Text("Profile Name") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(12.dp))

                Text("Icon & color", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(6.dp))
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(
                        listOf(
                            "person" to Icons.Default.Person,
                            "work" to Icons.Default.Work,
                            "school" to Icons.Default.School,
                            "science" to Icons.Default.Science,
                            "shopping" to Icons.Default.ShoppingCart,
                            "globe" to Icons.Default.Public,
                            "star" to Icons.Default.Star,
                            "code" to Icons.Default.Code
                        )
                    ) { (name, icon) ->
                        val isSelected = selectedIcon == name
                        Surface(
                            shape = CircleShape,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            modifier = Modifier
                                .size(36.dp)
                                .clickable { selectedIcon = name }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = name,
                                    tint = if (isSelected) {
                                        MaterialTheme.colorScheme.onPrimary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(
                        listOf(
                            "#3B82F6", "#10B981", "#8B5CF6", "#F59E0B",
                            "#EC4899", "#06B6D4", "#EF4444"
                        )
                    ) { hex ->
                        val isSelected = selectedColor.equals(hex, ignoreCase = true)
                        Surface(
                            shape = CircleShape,
                            color = try {
                                Color(hex.toColorInt())
                            } catch (e: Exception) {
                                MaterialTheme.colorScheme.primary
                            },
                            border = if (isSelected) {
                                BorderStroke(2.dp, MaterialTheme.colorScheme.onSurface)
                            } else {
                                null
                            },
                            modifier = Modifier
                                .size(32.dp)
                                .clickable { selectedColor = hex }
                        ) {}
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = groupName,
                    onValueChange = { if (it.length <= 40) groupName = it },
                    label = { Text("Group / folder (optional)") },
                    placeholder = { Text("e.g. Work, Testing, Banking") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Pin to top", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "Pinned profiles stay first in the profile manager and MCP scope",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = pinned, onCheckedChange = { pinned = it })
                }

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = customUserAgent,
                    onValueChange = {
                        // No CR/LF/control chars in a UA (header injection).
                        val cleaned = it.filter { ch -> !ch.isISOControl() }
                        if (cleaned.length <= 512) customUserAgent = cleaned
                    },
                    label = { Text("Custom User-Agent (optional)") },
                    placeholder = { Text("Leave empty to use the preset") },
                    minLines = 2,
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp),
                    supportingText = {
                        Text(
                            "Only change this if a site needs a specific identity. A blank value uses the fingerprint preset.",
                            fontSize = 10.5.sp
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(14.dp))

                Text("Privacy defaults", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "These apply to this profile's tabs and can also be changed from Settings.",
                    fontSize = 10.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Ad blocking", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "Block ads and trackers in this profile",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = adBlockEnabled,
                        onCheckedChange = { adBlockEnabled = it }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Block third-party cookies", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "Stop cross-site cookie tracking",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = blockThirdPartyCookies,
                        onCheckedChange = { blockThirdPartyCookies = it }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Background playback", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "Keep audio/video playing when this tab is hidden",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = backgroundPlayEnabled,
                        onCheckedChange = { backgroundPlayEnabled = it }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("WebRTC IP leak shield", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "Block STUN local/public IP discovery across WebRTC peer connections",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = webRtcProtectionEnabled,
                        onCheckedChange = { webRtcProtectionEnabled = it }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Anti-fingerprinting", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "Per-profile canvas/WebGL/audio identity. Off = fully native, " +
                                "for sites that block modified fingerprints",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = antiFingerprintingEnabled,
                        onCheckedChange = { antiFingerprintingEnabled = it }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Login compatibility exceptions",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "Clean native surface on GitHub, Google/Microsoft/Apple login " +
                                "and captcha hosts so signup is not flagged as a bot",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = authCompatExceptionsEnabled,
                        onCheckedChange = { authCompatExceptionsEnabled = it }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Hardware noise (experimental)",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "Seeded canvas/WebGL/audio perturbation for per-profile " +
                "hash isolation. Off by default: checkers flag noise " +
                "as masking and a spoofed GPU contradicts real limits",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = hardwareNoiseEnabled,
                        onCheckedChange = { hardwareNoiseEnabled = it }
                    )
                }


                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Force text selection", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "Allow selecting/copying text on sites that block it, " +
                                "in this profile. Per-site override in Privacy Shield",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = forceTextSelectionEnabled,
                        onCheckedChange = { forceTextSelectionEnabled = it }
                    )
                }

                if (profile.id != "default_personal") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Lock profile with Device PIN / Biometric", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text(
                                if (isDeviceSecure) {
                                    "Require Android screen lock credential before opening this profile"
                                } else {
                                    "Set a screen lock PIN/fingerprint in Android Settings to enable"
                                },
                                fontSize = 10.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = requireDeviceAuth,
                            enabled = isDeviceSecure || requireDeviceAuth,
                            onCheckedChange = { requireDeviceAuth = it }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                OutlinedTextField(
                    value = proxyUrl,
                    onValueChange = { if (it.length <= 256) proxyUrl = it },
                    label = { Text("Per-Profile Proxy (optional)") },
                    placeholder = { Text("socks5://127.0.0.1:9050 or http://host:8080") },
                    singleLine = true,
                    isError = !isProxyValid,
                    shape = RoundedCornerShape(12.dp),
                    supportingText = {
                        Text(
                            text = when {
                                !isProxyValid -> "Enter a valid proxy (e.g. socks5://127.0.0.1:9050 or http://10.0.0.2:8080)"
                                !proxySupported -> "Note: WebView proxy override is not supported by this system WebView version"
                                else -> "Routes this profile's traffic & DNS through SOCKS5 (e.g. Orbot/Tor) or HTTP proxy. Supports user:pass@host and [IPv6] hosts. Leave empty for direct connection."
                            },
                            fontSize = 10.5.sp
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                // Quick Tor/Orbot preset chip + Rotate Hardware Seed button
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AssistChip(
                        onClick = { proxyUrl = "socks5://127.0.0.1:9050" },
                        label = { Text("Orbot / Tor (9050)", fontSize = 11.sp) }
                    )
                    if (proxyUrl.isNotBlank()) {
                        AssistChip(
                            onClick = { proxyUrl = "" },
                            label = { Text("Direct", fontSize = 11.sp) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Isolated Hardware Seed",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Canvas/WebGL/Audio ID: #${java.lang.Long.toUnsignedString(currentSeed, 16).takeLast(8).uppercase()}",
                                fontSize = 10.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(
                            onClick = {
                                // Local only: the new seed is applied on Save
                                // and discarded on Cancel. Rotating in the
                                // ViewModel here too double-generated and made
                                // Cancel unable to cancel.
                                var next = java.security.SecureRandom().nextLong()
                                while (next == 0L) next = java.security.SecureRandom().nextLong()
                                currentSeed = next
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Rotate", fontSize = 11.5.sp)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text("Browser fingerprint & identity", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "Choose the device identity presented to websites for this profile.",
                    fontSize = 10.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))

                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    FingerprintPreset.selectable.forEach { preset ->
                        val isSelected = selectedPreset == preset
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                            border = BorderStroke(
                                if (isSelected) 1.5.dp else 1.dp,
                                if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { selectedPreset = preset }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = { selectedPreset = preset },
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = preset.displayName,
                                        fontSize = 13.sp,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = preset.description,
                                        fontSize = 10.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                if (onClearData != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    if (!isolationSupported) {
                        Text(
                            "Cookie isolation needs a newer Android System WebView. On this version, clearing cookies affects the shared WebView jar.",
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    TextButton(
                        onClick = { showClearConfirm = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Clear cookies & site data for this profile")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(
                        profile.copy(
                            displayName = displayName.trim().ifBlank { profile.displayName },
                            customUserAgent = com.sky.browser.browser.sanitizeUserAgent(customUserAgent),
                            fingerprintPreset = selectedPreset.name,
                            adBlockEnabled = adBlockEnabled,
                            blockThirdPartyCookies = blockThirdPartyCookies,
                            backgroundPlayEnabled = backgroundPlayEnabled,
                            fingerprintSeed = currentSeed,
                            webRtcProtectionEnabled = webRtcProtectionEnabled,
                            antiFingerprintingEnabled = antiFingerprintingEnabled,
                            authCompatExceptionsEnabled = authCompatExceptionsEnabled,
                            hardwareNoiseEnabled = hardwareNoiseEnabled,
                            forceTextSelectionEnabled = forceTextSelectionEnabled,
                            proxyUrl = proxyUrl.trim(),
                            requireDeviceAuth = requireDeviceAuth,
                            iconName = selectedIcon,
                            colorHex = selectedColor,
                            groupName = groupName.trim().take(40),
                            pinned = pinned
                        )
                    )
                },
                enabled = displayName.isNotBlank() && isProxyValid
            ) {
                Text("Save Profile")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )

    if (showClearConfirm && onClearData != null) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Clear site data?") },
            text = {
                Text(
                    "This removes cookies and site storage for '${profile.displayName}'. " +
                        "History, bookmarks, and downloads are not deleted."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearConfirm = false
                        onClearData()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Clear data")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
fun CreateProfileDialog(
    onConfirm: (name: String, icon: String, colorHex: String, preset: String) -> Unit,
    onDismiss: () -> Unit
) {
    var profileName by remember { mutableStateOf("") }
    var selectedIcon by remember { mutableStateOf("person") }
    var selectedColor by remember { mutableStateOf("#3B82F6") }
    var selectedPreset by remember { mutableStateOf(FingerprintPreset.DEFAULT) }

    val iconOptions = listOf(
        "person" to Icons.Default.Person,
        "work" to Icons.Default.Work,
        "school" to Icons.Default.School,
        "science" to Icons.Default.Science,
        "shopping" to Icons.Default.ShoppingCart,
        "globe" to Icons.Default.Public,
        "star" to Icons.Default.Star,
        "code" to Icons.Default.Code
    )

    val colorOptions = listOf(
        "#3B82F6", // Blue
        "#10B981", // Emerald
        "#8B5CF6", // Purple
        "#F59E0B", // Amber
        "#EC4899", // Pink
        "#06B6D4", // Cyan
        "#EF4444"  // Rose
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create New Profile") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                OutlinedTextField(
                    value = profileName,
                    onValueChange = {
                        if (it.length <= 32) {
                            profileName = it.replace("\\s+".toRegex(), " ")
                        }
                    },
                    label = { Text("Profile Name") },
                    placeholder = { Text("e.g., Dev, Travel, Banking") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    supportingText = {
                        Text(
                            text = "${profileName.length}/32",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(14.dp))

                Text("Profile Icon", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(6.dp))
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(iconOptions) { (name, icon) ->
                        val isSelected = selectedIcon == name
                        Surface(
                            shape = CircleShape,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .size(36.dp)
                                .clickable { selectedIcon = name }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = name,
                                    tint = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text("Theme Color", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(6.dp))
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(colorOptions) { hex ->
                        val color = Color(hex.toColorInt())
                        val isSelected = selectedColor == hex
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(color)
                                .clickable { selectedColor = hex },
                            contentAlignment = Alignment.Center
                        ) {
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text("Browser Fingerprint & Identity", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(6.dp))
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    FingerprintPreset.selectable.forEach { preset ->
                        val isSelected = selectedPreset == preset
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                            border = BorderStroke(
                                if (isSelected) 1.5.dp else 1.dp,
                                if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { selectedPreset = preset }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = { selectedPreset = preset },
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = preset.displayName,
                                        fontSize = 12.5.sp,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = preset.description,
                                        fontSize = 10.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (profileName.isNotBlank()) {
                        onConfirm(profileName.trim(), selectedIcon, selectedColor, selectedPreset.name)
                    }
                },
                enabled = profileName.isNotBlank()
            ) {
                Text("Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

/**
 * Auto-formats profile display names to keep them clean and prevent excessive vertical wrapping.
 */
private fun formatProfileName(raw: String): String {
    val cleaned = raw.trim().replace("\\s+".toRegex(), " ")
    return if (cleaned.length > 24) {
        cleaned.take(22).trimEnd() + "…"
    } else {
        cleaned
    }
}

