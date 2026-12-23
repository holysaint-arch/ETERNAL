package app.smartvpn.ui

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import app.smartvpn.data.AppSettings
import app.smartvpn.data.ProfileStore
import app.smartvpn.data.IpMode
import app.smartvpn.data.ShareSettings
import app.smartvpn.data.ThemeMode
import app.smartvpn.data.UserPrefs
import app.smartvpn.data.looksLikeDns
import app.smartvpn.data.TransportMode
import app.smartvpn.data.transports
import app.smartvpn.vpn.VpnState
import app.smartvpn.vpn.VpnStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalUriHandler
@Composable
fun SettingsScreen(onBack: () -> Unit, onAddTile: (() -> Unit)?) {
    val palette = LocalPalette.current
    val settings by AppSettings.state.collectAsStateWithLifecycle()
    val state by VpnStatus.state.collectAsStateWithLifecycle()
    val logs by VpnStatus.logs.collectAsStateWithLifecycle()
    val prefs by UserPrefs.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    var sheet by remember { mutableStateOf<String?>(null) }
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    }
    val hasMontreal = remember { fontAvailable(context) }

    fun open(url: String) {
        try {
            uriHandler.openUri(url)
        } catch (e: Exception) {
            Toast.makeText(context, url, Toast.LENGTH_LONG).show()
        }
    }

    val scope = rememberCoroutineScope()
    var preparingLog by remember { mutableStateOf(false) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = try {
                DiagnosticShare.saveTo(context, uri)
            } catch (e: Exception) {
                app.smartvpn.vpn.DiagnosticLog.error("EXPORT", "Saving the diagnostic log failed", e)
                false
            }
            Toast.makeText(context, if (ok) "Log saved" else "Could not save the log", Toast.LENGTH_SHORT).show()
        }
    }

    Column(modifier = Modifier.fillMaxSize().systemBarsPadding()) {
        SubpageHeader("SETTINGS", badge = if (version.isNotEmpty()) "V$version" else null)
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GroupLabel("APPEARANCE")
            MatteCard {
                SettingRow("Theme", hint = prefs.themeMode.hint, onClick = { sheet = "theme" }) {
                    ValueText(prefs.themeMode.label.uppercase())
                }
                RowDivider()
                SettingRow(
                    "Font",
                    hint = if (!prefs.systemFont && !hasMontreal) "$APP_FONT_NAME files are not installed, so the system font shows" else null,
                    onClick = { sheet = "font" },
                ) { ValueText(if (prefs.systemFont) "SYSTEM" else APP_FONT_NAME.uppercase()) }
                RowDivider()
                SwitchRow("Reduced ring motion", "Slower, calmer animation that also saves battery", prefs.reducedMotion) { v ->
                    UserPrefs.edit { it.copy(reducedMotion = v) }
                }
                RowDivider()
                SwitchRow("Haptic feedback", "A short vibration when you tap the ring", prefs.haptics) { v ->
                    UserPrefs.edit { it.copy(haptics = v) }
                }
            }

            GroupLabel("CONNECTION")
            MatteCard {
                SettingRow("Connection type", hint = "Smart Connect only uses servers of this kind", onClick = { sheet = "transport" }) {
                    ValueText(settings.transport.label.uppercase())
                }
                RowDivider()
                SettingRow("Connection timeout", hint = "How long the app keeps looking for a working server", onClick = { sheet = "timeout" }) {
                    ValueText(AppSettings.timeoutChoices.firstOrNull { it.first == settings.timeoutSec }?.second?.uppercase() ?: "")
                }
                RowDivider()
                SwitchRow(
                    "Use the fastest config if your pick fails",
                    "The app tells you when it connects to a different config. Your pick is never replaced.",
                    prefs.fallback,
                ) { v -> UserPrefs.edit { it.copy(fallback = v) } }
                RowDivider()
                SettingRow("IP version", onClick = { sheet = "ip" }) { ValueText(prefs.ipMode.label.uppercase()) }
            }

            GroupLabel("SECURITY")
            MatteCard {
                SwitchRow(
                    "Kill switch",
                    "If the VPN fails, block the internet until you reconnect or disconnect",
                    prefs.killSwitch,
                ) { v -> UserPrefs.edit { it.copy(killSwitch = v) } }
                RowDivider()
                SettingRow(
                    "Android VPN settings",
                    hint = "For the strongest protection, also turn on Always-on VPN and Block connections without VPN for ETERNAL",
                    onClick = {
                        try {
                            context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (e: Exception) {
                            Toast.makeText(context, "Open Android Settings > Network > VPN", Toast.LENGTH_LONG).show()
                        }
                    },
                ) { LineIcon(LineIcons.ChevronRight, palette.muted, 16.dp) }
            }

            GroupLabel("DNS AND BLOCKING")
            MatteCard {
                var dns by remember { mutableStateOf(prefs.customDns) }
                val valid = looksLikeDns(dns)
                Text("Custom DNS", color = palette.text, fontSize = 13.sp)
                Text("Leave empty for automatic DNS. Applies the next time you connect.", color = palette.muted, fontSize = 11.sp)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = dns,
                    onValueChange = {
                        dns = it
                        if (looksLikeDns(it)) UserPrefs.edit { p -> p.copy(customDns = it.trim()) }
                    },
                    singleLine = true,
                    isError = !valid,
                    label = { Text("8.8.8.8 or https://dns.google/dns-query") },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!valid) {
                    Text("That is not an IP address or a DNS link", color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
                } else if (dns.isNotBlank()) {
                    Text("Custom DNS is on, so the blocking options below are not used.", color = palette.muted, fontSize = 11.sp)
                }
                Spacer(Modifier.height(4.dp))
                RowDivider()
                SwitchRow("Ad blocker", "Hides most ads in apps and websites", prefs.blockAds) { v -> UserPrefs.edit { it.copy(blockAds = v) } }
                RowDivider()
                SwitchRow("Block trackers", "Stops known tracking and analytics domains", prefs.blockTrackers) { v -> UserPrefs.edit { it.copy(blockTrackers = v) } }
                RowDivider()
                SwitchRow("Block adult sites", "Uses a family-safe DNS (also blocks ads and malware)", prefs.blockAdult) { v -> UserPrefs.edit { it.copy(blockAdult = v) } }
                RowDivider()
                SwitchRow("Block malicious sites", "Blocks known malware and phishing domains", prefs.blockMalicious) { v -> UserPrefs.edit { it.copy(blockMalicious = v) } }
                Text(
                    "Blocking works through a filtering DNS server. Apps that bring their own private DNS can get around it.",
                    color = LocalPalette.current.faint, fontSize = 10.5.sp, modifier = Modifier.padding(top = 6.dp),
                )
            }

            GroupLabel("SHARING")
            ShareCard(connected = state is VpnState.Connected)

            GroupLabel("QUICK ACCESS")
            MatteCard {
                SettingRow(
                    "Quick settings tile",
                    hint = if (onAddTile != null) "Connect from the swipe-down panel with one tap" else "Swipe down twice, tap the pencil and drag the ETERNAL tile into the panel",
                    onClick = onAddTile,
                ) { if (onAddTile != null) LineIcon(LineIcons.ChevronRight, palette.muted, 16.dp) }
            }

            GroupLabel("SUPPORT")
            MatteCard {
                SettingRow(
                    "Share diagnostic logs",
                    hint = if (preparingLog) "Preparing the file" else "The full connection history as a text file. Passwords, keys and tokens are removed, server addresses stay.",
                    onClick = {
                        if (!preparingLog) {
                            preparingLog = true
                            scope.launch {
                                try {
                                    val file = DiagnosticShare.build(context)
                                    if (file == null) Toast.makeText(context, "There are no logs yet", Toast.LENGTH_SHORT).show()
                                    else DiagnosticShare.share(context, file)
                                } catch (e: Exception) {
                                    app.smartvpn.vpn.DiagnosticLog.error("EXPORT", "Sharing the diagnostic log failed", e)
                                    Toast.makeText(context, "Could not prepare the log", Toast.LENGTH_SHORT).show()
                                } finally {
                                    preparingLog = false
                                }
                            }
                        }
                    },
                ) { LineIcon(LineIcons.ChevronRight, palette.muted, 16.dp) }
                RowDivider()
                SettingRow(
                    "Export diagnostic logs",
                    hint = "Save the same text file to a place you choose",
                    onClick = { exportLauncher.launch(DiagnosticShare.fileName()) },
                ) { LineIcon(LineIcons.ChevronRight, palette.muted, 16.dp) }
            }

            GroupLabel("ABOUT")
            MatteCard {
                SettingRow("App version") { ValueText(version) }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    when (sheet) {
        "theme" -> ChoiceSheet("THEME", onDismiss = { sheet = null }) {
            ThemeMode.entries.forEach { mode ->
                ChoiceRow(mode.label, mode.hint, prefs.themeMode == mode) {
                    UserPrefs.edit { it.copy(themeMode = mode) }
                    sheet = null
                }
            }
        }
        "font" -> ChoiceSheet("FONT", onDismiss = { sheet = null }) {
            ChoiceRow(APP_FONT_NAME, if (hasMontreal) "Default" else "Font files are not installed yet", !prefs.systemFont) {
                UserPrefs.edit { it.copy(systemFont = false) }
                sheet = null
            }
            ChoiceRow("System font", "Your phone's own font", prefs.systemFont) {
                UserPrefs.edit { it.copy(systemFont = true) }
                sheet = null
            }
        }
        "transport" -> ChoiceSheet("CONNECTION TYPE", onDismiss = { sheet = null }) {
            TransportMode.entries.forEach { mode ->
                ChoiceRow(
                    mode.label,
                    when (mode) {
                        TransportMode.AUTO -> "Use every server (recommended)"
                        TransportMode.TCP -> "VLESS, VMess, Trojan, Shadowsocks, OpenVPN-TCP. Slower, but passes strict networks."
                        TransportMode.UDP -> "Hysteria2, WireGuard, Shadowsocks, OpenVPN-UDP. Faster, but some networks block it."
                    },
                    settings.transport == mode,
                ) {
                    AppSettings.setTransport(mode)
                    sheet = null
                }
            }
        }
        "timeout" -> ChoiceSheet("CONNECTION TIMEOUT", onDismiss = { sheet = null }) {
            AppSettings.timeoutChoices.forEach { (seconds, label) ->
                ChoiceRow(label, if (seconds == 0) "Never gives up until you press disconnect" else null, settings.timeoutSec == seconds) {
                    AppSettings.setTimeout(seconds)
                    sheet = null
                }
            }
        }
        "ip" -> ChoiceSheet("IP VERSION", onDismiss = { sheet = null }) {
            IpMode.entries.forEach { mode ->
                ChoiceRow(mode.label, mode.hint, prefs.ipMode == mode) {
                    UserPrefs.edit { it.copy(ipMode = mode) }
                    sheet = null
                }
            }
        }
    }
}

@Composable
internal fun ShareCard(connected: Boolean) {
    val share by ShareSettings.state.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var ips by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(share.enabled, connected) {
        if (share.enabled) ips = withContext(Dispatchers.IO) { localAddresses() }
    }
    Card(
        modifier = Modifier.fillMaxWidth().animateContentSize(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Share over hotspot", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Other phones use this VPN without any app",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = share.enabled, onCheckedChange = {
                    ShareSettings.setEnabled(it)
                    if (connected) {
                        Toast.makeText(context, "Applies the next time you connect", Toast.LENGTH_SHORT).show()
                    }
                })
            }
            AnimatedVisibility(visible = share.enabled) {
                Column(modifier = Modifier.padding(top = 10.dp)) {
                    Text(
                        "1. Turn on your phone's hotspot.\n" +
                            "2. On the other phone, join that Wi-Fi, open its settings, set Proxy to Manual and enter:",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(6.dp))
                    val host = ips.firstOrNull() ?: "(turn on hotspot / Wi-Fi)"
                    val details = "Host: $host\nPort: ${share.port}\nUser: ${share.user}\nPassword: ${share.pass}"
                    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(10.dp)) {
                        Text(
                            details,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(10.dp).fillMaxWidth(),
                        )
                    }
                    if (ips.size > 1) {
                        Text(
                            "Other addresses of this phone: " + ips.drop(1).joinToString(", "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row {
                        TextButton(onClick = { clipboard.setText(AnnotatedString(details)) }) { Text("Copy") }
                        TextButton(onClick = { ShareSettings.newPassword() }) { Text("New password") }
                    }
                    Text(
                        "Works only while the VPN is connected. Keep the password private.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** This phone's own IPv4 addresses on Wi-Fi / hotspot networks (not the VPN or mobile data). */
private fun localAddresses(): List<String> = try {
    java.net.NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.name.startsWith("tun") && !it.name.startsWith("rmnet") }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<java.net.Inet4Address>()
        .filter { it.isSiteLocalAddress }
        .mapNotNull { it.hostAddress }
        .filter { it != "172.19.0.1" }
        .distinct()
} catch (e: Exception) {
    emptyList()
}

