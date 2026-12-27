package app.smartvpn

import app.smartvpn.vpn.engine.EngineLifecycle
import app.smartvpn.vpn.engine.EngineState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineLifecycleTest {

    @Test
    fun normalStartupPathIsValid() {
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Idle, EngineState.Initializing))
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Initializing, EngineState.Validating))
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Validating, EngineState.Starting))
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Starting, EngineState.Connected(120)))
    }

    @Test
    fun cannotSkipStraightToConnected() {
        assertFalse(EngineLifecycle.isValidTransition(EngineState.Idle, EngineState.Connected(50)))
        assertFalse(EngineLifecycle.isValidTransition(EngineState.Initializing, EngineState.Connected(50)))
        assertFalse(EngineLifecycle.isValidTransition(EngineState.Validating, EngineState.Connected(50)))
    }

    @Test
    fun connectedCanDropToReconnectingAndRecover() {
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Connected(80), EngineState.Reconnecting("lost network")))
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Reconnecting("lost network"), EngineState.Connected(95)))
    }

    @Test
    fun connectedAndReconnectingMayRefreshThemselves() {
        // A fresh latency number, or an updated reason, is not a new lifecycle step.
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Connected(80), EngineState.Connected(95)))
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Reconnecting("a"), EngineState.Reconnecting("b")))
    }

    @Test
    fun oneShotStatesAreNotTheirOwnSuccessor() {
        assertFalse(EngineLifecycle.isValidTransition(EngineState.Starting, EngineState.Starting))
        assertFalse(EngineLifecycle.isValidTransition(EngineState.Validating, EngineState.Validating))
        assertFalse(EngineLifecycle.isValidTransition(EngineState.Stopped, EngineState.Stopped))
    }

    @Test
    fun stoppingAlwaysReachableButOnlyStoppedFollowsStopping() {
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Idle, EngineState.Stopping))
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Starting, EngineState.Stopping))
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Connected(1), EngineState.Stopping))
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Stopping, EngineState.Stopped))
        assertFalse(EngineLifecycle.isValidTransition(EngineState.Stopping, EngineState.Idle))
        assertFalse(EngineLifecycle.isValidTransition(EngineState.Stopping, EngineState.Connected(1)))
    }

    @Test
    fun stoppedEngineCanOnlyBeReusedByInitializingAgain() {
        assertTrue(EngineLifecycle.isValidTransition(EngineState.Stopped, EngineState.Initializing))
        assertFalse(EngineLifecycle.isValidTransition(EngineState.Stopped, EngineState.Connected(1)))
        assertFalse(EngineLifecycle.isValidTransition(EngineState.Stopped, EngineState.Starting))
    }

    @Test
    fun failedCanRetryOrStopButNotJumpToConnected() {
        val failed = EngineState.Failed("rejected by the engine", retryable = false)
        assertTrue(EngineLifecycle.isValidTransition(failed, EngineState.Initializing))
        assertTrue(EngineLifecycle.isValidTransition(failed, EngineState.Stopping))
        assertTrue(EngineLifecycle.isValidTransition(failed, EngineState.Stopped))
        assertFalse(EngineLifecycle.isValidTransition(failed, EngineState.Connected(1)))
        assertFalse(EngineLifecycle.isValidTransition(failed, EngineState.Validating))
    }

    @Test
    fun isTerminalOnlyForStopped() {
        assertTrue(EngineLifecycle.isTerminal(EngineState.Stopped))
        assertFalse(EngineLifecycle.isTerminal(EngineState.Idle))
        assertFalse(EngineLifecycle.isTerminal(EngineState.Failed("x", false)))
        assertFalse(EngineLifecycle.isTerminal(EngineState.Connected(1)))
    }

    @Test
    fun isHealthyOnlyForConnected() {
        assertTrue(EngineLifecycle.isHealthy(EngineState.Connected(1)))
        assertFalse(EngineLifecycle.isHealthy(EngineState.Starting))
        assertFalse(EngineLifecycle.isHealthy(EngineState.Reconnecting("x")))
        assertFalse(EngineLifecycle.isHealthy(EngineState.Stopped))
    }
}
