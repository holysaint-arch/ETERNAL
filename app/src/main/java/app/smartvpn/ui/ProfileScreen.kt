package app.smartvpn.ui

import android.widget.Toast
import kotlinx.coroutines.launch
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.smartvpn.data.UserPrefs
import app.smartvpn.vpn.VpnStatus


/** Profile: email for plan receipts and log export. */
@Composable
fun ProfileScreen(onBack: () -> Unit) {
    val prefs by UserPrefs.state.collectAsStateWithLifecycle()
    val logs by VpnStatus.logs.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    var email by remember(prefs.email) { mutableStateOf(prefs.email) }
    val trimmed = email.trim()
    val validEmail = android.util.Patterns.EMAIL_ADDRESS.matcher(trimmed).matches()

    val scope = rememberCoroutineScope()
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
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
        SubpageHeader("PROFILE", badge = "NO PLAN", onBack = onBack)

        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MatteCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("ETERNAL PRO", color = LocalPalette.current.text, fontSize = 13.sp, fontWeight = FontWeight.Medium, letterSpacing = 2.sp, modifier = Modifier.weight(1f))
                    Tag("COMING SOON")
                }
                Text(
                    "Paid plans are not available yet, so nothing can be bought in this app.",
                    color = LocalPalette.current.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp),
                )
            }
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Email, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(if (prefs.email.isEmpty()) "Sign up" else "Your account", style = MaterialTheme.typography.titleSmall)
                    }
                    Text(
                        "When you buy a Pro plan, the receipt is sent to this email.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it },
                        singleLine = true,
                        label = { Text("Email") },
                        isError = trimmed.isNotEmpty() && !validEmail,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(modifier = Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            enabled = validEmail && trimmed != prefs.email,
                            onClick = {
                                UserPrefs.edit { it.copy(email = trimmed) }
                                Toast.makeText(context, "Email saved", Toast.LENGTH_SHORT).show()
                            },
                        ) { Text(if (prefs.email.isEmpty()) "Sign up" else "Save") }
                        if (prefs.email.isNotEmpty()) {
                            TextButton(onClick = {
                                UserPrefs.edit { it.copy(email = "") }
                                email = ""
                            }) { Text("Sign out") }
                        }
                    }
                    Text(
                        "For now the email is kept only on this phone. Pro plans and receipts are not live yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            LinkRow(
                title = "Export logs",
                subtitle = "The full connection history. Save as a text file to send to support",
                icon = { Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(22.dp)) },
                onClick = { exportLauncher.launch(DiagnosticShare.fileName()) },
            )
            Text(
                "Logs can contain server names and addresses. Check them before sharing.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun LinkRow(title: String, subtitle: String, icon: @Composable () -> Unit, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            icon()
        }
    }
}
