package app.smartvpn.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Which kind of connection the user prefers. */
enum class TransportMode(val label: String) {
    AUTO("Auto"),
    TCP("TCP only"),
    UDP("UDP only"),
}

data class Settings(
    val transport: TransportMode = TransportMode.AUTO,
    /** How long Smart Connect keeps trying, in seconds. 0 = keep retrying until it works. */
    val timeoutSec: Int = 30,
    /** Servers the user switched off (everything else is used). */
    val excluded: Set<String> = emptySet(),
)

/** Saves the user's choices from the Settings screen. */
object AppSettings {
    private const val PREFS = "smartvpn_settings"

    val timeoutChoices = listOf(10 to "10 seconds", 30 to "30 seconds", 60 to "1 minute", 120 to "2 minutes", 0 to "Keep retrying")

    private val _state = MutableStateFlow(Settings())
    val state: StateFlow<Settings> = _state.asStateFlow()
    private var appContext: Context? = null

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val p = prefs()
        _state.value = Settings(
            transport = runCatching { TransportMode.valueOf(p.getString("transport", "AUTO")!!) }
                .getOrDefault(TransportMode.AUTO),
            timeoutSec = p.getInt("timeout", 30),
            excluded = p.getStringSet("excluded", emptySet())?.toSet() ?: emptySet(),
        )
    }

    @Synchronized
    fun setTransport(mode: TransportMode) {
        _state.value = _state.value.copy(transport = mode)
        prefs().edit().putString("transport", mode.name).apply()
    }

    @Synchronized
    fun setTimeout(seconds: Int) {
        _state.value = _state.value.copy(timeoutSec = seconds)
        prefs().edit().putInt("timeout", seconds).apply()
    }

    @Synchronized
    fun setIncluded(id: String, included: Boolean) {
        val next = if (included) _state.value.excluded - id else _state.value.excluded + id
        saveExcluded(next)
    }

    @Synchronized
    fun selectAll() = saveExcluded(emptySet())

    @Synchronized
    fun selectNone(all: List<Profile>) = saveExcluded(all.map { it.id }.toSet())

    private fun saveExcluded(set: Set<String>) {
        _state.value = _state.value.copy(excluded = set)
        prefs().edit().putStringSet("excluded", set).apply()
    }

    private fun prefs() =
        (appContext ?: error("AppSettings.init() was not called"))
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** Which network transports a server can use. */
fun Profile.transports(): Set<String> {
    val type = (outbound["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
    return when (type) {
        "hysteria2", "wireguard" -> setOf("udp")
        "shadowsocks" -> setOf("tcp", "udp")
        "openvpn" -> setOf(
            ((outbound["proto"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "udp").let {
                if (it.startsWith("tcp")) "tcp" else "udp"
            },
        )
        else -> setOf("tcp")
    }
}

val Profile.isOpenVpn: Boolean get() = engine == "openvpn"

/** DNS-tunnel servers need their helper program, so they are only used when picked by hand (never by Smart Connect). */
val Profile.hasTunnel: Boolean get() = tunnel != null

/** Cisco AnyConnect entries are handed to the official Cisco Secure Client; this app has no engine for them. */
val Profile.isCisco: Boolean get() = engine == "cisco"

/**
 * The servers Smart Connect may use: switched on, matching the TCP/UDP choice, and not quarantined.
 * [quarantined] is the set of profile ids HealthPolicy judged dead (see QuarantineStore); it defaults to empty so
 * this stays a pure function callers (and existing tests) can use without pulling in QuarantineStore/Android.
 */
fun usableProfiles(all: List<Profile>, settings: Settings, quarantined: Set<String> = emptySet()): List<Profile> =
    all.filter { it.id !in settings.excluded && !it.isCisco && !it.hasTunnel && it.id !in quarantined }.filter {
        when (settings.transport) {
            TransportMode.AUTO -> true
            TransportMode.TCP -> "tcp" in it.transports()
            TransportMode.UDP -> "udp" in it.transports()
        }
    }
