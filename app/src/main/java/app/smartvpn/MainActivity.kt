package app.smartvpn

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import app.smartvpn.data.AppSettings
import app.smartvpn.data.NetworkMemory
import app.smartvpn.data.ProfileStore
import app.smartvpn.data.isCisco
import app.smartvpn.vpn.CiscoHandoff
import app.smartvpn.data.ShareSettings
import app.smartvpn.data.UserPrefs
import app.smartvpn.ui.MainScreen
import app.smartvpn.ui.SmartVpnTheme
import app.smartvpn.vpn.SmartVpnService
import app.smartvpn.vpn.VpnState
import app.smartvpn.vpn.VpnStatus

class MainActivity : ComponentActivity() {

    private var pendingProfileId: String? = null

    private val vpnPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startVpn(pendingProfileId)
        } else {
            VpnStatus.set(VpnState.Failed("VPN permission was not granted"))
        }
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* the VPN works without it; the notification just stays hidden */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        app.smartvpn.vpn.DiagnosticLog.init(this)
        ProfileStore.init(this)
        NetworkMemory.init(this)
        ShareSettings.init(this)
        AppSettings.init(this)
        UserPrefs.init(this)
        app.smartvpn.data.SessionHistory.start(this)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            SmartVpnTheme {
                MainScreen(
                    onConnect = { profileId -> requestConnect(profileId) },
                    onDisconnect = { sendAction(SmartVpnService.ACTION_DISCONNECT) },
                    onTest = { ids -> startVpnAction(SmartVpnService.ACTION_TEST, ids) },
                    onFastest = { sendAction(SmartVpnService.ACTION_FASTEST) },
                    onAddTile = if (Build.VERSION.SDK_INT >= 33) ({ addTile() }) else null,
                )
            }
        }
    }

    /** profileId == null means Smart Connect. */
    private fun requestConnect(profileId: String?) {
        // Cisco entries cannot run inside this app: hand them to the official Cisco Secure Client.
        val picked = profileId?.let { ProfileStore.find(it) }
        if (picked != null && picked.isCisco) {
            android.widget.Toast.makeText(this, CiscoHandoff.open(this, picked), android.widget.Toast.LENGTH_LONG).show()
            return
        }
        pendingProfileId = profileId
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            vpnPermission.launch(permissionIntent)
        } else {
            startVpn(profileId)
        }
    }

    private fun startVpn(profileId: String?) {
        val intent = Intent(this, SmartVpnService::class.java).setAction(SmartVpnService.ACTION_CONNECT)
        if (profileId != null) intent.putExtra(SmartVpnService.EXTRA_PROFILE_ID, profileId)
        // Show "Connecting" in the same frame as the tap; the service takes a moment to start.
        VpnStatus.set(VpnState.Connecting("Connecting"))
        ContextCompat.startForegroundService(this, intent)
    }

    /** For actions that may start the service from scratch (it then runs in the foreground). */
    private fun startVpnAction(action: String, ids: Set<String>? = null) {
        val intent = Intent(this, SmartVpnService::class.java).setAction(action)
        if (ids != null) intent.putExtra(SmartVpnService.EXTRA_TEST_IDS, ids.toTypedArray())
        ContextCompat.startForegroundService(this, intent)
    }

    /** Asks Android to add the ETERNAL button to the quick-settings panel (Android 13+). */
    private fun addTile() {
        if (Build.VERSION.SDK_INT < 33) return
        val manager = getSystemService(android.app.StatusBarManager::class.java)
        manager.requestAddTileService(
            android.content.ComponentName(this, app.smartvpn.vpn.VpnTileService::class.java),
            "ETERNAL",
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_notify),
            mainExecutor,
        ) { }
    }

    private fun sendAction(action: String) {
        startService(Intent(this, SmartVpnService::class.java).setAction(action))
    }
}
