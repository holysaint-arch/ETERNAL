package app.smartvpn.vpn.engine

/**
 * The lifecycle state of a VPN engine, normalized so the Connection Manager (and, later, the Engine Router) can
 * reason about any engine -- sing-box, OpenVPN, or a future one -- without knowing its internals.
 *
 * This is the first increment of the Engine Adapter foundation. It is a pure, Android-free data model, deliberately
 * NOT yet wired into SmartVpnService's live sing-box/OpenVPN code paths: today those engines keep their own,
 * engine-specific state reporting (VpnState, OpenVpnEngine's management-socket states). Routing them through this
 * model is a separate, later migration, so that one engine failing or behaving oddly can never break the other.
 *
 * [Connected] and [Reconnecting] are the only states a healthy engine repeats itself into (a fresh latency number,
 * an updated reason) without that counting as a lifecycle violation -- see [EngineLifecycle.isValidTransition].
 */
sealed class EngineState {
    /** Created but not yet asked to do anything. */
    object Idle : EngineState()

    /** Engine-level setup (e.g. loading its native library, opening its control socket) is running. */
    object Initializing : EngineState()

    /** A specific profile's configuration is being checked against the engine before it is dialed. */
    object Validating : EngineState()

    /** The engine is dialing a server. Nothing has been confirmed as carrying traffic yet. */
    object Starting : EngineState()

    /**
     * The engine reports success AND it was confirmed end-to-end (never on a loopback/control-plane answer alone --
     * see SmartVpnService's tunnelProvenEndToEnd/confirmTunnelTraffic, which is what any real adapter must call
     * before reporting this state).
     */
    data class Connected(val latencyMs: Long) : EngineState()

    /** Was connected, lost it, and is trying to recover without a full restart. */
    data class Reconnecting(val reason: String) : EngineState()

    /** Stop was requested; cleanup is in progress. */
    object Stopping : EngineState()

    /** Fully stopped and safe to discard or reuse for a new attempt. */
    object Stopped : EngineState()

    /** Could not reach [Connected] and gave up. [retryable] is a hint, not a guarantee, to whoever picks the next profile. */
    data class Failed(val reason: String, val retryable: Boolean) : EngineState()
}
