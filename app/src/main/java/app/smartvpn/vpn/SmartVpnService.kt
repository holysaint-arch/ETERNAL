package app.smartvpn.vpn

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import app.smartvpn.MainActivity
import app.smartvpn.R
import app.smartvpn.core.ClashApi
import app.smartvpn.core.ConfigBuilder
import app.smartvpn.core.EngineServer
import app.smartvpn.core.LocalProxy
import app.smartvpn.core.ShareProxy
import app.smartvpn.data.ConnectIntent
import app.smartvpn.data.ShareSettings
import app.smartvpn.data.AppSettings
import app.smartvpn.data.UserPrefs
import app.smartvpn.core.NetOptions
import app.smartvpn.data.NetworkMemory
import app.smartvpn.data.isOpenVpn
import app.smartvpn.data.hasTunnel
import app.smartvpn.data.isCisco
import app.smartvpn.data.usableProfiles
import app.smartvpn.data.Profile
import app.smartvpn.data.ProfileStore
import app.smartvpn.data.ProfileHealth
import app.smartvpn.data.QuarantineStore
import app.smartvpn.data.AttemptResult
import io.nekohasekai.libbox.BoxService
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.security.SecureRandom
import io.nekohasekai.libbox.NetworkInterface as BoxNetworkInterface
import io.nekohasekai.libbox.Notification as BoxNotification

/**
 * The VPN. Runs ONE sing-box engine (through libbox) that holds every server behind a
 * selector, and implements the Android side that libbox needs (PlatformInterface).
 *
 * Smart Connect = ping all servers at once, switch to the fastest one that really carries
 * traffic, and keep watching; if it dies, test again and move to the next best one.
 */
class SmartVpnService : VpnService(), PlatformInterface {

    companion object {
        const val ACTION_CONNECT = "app.smartvpn.CONNECT"
        const val ACTION_DISCONNECT = "app.smartvpn.DISCONNECT"
        const val ACTION_TEST = "app.smartvpn.TEST"
        const val ACTION_FASTEST = "app.smartvpn.FASTEST"
        const val ACTION_PAUSE = "app.smartvpn.PAUSE"
        const val ACTION_RESUME = "app.smartvpn.RESUME"

        /** Sent after a reboot or an app update: reconnect if the user had the VPN on. */
        const val ACTION_RESTORE = "app.smartvpn.RESTORE"

        /** Leave out (or empty) for Smart Connect; set to a profile id to use only that profile. */
        const val EXTRA_PROFILE_ID = "profile_id"

        /** For ACTION_TEST: only ping these profile ids (leave out to ping everything). */
        const val EXTRA_TEST_IDS = "test_ids"

        private const val CHANNEL_ID = "vpn_status"
        private const val NOTIFICATION_ID = 1
        private const val PROBE_TIMEOUT_MS = 6000L
        /** DNS tunnels are slow: one request can take many seconds, so their health checks wait longer. */
        private const val TUNNEL_PROBE_TIMEOUT_MS = 25_000L
        private const val OUTAGE_POLL_MS = 5_000L
        private const val OUTAGE_WAIT_CAP_MS = 120_000L
        private val ANSI = Regex("\u001B\\[[0-9;]*m")
    }

    /** A server inside the running engine. */
    private data class Entry(val profile: Profile, val tag: String)

    private enum class Wake { CHECK, RETEST, NETWORK }

    /** True when the last end of the OpenVPN session was only a network change, so reconnecting needs no pause. */
    @Volatile private var quickRestart = false

    /** Config text -> "sing-box accepted it". Lives as long as the service process. */
    private val checkedConfigs = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mainJob: Job? = null
    private var statsJob: Job? = null
    private var ipJob: Job? = null
    private var liveTestJob: Job? = null

    private val boxLock = Any()
    private var box: BoxService? = null
    private var tunPfd: ParcelFileDescriptor? = null
    /** Kill switch: an empty tunnel that swallows all traffic while the VPN is down. */
    private var blockPfd: ParcelFileDescriptor? = null

    /** True while the user wants the VPN on (kept through network loss; cleared by Disconnect and Pause). */
    @Volatile private var wantConnected = false
    private var lastSelectedId: String? = null
    @Volatile
    private var local: LocalProxy? = null
    @Volatile
    private var clash: ClashClient? = null
    @Volatile
    private var entries: List<Entry> = emptyList()
    @Volatile
    private var currentName: String = ""

    private lateinit var connectivity: ConnectivityManager
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastInterfaceName: String? = null

    /** Wakes the watch loop early: "the phone's network changed" or "test again now". */
    private val wake = Channel<Wake>(Channel.CONFLATED)

    // Battery: while the screen is off nobody is looking at speed numbers or the status, so background work slows down
    // or stops, and everything wakes up at once when the screen turns on.
    private val statsWake = Channel<Unit>(Channel.CONFLATED)

    /** The running DNS-tunnel helper (dnstt or Soar), when the picked server uses one. */
    @Volatile private var helper: TunnelHelper? = null
    private fun stopHelper() {
        val h = helper
        helper = null
        h?.stop()
    }

    private fun probeTimeout(profile: Profile) = if (profile.tunnel != null) TUNNEL_PROBE_TIMEOUT_MS else PROBE_TIMEOUT_MS

