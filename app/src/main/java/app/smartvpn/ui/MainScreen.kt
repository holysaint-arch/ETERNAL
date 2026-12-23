package app.smartvpn.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material.icons.filled.ArrowBack
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import app.smartvpn.data.AppSettings
import app.smartvpn.data.isOpenVpn
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.smartvpn.data.Profile
import app.smartvpn.data.ProfileStore
import app.smartvpn.data.UserPrefs
import app.smartvpn.data.ShareSettings
import app.smartvpn.parse.Importer
import app.smartvpn.vpn.Format
import app.smartvpn.vpn.IpInfo
import app.smartvpn.vpn.VpnState
import app.smartvpn.vpn.VpnStatus
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MainScreen(
    onConnect: (profileId: String?) -> Unit,
    onDisconnect: () -> Unit,
    onTest: (Set<String>?) -> Unit,
    onFastest: () -> Unit,
    onAddTile: (() -> Unit)? = null,
) {
    var page by rememberSaveable { mutableStateOf("home") }
    val state by VpnStatus.state.collectAsStateWithLifecycle()
    val active = state is VpnState.Connecting || state is VpnState.Connected

    BackHandler(enabled = page != "home") { page = "home" }

    // Locations and Profile are full pages, like in the design; only the three main pages show the tab bar.
    val showBar = page != "profile" && page != "plans"

    Box(modifier = Modifier.fillMaxSize().background(LocalPalette.current.background)) {
        StudioBackground()
        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .then(if (showBar) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier),
            ) {
                when (page) {
                    "settings" -> SettingsScreen(onBack = { page = "home" }, onAddTile = onAddTile)
                    "plans" -> LocationsScreen(
                        onBack = { page = "home" },
                        onConnect = onConnect,
                        onTest = onTest,
                        onFastest = onFastest,
                    )
                    "stats" -> StatsScreen()
                    "profile" -> ProfileScreen(onBack = { page = "home" })
                    else -> HomeScreen(
                        onToggle = {
                            if (active) {
                                onDisconnect()
                            } else {
                                // The saved pick is used; without one (or if it was deleted) Smart Connect runs.
                                val pick = UserPrefs.state.value.selectedId
                                onConnect(pick.takeIf { id -> id.isNotEmpty() && ProfileStore.find(id) != null })
                            }
                        },
                        onProfile = { page = "profile" },
                        onPickServer = { page = "plans" },
                        onSettings = { page = "settings" },
                    )
                }
            }
            if (showBar) EternalTabBar(selected = page, onSelect = { page = it })
        }
    }
}

// ------------------------------------------------------------ Server list

