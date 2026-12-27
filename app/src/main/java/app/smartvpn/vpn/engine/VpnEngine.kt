package app.smartvpn.vpn.engine

import app.smartvpn.data.Profile
import kotlinx.coroutines.flow.StateFlow

/**
 * A normalized lifecycle contract a VPN engine -- sing-box, OpenVPN, or a future one -- can be wrapped in, so the
 * code above it (a future Connection Manager / Engine Router) can start, stop, validate and health-check any engine
 * the same way, and one engine's bugs or crashes cannot reach into another's code path.
 *
 * Scope note (this increment only): this is the interface and its lifecycle states ([EngineState],
 * [EngineLifecycle]) only. SmartVpnService's real sing-box path (trySingbox/watchSingbox/ConfigBuilder/ClashClient)
 * and its real OpenVPN path (tryOpenVpn/OpenVpnEngine) are NOT yet rewritten to implement or go through this
 * interface -- "keep existing engine implementations working through adapters, do not migrate or replace engines
 * yet" was the explicit instruction this was built under. Adapting each engine to this contract, one at a time,
 * without changing its observable behavior, is the next phase.
 *
 * Every implementation must hold to the same rule already enforced by hand in SmartVpnService: [EngineState.Connected]
 * is reported only after a real, end-to-end proof (a socket bound to the actual VPN network answered), never on a
 * loopback/control-plane probe or a "the subprocess says CONNECTED" message alone.
 */
interface VpnEngine {
    /** Stable id for logs and diagnostics, e.g. "singbox" or "openvpn". Never the profile id. */
    val id: String

    /** Current lifecycle state; a future Connection Manager observes this instead of polling. */
    val state: StateFlow<EngineState>

    /** One-time engine-level setup (loading a native library, opening a control socket). Safe to call once per engine instance. */
    suspend fun initialize()

    /** Checks [profile]'s configuration against this engine without dialing anything. */
    suspend fun validate(profile: Profile): ValidationResult

    /** Dials [profile]. Must not report [EngineState.Connected] without an end-to-end proof (see class doc). */
    suspend fun start(profile: Profile): StartResult

    /** Stops the current connection, if any. Safe to call when already stopped. */
    suspend fun stop()

    /** Releases any resources this engine instance holds (sockets, native handles, temp files). Terminal: a new instance is needed after this. */
    suspend fun cleanup()

    /** A snapshot for diagnostics -- does not replace observing [state]. */
    fun healthReport(): EngineHealth
}

/** Result of [VpnEngine.validate]. */
sealed interface ValidationResult {
    /** The engine accepts this configuration; it may still fail to connect later for unrelated (e.g. network) reasons. */
    object Ok : ValidationResult

    /** The engine itself rejects this configuration (e.g. schema drift, unsupported field). Deterministic: retrying without changing the config will not help. */
    data class Rejected(val reason: String) : ValidationResult
}

/** Result of [VpnEngine.start]. */
sealed interface StartResult {
    data class Started(val state: EngineState.Connected) : StartResult

    /** [retryable] is a hint for the caller (e.g. a dropped network is retryable, a rejected login usually is not). */
    data class Failed(val reason: String, val retryable: Boolean) : StartResult
}

/** A point-in-time diagnostic snapshot; [state] mirrors [VpnEngine.state] at the moment this was taken. */
data class EngineHealth(val state: EngineState, val lastError: String?, val sinceMs: Long)