    /** Starts the helper for a DNS-tunnel server and returns the profile pointing at it. */
    private suspend fun startTunnel(profile: Profile): Profile {
        val tunnel = profile.tunnel ?: return profile
        stopHelper()
        VpnStatus.set(VpnState.Connecting("Starting the ${profile.protocol.uppercase()} tunnel"))
        updateNotification("Starting the tunnel...")
        val started = TunnelHelper.start(this, tunnel, freePort())
        helper = started
        val patch = buildMap<String, kotlinx.serialization.json.JsonElement> {
            put("server", kotlinx.serialization.json.JsonPrimitive("127.0.0.1"))
            put("server_port", kotlinx.serialization.json.JsonPrimitive(started.port))
            if (started.socksUser != null && started.socksPass != null) {
                put("username", kotlinx.serialization.json.JsonPrimitive(started.socksUser))
                put("password", kotlinx.serialization.json.JsonPrimitive(started.socksPass))
            }
        }
        return profile.copy(outbound = kotlinx.serialization.json.JsonObject(profile.outbound + patch))
    }
    private val ovpnEvents = Channel<Unit>(Channel.CONFLATED)
    private fun screenOn(): Boolean = getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Screen off: nobody reads the speed, so OpenVPN stops reporting it (no wake-ups, no notification posts).
            val seconds = if (intent?.action == Intent.ACTION_SCREEN_OFF) 0 else 2
            ovpn?.let { engine -> scope.launch(Dispatchers.IO) { engine.setByteCount(seconds) } }
            if (intent?.action == Intent.ACTION_SCREEN_OFF) return
            statsWake.trySend(Unit)
            ovpnEvents.trySend(Unit)
            wake.trySend(Wake.CHECK)
        }
    }

    // ---------------------------------------------------------------- Service

    override fun onCreate() {
        super.onCreate()
        DiagnosticLog.init(this)
        connectivity = getSystemService(ConnectivityManager::class.java)
        ProfileStore.init(this)
        NetworkMemory.init(this)
        ProfileHealth.init(this)
        QuarantineStore.init(this)
        ShareSettings.init(this)
        AppSettings.init(this)
        UserPrefs.init(this)
        app.smartvpn.data.SessionHistory.start(this)
        createChannel()
        val screenFilter = android.content.IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(screenReceiver, screenFilter)
        DiagnosticLog.event("APP", "service created")
        try {
            connectivity.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(),
                diagCallback,
            )
        } catch (e: Exception) {
            DiagnosticLog.error("NET", "Could not watch the network for the diagnostic log", e)
        }
    }

    // Read-only listener for the diagnostic log. It never changes behaviour: it only writes what Android reports,
    // and only when something differs from what it wrote last time for that network.
    private val diagLast = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var diagKey = ""

    private fun diagTransport(caps: NetworkCapabilities) = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        else -> "other"
    }

    private fun diagNetworkKey() {
        try {
            val key = NetworkKey.current(this)
            if (key != diagKey) {
                DiagnosticLog.event("NETKEY", "changed: ${diagKey.ifEmpty { "(none)" }} -> $key")
                diagKey = key
            }
        } catch (e: Exception) {
            // the label is only informational
        }
    }

    private val diagCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            DiagnosticLog.event("NET", "onAvailable net=$network")
            diagNetworkKey()
        }

        override fun onLost(network: Network) {
            diagLast.remove("c$network")
            diagLast.remove("l$network")
            DiagnosticLog.event("NET", "onLost net=$network")
            diagNetworkKey()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val summary = "transport=${diagTransport(caps)} validated=" +
                "${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} metered=" +
                "${!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)}"
            if (diagLast.put("c$network", summary) != summary) {
                DiagnosticLog.event("NET", "onCapabilitiesChanged net=$network $summary")
            }
        }

        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
            val v4 = lp.linkAddresses.count { it.address is java.net.Inet4Address }
            val v6 = lp.linkAddresses.count { it.address is java.net.Inet6Address }
            val default4 = lp.routes.any { it.isDefaultRoute && it.gateway is java.net.Inet4Address }
            val default6 = lp.routes.any { it.isDefaultRoute && it.gateway is java.net.Inet6Address }
            val mtu = if (Build.VERSION.SDK_INT >= 29) lp.mtu else 0
            val summary = "iface=${lp.interfaceName} addresses=v4:$v4/v6:$v6 defaultRoute=v4:$default4/v6:$default6 " +
                "dns=${lp.dnsServers.size} mtu=$mtu"
            if (diagLast.put("l$network", summary) != summary) {
                DiagnosticLog.event("NET", "onLinkPropertiesChanged net=$network $summary")
            }
            diagNetworkKey()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when {
            action == ACTION_CONNECT -> {
                goForeground("Connecting...")
                // Without an explicit config (tile, notification) the saved pick is used, never a silent reset.
                connect(
                    intent?.getStringExtra(EXTRA_PROFILE_ID)?.takeIf { it.isNotEmpty() }
                        ?: UserPrefs.state.value.selectedId.takeIf { it.isNotEmpty() && ProfileStore.find(it) != null },
                )
            }
            action == ACTION_DISCONNECT -> disconnect()
            action == ACTION_TEST -> testServers(intent?.getStringArrayExtra(EXTRA_TEST_IDS)?.toSet())
            action == ACTION_FASTEST -> wake.trySend(Wake.RETEST)
            action == ACTION_PAUSE -> pause()
            action == ACTION_RESUME -> {
                goForeground("Resuming...")
                connect(lastSelectedId ?: savedSessionProfile())
            }
            // Android restarted the service after closing the app (no intent), a reboot / update, or the
            // system's always-on VPN started it.
            action == null || action == ACTION_RESTORE || action == VpnService.SERVICE_INTERFACE -> {
                val restored = restore(alwaysOn = action == VpnService.SERVICE_INTERFACE)
                if (!restored) {
                    if (action == null) {
                        stopSelf()
                    } else {
                        // Started with startForegroundService, so a notification must be shown before stopping.
                        try { goForeground("ETERNAL") } catch (e: Exception) { /* nothing to show it for */ }
                        leaveForeground()
                    }
                }
            }
        }
        // Sticky only while the user wants the VPN on, so Disconnect really ends the service.
        return if (wantConnected) START_STICKY else START_NOT_STICKY
    }

    /** The config the last session started with, if it still exists; otherwise the user's saved pick. */
    private fun savedSessionProfile(): String? {
        val stored = ConnectIntent.profileId(this)
        val pick = UserPrefs.state.value.selectedId
        return planRestore(
            wanted = true,
            permissionGranted = true,
            storedId = stored,
            storedExists = stored.isNotEmpty() && ProfileStore.find(stored) != null,
            pickId = pick,
            pickExists = pick.isNotEmpty() && ProfileStore.find(pick) != null,
        ).profileId
    }

    /** Reconnects after Android brought the service back. Returns true when a session was started. */
    private fun restore(alwaysOn: Boolean): Boolean {
        val stored = ConnectIntent.profileId(this)
        val pick = UserPrefs.state.value.selectedId
        val plan = planRestore(
            wanted = ConnectIntent.wanted(this) || alwaysOn,
            permissionGranted = prepare(this) == null,
            storedId = stored,
            storedExists = stored.isNotEmpty() && ProfileStore.find(stored) != null,
            pickId = pick,
            pickExists = pick.isNotEmpty() && ProfileStore.find(pick) != null,
        )
        if (!plan.connect) {
            VpnStatus.log("Not reconnecting: ${plan.reason}")
            return false
        }
        VpnStatus.log(if (alwaysOn) "Always-on VPN started the service; reconnecting" else "Android restarted the service; reconnecting")
        try {
            goForeground("Reconnecting...")
        } catch (e: Exception) {
            // The system may refuse a notification here; the tunnel itself is still worth bringing back.
            VpnStatus.log("Could not show the notification: ${e.message}")
        }
        connect(plan.profileId)
        return true
    }

    override fun onRevoke() {
        // The user turned the VPN off in Android settings, or another VPN took over.
        VpnStatus.log("VPN permission revoked by the system")
        disconnect()
    }

    override fun onDestroy() {
        DiagnosticLog.event("APP", "service destroyed")
        try { unregisterReceiver(screenReceiver) } catch (e: IllegalArgumentException) { /* was not registered */ }
        try { connectivity.unregisterNetworkCallback(diagCallback) } catch (e: Exception) { /* was not registered */ }
        scope.coroutineContext[Job]?.cancel()
        stopBox()
        releaseKillSwitch()
        if (VpnStatus.state.value !is VpnState.Failed) {
            VpnStatus.set(VpnState.Disconnected)
        }
        super.onDestroy()
    }

    // ------------------------------------------------------- Connect / session

    private fun connect(selectedId: String?) {
        val fresh = !wantConnected
        wantConnected = true
        val mode = if (selectedId == null) "smart connect" else "fixed server"
        if (fresh) DiagnosticLog.beginSession("connect requested ($mode)")
        else DiagnosticLog.event("CONNECT", "connect requested again ($mode), session continues")
        lastSelectedId = selectedId
        ConnectIntent.setProfile(this, selectedId)
        ConnectIntent.setWanted(this, true)
        // Answer the tap at once; the steps below take a moment to start.
        VpnStatus.set(VpnState.Connecting("Connecting"))
        val previous = mainJob
        mainJob = scope.launch {
            previous?.cancelAndJoin()
            withContext(Dispatchers.IO) { stopBox() }
            sessionLoop(selectedId)
        }
    }

    /** Pause: tunnel off and internet open, but the pick stays and Resume brings it back. */
    private fun pause() {
        wantConnected = false
        ConnectIntent.setWanted(this, false)
        VpnStatus.set(VpnState.Paused)
        val previous = mainJob
        mainJob = scope.launch {
            previous?.cancelAndJoin()
            withContext(Dispatchers.IO) { stopBox() }
            releaseKillSwitch()
            VpnStatus.setFallbackNote(null)
            VpnStatus.log("Paused")
            VpnStatus.set(VpnState.Paused)
            updateNotification(null)
        }
    }

    private fun disconnect() {
        wantConnected = false
        ConnectIntent.setWanted(this, false)
        VpnStatus.set(VpnState.Disconnected)
        val previous = mainJob
        mainJob = scope.launch {
            previous?.cancelAndJoin()
            withContext(Dispatchers.IO) { stopBox() }
            releaseKillSwitch()
            VpnStatus.setFallbackNote(null)
            VpnStatus.log("Disconnected")
            VpnStatus.set(VpnState.Disconnected)
            leaveForeground()
        }
    }

    /**
     * Checks every server's config with sing-box itself, so one bad server cannot break the others.
     * [selectedId] is the user's fixed pick, if any -- it is never auto-quarantined by this check (HealthPolicy
     * exempts a selected/connected/recent/tunnel/Cisco profile), only excluded from this one attempt, since a
     * config that fails sing-box's own validation genuinely cannot connect regardless of who picked it.
     */
    private fun prepareEntries(all: List<Profile>, selectedId: String? = null): List<Entry> {
        LibboxSetup.ensure(this)
        val result = mutableListOf<Entry>()
        val connectedId = (VpnStatus.state.value as? VpnState.Connected)?.profileId
        for (profile in all) {
            val tag = "s${result.size}"
            // A config that was already checked in this run is not checked again, so a reconnect with many
            // servers does not repeat the same work.
            val cacheKey = profile.outbound.toString()
            val known = checkedConfigs[cacheKey]
            if (known == true) {
                result.add(Entry(profile, tag))
                continue
            }
            if (known == false) continue
            val server = EngineServer(tag, profile.outbound)
            try {
                val probeConfig = ConfigBuilder.buildMulti(
                    listOf(server), tag, LocalProxy(1080, "u", "p"), ClashApi(9090, "s"),
                    withTun = false,
                )
                Libbox.checkConfig(probeConfig)
                checkedConfigs[cacheKey] = true
                result.add(Entry(profile, tag))
            } catch (e: Throwable) {
                checkedConfigs[cacheKey] = false
                val reason = e.message ?: e.javaClass.simpleName
                VpnStatus.log("Skipped ${profile.name}: $reason")
                DiagnosticLog.error("ERROR", "Config check failed for ${profile.name}", e)
                // A rejection here is deterministic and network-independent (the config itself does not satisfy
                // the engine running today), unlike a live connection failure, so it bypasses HealthPolicy's
                // multi-network/multi-day streak gate (built for flaky live attempts) and is quarantined at once.
                // The profile is never deleted from ProfileStore and can always be restored from the quarantine list.
                if (!HealthPolicy.isExempt(profile, selectedId, connectedId)) {
                    QuarantineStore.add(profile.id, profile.name, "Rejected by the engine: $reason")
                }
            }
        }
        return result
    }

    /** Starts the engine with all servers. Throws when it cannot start. */
    private fun startEngine(list: List<Entry>, selected: Entry, withTun: Boolean) {
        val proxy = LocalProxy(freePort(), randomToken(8), randomToken(20))
        val api = ClashApi(freePort(), randomToken(24))
        try {
            LibboxSetup.ensure(this)
            val config = ConfigBuilder.buildMulti(
                list.map { EngineServer(it.tag, it.profile.outbound) },
                selected.tag, proxy, api, withTun = withTun, logLevel = "warn",
                share = ShareSettings.state.value.takeIf { it.enabled && withTun }
                    ?.let { ShareProxy(it.port, it.user, it.pass) },
                net = UserPrefs.state.value.let { NetOptions(it.dnsAddress(), it.dnsStrategy()) },
                excludePackage = if (helper != null) packageName else null,
            )
            val service = Libbox.newService(config, this)
            synchronized(boxLock) { box = service }
            local = proxy
            clash = ClashClient(api)
            entries = list
            service.start()
        } catch (e: Throwable) {
            stopBox()
            throw e
        }
    }

    private enum class Outcome { LOST, CANNOT_CONNECT, CONFIG_ERROR, CANCELLED }

    private fun noNetwork() = pickBestNetwork() == null

    /** The IP addresses (not names) of a profile's server, for the direct internet test. */
    private fun endpointsOf(profile: Profile): List<Pair<String, Int>> {
        val host = (profile.outbound["server"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return emptyList()
        val port = (profile.outbound["server_port"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: return emptyList()
        val isIp = host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        // A DNS-tunnel server is this phone's own helper (127.x), not a machine to test from outside.
        return if (isIp && !host.startsWith("127.")) listOf(host to port) else emptyList()
    }

    /**
     * A network is ready for a connection when it has a usable IP address and a default route. "Available" and the
     * INTERNET capability alone are not enough: right after a network appears it may have neither yet, and a connection
     * started then fails at once with "Network is unreachable". VALIDATED is deliberately not required (Android needs
     * seconds to validate, and some working networks never are).
     */
    private fun isPathReady(network: Network): Boolean {
        val properties = connectivity.getLinkProperties(network) ?: return false
        val hasAddress = properties.linkAddresses.any {
            val a = it.address
            !a.isLoopbackAddress && !a.isLinkLocalAddress && !a.isAnyLocalAddress
        }
        return hasAddress && properties.routes.any { it.isDefaultRoute }
    }

    private fun pathReady(): Boolean = pickBestNetwork()?.let { isPathReady(it) } == true

    /**
     * Waits (without a fixed delay) until some network can really carry a connection. If a network exists but never
     * becomes ready, gives up after [readyWaitMs] and returns false so the caller still tries, as before.
     */
    private suspend fun awaitPathReady(readyWaitMs: Long = 5_000L): Boolean {
        if (noNetwork()) awaitNetwork(0)
        if (pathReady()) {
            stage("LinkProperties ready (already)")
            return true
        }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { if (pathReady()) gate.complete(Unit) }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (pathReady()) gate.complete(Unit)
            }
        }
        connectivity.registerNetworkCallback(request, callback)
        try {
            if (pathReady() || withTimeoutOrNull(readyWaitMs) { gate.await() } != null) {
                val best = pickBestNetwork()
                val name = best?.let { connectivity.getLinkProperties(it)?.interfaceName }
                stage("LinkProperties ready on ${name ?: "?"}: IP address and default route present (${best?.let { describeNetwork(it) } ?: "?"})")
                return true
            }
            stage("LinkProperties not ready after $readyWaitMs ms (no IP address or default route), trying anyway")
            return false
        } finally {
            try { connectivity.unregisterNetworkCallback(callback) } catch (e: Exception) { }
        }
    }

    /**
     * True when a plain connection outside the tunnel succeeds on the real network. Used only after the VPN check failed,
     * to tell "the internet is down" (wait) from "this server is down" (switch). Several targets, so one blocked
     * address cannot make the internet look down.
     */
    private fun directInternetUp(extra: List<Pair<String, Int>>): Boolean {
        val network = pickBestNetwork() ?: return false
        for ((host, port) in extra + listOf("1.1.1.1" to 443, "8.8.8.8" to 443)) {
            val socket = java.net.Socket()
            try {
                protect(socket)
                network.bindSocket(socket)
                socket.connect(java.net.InetSocketAddress(host, port), 2_500)
                return true
            } catch (e: Exception) {
                // this target did not answer
            } finally {
                try { socket.close() } catch (e: Exception) { }
            }
        }
        return false
    }

    /** Suspends until a real (non-VPN) network with internet exists. No connection attempts happen meanwhile. */
    private suspend fun awaitNetwork(settleMs: Long = 600) {
        if (!noNetwork()) return
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                gate.complete(Unit)
            }
        }
        connectivity.registerNetworkCallback(request, callback)
        try {
            if (!noNetwork()) return
            gate.await()
            delay(settleMs) // let the new network settle before connecting
        } finally {
            try { connectivity.unregisterNetworkCallback(callback) } catch (e: Exception) { }
        }
    }

    /**
     * Keeps the user's intent alive: connect, and when the connection or the internet is lost wait for the
     * network and reconnect with growing pauses. Stops after [Backoff.MAX_ATTEMPTS] failures in a row.
     */
    private suspend fun sessionLoop(selectedId: String?) {
        var everConnected = false
        var failures = 0
        while (currentCoroutineContext().isActive && wantConnected) {
            if (noNetwork()) {
                VpnStatus.log("No internet, waiting for a network")
                VpnStatus.set(VpnState.Connecting(STEP_WAITING_FOR_INTERNET))
                updateNotification("Waiting for the internet...")
                awaitNetwork()
                VpnStatus.log("Network is back")
            }
            when (runSessionOnce(selectedId)) {
                Outcome.CANCELLED, Outcome.CONFIG_ERROR -> return
                Outcome.LOST -> {
                    everConnected = true
                    failures = 0
                }
                Outcome.CANNOT_CONNECT -> {
                    if (!everConnected) {
                        fail(
                            if (selectedId == null) "No config worked within the time limit"
                            else "Could not connect with this config",
                        )
                        return
                    }
                    failures++
                }
            }
            currentCoroutineContext().ensureActive()
            if (!wantConnected) return
            if (failures >= Backoff.MAX_ATTEMPTS) {
                fail("Could not reconnect. Tap Connect to try again.")
                return
            }
            if (UserPrefs.state.value.killSwitch) engageKillSwitch()
            VpnStatus.set(VpnState.Connecting("Connection lost, reconnecting"))
            updateNotification("Reconnecting...")
            if (quickRestart) quickRestart = false else delay(Backoff.delayMs(failures))
        }
    }

    /** One connection round for the saved pick (or Smart Connect when [selectedId] is null). */
    private suspend fun runSessionOnce(selectedId: String?): Outcome {
        val smart = selectedId == null
        val settings = AppSettings.state.value
        val everything = ProfileStore.profiles.value
        if (everything.isEmpty()) {
            fail("Add a config first", block = false)
            return Outcome.CONFIG_ERROR
        }
        val pick = if (smart) null else everything.firstOrNull { it.id == selectedId }
        if (!smart && pick == null) {
            fail("The selected config no longer exists. Pick another one.", block = false)
            return Outcome.CONFIG_ERROR
        }
        if (pick != null && pick.isCisco) {
            fail("Cisco configs open in Cisco Secure Client", block = false)
            return Outcome.CONFIG_ERROR
        }
        // Smart Connect uses the configs switched on in Settings, the TCP/UDP choice, and skips anything
        // HealthPolicy already quarantined as dead. A picked config is used exactly as picked -- quarantine never
        // blocks a fixed choice, it only keeps Smart Connect from endlessly retrying a server judged not working.
        val quarantined = QuarantineStore.all().map { it.profileId }.toSet()
        val pool = if (smart) usableProfiles(everything, settings, quarantined) else listOf(pick!!)
        if (pool.isEmpty()) {
            fail("No config matches your Settings (check the config list and TCP/UDP)", block = false)
            return Outcome.CONFIG_ERROR
        }
        VpnStatus.setFallbackNote(null)

        val budgetMs = if (settings.timeoutSec == 0) Long.MAX_VALUE else settings.timeoutSec * 1000L
        val startedAt = SystemClock.elapsedRealtime()
        val others = if (smart) emptyList() else usableProfiles(everything, settings, quarantined).filter { it.id != pick!!.id }
        val useFallback = !smart && UserPrefs.state.value.fallback && others.isNotEmpty()

        // Phase 1: the pick. With a fallback available it gets half of the time limit (20 s when unlimited).
        val phase1 = if (!useFallback) budgetMs else if (budgetMs == Long.MAX_VALUE) 20_000L else budgetMs / 2
        runPool(pool, selectedId, smart, phase1)?.let { return it }

        // Phase 2: the saved pick failed, so use the fastest other config. The pick itself is never changed.
        if (useFallback && currentCoroutineContext().isActive) {
            val note = "${pick!!.name} is not available. Using the fastest working config instead."
            VpnStatus.log(note)
            VpnStatus.setFallbackNote(note)
            val left = if (budgetMs == Long.MAX_VALUE) Long.MAX_VALUE else maxOf(budgetMs - (SystemClock.elapsedRealtime() - startedAt), 5_000L)
            runPool(others, null, true, left)?.let { return it }
            VpnStatus.setFallbackNote(null)
        }
        withContext(Dispatchers.IO) { stopBox() }
        return Outcome.CANNOT_CONNECT
    }

    /**
     * Tries a group of configs until one connects or [budgetMs] runs out.
     * Returns null when nothing connected; otherwise the outcome after the connection ended.
     */
    private suspend fun runPool(pool: List<Profile>, selectedId: String?, smart: Boolean, budgetMs: Long): Outcome? {
        val singboxPool = pool.filter { !it.isOpenVpn && !it.isCisco }
        val ovpnPool = pool.filter { it.isOpenVpn }
        val startedAt = SystemClock.elapsedRealtime()
        fun timeLeft(): Long =
            if (budgetMs == Long.MAX_VALUE) Long.MAX_VALUE else budgetMs - (SystemClock.elapsedRealtime() - startedAt)

        var attempt = 0
        while (currentCoroutineContext().isActive) {
            attempt++
            val networkKey = NetworkKey.current(this)
            VpnStatus.set(VpnState.Connecting(if (attempt == 1) "Connecting" else "Trying again (round $attempt)"))
            updateNotification("Connecting...")

            if (singboxPool.isNotEmpty()) {
                val outcome = trySingbox(singboxPool, selectedId, networkKey, smart, timeLeft())
                if (outcome == SessionEnd.CONNECTED_THEN_LOST) return Outcome.LOST
                if (outcome == SessionEnd.CANCELLED) return Outcome.CANCELLED
            }
            if (VpnStatus.state.value !is VpnState.Connected && ovpnPool.isNotEmpty()) {
                val outcome = tryOpenVpn(ovpnPool, networkKey, timeLeft(), selectedId)
                if (outcome == SessionEnd.CONNECTED_THEN_LOST) return Outcome.LOST
                if (outcome == SessionEnd.CANCELLED) return Outcome.CANCELLED
            }
            if (timeLeft() <= 0) break
            VpnStatus.log("No config worked, retrying")
            delay(minOf(2000L, maxOf(timeLeft(), 200L)))
            if (timeLeft() <= 0) break
        }
        if (!currentCoroutineContext().isActive) return Outcome.CANCELLED
        return null
    }

    private enum class SessionEnd { NO_SERVER, CONNECTED_THEN_LOST, CANCELLED }

    /** One round with the sing-box servers: start the engine, ping, connect, then watch. */
    private suspend fun trySingbox(
        pool: List<Profile>,
        selectedId: String?,
        networkKey: String,
        smart: Boolean,
        timeLeftMs: Long,
    ): SessionEnd {
        val ready = try {
            pool.map { if (it.tunnel != null) startTunnel(it) else it }
        } catch (e: kotlinx.coroutines.CancellationException) {
            stopHelper()
            throw e
        } catch (e: Exception) {
            VpnStatus.log("Could not start the tunnel: ${e.message ?: e.javaClass.simpleName}")
            DiagnosticLog.error("ERROR", "Tunnel helper start failed", e)
            stopHelper()
            return SessionEnd.NO_SERVER
        }
        val list = withContext(Dispatchers.IO) { prepareEntries(ready, selectedId) }
        if (list.isEmpty()) { stopHelper(); return SessionEnd.NO_SERVER }
        val fixed = if (smart) null else list.firstOrNull { it.profile.id == selectedId }
        if (!smart && fixed == null) { stopHelper(); return SessionEnd.NO_SERVER }
        val remembered = NetworkMemory.order(networkKey, list.map { it.profile })
            .firstOrNull()?.let { p -> list.first { it.profile.id == p.id } }
        val start = fixed ?: remembered ?: list.first()
        VpnStatus.log("Network: $networkKey, ${list.size} server(s)")

        try {
            withContext(Dispatchers.IO) { startEngine(list, start, withTun = true) }
        } catch (e: Throwable) {
            VpnStatus.log("Could not start: ${e.message ?: e.javaClass.simpleName}")
            DiagnosticLog.error("ERROR", "Engine start failed", e)
            return SessionEnd.NO_SERVER
        }
        currentCoroutineContext().ensureActive()
        VpnStatus.setTraffic(Traffic())
        VpnStatus.setIp(null)
        startStats()

        val pingMs = timeLeftMs.coerceIn(3000L, 5000L).toInt()
        var current: Entry? =
            if (smart) chooseFastest(list, networkKey, null, pingMs, measureSpeed = true, selectedId)
            else verifyFixed(start, networkKey, selectedId)
        if (current == null) {
            withContext(Dispatchers.IO) { stopBox() }
            return SessionEnd.NO_SERVER
        }
        announce(current)
        watchSingbox(list, current, smart, selectedId)
        return SessionEnd.CONNECTED_THEN_LOST
    }

    /**
     * Right after a network change or return, checks the tunnel every quarter second with short timeouts (1.5 s) and returns
     * the round trip as soon as it works, so the app turns "Connected" again within a moment. Gives up after
     * [maxMs] (or when the network disappears again); the normal, slower checks take over.
     */
    private suspend fun quickRecover(proxy: LocalProxy, slow: Boolean = false, windowMs: Long = if (slow) 60_000L else 20_000L): Long? {
        val end = SystemClock.elapsedRealtime() + windowMs
        while (currentCoroutineContext().isActive && SystemClock.elapsedRealtime() < end) {
            if (noNetwork()) return null
            val ms = withContext(Dispatchers.IO) { if (slow) Prober.probe(proxy, 10_000L, 11_000L) else Prober.probe(proxy, 1_500L, 2_000L) }
            if (ms != null) return ms
            delay(250)
        }
        return null
    }

    /** Watches the live sing-box connection until it is lost for good (then fails) or the user stops it. */
    private suspend fun watchSingbox(list: List<Entry>, first: Entry, smart: Boolean, selectedId: String?) {
        var current = first
        var failures = 0
        var gaveUpWaiting = false
        var networkKey = NetworkKey.current(this)
        releaseKillSwitch()
        wake.tryReceive()
        while (currentCoroutineContext().isActive) {
            var reason: Wake? = null
            var recoverNow = false
            if (noNetwork()) {
                // No internet at all. Do nothing: no probes, no server tests, no rebuild. The engine stays up and
                // picks the new network by itself; one check follows as soon as a network is back.
                VpnStatus.set(VpnState.Connecting(STEP_WAITING_FOR_INTERNET))
                updateNotification("Waiting for the internet...")
                failures = 0
                awaitNetwork(120)
                VpnStatus.log("Network is back, checking the connection")
                recoverNow = true
            } else {
                reason = withTimeoutOrNull(if (failures > 0) 4_000L else if (screenOn()) 45_000L else 600_000L) { wake.receive() }
                // The internet went away while we slept: no check can work, the top of the loop handles it.
                if (reason != null && noNetwork()) continue
                if (reason == Wake.NETWORK) recoverNow = true
            }

            if (recoverNow) {
                val quickProxy = local ?: return
                VpnStatus.set(VpnState.Connecting("Reconnecting"))
                updateNotification("Reconnecting...")
                val isTunnel = current.profile.tunnel != null
                // After the network returns, a healthy engine answers within a second or two. If it does not, its old
                // server connection is dead: restart the engine at once (like the OpenVPN app does) instead of waiting.
                val back = quickRecover(quickProxy, isTunnel, if (isTunnel) 60_000L else 4_000L)
                // The local proxy answering is necessary but not sufficient: it only proves sing-box's own loopback
                // inbound can reach the outbound, not that the Android TUN interface real app traffic uses is
                // actually carrying anything. A real, OS-level, VPN-network-bound connection must also be answered
                // before this is shown as Connected again (see confirmTunnelTraffic/boundTunnelProbe).
                val recoverProof = if (back != null) tunnelProvenEndToEnd() else null
                if (recoverProof is Proof.Ok) {
                    failures = 0
                    gaveUpWaiting = false
                    VpnStatus.set(VpnState.Connected(current.profile.id, current.profile.name, back!!))
                    updateNotification(null)
                    VpnStatus.log("Connection is back")
                    continue
                }
                if (recoverProof != null) {
                    // This specific case (loopback recovered, real tunnel didn't) used to be silently absorbed by the
                    // restart below with no health record at all -- recorded now so a profile that keeps doing this
                    // can eventually be quarantined, the same as every other real failure.
                    networkKey = NetworkKey.current(this)
                    recordHealth(current.profile.id, current.profile.name, networkKey, recoverProof.toAttemptResult(), selectedId)
                    VpnStatus.log("The local test recovered but the VPN tunnel itself is not carrying traffic yet, treating it as still down")
                }
                if (noNetwork()) continue
                if (!isTunnel) {
                    VpnStatus.log("The tunnel did not come back by itself, restarting it")
                    quickRestart = true
                    withContext(Dispatchers.IO) { stopBox() }
                    return
                }
            }

            if (reason == Wake.RETEST && smart) {
                networkKey = NetworkKey.current(this)
                val better = chooseFastest(list, networkKey, null, 5000, measureSpeed = true, selectedId)
                if (better == null) {
                    withContext(Dispatchers.IO) { stopBox() }
                    VpnStatus.log("None of the configs worked")
                    return
                }
                current = better
                announce(better)
                failures = 0
                continue
            }

            val proxy = local ?: return
            val probeMs = probeTimeout(current.profile)
            val latency = withContext(Dispatchers.IO) {
                Prober.probe(proxy, probeMs, if (current.profile.tunnel != null) probeMs else Long.MAX_VALUE)
            }
            if (latency != null) {
                failures = 0
                gaveUpWaiting = false
                VpnStatus.set(VpnState.Connected(current.profile.id, current.profile.name, latency))
                continue
            }
            if (noNetwork()) {
                // The internet went away while we were checking; that says nothing about the server.
                failures = 0
                continue
            }
            // The check failed, so do not keep showing "Connected" while we find out why.
            if (VpnStatus.state.value is VpnState.Connected) VpnStatus.set(VpnState.Connecting("Checking the connection"))
            // Is the internet itself down (router or provider), or only this server? Ask the real network directly.
            val internetUp = withContext(Dispatchers.IO) { directInternetUp(endpointsOf(current.profile)) }
            if (!internetUp && !gaveUpWaiting) {
                VpnStatus.log("The internet looks down. Waiting quietly, no server tests")
                VpnStatus.set(VpnState.Connecting(STEP_WAITING_FOR_INTERNET))
                updateNotification("Waiting for the internet...")
                var waited = 0L
                while (currentCoroutineContext().isActive && waited < OUTAGE_WAIT_CAP_MS) {
                    delay(OUTAGE_POLL_MS)
                    waited += OUTAGE_POLL_MS
                    if (noNetwork()) break
                    if (withContext(Dispatchers.IO) { directInternetUp(endpointsOf(current.profile)) }) break
                }
                // If the wait ran out, treat the next failure as a real server problem (the direct test may be wrong here).
                if (waited >= OUTAGE_WAIT_CAP_MS) gaveUpWaiting = true
                VpnStatus.log("Checking the connection again")
                failures = 0
                wake.trySend(Wake.CHECK)
                continue
            }
            failures++
            VpnStatus.log("Health check failed ($failures/2)")
            if (failures < 2) continue

            // The connection stopped carrying traffic.
            networkKey = NetworkKey.current(this)
            NetworkMemory.record(networkKey, current.profile.id, false)
            recordHealth(current.profile.id, current.profile.name, networkKey, AttemptResult.HARD_FAIL, selectedId)
            if (!smart) {
                withContext(Dispatchers.IO) { stopBox() }
                VpnStatus.log("Connection lost")
                return
            }
            VpnStatus.log("Connection lost on ${current.profile.name}, testing the others")
            val next = chooseFastest(list, networkKey, current, 5000, selectedId = selectedId)
            if (next == null) {
                withContext(Dispatchers.IO) { stopBox() }
                VpnStatus.log("None of the configs worked on this network")
                return
            }
            current = next
            announce(next)
            failures = 0
        }
    }

    // ------------------------------------------------------------- OpenVPN

    private var ovpn: OpenVpnEngine? = null

    /** Tries each OpenVPN server in turn. Returns when connected-and-lost, cancelled, or none worked. */
    private suspend fun tryOpenVpn(pool: List<Profile>, networkKey: String, timeLeftMs: Long, selectedId: String?): SessionEnd {
        if (!OpenVpnEngine.isAvailable(this)) {
            VpnStatus.log("OpenVPN engine is not included in this build")
            return SessionEnd.NO_SERVER
        }
        val order = NetworkMemory.order(networkKey, pool)
        for (profile in order) {
            currentCoroutineContext().ensureActive()
            VpnStatus.set(VpnState.Connecting("OpenVPN: ${profile.name}"))
            updateNotification("OpenVPN: ${profile.name}")
            val perServerMs = if (timeLeftMs == Long.MAX_VALUE) 40_000L else timeLeftMs.coerceIn(8_000L, 40_000L)

            val engine = OpenVpnEngine(
                context = this,
                profile = profile,
                newBuilder = { Builder() },
                protectSocket = { protect(it) },
                onBytes = { down, up -> onOvpnBytes(down, up) },
                onReconnecting = { ovpnEvents.trySend(Unit) },
                onState = { state ->
                    when (state) {
                        "TCP_CONNECT" -> { tcpAttempts++; stage("TCP connection attempt #$tcpAttempts") }
                        "WAIT" -> stage("TCP connected, waiting for the server's first answer")
                        "CONNECTED" -> stage("OpenVPN CONNECTED")
                        else -> stage("OpenVPN state $state")
                    }
                    // Whoever waits for OpenVPN (start wait, recovery wait) wakes up on the event itself.
                    if (state == "CONNECTED" || state == "RECONNECTING" || state == "EXITING" || state == "AUTH_FAILED") ovpnEvents.trySend(Unit)
                },
            )
            ovpn = engine
            engine.networkReady = { pathReady() }
            lastOvpnBytes = null
            connectedNetwork = null
            linkLost = false
            stage("starting OpenVPN program for ${profile.name}")
            // The hold is released by the network callbacks the moment a network is ready; this loop only sleeps until
            // OpenVPN reports a state (or one second passes as a safety net), it does not poll.
            val startCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (pathReady()) engine.onNetworkAvailable()
                    ovpnEvents.trySend(Unit)
                }
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    if (pathReady()) engine.releasePendingHold()
                }
            }
            val startRequest = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            ovpnEvents.tryReceive() // forget old signals
            connectivity.registerNetworkCallback(startRequest, startCallback)
            try {
                withContext(Dispatchers.IO) { engine.start() }
                val startedAt = SystemClock.elapsedRealtime()
                val until = startedAt + perServerMs
                while (currentCoroutineContext().isActive && !engine.connected && engine.failure == null &&
                    !engine.ended && SystemClock.elapsedRealtime() < until
                ) {
                    if (engine.holdWaiting) {
                        if (pathReady()) engine.releasePendingHold()
                        // A network exists but never got an address or route: try anyway after 5 s, as before.
                        else if (!noNetwork() && SystemClock.elapsedRealtime() - startedAt > 5_000L) engine.onNetworkAvailable()
                    }
                    withTimeoutOrNull(1_000L) { ovpnEvents.receive() }
                }
            } finally {
                try { connectivity.unregisterNetworkCallback(startCallback) } catch (e: IllegalArgumentException) { /* already gone */ }
            }
            if (!currentCoroutineContext().isActive) return SessionEnd.CANCELLED

            if (!engine.connected) {
                VpnStatus.log("OpenVPN ${profile.name}: ${engine.failure ?: "no answer in time"}")
                NetworkMemory.record(networkKey, profile.id, false)
                recordHealth(profile.id, profile.name, networkKey, AttemptResult.HARD_FAIL, selectedId)
                withContext(Dispatchers.IO) { engine.stop() }
                ovpn = null
                continue
            }

            // OpenVPN says CONNECTED. That alone proves nothing, so "Connected" is shown only after a connection bound to
            // the VPN network has been answered. There is no unbound fallback: a test that could leave around the
            // tunnel would turn a broken tunnel into a false "Connected".
            val proof = withContext(Dispatchers.IO) { confirmTunnelTraffic() }
            val latency = (proof as? Proof.Ok)?.ms
            if (latency == null) {
                VpnStatus.log("OpenVPN ${profile.name}: connected but traffic could not be confirmed (${describeProof(proof)}), not shown as Connected")
                if (proof is Proof.NoTraffic) {
                    NetworkMemory.record(networkKey, profile.id, false)
                    recordHealth(profile.id, profile.name, networkKey, AttemptResult.HARD_FAIL, selectedId)
                } else {
                    // CannotVerify (no VPN network visible yet, bind refused, no route to the test addresses) says
                    // nothing about this server -- it is an environment/timing problem, not a dead config.
                    recordHealth(profile.id, profile.name, networkKey, AttemptResult.INCONCLUSIVE, selectedId)
                }
                withContext(Dispatchers.IO) { engine.stop() }
                ovpn = null
                continue
            }
            recordConnectedNetwork(engine)
            NetworkMemory.record(networkKey, profile.id, true)
            currentName = profile.name
            VpnStatus.set(VpnState.Connected(profile.id, profile.name, latency))
            VpnStatus.log("Connected via ${profile.name} (OpenVPN)")
            stage("new OpenVPN program connected and traffic confirmed")
            outageOver()
            VpnStatus.setTraffic(Traffic())
            updateNotification(null)
            refreshIp(direct = true)

            // Watch. Nothing here polls: the loop sleeps until the system reports a network change or the screen turns
            // on, and otherwise checks the traffic every 15 seconds (screen on) or 90 seconds (screen off).
            // OpenVPN keeps its UDP socket on the network it started on, so after the internet drops or the network
            // changes, the quickest reliable recovery is to start it again, not to wait for it to notice.
            var failures = 0
            var networkProblem = false
            val watchStartedAt = SystemClock.elapsedRealtime()
            val netCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // Registering a callback reports the networks that already exist at once; that is not a return.
                    if (netBackAt == 0L && SystemClock.elapsedRealtime() - watchStartedAt > 1_500L) {
                        val now = SystemClock.elapsedRealtime()
                        if (netLostAt == 0L) netLostAt = now
                        netBackAt = now
                        tcpAttempts = 0
                        stage("network available: ${describeNetwork(network)}")
                    }
                    if (pathReady()) engine.onNetworkAvailable()
                    ovpnEvents.trySend(Unit)
                }
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    if (pathReady()) engine.releasePendingHold()
                }
                override fun onLost(network: Network) {
                    if (network == connectedNetwork) {
                        // The network OpenVPN's socket lives on is gone, even if another one is up already or this one
                        // is back before the loop looks: that socket is dead and needs a restart.
                        linkLost = true
                        stage("the network OpenVPN uses was lost (net ${network.networkHandle})")
                    }
                    if (netLostAt == 0L && netBackAt == 0L) {
                        netLostAt = SystemClock.elapsedRealtime()
                        stage("network lost (net ${network.networkHandle})")
                    }
                    ovpnEvents.trySend(Unit)
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (netBackAt != 0L && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        stage("Android confirms the network has internet")
                    }
                }
            }
            val netRequest = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            ovpnEvents.tryReceive() // forget old signals
            connectivity.registerNetworkCallback(netRequest, netCallback)
            var pendingEvent = false
            var reconnectingSince = 0L
            var internetBackAt = 0L
            var nudged = false
            var liveKey = networkKey
            // Called by selfRecovered() on every wake-up while OpenVPN is reconnecting by itself. Sends the one soft restart of
            // this outage once OpenVPN has been silent for 5 s (the immediate call after the network returned may have been
            // too early for that). Never sends a second one: [nudged] is shared with the immediate calls.
            val stallRescue: () -> Boolean = rescue@{
                if (nudged || engine.silentForMs() < 5_000L) return@rescue false
                if (!engine.requestSoftRestart("the internet works but OpenVPN reported nothing for 5 s", 5_000L, true)) return@rescue false
                nudged = true
                stage("OpenVPN was stuck while reconnecting, soft restart (SIGUSR1) sent (${engine.describeState()})")
                true
            }
            try {
                while (currentCoroutineContext().isActive) {
                    if (!pendingEvent) {
                        // Network changes and OpenVPN's own "link dropped" report wake this loop at once, so the
                        // timers below only back them up and can be long (every wake-up costs battery).
                        val downFor = if (reconnectingSince == 0L) 0L else SystemClock.elapsedRealtime() - reconnectingSince
                        val wait = when {
                            engine.reconnecting -> when {
                                downFor < 30_000L -> if (screenOn()) 1_000L else 3_000L
                                downFor < 300_000L -> 5_000L
                                else -> 15_000L
                            }
                            failures > 0 -> 5_000L
                            screenOn() -> 45_000L
                            else -> 1_800_000L
                        }
                        withTimeoutOrNull(wait) { ovpnEvents.receive() }
                    }
                    pendingEvent = false
                    if (engine.holdWaiting) {
                        if (pathReady()) engine.releasePendingHold()
                        // A network exists but never got an address or route: go on anyway after 5 s.
                        else if (!noNetwork() && engine.holdWaitingMs > 5_000L) engine.onNetworkAvailable()
                    }
                    if (noNetwork()) {
                        // No internet: wait quietly (no probes), then start OpenVPN again on the network that comes back.
                        VpnStatus.set(VpnState.Connecting(STEP_WAITING_FOR_INTERNET))
                        updateNotification("Waiting for the internet...")
                        awaitPathReady()
                        engine.onNetworkAvailable()
                        stage("a network is back, OpenVPN link is ${if (engine.reconnecting) "known to be down, it reconnects by itself" else "not reported down"}")
                        stage("OpenVPN state: ${engine.describeState()}")
                        val connectsBefore = engine.connectCount
                        var nudgeSent = false
                        // OpenVPN that already knows its link is down retries by itself the moment the hold is
                        // released; another signal would throw away a connection that is being made. Only a link
                        // OpenVPN still believes is up (a dead TCP socket after a network switch) needs one nudge.
                        if (!nudged) {
                            nudgeSent = engine.requestSoftRestart("the old link may be dead after the network returned", 5_000L)
                            if (nudgeSent) {
                                nudged = true
                                stage("OpenVPN still believes the old link is up, soft restart (SIGUSR1) sent")
                            }
                        }
                        // The same OpenVPN program is still alive and retrying, with its tunnel open. Let it finish
                        // the job: a fresh program has to start, resolve and log in again, which is much slower.
                        if (selfRecovered(engine, 10_000L, if (nudgeSent) connectsBefore else -1, stallRescue)) {
                            stage("OpenVPN reports connected, checking that traffic flows")
                            if (tunnelCarriesTraffic(engine)) {
                                stage("traffic through the tunnel confirmed, same OpenVPN program")
                                outageOver()
                                VpnStatus.log("OpenVPN reconnected by itself")
                                VpnStatus.set(VpnState.Connected(profile.id, profile.name, proofMs))
                                liveKey = NetworkKey.current(this)
                                reconnectingSince = 0L
                                internetBackAt = 0L
                                pendingEvent = true
                                continue
                            }
                            VpnStatus.log("OpenVPN says it is connected but the tunnel carries no traffic, restarting it")
                            networkProblem = true
                            break
                        }
                        stage("OpenVPN did not recover in time (${engine.describeState()}), starting a new OpenVPN program")
                        VpnStatus.log("Network is back, restarting OpenVPN on it")
                        networkProblem = true
                        break
                    }
                    val now = NetworkKey.current(this)
                    // onLost can be missed or arrive after the loop looked: a network object Android no longer knows is lost too.
                    val socketNetworkLost = linkLost || connectedNetwork?.let { connectivity.getNetworkCapabilities(it) == null } == true
                    if (socketNetworkLost ||
                        (now != liveKey && now != "offline" && !now.endsWith("unknown") && !liveKey.endsWith("unknown"))
                    ) {
                        linkLost = false
                        connectedNetwork = null
                        stage(if (socketNetworkLost) "the network OpenVPN's socket was on went away and came back" else "the network changed (${liveKey.substringBefore(':')} to ${now.substringBefore(':')})")
                        awaitPathReady()
                        engine.onNetworkAvailable()
                        stage("OpenVPN state: ${engine.describeState()}")
                        val connectsBefore = engine.connectCount
                        var nudgeSent = false
                        // OpenVPN that already knows its link is down retries by itself the moment the hold is
                        // released; another signal would throw away a connection that is being made. Only a link
                        // OpenVPN still believes is up (a dead TCP socket after a network switch) needs one nudge.
                        if (!nudged) {
                            nudgeSent = engine.requestSoftRestart("the old link may be dead after the network returned", 5_000L)
                            if (nudgeSent) {
                                nudged = true
                                stage("OpenVPN still believes the old link is up, soft restart (SIGUSR1) sent")
                            }
                        }
                        if (selfRecovered(engine, 10_000L, if (nudgeSent) connectsBefore else -1, stallRescue)) {
                            stage("OpenVPN reports connected, checking that traffic flows")
                            if (tunnelCarriesTraffic(engine)) {
                                stage("traffic through the tunnel confirmed, same OpenVPN program")
                                outageOver()
                                VpnStatus.log("OpenVPN reconnected by itself")
                                VpnStatus.set(VpnState.Connected(profile.id, profile.name, proofMs))
                                liveKey = now
                                reconnectingSince = 0L
                                internetBackAt = 0L
                                pendingEvent = true
                                continue
                            }
                            VpnStatus.log("OpenVPN says it is connected but the tunnel carries no traffic, restarting it")
                            networkProblem = true
                            break
                        }
                        stage("OpenVPN did not recover in time (${engine.describeState()}), starting a new OpenVPN program")
                        VpnStatus.log("The network changed, restarting OpenVPN on it")
                        networkProblem = true
                        break
                    }
                    if (engine.ended || engine.failure != null) {
                        VpnStatus.log("OpenVPN connection ended: ${engine.failure ?: "closed"}")
                        break
                    }
                    if (engine.reconnecting) {
                        // OpenVPN itself reports within a second that the link to the server is gone. Say so at once
                        // (never keep showing "Connected"), and do not run slow checks while it is down.
                        if (reconnectingSince == 0L) {
                            reconnectingSince = SystemClock.elapsedRealtime()
                            VpnStatus.log("The link to the server dropped")
                        }
                        if (VpnStatus.state.value is VpnState.Connected) {
                            VpnStatus.set(VpnState.Connecting("Reconnecting"))
                            updateNotification("Reconnecting...")
                        }
                        val check = waitOrNetworkEvent { directInternetUp(endpointsOf(profile)) }
                        if (check.interrupted) { pendingEvent = true; continue }
                        if (check.value == true) {
                            // The internet works again. OpenVPN normally reconnects within a few seconds on its own and
                            // keeps its tunnel; only if it has not by then is it started fresh.
                            val at = SystemClock.elapsedRealtime()
                            if (internetBackAt == 0L) internetBackAt = at
                            engine.releasePendingHold()
                            // OpenVPN is reconnecting by itself and is left alone while it reports progress. If it has said
                            // nothing for 5 s although the internet works, it is stuck inside its own connection wait: ONE soft
                            // restart per outage frees it. Only if that does not help either is a new program started.
                            if (!nudged && at - internetBackAt >= 3_000L &&
                                engine.requestSoftRestart("the internet works but OpenVPN reported nothing for 5 s", 5_000L, true)
                            ) {
                                nudged = true
                                stage("OpenVPN was stuck while reconnecting, soft restart (SIGUSR1) sent (${engine.describeState()})")
                            }
                            if (at - internetBackAt >= (if (nudged) 16_000L else 10_000L)) {
                                stage("OpenVPN still not connected (${engine.describeState()})")
                                VpnStatus.log("The internet is back but OpenVPN did not reconnect, restarting it")
                                networkProblem = true
                                break
                            }
                        } else {
                            internetBackAt = 0L
                            VpnStatus.set(VpnState.Connecting(STEP_WAITING_FOR_INTERNET))
                            updateNotification("Waiting for the internet...")
                        }
                        continue
                    }
                    reconnectingSince = 0L
                    internetBackAt = 0L
                    nudged = false
                    val probe = waitOrNetworkEvent { boundTunnelProbe() }
                    if (probe.interrupted) { pendingEvent = true; continue }
                    val ms = (probe.value as? Proof.Ok)?.ms
                    if (ms != null) {
                        failures = 0
                        VpnStatus.set(VpnState.Connected(profile.id, profile.name, ms))
                    } else {
                        failures++
                        // Show the truth while we find out why, and check whether the internet itself is down.
                        if (VpnStatus.state.value is VpnState.Connected) VpnStatus.set(VpnState.Connecting("Checking the connection"))
                        val check = waitOrNetworkEvent { directInternetUp(endpointsOf(profile)) }
                        if (check.interrupted) { pendingEvent = true; continue }
                        if (check.value != true) {
                            VpnStatus.set(VpnState.Connecting(STEP_WAITING_FOR_INTERNET))
                            updateNotification("Waiting for the internet...")
                            failures = 0
                        } else if (failures >= 2) {
                            VpnStatus.log("OpenVPN stopped carrying traffic")
                            break
                        }
                    }
                }
            } finally {
                try { connectivity.unregisterNetworkCallback(netCallback) } catch (e: IllegalArgumentException) { /* already gone */ }
            }
            if (!currentCoroutineContext().isActive) return SessionEnd.CANCELLED
            // A dropped network says nothing about the server, so it does not count against it.
            if (!networkProblem) {
                NetworkMemory.record(networkKey, profile.id, false)
                recordHealth(profile.id, profile.name, networkKey, AttemptResult.HARD_FAIL, selectedId)
            } else {
                quickRestart = true
                recordHealth(profile.id, profile.name, networkKey, AttemptResult.INCONCLUSIVE, selectedId)
            }
            withContext(Dispatchers.IO) { engine.stop(fast = networkProblem) }
            ovpn = null
            withContext(Dispatchers.IO) { stopBox() }
            VpnStatus.log("Connection lost")
            return SessionEnd.CONNECTED_THEN_LOST
        }
        return SessionEnd.NO_SERVER
    }

    /**
     * True when OpenVPN, which already knows its link to the server is down, brings it back by itself within [ms].
     * When it does not know (nothing was reported), this is false and the caller restarts it as before.
     */
    private suspend fun selfRecovered(
        engine: OpenVpnEngine,
        ms: Long,
        connectsBefore: Int = -1,
        stallNudge: (() -> Boolean)? = null,
    ): Boolean {
        // [connectsBefore] >= 0: we just told a link that still looked up to reconnect, so wait for a NEW connection.
        var newConnectionAfter = connectsBefore
        if (newConnectionAfter < 0 && !engine.reconnecting) return false
        var deadline = SystemClock.elapsedRealtime() + ms
        while (currentCoroutineContext().isActive) {
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0L) return false
            withTimeoutOrNull(minOf(left, 1_000L)) { ovpnEvents.receive() }
            if (engine.ended || engine.failure != null) return false
            // OpenVPN reconnects by itself and no restart was sent yet: if it goes quiet for 5 s, [stallNudge] sends the one
            // soft restart. This runs on every wake-up (an event, or at the latest after 1 s), so a restart that was too early
            // at the moment the network returned is simply tried again once the 5 s are over.
            if (stallNudge != null && newConnectionAfter < 0 && engine.reconnecting) {
                val before = engine.connectCount
                if (stallNudge()) {
                    newConnectionAfter = before
                    // The new handshake needs about 4 s; the full restart must not cut it off.
                    deadline = maxOf(deadline, SystemClock.elapsedRealtime() + 8_000L)
                }
            }
            if (newConnectionAfter >= 0) {
                if (engine.connectCount > newConnectionAfter && !engine.reconnecting) return true
            } else if (!engine.reconnecting && engine.connected) return true
        }
        return false
    }

    /**
     * True only when a connection bound to the VPN network was answered (see [boundTunnelProbe]). There is no fallback
     * to an unbound test or to byte counters: those can succeed while the tunnel carries nothing, which would show a
     * false "Connected". A failed or impossible proof is reported in the log and the caller treats it as "no traffic".
     */
    private suspend fun tunnelCarriesTraffic(engine: OpenVpnEngine): Boolean {
        proofMs = -1L
        val proof = withContext(Dispatchers.IO) { confirmTunnelTraffic() }
        if (proof is Proof.Ok) {
            proofMs = proof.ms
            stage("traffic confirmed: ${proof.how} in ${proof.ms} ms")
            recordConnectedNetwork(engine)
            return true
        }
        stage("traffic NOT confirmed: ${describeProof(proof)}")
        return false
    }

    /**
     * Engine-agnostic end-to-end check: the real proof a socket bound to the actual Android VPN network (whichever
     * engine populated it) got an answer. This is the sing-box path's equivalent of [tunnelCarriesTraffic] -- the
     * loopback proxy probe (selectAndProbe/ClashClient) only proves the selected server itself is reachable from
     * inside sing-box's own process, never that ordinary app traffic actually goes through the TUN interface, so a
     * socket explicitly bound to the VPN network is the only honest test (see openTun -- ETERNAL's own process is no
     * longer excluded from its own sing-box tunnel, precisely so this bind can succeed; it never worked while that
     * exclusion was in place, which is why every sing-box profile used to fail this check 100% of the time).
     * Returns the full [Proof] (not just a boolean) so callers can tell a real failure ([Proof.NoTraffic]) apart from
     * an inconclusive one ([Proof.CannotVerify], e.g. the VPN network briefly not visible yet) the same way
     * [tryOpenVpn] already does -- conflating the two was how a profile could be blamed for an environment problem.
     */
    private suspend fun tunnelProvenEndToEnd(): Proof = withContext(Dispatchers.IO) { confirmTunnelTraffic() }

    /** The AttemptResult a raw [Proof] maps to, for health tracking. [Proof.Ok] resets a profile's failure streak. */
    private fun Proof.toAttemptResult(): AttemptResult = when (this) {
        is Proof.Ok -> AttemptResult.SUCCESS
        is Proof.CannotVerify -> AttemptResult.INCONCLUSIVE
        Proof.NoTraffic -> AttemptResult.HARD_FAIL
    }

    /**
     * Records one real connection-attempt outcome for health tracking (see HealthPolicy/ProfileHealth). A HARD_FAIL
     * that is not exempt (selected, connected, recently added, a tunnel/Cisco entry) and earns automatic quarantine
     * under HealthPolicy is moved to QuarantineStore -- never deleted, always restorable from there.
     */
    private fun recordHealth(profileId: String, profileName: String, networkKey: String, result: AttemptResult, selectedId: String?) {
        ProfileHealth.record(profileId, networkKey, result)
        if (result != AttemptResult.HARD_FAIL) return
        val connectedId = (VpnStatus.state.value as? VpnState.Connected)?.profileId
        val profile = ProfileStore.find(profileId) ?: return
        if (HealthPolicy.isExempt(profile, selectedId, connectedId)) return
        if (HealthPolicy.shouldQuarantine(ProfileHealth.history(profileId))) {
            QuarantineStore.add(profileId, profileName, "Failed to connect repeatedly across multiple networks over several days")
        }
    }

    private class Waited<T>(val value: T?, val interrupted: Boolean)

    /**
     * Runs [work] on a background thread but stops waiting for it the moment the system reports a network event
     * (the work itself may run on until its own timeout, nobody waits for it). A slow check must never make the app
     * deaf to "the internet is back".
     */
    private suspend fun <T> waitOrNetworkEvent(work: () -> T): Waited<T> {
        val job = scope.async(Dispatchers.IO) { work() }
        try {
            return select<Waited<T>> {
                job.onAwait { Waited(it, false) }
                ovpnEvents.onReceive { Waited<T>(null, true) }
            }
        } finally {
            if (job.isActive) job.cancel()
        }
    }

    private var lastOvpnBytes: Triple<Long, Long, Long>? = null
    private var lastOvpnNotifyAt = 0L

    @Volatile private var ovpnBytesTotal = 0L

    /** Milliseconds the last bound proof took; -1 when the last confirmation used the byte counter instead. */
    @Volatile private var proofMs = -1L

    private sealed interface Proof {
        /** A bound connection was answered [ms] after it started; [how] says by whom (connected, or reset by the far end). */
        class Ok(val ms: Long, val how: String) : Proof
        /** The test connections could be made but none was answered. */
        object NoTraffic : Proof
        /** The test itself could not be done (no VPN network to bind to, bind refused, no route to the test addresses). */
        class CannotVerify(val reason: String) : Proof
    }

    private fun describeProof(proof: Proof): String = when (proof) {
        is Proof.Ok -> "${proof.how} in ${proof.ms} ms"
        is Proof.NoTraffic -> "no test connection through the tunnel was answered"
        is Proof.CannotVerify -> "cannot verify: ${proof.reason}"
    }

    /** One try, and one more 300 ms later if it failed (the VPN network can need a moment to show up in Android). */
    private fun confirmTunnelTraffic(): Proof {
        val first = boundTunnelProbe()
        if (first is Proof.Ok) return first
        try { Thread.sleep(300) } catch (e: InterruptedException) { return first }
        return boundTunnelProbe()
    }

    /**
     * What the proof shows: a TCP connection from a socket pinned to the VPN's own Network (Network.bindSocket, never
     * protect()ed, and this app is not excluded from the tunnel in OpenVPN mode) was ANSWERED by a far-away address,
     * either with SYN-ACK or with a reset. Such a socket can only leave through the tunnel interface, so the answer
     * went phone -> tun -> OpenVPN -> server -> internet and back. If the tunnel has no route, Android fails the
     * connect at once instead of using the ISP, so it cannot pass by going around the VPN.
     *
     * What it does NOT show: that DNS works, that IPv6 works, that routes other than the ones to the test addresses
     * exist, that big packets pass (MTU), that data keeps flowing after the handshake, or that other apps' sockets are
     * routed the same way. It also is not a check of the public IP.
     *
     * The result is explicit: [Proof.Ok], [Proof.NoTraffic] or [Proof.CannotVerify]; bindSocket failures, timeouts and
     * "no route" are counted and logged separately.
     */
    @Suppress("DEPRECATION")
    private fun boundTunnelProbe(): Proof {
        val vpnNetworks = connectivity.allNetworks.filter {
            connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        if (vpnNetworks.isEmpty()) {
            DiagnosticLog.event("PROOF", "cannot verify: no VPN network is visible to Android, nothing to bind a test connection to")
            return Proof.CannotVerify("no VPN network is visible to Android")
        }
        class Target(val net: Network, val host: String, val port: Int)
        val targets = ArrayList<Target>()
        for (net in vpnNetworks) {
            // IPv4 and IPv6 public resolvers both, so a tunnel with no IPv4 route at all (IPv6-only) still has a real
            // target to prove itself against, instead of being unable to ever reach Proof.Ok.
            for (host in listOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "2606:4700:4700::1111", "2001:4860:4860::8888")) {
                targets.add(Target(net, host, 443))
            }
            // The tunnel's own DNS servers also answer on TCP 53, which covers a tunnel that does not route the public ones.
            connectivity.getLinkProperties(net)?.dnsServers.orEmpty()
                .mapNotNull { it.hostAddress }.take(3)
                .forEach { targets.add(Target(net, it, 53)) }
        }
        class Hit(val ms: Long, val how: String)
        val hits = java.util.concurrent.LinkedBlockingQueue<Hit>()
        val sockets = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
        val done = java.util.concurrent.CountDownLatch(targets.size)
        val bindFailures = java.util.concurrent.atomic.AtomicInteger()
        val timeouts = java.util.concurrent.atomic.AtomicInteger()
        val noRoute = java.util.concurrent.atomic.AtomicInteger()
        val refused = java.util.concurrent.atomic.AtomicInteger()
        val other = java.util.concurrent.atomic.AtomicInteger()
        val bindError = java.util.concurrent.atomic.AtomicReference<String?>(null)
        for (t in targets) {
            Thread({
                val socket = java.net.Socket()
                sockets.add(socket)
                try {
                    val bound = try {
                        t.net.bindSocket(socket)
                        true
                    } catch (e: Exception) {
                        bindFailures.incrementAndGet()
                        bindError.compareAndSet(null, "${e.javaClass.simpleName}: ${e.message}")
                        false
                    }
                    if (bound) {
                        val started = SystemClock.elapsedRealtime()
                        try {
                            socket.connect(java.net.InetSocketAddress(t.host, t.port), 2_500)
                            hits.offer(Hit(SystemClock.elapsedRealtime() - started, "connection to ${t.host}:${t.port} through the VPN network answered"))
                        } catch (e: java.net.SocketTimeoutException) {
                            timeouts.incrementAndGet()
                        } catch (e: java.net.ConnectException) {
                            val m = e.message.orEmpty()
                            when {
                                // A TCP reset used to count as proof the path is real ("something at the far end
                                // answered"), but a reset is not only sent by a real remote host: right after a
                                // network change, a Network whose kernel route/rule for a VPN is still being torn
                                // down or rebuilt can itself bounce the connection immediately and locally, long
                                // before anything leaves the device. That false "answer" is near-instant (tens of
                                // ms), while a reset genuinely carried by the tunnel to 1.1.1.1/8.8.8.8/9.9.9.9 is
                                // not -- this is the exact gap a stale-route reconnect can slip through as a false
                                // Connected with a suspiciously low latency. A reset is now only ever neutral
                                // evidence (see refused below), never proof on its own.
                                m.contains("refused", true) || m.contains("ECONNREFUSED") -> refused.incrementAndGet()
                                m.contains("unreachable", true) || m.contains("ENETUNREACH") || m.contains("EHOSTUNREACH") -> noRoute.incrementAndGet()
                                else -> other.incrementAndGet()
                            }
                        } catch (e: Exception) {
                            other.incrementAndGet()
                        }
                    }
                } finally {
                    try { socket.close() } catch (e: Exception) { }
                    done.countDown()
                }
                // Daemon: a straggler that is still inside connect() after this function has already returned its
                // Proof (the early-exit path below does not wait for every thread) must never be able to keep the
                // app's process alive on its own; it still self-terminates within its own 2.5 s connect timeout.
            }, "tunnel-proof").apply { isDaemon = true }.start()
        }
        val deadline = SystemClock.elapsedRealtime() + 2_800L
        var hit: Hit? = null
        try {
            while (hit == null) {
                hit = hits.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (hit != null || done.count == 0L || SystemClock.elapsedRealtime() >= deadline) break
            }
        } catch (e: InterruptedException) {
            // Answer with what is known, but do not swallow the interrupt: restore the flag so anything that relies
            // on it (a future runInterruptible wrapper, or code higher up checking isInterrupted) still sees it.
            Thread.currentThread().interrupt()
        }
        if (hit == null) hit = hits.poll()
        for (sock in sockets) { try { sock.close() } catch (e: Exception) { } }
        val counts = "vpnNetworks=${vpnNetworks.size} targets=${targets.size} bindFailures=${bindFailures.get()} timeouts=${timeouts.get()} noRoute=${noRoute.get()} refused=${refused.get()} other=${other.get()}"
        if (hit != null) {
            DiagnosticLog.event("PROOF", "${hit.how} in ${hit.ms} ms ($counts)")
            return Proof.Ok(hit.ms, hit.how)
        }
        // The counts-to-verdict decision itself is a pure function (see ProofClassification) so it can be unit-tested
        // without real sockets; a bind-failure reason string from this specific attempt is appended here since the
        // pure classifier only knows the bind-failure count, not which exception caused it.
        when (val verdict = ProofClassification.classify(
            targets = targets.size,
            bindFailures = bindFailures.get(),
            noRoute = noRoute.get(),
            timeouts = timeouts.get(),
            refused = refused.get(),
            other = other.get(),
        )) {
            is ProofClassification.Verdict.CannotVerify -> {
                val why = if (verdict.why.startsWith("bindSocket failed")) "${verdict.why} (${bindError.get()})" else verdict.why
                DiagnosticLog.event("PROOF", "cannot verify: $why ($counts)")
                return Proof.CannotVerify(why)
            }
            ProofClassification.Verdict.NoTraffic -> {
                DiagnosticLog.event("PROOF", "no bound connection through the VPN network was answered ($counts)")
                return Proof.NoTraffic
            }
        }
    }

    /** The physical network the OpenVPN socket lives on, found by the local address OpenVPN reported. */
    @Volatile private var connectedNetwork: Network? = null

    /** Set when that network went away; the watch loop then restarts the link even if the network came back at once. */
    @Volatile private var linkLost = false

    @Suppress("DEPRECATION")
    private fun networkOwning(ip: String): Network? = connectivity.allNetworks.firstOrNull { n ->
        connectivity.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false &&
            connectivity.getLinkProperties(n)?.linkAddresses?.any { it.address.hostAddress == ip } == true
    }

    private fun recordConnectedNetwork(engine: OpenVpnEngine) {
        val ip = engine.localSocketIp
        val owner = if (ip != null) networkOwning(ip) else null
        connectedNetwork = owner
        VpnStatus.log(
            "OpenVPN socket: local ${ip ?: "?"} to server ${engine.remoteSocketIp ?: "?"}, " +
                (if (owner != null) "on ${describeNetwork(owner)}" else "no physical network owns that address"),
        )
        val preferred = pickBestNetwork()
        if (owner != null && preferred != null && owner != preferred) {
            VpnStatus.log("note: the preferred network is ${describeNetwork(preferred)}, OpenVPN's socket is on another one")
        }
    }

    /** "net 123 wifi iface=wlan0 ip=192.168.1.5 validated=true", for the log. */
    private fun describeNetwork(network: Network): String {
        val caps = connectivity.getNetworkCapabilities(network)
        val properties = connectivity.getLinkProperties(network)
        val transport = when {
            caps == null -> "gone"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        val ip = properties?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }?.hostAddress ?: "-"
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        return "net ${network.networkHandle} $transport iface=${properties?.interfaceName ?: "-"} ip=$ip validated=$validated"
    }

    // Timeline of a network outage, to measure where the time goes: every line says how long after the network came
    // back it happened. Cleared when traffic through the tunnel is confirmed again.
    @Volatile private var netLostAt = 0L
    @Volatile private var netBackAt = 0L
    @Volatile private var tcpAttempts = 0
    private fun stage(text: String) {
        val now = SystemClock.elapsedRealtime()
        val tag = when {
            netBackAt != 0L -> "+${now - netBackAt} ms after the network returned"
            netLostAt != 0L -> "${now - netLostAt} ms into the outage"
            else -> return
        }
        VpnStatus.log("[$tag] $text")
    }
    private fun outageOver() { netLostAt = 0L; netBackAt = 0L; tcpAttempts = 0; linkLost = false }

    private fun onOvpnBytes(down: Long, up: Long) {
        ovpnBytesTotal = down + up
        val now = SystemClock.elapsedRealtime()
        val last = lastOvpnBytes
        var downSpeed = 0L
        var upSpeed = 0L
        if (last != null) {
            val seconds = ((now - last.third) / 1000.0).coerceAtLeast(0.2)
            downSpeed = ((down - last.first) / seconds).toLong().coerceAtLeast(0)
            upSpeed = ((up - last.second) / seconds).toLong().coerceAtLeast(0)
        }
        lastOvpnBytes = Triple(down, up, now)
        VpnStatus.setTraffic(Traffic(upSpeed, downSpeed, up, down))
        // Every post wakes the system UI, so the notification is refreshed at most every 5 seconds.
        if (now - lastOvpnNotifyAt >= 5_000L && VpnStatus.state.value is VpnState.Connected) {
            lastOvpnNotifyAt = now
            updateNotification(null)
        }
    }

    /** Pings every server at once, then takes the fastest one that really carries traffic. */
    private suspend fun chooseFastest(
        list: List<Entry>,
        networkKey: String,
        avoid: Entry?,
        pingMs: Int = 5000,
        measureSpeed: Boolean = false,
        selectedId: String? = null,
    ): Entry? {
        val api = clash ?: return null
        VpnStatus.set(VpnState.Connecting("Testing ${list.size} server(s)"))
        updateNotification("Testing ${list.size} servers...")
        publishPings(list, emptyMap(), testing = true)

        val result = withContext(Dispatchers.IO) {
            try {
                api.testAll(pingMs)
            } catch (e: Exception) {
                VpnStatus.log("Ping test failed: ${e.message}")
                emptyMap()
            }
        }
        publishPings(list, result, testing = false)
        currentCoroutineContext().ensureActive()

        val ranked = list.filter { result.containsKey(it.tag) }.sortedBy { result[it.tag] }
        val order = if (avoid != null) ranked.filter { it != avoid } + ranked.filter { it == avoid } else ranked
        VpnStatus.log("${ranked.size} of ${list.size} servers answered")

        // Every candidate this round that actually reached a real pass/fail verdict (not "never answered ping" --
        // those never get this far at all), so a batch where most of them failed can be blamed on the network
        // instead of quarantining every server in it one by one (see HealthPolicy.massFailureSuppresses).
        val batchOutcomes = mutableListOf<AttemptResult>()
        fun recordBatchOutcome(profile: Profile, raw: AttemptResult) {
            val effective = if (raw == AttemptResult.HARD_FAIL && HealthPolicy.massFailureSuppresses(batchOutcomes + raw)) {
                AttemptResult.INCONCLUSIVE
            } else raw
            batchOutcomes.add(raw)
            recordHealth(profile.id, profile.name, networkKey, effective, selectedId)
        }

        // Ping is not speed. Among the few servers with similar ping, a short download decides which is fastest.
        if (measureSpeed && avoid == null && ranked.size >= 2) {
            val bestPing = result[ranked.first().tag] ?: 0
            val finalists = ranked.take(3).filter { (result[it.tag] ?: Int.MAX_VALUE) <= maxOf(bestPing * 2, bestPing + 150) }
            if (finalists.size >= 2) {
                VpnStatus.set(VpnState.Connecting("Measuring speed"))
                updateNotification("Measuring speed...")
                var winner: Entry? = null
                var winnerSpeed = -1L
                for (candidate in finalists) {
                    currentCoroutineContext().ensureActive()
                    withContext(Dispatchers.IO) { selectAndProbe(api, candidate) } ?: continue
                    val speed = withContext(Dispatchers.IO) { Prober.speedKbps(local) }
                    VpnStatus.log("${candidate.profile.name}: ping ${result[candidate.tag]} ms, speed ${if (speed == null) "unknown" else "%.1f Mbit/s".format(speed / 1000.0)}")
                    if ((speed ?: 0L) > winnerSpeed) {
                        winner = candidate
                        winnerSpeed = speed ?: 0L
                    }
                }
                if (winner != null) {
                    val ok = withContext(Dispatchers.IO) { selectAndProbe(api, winner) }
                    // A local-proxy answer alone never earns Connected: the test traffic above never touched the
                    // Android TUN interface (this app's own process is excluded from the tunnel). Only a socket bound
                    // to the real VPN network, as tunnelProvenEndToEnd checks, proves app traffic actually crosses it.
                    val winnerProof = if (ok != null) tunnelProvenEndToEnd() else null
                    if (winnerProof is Proof.Ok) {
                        list.filter { !result.containsKey(it.tag) }.forEach {
                            NetworkMemory.record(networkKey, it.profile.id, false)
                        }
                        NetworkMemory.record(networkKey, winner.profile.id, true)
                        recordBatchOutcome(winner.profile, AttemptResult.SUCCESS)
                        VpnStatus.set(VpnState.Connected(winner.profile.id, winner.profile.name, ok!!))
                        return winner
                    }
                    if (winnerProof != null) {
                        recordBatchOutcome(winner.profile, winnerProof.toAttemptResult())
                        VpnStatus.log("${winner.profile.name} answered the local test but the VPN tunnel did not carry traffic; trying another server")
                    }
                }
            }
        }

        for (entry in order) {
            currentCoroutineContext().ensureActive()
            val ok = withContext(Dispatchers.IO) { selectAndProbe(api, entry) }
            // Same rule as the speed-test winner above: the loopback probe alone cannot establish Connected.
            val proof = if (ok != null) tunnelProvenEndToEnd() else null
            if (proof is Proof.Ok) {
                list.filter { !result.containsKey(it.tag) }.forEach {
                    NetworkMemory.record(networkKey, it.profile.id, false)
                }
                NetworkMemory.record(networkKey, entry.profile.id, true)
                recordBatchOutcome(entry.profile, AttemptResult.SUCCESS)
                VpnStatus.set(VpnState.Connected(entry.profile.id, entry.profile.name, ok!!))
                return entry
            }
            if (proof != null) {
                recordBatchOutcome(entry.profile, proof.toAttemptResult())
                VpnStatus.log("${entry.profile.name} answered the local test but the VPN tunnel did not carry traffic; trying another server")
            }
            NetworkMemory.record(networkKey, entry.profile.id, false)
        }
        return null
    }

    private suspend fun verifyFixed(entry: Entry, networkKey: String, selectedId: String? = null): Entry? {
        val api = clash ?: return null
        VpnStatus.set(VpnState.Connecting("Connecting to ${entry.profile.name}"))
        val ok = withContext(Dispatchers.IO) { selectAndProbe(api, entry) }
        // See chooseFastest: a successful local proxy probe is necessary but not sufficient. Only a real, OS-level,
        // VPN-network-bound connection (tunnelProvenEndToEnd) proves app traffic actually crosses the tunnel.
        val proof = if (ok != null) tunnelProvenEndToEnd() else null
        if (proof != null && proof !is Proof.Ok) {
            VpnStatus.log("${entry.profile.name} answered the local test but the VPN tunnel itself did not carry traffic; not shown as Connected")
            recordHealth(entry.profile.id, entry.profile.name, networkKey, proof.toAttemptResult(), selectedId)
        }
        val verified = proof is Proof.Ok
        NetworkMemory.record(networkKey, entry.profile.id, verified)
        if (!verified) return null
        recordHealth(entry.profile.id, entry.profile.name, networkKey, AttemptResult.SUCCESS, selectedId)
        VpnStatus.set(VpnState.Connected(entry.profile.id, entry.profile.name, ok!!))
        return entry
    }

    /** Switches the selector to [entry] and checks real traffic. Returns the latency, or null. */
    private fun selectAndProbe(api: ClashClient, entry: Entry): Long? {
        val proxy = local ?: return null
        return try {
            api.select(entry.tag)
            val limit = probeTimeout(entry.profile)
            val latency = Prober.probe(proxy, limit, if (entry.profile.tunnel != null) limit else Long.MAX_VALUE)
            if (latency == null) VpnStatus.log("No traffic through ${entry.profile.name}")
            latency
        } catch (e: Exception) {
            VpnStatus.log("Switch failed: ${e.message}")
            null
        }
    }

    private fun announce(entry: Entry) {
        currentName = entry.profile.name
        VpnStatus.log("Connected via ${entry.profile.name}")
        updateNotification(null)
        refreshIp()
    }

    private fun publishPings(list: List<Entry>, result: Map<String, Int>, testing: Boolean) {
        VpnStatus.setPings(
            PingResults(
                ms = list.associate { it.profile.id to (result[it.tag] ?: -1) },
                testing = testing,
            ),
        )
    }

    // ----------------------------------------------------- Ping test (button)

    /** The "Test all" button. Works while connected (on the live engine) and while disconnected (headless). */
    private fun testServers(ids: Set<String>? = null) {
        val state = VpnStatus.state.value
        if (state is VpnState.Connected) {
            if (liveTestJob?.isActive == true) return
            val api = clash ?: return
            val list = entries
            liveTestJob = scope.launch {
                publishPings(list, VpnStatus.pings.value.ms.mapNotNull { (id, ms) ->
                    list.firstOrNull { it.profile.id == id }?.let { it.tag to ms }
                }.toMap(), testing = true)
                val result = withContext(Dispatchers.IO) {
                    try { api.testAll(5000) } catch (e: Exception) { emptyMap() }
                }
                publishPings(list, result, testing = false)
            }
            return
        }
        if (state is VpnState.Connecting) return

        goForeground("Testing servers...")
        val previous = mainJob
        mainJob = scope.launch {
            previous?.cancelAndJoin()
            withContext(Dispatchers.IO) { stopBox() }
            val all = ProfileStore.profiles.value.filter { !it.isOpenVpn && !it.isCisco && !it.hasTunnel && (ids == null || it.id in ids) }
            if (all.isEmpty()) {
                leaveForeground()
                return@launch
            }
            VpnStatus.setPings(PingResults(VpnStatus.pings.value.ms, testing = true))
            try {
                withContext(Dispatchers.IO) {
                    // The "Test all" button has no notion of a fixed pick; nothing here should be exempted on
                    // that basis alone.
                    val list = prepareEntries(all, selectedId = null)
                    if (list.isEmpty()) return@withContext
                    startEngine(list, list.first(), withTun = false)
                    val result = clash!!.testAll(5000)
                    val ms = all.associate { p ->
                        p.id to (list.firstOrNull { it.profile.id == p.id }?.let { result[it.tag] } ?: -1)
                    }
                    VpnStatus.setPings(PingResults(VpnStatus.pings.value.ms + ms, testing = false))
                }
            } catch (e: Throwable) {
                VpnStatus.log("Test failed: ${e.message ?: e.javaClass.simpleName}")
                DiagnosticLog.error("ERROR", "Ping test failed", e)
            } finally {
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { stopBox() }
                VpnStatus.setPings(PingResults(VpnStatus.pings.value.ms, testing = false))
                leaveForeground()
            }
        }
    }

    // ------------------------------------------------------- Stats and IP

    private fun startStats() {
        statsJob?.cancel()
        statsJob = scope.launch {
            var upTotal = 0L
            var downTotal = 0L
            var lastNotifyAt = 0L
            // Start from the engine's own totals so the session numbers are right, then add each second as it arrives.
            clash?.let { api -> withContext(Dispatchers.IO) { api.totals() }?.let { upTotal = it.first; downTotal = it.second } }
            while (isActive) {
                val api = clash ?: break
                if (!screenOn()) {
                    // Screen off: nobody is watching, so stop listening. Look again every 5 minutes (one cheap check to keep
                    // the totals right), or at once when the screen turns on.
                    VpnStatus.setTraffic(Traffic(0, 0, upTotal, downTotal))
                    withTimeoutOrNull(300_000L) { statsWake.receive() }
                    withContext(Dispatchers.IO) { api.totals() }?.let { upTotal = it.first; downTotal = it.second }
                    continue
                }
                api.streamTraffic { up, down ->
                    upTotal += up
                    downTotal += down
                    VpnStatus.setTraffic(Traffic(up, down, upTotal, downTotal))
                    // Re-post the notification at most every 5 s: every post wakes the system UI, and on some phones it
                    // makes the entry jump around the notification list.
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastNotifyAt >= 5_000L && VpnStatus.state.value is VpnState.Connected) {
                        lastNotifyAt = now
                        updateNotification(null)
                    }
                    screenOn()
                }
                // The stream ended (screen went off, or the engine closed it). Never spin if it ends at once.
                if (isActive && screenOn()) delay(2000)
            }
        }
    }

    private fun refreshIp(direct: Boolean = false) {
        val proxy = if (direct) null else (local ?: return)
        ipJob?.cancel()
        VpnStatus.setIp(null)
        ipJob = scope.launch {
            // The new server may need a moment before the first request goes through.
            repeat(3) { attempt ->
                val details = withContext(Dispatchers.IO) { IpInfo.lookup(proxy) }
                if (details != null) {
                    VpnStatus.setIp(details)
                    return@launch
                }
                delay(1500L * (attempt + 1))
            }
        }
    }

    private fun stopBox() {
        statsJob?.cancel()
        stopHelper()
        ipJob?.cancel()
        ovpn?.let {
            try { it.stop() } catch (e: Exception) { }
        }
        ovpn = null
        val (service, pfd) = synchronized(boxLock) {
            val pair = Pair(box, tunPfd)
            box = null
            tunPfd = null
            pair
        }
        local = null
        clash = null
        entries = emptyList()
        currentName = ""
        try {
            service?.close()
        } catch (e: Throwable) {
            VpnStatus.log("Stop error: ${e.message}")
            DiagnosticLog.error("ERROR", "Engine stop failed", e)
        }
        try {
            pfd?.close()
        } catch (e: Exception) {
            // already closed
        }
        VpnStatus.setTraffic(Traffic())
        VpnStatus.setIp(null)
    }

    private fun fail(message: String, block: Boolean = true) {
        VpnStatus.log(message)
        VpnStatus.set(VpnState.Failed(message))
        if (block && UserPrefs.state.value.killSwitch) {
            engageKillSwitch()
            if (blockPfd != null) {
                updateNotification("Kill switch: internet is blocked until you reconnect or disconnect")
                return
            }
        }
        leaveForeground()
    }

    /** Kill switch: holds an empty VPN tunnel that drops every packet, so nothing leaks outside the VPN. */
    private fun engageKillSwitch() {
        if (blockPfd != null) return
        try {
            val builder = Builder()
                .setSession("ETERNAL kill switch")
                .addAddress("172.19.0.1", 30)
                .addRoute("0.0.0.0", 0)
                .addAddress("fdfe:dcba:9876::1", 126)
                .addRoute("::", 0)
            try { builder.addDisallowedApplication(packageName) } catch (e: Exception) { }
            blockPfd = builder.establish()
            if (blockPfd != null) VpnStatus.log("Kill switch on: traffic is blocked until you reconnect")
        } catch (e: Exception) {
            VpnStatus.log("Kill switch could not start: ${e.message}")
        }
    }

    private fun releaseKillSwitch() {
        try { blockPfd?.close() } catch (e: Exception) { }
        blockPfd = null
    }

    // ----------------------------------------------------------- Notification

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "VPN status", NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /** [text] null = show the live speed line for the connected server. */
    private fun buildNotification(text: String?): android.app.Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, SmartVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pause = PendingIntent.getService(
            this, 2,
            Intent(this, SmartVpnService::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // Resume may start the service again if Android stopped it, so it must be allowed to run in the foreground.
        val resume = PendingIntent.getForegroundService(
            this, 3,
            Intent(this, SmartVpnService::class.java).setAction(ACTION_RESUME),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val state = VpnStatus.state.value
        val paused = state is VpnState.Paused
        val connected = text == null && state is VpnState.Connected
        val title = when {
            connected -> "Connected - $currentName"
            paused -> "Paused"
            else -> "ETERNAL"
        }
        val body = if (paused) {
            "Your selected config is kept. Tap Resume to connect again."
        } else if (connected) {
            val t = VpnStatus.traffic.value
            val ip = VpnStatus.ip.value
            val place = if (ip != null) "${IpInfo.flag(ip.countryCode)} ${ip.country}  ${ip.ip}\n" else ""
            place + "Down ${Format.speed(t.downSpeed)}   Up ${Format.speed(t.upSpeed)}\n" +
                "Total: down ${Format.bytes(t.downTotal)}, up ${Format.bytes(t.upTotal)}"
        } else {
            text ?: "Working..."
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(body.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setColor(0xFF22C55E.toInt())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setWhen(notifyWhen)
            .setShowWhen(false)
            .setContentIntent(open)
            .addAction(0, "Disconnect", stop)
        if (connected) builder.addAction(0, "Pause", pause)
        if (paused) builder.addAction(0, "Resume", resume)
        return builder.build()
    }

    // A fixed time stamp keeps the entry in the same place in the notification list when it is updated.
    private var notifyWhen = System.currentTimeMillis()

    private fun goForeground(text: String) {
        notifyWhen = System.currentTimeMillis()
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String?) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun leaveForeground() {
        mainHandler.post {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    // ------------------------------------------------- PlatformInterface (libbox)

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        // Keeps sing-box's own connections to the server outside the VPN (no loop).
        protect(fd)
    }

    override fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) throw Exception("android: VPN permission is missing")

        val builder = Builder()
            .setSession("ETERNAL")
            .setMtu(options.getMTU())

        var hasV4 = false
        var hasV6 = false
        val addresses4 = options.getInet4Address()
        while (addresses4.hasNext()) {
            val p = addresses4.next()
            builder.addAddress(p.address(), p.prefix())
            hasV4 = true
        }
        val addresses6 = options.getInet6Address()
        while (addresses6.hasNext()) {
            val p = addresses6.next()
            builder.addAddress(p.address(), p.prefix())
            hasV6 = true
        }

        if (options.getAutoRoute()) {
            builder.addDnsServer(options.getDNSServerAddress().getValue())

            val routes4 = options.getInet4RouteAddress()
            if (routes4.hasNext()) {
                while (routes4.hasNext()) {
                    val p = routes4.next()
                    builder.addRoute(p.address(), p.prefix())
                }
            } else if (hasV4) {
                builder.addRoute("0.0.0.0", 0)
            }
            val routes6 = options.getInet6RouteAddress()
            if (routes6.hasNext()) {
                while (routes6.hasNext()) {
                    val p = routes6.next()
                    builder.addRoute(p.address(), p.prefix())
                }
            } else if (hasV6) {
                builder.addRoute("::", 0)
            }

            if (Build.VERSION.SDK_INT >= 33) {
                val exclude4 = options.getInet4RouteExcludeAddress()
                while (exclude4.hasNext()) {
                    val p = exclude4.next()
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                }
                val exclude6 = options.getInet6RouteExcludeAddress()
                while (exclude6.hasNext()) {
                    val p = exclude6.next()
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                }
            }
        }

        // ETERNAL's own process used to be excluded here (addDisallowedApplication), on the theory that its own
        // traffic -- profile checks, subscription downloads -- should stay outside the tunnel. That is also exactly
        // why confirmTunnelTraffic/boundTunnelProbe (the real end-to-end check gating every "Connected" state for
        // this engine) could never succeed: Android enforces a disallowed app's exclusion from a VPN's underlying
        // Network at the UID level, for ALL use of that Network by that UID -- including an explicit
        // Network.bindSocket() call from this very process, not only default/automatic routing. So the app that is
        // supposed to prove the tunnel carries traffic was never able to reach that tunnel's Network at all, and
        // every sing-box profile (VLESS/VMess/Trojan/Shadowsocks/Hysteria2/WireGuard) failed verification 100% of
        // the time once that check started being enforced -- while OpenVPN's engine (openTun() below has no such
        // exclusion) passed, because its own process was never excluded from its own tunnel in the first place.
        // Removed to match OpenVPN's already-working model. sing-box's own outbound socket to the real remote
        // server still bypasses this tunnel correctly via protect() (autoDetectInterfaceControl), which is a
        // separate, lower-level mechanism unaffected by this change; this builder setting only ever governed normal
        // default-routed traffic and explicit Network.bindSocket() calls.
        val pfd = builder.establish()
            ?: throw Exception("android: VPN was not established (permission revoked?)")
        synchronized(boxLock) { tunPfd = pfd }
        return pfd.fd
    }

    override fun writeLog(message: String) {
        val clean = message.replace(ANSI, "").trim()
        if (clean.isNotEmpty()) VpnStatus.log(clean)
    }

    override fun useProcFS(): Boolean = Build.VERSION.SDK_INT < 29

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): Int {
        if (Build.VERSION.SDK_INT < 29) throw Exception("android: not supported on this version")
        val uid = connectivity.getConnectionOwnerUid(
            ipProtocol,
            InetSocketAddress(sourceAddress, sourcePort),
            InetSocketAddress(destinationAddress, destinationPort),
        )
        if (uid == Process.INVALID_UID) throw Exception("android: connection owner not found")
        return uid
    }

    override fun packageNameByUid(uid: Int): String {
        val packages = packageManager.getPackagesForUid(uid)
        return packages?.firstOrNull() ?: throw Exception("android: package not found")
    }

    override fun uidByPackageName(packageName: String): Int {
        return try {
            packageManager.getApplicationInfo(packageName, 0).uid
        } catch (e: Exception) {
            throw Exception("android: package not found")
        }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        closeDefaultInterfaceMonitor(listener)

        // Tell sing-box right away which network is the real one (not the VPN).
        pickBestNetwork()?.let { notifyDefaultInterface(listener, it) }

        // NetworkRequest.Builder() excludes VPN networks by default.
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                notifyDefaultInterface(listener, network)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                notifyDefaultInterface(listener, network)
            }

            override fun onLost(network: Network) {
                val best = pickBestNetwork()
                if (best == null) {
                    lastInterfaceName = null
                    listener.updateDefaultInterface("", -1, false, false)
                    if (VpnStatus.state.value is VpnState.Connected) {
                        VpnStatus.log("The internet connection disappeared")
                        VpnStatus.set(VpnState.Connecting(STEP_WAITING_FOR_INTERNET))
                        wake.trySend(Wake.CHECK)
                    }
                } else {
                    notifyDefaultInterface(listener, best)
                }
            }
        }
        networkCallback = callback
        if (Build.VERSION.SDK_INT >= 31) {
            connectivity.registerBestMatchingNetworkCallback(request, callback, mainHandler)
        } else {
            connectivity.requestNetwork(request, callback, mainHandler)
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        networkCallback?.let {
            try {
                connectivity.unregisterNetworkCallback(it)
            } catch (e: Exception) {
                // not registered
            }
        }
        networkCallback = null
    }

    @Suppress("DEPRECATION")
    private fun pickBestNetwork(): Network? {
        val usable = connectivity.allNetworks.filter { network ->
            val caps = connectivity.getNetworkCapabilities(network)
            caps != null &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        // Android's own default is the validated network with the best transport. The API that names it directly while
        // a VPN is up is not used (not verifiable here), so the same order is applied: validated first, then ethernet,
        // wifi, cellular; the network handle only breaks ties so the choice does not flip between calls.
        return usable.minWithOrNull(
            compareBy<Network>(
                { if (connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) 0 else 1 },
                { transportRank(connectivity.getNetworkCapabilities(it)) },
                { it.networkHandle },
            ),
        )
    }

    private fun transportRank(caps: NetworkCapabilities?): Int = when {
        caps == null -> 9
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 0
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 1
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
        else -> 3
    }

    private fun notifyDefaultInterface(listener: InterfaceUpdateListener, network: Network) {
        val properties = connectivity.getLinkProperties(network) ?: return
        val name = properties.interfaceName ?: return
        val index = try {
            NetworkInterface.getByName(name)?.index
        } catch (e: Exception) {
            null
        } ?: return
        val caps = connectivity.getNetworkCapabilities(network)
        val expensive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        listener.updateDefaultInterface(name, index, expensive, false)
        if (lastInterfaceName != null && lastInterfaceName != name) {
            // The phone switched networks (Wi-Fi <-> mobile data): show it at once, then recover quickly.
            if (VpnStatus.state.value is VpnState.Connected) VpnStatus.set(VpnState.Connecting("Switching network"))
            wake.trySend(Wake.NETWORK)
        }
        lastInterfaceName = name
    }

    @Suppress("DEPRECATION")
    override fun getInterfaces(): NetworkInterfaceIterator {
        val javaInterfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        val result = mutableListOf<BoxNetworkInterface>()
        for (network in connectivity.allNetworks) {
            val properties = connectivity.getLinkProperties(network) ?: continue
            val caps = connectivity.getNetworkCapabilities(network) ?: continue
            val name = properties.interfaceName ?: continue
            val javaIf = javaInterfaces.firstOrNull { it.name == name } ?: continue

            val item = BoxNetworkInterface()
            item.setName(name)
            item.setIndex(javaIf.index)
            try {
                item.setMTU(javaIf.mtu)
            } catch (e: Exception) {
                // keep default
            }
            item.setDNSServer(
                StringArray(properties.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }),
            )
            item.setType(
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                },
            )
            item.setAddresses(
                StringArray(
                    javaIf.interfaceAddresses.mapNotNull { address ->
                        val host = address.address.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                        "$host/${address.networkPrefixLength}"
                    },
                ),
            )
            var flags = 0
            try {
                if (javaIf.isUp) flags = flags or OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                if (javaIf.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
                if (javaIf.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
                if (javaIf.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
            } catch (e: Exception) {
                // keep what we have
            }
            item.setFlags(flags)
            item.setMetered(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            result.add(item)
        }
        return InterfaceArray(result)
    }

    override fun underNetworkExtension(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun readWIFIState(): WIFIState? = null

    override fun clearDNSCache() {
        // Nothing to do on Android.
    }

    override fun sendNotification(notification: BoxNotification) {
        // Not used.
    }

    // ---------------------------------------------------------------- Helpers

    private class StringArray(items: List<String>) : StringIterator {
        private val size = items.size
        private val iterator = items.iterator()
        override fun len(): Int = size
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): String = iterator.next()
    }

    private class InterfaceArray(items: List<BoxNetworkInterface>) : NetworkInterfaceIterator {
        private val iterator = items.iterator()
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): BoxNetworkInterface = iterator.next()
    }

    private fun freePort(): Int =
        ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun randomToken(length: Int): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val random = SecureRandom()
        return buildString { repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) } }
    }

    private object LibboxSetup {
        private var done = false

        @Synchronized
        fun ensure(context: Context) {
            if (done) return
            val base = File(context.filesDir, "singbox").apply { mkdirs() }
            val work = File(base, "work").apply { mkdirs() }
            val temp = File(context.cacheDir, "singbox").apply { mkdirs() }
            val options = SetupOptions()
            options.setBasePath(base.path)
            options.setWorkingPath(work.path)
            options.setTempPath(temp.path)
            // Works around a Go runtime bug on Android 7.x-8.x
            options.setFixAndroidStack(Build.VERSION.SDK_INT in 24..27)
            Libbox.setup(options)
            done = true
        }
    }
}
