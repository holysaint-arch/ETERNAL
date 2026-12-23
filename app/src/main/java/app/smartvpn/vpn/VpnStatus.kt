package app.smartvpn.vpn

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The [VpnState.Connecting] step used while there is no internet at all. Nothing is tested or retried until it returns. */
const val STEP_WAITING_FOR_INTERNET = "Waiting for the internet"

sealed interface VpnState {
    data object Disconnected : VpnState

    /** [step] is a short sentence about what is happening now. */
    data class Connecting(val step: String) : VpnState

    data class Connected(
        val profileId: String,
        val profileName: String,
        val latencyMs: Long,
    ) : VpnState

    data class Failed(val message: String) : VpnState

    /** The user paused the VPN from the notification. The pick and the intent to resume are kept. */
    data object Paused : VpnState
}

/** Live speed (bytes per second) and totals (bytes) since the tunnel started. */
data class Traffic(
    val upSpeed: Long = 0,
    val downSpeed: Long = 0,
    val upTotal: Long = 0,
    val downTotal: Long = 0,
)

/** Result of the last ping test: profile id -> milliseconds, or -1 when the server did not answer. */
data class PingResults(val ms: Map<String, Int> = emptyMap(), val testing: Boolean = false)

/** Shared between the VPN service and the screen (they live in the same process). */
object VpnStatus {
    private val _state = MutableStateFlow<VpnState>(VpnState.Disconnected)
    val state: StateFlow<VpnState> = _state.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _traffic = MutableStateFlow(Traffic())
    val traffic: StateFlow<Traffic> = _traffic.asStateFlow()

    private val _ip = MutableStateFlow<app.smartvpn.vpn.IpDetails?>(null)
    val ip: StateFlow<app.smartvpn.vpn.IpDetails?> = _ip.asStateFlow()

    /** When the current tunnel came up (epoch millis); 0 when not connected. */
    private val _connectedSince = MutableStateFlow(0L)
    val connectedSince: StateFlow<Long> = _connectedSince.asStateFlow()

    /** Last 60 speed samples (download, upload) in bytes per second, for the Stats chart. Empty when not connected. */
    private val _history = MutableStateFlow<List<Pair<Long, Long>>>(emptyList())
    val history: StateFlow<List<Pair<Long, Long>>> = _history.asStateFlow()

    private val _pings = MutableStateFlow(PingResults())
    val pings: StateFlow<PingResults> = _pings.asStateFlow()

    /** Set while a different config than the user's pick is in use, e.g. "Using X because Y did not answer". */
    private val _fallbackNote = MutableStateFlow<String?>(null)
    val fallbackNote: StateFlow<String?> = _fallbackNote.asStateFlow()

    fun setFallbackNote(value: String?) {
        _fallbackNote.value = value
    }

    fun setTraffic(value: Traffic) {
        _traffic.value = value
        if (_state.value is VpnState.Connected) {
            _history.update { (it + (value.downSpeed to value.upSpeed)).takeLast(60) }
        }
    }

    fun setIp(value: app.smartvpn.vpn.IpDetails?) {
        _ip.value = value
    }

    fun setPings(value: PingResults) {
        _pings.value = value
    }

    fun set(newState: VpnState) {
        val wasConnected = _state.value is VpnState.Connected
        if (newState != _state.value) DiagnosticLog.event("STATE", describe(newState))
        _state.value = newState
        if (newState is VpnState.Connected) {
            if (!wasConnected) _connectedSince.value = System.currentTimeMillis()
        } else {
            _connectedSince.value = 0L
            _history.value = emptyList()
        }
    }

    fun log(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "$time  $message"
        _logs.update { (it + line).takeLast(300) }
        DiagnosticLog.append(message)
    }

    fun describe(s: VpnState): String = when (s) {
        is VpnState.Disconnected -> "Disconnected"
        is VpnState.Connecting -> "Connecting: ${s.step}"
        is VpnState.Connected -> "Connected via ${s.profileName} (${s.latencyMs} ms)"
        is VpnState.Failed -> "Failed: ${s.message}"
        is VpnState.Paused -> "Paused"
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}
