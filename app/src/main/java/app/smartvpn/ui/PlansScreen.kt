package app.smartvpn.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.widget.Toast
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import app.smartvpn.data.hasTunnel
import app.smartvpn.data.isCisco
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.smartvpn.data.AppSettings
import app.smartvpn.data.Profile
import app.smartvpn.data.ProfileStore
import app.smartvpn.data.SortMode
import app.smartvpn.data.UserPrefs
import app.smartvpn.data.isOpenVpn
import app.smartvpn.vpn.VpnState
import app.smartvpn.vpn.VpnStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Middle button: choose where servers come from (Pro, Free, or your own configs)
 * and manage your personal configs.
 */
@Composable
fun PlansScreen(
    onBack: () -> Unit,
    onConnect: (profileId: String?) -> Unit,
    onTest: (Set<String>?) -> Unit,
    onFastest: () -> Unit,
    embedded: Boolean = false,
) {
    val profiles by ProfileStore.profiles.collectAsStateWithLifecycle()
    val state by VpnStatus.state.collectAsStateWithLifecycle()
    val logs by VpnStatus.logs.collectAsStateWithLifecycle()
    val pings by VpnStatus.pings.collectAsStateWithLifecycle()
    val settings by AppSettings.state.collectAsStateWithLifecycle()
    val prefs by UserPrefs.state.collectAsStateWithLifecycle()

    val context = LocalContext.current
    var showAdd by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    var showAll by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var loginFor by remember { mutableStateOf<Profile?>(null) }
    var infoFor by remember { mutableStateOf<Profile?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var confirmDelete by remember { mutableStateOf<Set<String>?>(null) }

    LaunchedEffect(profiles) { selected = selected.intersect(profiles.map { it.id }.toSet()) }

    val connected = state is VpnState.Connected
    val currentId = (state as? VpnState.Connected)?.profileId
    val byPing = remember(profiles, pings) {
        profiles.sortedBy { p -> pings.ms[p.id]?.takeIf { it > 0 } ?: Int.MAX_VALUE }
    }
    val sorted = remember(profiles, pings, prefs.sort) {
        when (prefs.sort) {
            SortMode.MANUAL -> profiles
            SortMode.PING -> byPing
            SortMode.DATE -> profiles.sortedByDescending { it.addedAt }
            SortMode.TYPE -> profiles.sortedWith(compareBy({ it.protocol }, { it.name.lowercase() }))
        }
    }
    // While connected only the 5 fastest are shown (plus the one in use).
    val visible = remember(sorted, byPing, connected, showAll, settings, currentId) {
        if (connected && !showAll) {
            val top = byPing.filter { it.id !in settings.excluded }.take(5).toMutableList()
            if (currentId != null && top.none { it.id == currentId }) {
                profiles.firstOrNull { it.id == currentId }?.let {
                    top.add(0, it)
                    if (top.size > 5) top.removeAt(5)
                }
            }
            top
        } else {
            sorted
        }
    }
    val hiddenCount = profiles.size - visible.size

    Column(modifier = Modifier.fillMaxSize().then(if (embedded) Modifier else Modifier.systemBarsPadding()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (!embedded) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back", tint = LocalPalette.current.text) }
            Text(
                "Servers",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { showLogs = !showLogs }) { Text(if (showLogs) "Hide log" else "Log") }
        }

        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                PillText(if (showLogs) "HIDE LOG" else "LOG", onClick = { showLogs = !showLogs })
            }
        }

        if (!embedded) {
        // ---- Where the servers come from
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SourceCard("Pro plan", "Coming soon", false, false, Modifier.weight(1f))
            SourceCard("Free plan", "Coming soon", false, false, Modifier.weight(1f))
            SourceCard(
                "Personal configs",
                "${profiles.size} saved",
                selected = prefs.source == "personal",
                enabled = true,
                modifier = Modifier.weight(1f),
                onClick = { UserPrefs.edit { it.copy(source = "personal") } },
            )
        }
        }
        Spacer(Modifier.height(12.dp))

        // ---- Personal configs header
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "PERSONAL CONFIGS",
                color = LocalPalette.current.muted,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 1.8.sp,
                modifier = Modifier.weight(1f),
            )
            Box {
                PillText("SORT: ${prefs.sort.label.uppercase()}", onClick = { sortMenu = true })
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                    SortMode.entries.forEach { mode ->
                        DropdownMenuItem(
                            text = { Text(mode.label) },
                            onClick = {
                                UserPrefs.edit { it.copy(sort = mode) }
                                sortMenu = false
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier.size(40.dp).clip(CircleShape).glass(CircleShape).clickable { showAdd = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Add config", tint = LocalPalette.current.text, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.height(10.dp))

        // ---- Actions
        if (selecting) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PillText("ALL", onClick = { selected = profiles.map { it.id }.toSet() })
                PillText("NONE", onClick = { selected = emptySet() })
                Text("${selected.size} selected", color = LocalPalette.current.muted, fontSize = 10.5.sp, modifier = Modifier.weight(1f).padding(start = 4.dp))
                PillText("PING", enabled = selected.isNotEmpty() && !pings.testing, onClick = { onTest(selected) })
                PillText("DELETE", enabled = selected.isNotEmpty(), tint = LocalPalette.current.destructive, onClick = { confirmDelete = selected })
                PillText("DONE", strong = true, onClick = {
                    selecting = false
                    selected = emptySet()
                })
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PillText(
                    if (pings.testing) "TESTING..." else "PING ALL",
                    enabled = profiles.isNotEmpty() && !pings.testing,
                    onClick = { onTest(null) },
                )
                if (connected) PillText("SWITCH TO FASTEST", onClick = onFastest)
                Spacer(Modifier.weight(1f))
                PillText("SELECT", enabled = profiles.isNotEmpty(), onClick = { selecting = true })
            }
        }
        AnimatedVisibility(visible = pings.testing) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
        }
        Spacer(Modifier.height(6.dp))

        when {
            showLogs -> LogPanel(logs, Modifier.weight(1f))
            profiles.isEmpty() -> {
                val shape = RoundedCornerShape(18.dp)
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).clip(shape).glass(shape).padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("No servers yet", color = LocalPalette.current.text, fontSize = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Paste links, import from the clipboard, scan a QR code or pick files. Supported: VLESS, VMess, Trojan, " +
                            "Shadowsocks, Hysteria2, WireGuard .conf, OpenVPN .ovpn, SSH, dnstt and Soar DNS tunnels, AnyConnect links and subscription URLs.",
                        color = LocalPalette.current.muted,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                        lineHeight = 17.sp,
                    )
                    Spacer(Modifier.height(16.dp))
                    MonoButton("ADD A SERVER", onClick = { showAdd = true }, primary = true)
                }
            }
            else -> LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "smart") {
                    val shape = RoundedCornerShape(16.dp)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .glass(shape, selected = prefs.selectedId.isEmpty())
                            .clickable {
                                UserPrefs.select("")
                                if (state !is VpnState.Connecting && state !is VpnState.Connected) {
                                    Toast.makeText(context, "Smart Connect selected. Tap the ring on the home screen.", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Text("Smart Connect", color = LocalPalette.current.text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text(
                            if (prefs.selectedId.isEmpty()) "Selected  -  picks the fastest working config" else "Picks the fastest working config",
                            color = if (prefs.selectedId.isEmpty()) LocalPalette.current.text else LocalPalette.current.muted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
                items(visible, key = { it.id }) { profile ->
                    val index = visible.indexOf(profile)
                    ConfigRow(
                        profile = profile,
                        isCurrent = currentId == profile.id,
                        isPick = prefs.selectedId == profile.id,
                        enabledForSmart = profile.id !in settings.excluded,
                        ping = pings.ms[profile.id],
                        selecting = selecting,
                        checked = profile.id in selected,
                        showMove = prefs.sort == SortMode.MANUAL && !selecting && !(connected && !showAll),
                        canUp = index > 0,
                        canDown = index < visible.lastIndex,
                        onClick = {
                            if (selecting) {
                                selected = if (profile.id in selected) selected - profile.id else selected + profile.id
                            } else {
                                UserPrefs.select(profile.id)
                                if (state is VpnState.Connecting || state is VpnState.Connected) {
                                    onConnect(profile.id)
                                } else {
                                    Toast.makeText(context, "Selected. Tap Connect on the home screen.", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        onInfo = { infoFor = profile },
                        onLogin = { loginFor = profile },
                        onUp = { ProfileStore.move(profile.id, -1) },
                        onDown = { ProfileStore.move(profile.id, 1) },
                        modifier = Modifier.animateItem(),
                    )
                }
                if (connected && (hiddenCount > 0 || showAll)) {
                    item(key = "toggle-all") {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            PillText(if (showAll) "SHOW ONLY THE TOP 5" else "SHOW ALL ($hiddenCount MORE)", onClick = { showAll = !showAll })
                        }
                    }
                }
                if (!selecting) {
                    item(key = "add-row") {
                        val shape = RoundedCornerShape(16.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .glass(shape)
                                .clickable { showAdd = true }
                                .padding(vertical = 16.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = null, tint = LocalPalette.current.text, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("ADD A SERVER", color = LocalPalette.current.text, fontSize = 10.5.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.5.sp)
                        }
                    }
                }
            }
        }
    }

    if (showAdd) AddDialog(onDismiss = { showAdd = false })
    loginFor?.let { LoginDialog(it, onDismiss = { loginFor = null }) }
    infoFor?.let { p ->
        InfoDialog(
            profile = p,
            isCurrent = currentId == p.id,
            ping = pings.ms[p.id],
            onPing = { onTest(setOf(p.id)) },
            onDelete = {
                infoFor = null
                confirmDelete = setOf(p.id)
            },
            onDismiss = { infoFor = null },
        )
    }
    confirmDelete?.let { ids ->
        AlertDialog(
            containerColor = LocalPalette.current.surface,
            shape = RoundedCornerShape(20.dp),
            onDismissRequest = { confirmDelete = null },
            title = { Text(if (ids.size == 1) "Delete this config?" else "Delete ${ids.size} configs?") },
            text = { Text("This cannot be undone.") },
            confirmButton = {
                Button(onClick = {
                    if (prefs.selectedId in ids) UserPrefs.select("")
                    ProfileStore.removeAll(ids)
                    selected = selected - ids
                    confirmDelete = null
                    if (ProfileStore.profiles.value.isEmpty()) selecting = false
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

// ------------------------------------------------------------------ Pieces

/** A small glass pill with a short label: the buttons above the server list. */
@Composable
private fun PillText(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    strong: Boolean = false,
    tint: Color = Color.Unspecified,
) {
    val palette = LocalPalette.current
    val shape = RoundedCornerShape(999.dp)
    Text(
        text,
        color = if (enabled) (if (tint == Color.Unspecified) palette.text else tint) else palette.disabled,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 1.2.sp,
        maxLines = 1,
        modifier = modifier
            .clip(shape)
            .glass(shape, strong)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 8.dp),
    )
}

@Composable
private fun SourceCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
) {
    val container by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface,
        tween(300),
        label = "source",
    )
    val alpha = if (enabled) 1f else 0.5f
    Card(
        modifier = modifier.clickable(enabled = enabled, onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = container),
    ) {
        Column(
            modifier = Modifier.padding(10.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                if (enabled) Icons.Filled.Star else Icons.Filled.Lock,
                contentDescription = null,
                tint = (if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface).copy(alpha = alpha),
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                maxLines = 1,
                color = (if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant).copy(alpha = alpha),
            )
        }
    }
}

@Composable
private fun ConfigRow(
    profile: Profile,
    isCurrent: Boolean,
    isPick: Boolean,
    enabledForSmart: Boolean,
    ping: Int?,
    selecting: Boolean,
    checked: Boolean,
    showMove: Boolean,
    canUp: Boolean,
    canDown: Boolean,
    onClick: () -> Unit,
    onInfo: () -> Unit,
    onLogin: () -> Unit,
    onUp: () -> Unit,
    onDown: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val needsLogin = profile.isOpenVpn && profile.outbound.str("needs_auth") == "true"
    val hasLogin = !profile.outbound.str("username").isNullOrEmpty()
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .glass(shape, selected = isCurrent || isPick)
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(start = if (selecting) 4.dp else 16.dp, top = 6.dp, bottom = 6.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selecting) Checkbox(checked = checked, onCheckedChange = { onClick() })
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    profile.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabledForSmart) 1f else 0.5f),
                )
                Text(
                    profile.protocol.uppercase() +
                        (if (profile.isCisco) "  -  opens Cisco Secure Client" else "") +
                        (if (!enabledForSmart) "  -  not used by Smart Connect" else "") +
                        (if (isCurrent) "  -  in use" else if (isPick) "  -  selected" else ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isCurrent) LocalPalette.current.ok else if (isPick) LocalPalette.current.text else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (needsLogin) {
                TextButton(onClick = onLogin) { Text(if (hasLogin) "Login" else "Login needed") }
            }
            PingBadge(ping)
            if (showMove) {
                Column {
                    IconButton(onClick = onUp, enabled = canUp, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Move up", modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onDown, enabled = canDown, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Move down", modifier = Modifier.size(20.dp))
                    }
                }
            }
            IconButton(onClick = onInfo) {
                Icon(Icons.Filled.Info, contentDescription = "Info", tint = LocalPalette.current.text, modifier = Modifier.size(22.dp))
            }
        }
    }
}

@Composable
private fun InfoDialog(
    profile: Profile,
    isCurrent: Boolean,
    ping: Int?,
    onPing: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val (host, port) = serverOf(profile)
    val status = when {
        isCurrent -> "Connected"
        else -> "Not connected"
    } + when {
        ping == null -> "  -  not pinged yet"
        ping < 0 -> "  -  last ping: timed out"
        else -> "  -  last ping: $ping ms"
    }
    AlertDialog(
        containerColor = LocalPalette.current.surface,
        shape = RoundedCornerShape(20.dp),
        onDismissRequest = onDismiss,
        title = { Text("Config info") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoLine("ID", profile.id)
                InfoLine("Protocol", profile.protocol.uppercase())
                InfoLine("Name", profile.name)
                if (profile.tunnel != null) {
                    val t = profile.tunnel
                    InfoLine("Tunnel domain", (t["domain"] ?: t["zone"])?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.orEmpty())
                    InfoLine("Used by", "Picked by hand only, never by Smart Connect")
                } else {
                    InfoLine("Server address", host)
                    InfoLine("Port", port)
                }
                InfoLine("Source", profile.source)
                InfoLine("Connection status", status)
            }
        },
        confirmButton = {
            Row {
                if (!profile.isOpenVpn && !profile.isCisco && !profile.hasTunnel) TextButton(onClick = onPing) { Text("Ping") }
                TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

@Composable
private fun InfoLine(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value.ifEmpty { "-" }, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.content

/** The server address and port of a config (WireGuard keeps them inside its first peer). */
private fun serverOf(p: Profile): Pair<String, String> {
    val o = p.outbound
    val host = o.str("server")
    if (host != null) return host to (o.str("server_port") ?: "-")
    val peer = (o["peers"] as? JsonArray)?.firstOrNull() as? JsonObject
    if (peer != null) return (peer.str("address") ?: "-") to (peer.str("port") ?: "-")
    return "-" to "-"
}
