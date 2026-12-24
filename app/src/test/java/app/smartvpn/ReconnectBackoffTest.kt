package app.smartvpn

import app.smartvpn.vpn.ReconnectBackoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectBackoffTest {
    @Test
    fun firstTryIsNeverDelayed() {
        assertEquals(0L, ReconnectBackoff.delayFor(0))
    }

    @Test
    fun followsTheAgreedSchedule() {
        val expected = listOf(0L, 250L, 500L, 1_000L, 2_000L, 3_000L)
        for ((tries, ms) in expected.withIndex()) assertEquals(ms, ReconnectBackoff.delayFor(tries))
    }

    @Test
    fun staysAtThreeSecondsAndNeverGoesBackwards() {
        var last = -1L
        for (tries in 0..50) {
            val ms = ReconnectBackoff.delayFor(tries)
            assertTrue(ms >= last)
            last = ms
        }
        assertEquals(3_000L, ReconnectBackoff.delayFor(1_000))
    }

    @Test
    fun anInvalidCountFallsBackToNoDelay() {
        assertEquals(0L, ReconnectBackoff.delayFor(-5))
    }
}
