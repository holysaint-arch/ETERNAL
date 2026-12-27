package app.smartvpn.vpn.engine

/**
 * Validates transitions between [EngineState]s. Pure, no Android, no coroutines -- unit-testable on its own
 * (see EngineLifecycleTest), and meant to be the one place that knows which state changes are legal, instead of
 * each adapter re-deciding it ad hoc.
 *
 * A future adapter can use [isValidTransition] to refuse (and log) a state change its own engine code tried to make
 * by mistake -- for example, reporting Connected straight from Idle without ever validating or starting.
 */
object EngineLifecycle {

    private enum class Kind { IDLE, INITIALIZING, VALIDATING, STARTING, CONNECTED, RECONNECTING, STOPPING, STOPPED, FAILED }

    private fun kindOf(state: EngineState): Kind = when (state) {
        is EngineState.Idle -> Kind.IDLE
        is EngineState.Initializing -> Kind.INITIALIZING
        is EngineState.Validating -> Kind.VALIDATING
        is EngineState.Starting -> Kind.STARTING
        is EngineState.Connected -> Kind.CONNECTED
        is EngineState.Reconnecting -> Kind.RECONNECTING
        is EngineState.Stopping -> Kind.STOPPING
        is EngineState.Stopped -> Kind.STOPPED
        is EngineState.Failed -> Kind.FAILED
    }

    // A state can always move toward Stopping/Stopped (the user can stop at any point), and Failed can always be
    // retried from Initializing. Every other edge models the one real path an engine takes to get healthy.
    private val allowed: Map<Kind, Set<Kind>> = mapOf(
        Kind.IDLE to setOf(Kind.INITIALIZING, Kind.STOPPING),
        Kind.INITIALIZING to setOf(Kind.VALIDATING, Kind.FAILED, Kind.STOPPING),
        Kind.VALIDATING to setOf(Kind.STARTING, Kind.FAILED, Kind.STOPPING),
        Kind.STARTING to setOf(Kind.CONNECTED, Kind.FAILED, Kind.STOPPING),
        Kind.CONNECTED to setOf(Kind.RECONNECTING, Kind.FAILED, Kind.STOPPING),
        Kind.RECONNECTING to setOf(Kind.CONNECTED, Kind.FAILED, Kind.STOPPING),
        Kind.STOPPING to setOf(Kind.STOPPED),
        Kind.STOPPED to setOf(Kind.INITIALIZING),
        Kind.FAILED to setOf(Kind.INITIALIZING, Kind.STOPPING, Kind.STOPPED),
    )

    // Connected and Reconnecting are allowed to repeat themselves (a fresh latency number, an updated reason)
    // without that being a new transition; every other state is a one-shot step, never its own successor.
    private val selfLoopAllowed = setOf(Kind.CONNECTED, Kind.RECONNECTING)

    fun isValidTransition(from: EngineState, to: EngineState): Boolean {
        val f = kindOf(from)
        val t = kindOf(to)
        if (f == t) return f in selfLoopAllowed
        return allowed[f]?.contains(t) == true
    }

    /** True once the engine is fully stopped and safe to discard or reuse. */
    fun isTerminal(state: EngineState): Boolean = kindOf(state) == Kind.STOPPED

    /** True only for a confirmed, end-to-end Connected state -- never for Starting/Reconnecting. */
    fun isHealthy(state: EngineState): Boolean = state is EngineState.Connected
}