/** Username and password for an OpenVPN server. */
@Composable
internal fun LoginDialog(profile: Profile, onDismiss: () -> Unit) {
    fun current(key: String) = (profile.outbound[key] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
    var user by remember { mutableStateOf(current("username")) }
    var pass by remember { mutableStateOf(current("password")) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Login for ${profile.name}") },
        text = {
            Column {
                OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("Username") }, singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                ProfileStore.update(profile.id) { p ->
                    p.copy(
                        outbound = kotlinx.serialization.json.JsonObject(
                            p.outbound + mapOf(
                                "username" to kotlinx.serialization.json.JsonPrimitive(user),
                                "password" to kotlinx.serialization.json.JsonPrimitive(pass),
                            ),
                        ),
                    )
                }
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun PingBadge(ping: Int?) {
    val (text, color) = when {
        ping == null -> return
        ping < 0 -> "timeout" to MaterialTheme.colorScheme.error
        ping < 300 -> "$ping ms" to LocalPalette.current.ok
        ping < 800 -> "$ping ms" to LocalPalette.current.warn
        else -> "$ping ms" to MaterialTheme.colorScheme.error
    }
    Text(text, color = color, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 6.dp))
}

@Composable
internal fun LogPanel(logs: List<String>, modifier: Modifier) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preparing by remember { mutableStateOf(false) }
    Column(modifier = modifier) {
        Row {
            TextButton(onClick = { clipboard.setText(AnnotatedString(logs.joinToString("\n"))) }) { Text("Copy log") }
            TextButton(
                enabled = !preparing,
                onClick = {
                    preparing = true
                    scope.launch {
                        try {
                            val file = DiagnosticShare.build(context)
                            if (file == null) Toast.makeText(context, "There are no logs yet", Toast.LENGTH_SHORT).show()
                            else DiagnosticShare.share(context, file)
                        } catch (e: Exception) {
                            app.smartvpn.vpn.DiagnosticLog.error("EXPORT", "Sharing the diagnostic log failed", e)
                            Toast.makeText(context, "Could not prepare the log", Toast.LENGTH_SHORT).show()
                        } finally {
                            preparing = false
                        }
                    }
                },
            ) { Text(if (preparing) "Preparing" else "Share log") }
            TextButton(onClick = { VpnStatus.clearLogs() }) { Text("Clear") }
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            val listState = rememberLazyListState()
            LaunchedEffect(logs.size) {
                if (logs.isNotEmpty()) listState.scrollToItem(logs.lastIndex)
            }
            LazyColumn(state = listState, contentPadding = PaddingValues(8.dp)) {
                items(logs) { line -> Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            }
        }
    }
}

// ------------------------------------------------------------- Add dialog

@Composable
internal fun AddDialog(onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    fun report(outcome: Importer.Outcome, source: String) {
        val added = ProfileStore.addAll(outcome.profiles.map { it.copy(source = source) })
        outcome.errors.forEach { VpnStatus.log("Import: $it") }
        val message = when {
            outcome.profiles.isEmpty() -> outcome.errors.firstOrNull() ?: "Nothing imported"
            outcome.errors.isEmpty() -> "Added $added server(s)"
            else -> "Added $added server(s), ${outcome.errors.size} skipped (see Log)"
        }
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val content = result.contents
        if (content != null) {
            working = true
            scope.launch {
                report(Importer.fromInput(content), "QR scan")
                working = false
                onDismiss()
            }
        }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            working = true
            scope.launch {
                val all = mutableListOf<app.smartvpn.data.Profile>()
                val errors = mutableListOf<String>()
                for (uri in uris) {
                    val (name, body) = withContext(Dispatchers.IO) { readFile(context, uri) }
                    if (body == null) {
                        errors.add("$name: could not read")
                        continue
                    }
                    val outcome = Importer.fromFile(name, body)
                    all.addAll(outcome.profiles.map { it.copy(source = "File: $name") })
                    errors.addAll(outcome.errors)
                }
                report(Importer.Outcome(all, errors), "File")
                working = false
                onDismiss()
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text("Add configs") },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !working,
                        onClick = {
                            scanner.launch(
                                ScanOptions()
                                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                    .setPrompt("Point the camera at a QR code")
                                    .setBeepEnabled(false)
                                    .setCaptureActivity(PortraitCaptureActivity::class.java)
                                    .setOrientationLocked(true),
                            )
                        },
                    ) { Text("Scan QR") }
                    OutlinedButton(
                        enabled = !working,
                        onClick = { filePicker.launch(arrayOf("*/*")) },
                    ) { Text("Choose file") }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    enabled = !working,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val clip = clipboard.getText()?.text.orEmpty()
                        if (clip.isBlank()) {
                            Toast.makeText(context, "The clipboard is empty", Toast.LENGTH_SHORT).show()
                        } else {
                            working = true
                            scope.launch {
                                report(Importer.fromFile("", clip), "Clipboard")
                                working = false
                                onDismiss()
                            }
                        }
                    },
                ) { Text("Import from clipboard") }
                Spacer(Modifier.height(12.dp))
                Text(
                    "Or paste share links (one per line), a WireGuard config, or a subscription URL.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    minLines = 3,
                    maxLines = 7,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = { text = clipboard.getText()?.text ?: text }) { Text("Paste from clipboard") }
            }
        },
        confirmButton = {
            Button(
                enabled = text.isNotBlank() && !working,
                onClick = {
                    working = true
                    scope.launch {
                        report(Importer.fromFile("", text), "Pasted text")
                        working = false
                        onDismiss()
                    }
                },
            ) { Text(if (working) "Working..." else "Import") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text("Cancel") } },
    )
}

/** Reads a picked file (up to 1 MB of text). Returns its display name and content (null if unreadable). */
private fun readFile(context: Context, uri: Uri): Pair<String, String?> {
    var name = "file"
    try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) name = c.getString(0) ?: name
        }
    } catch (e: Exception) {
        // keep the default name
    }
    val body = try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val bytes = input.readBytes()
            String(bytes, 0, minOf(bytes.size, 1_000_000), Charsets.UTF_8)
        }
    } catch (e: Exception) {
        null
    }
    return name to body
}
