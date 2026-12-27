package app.smartvpn

import app.smartvpn.data.Attempt
import app.smartvpn.data.AttemptResult.HARD_FAIL
import app.smartvpn.data.AttemptResult.INCONCLUSIVE
import app.smartvpn.data.AttemptResult.SUCCESS
import app.smartvpn.data.Profile
import app.smartvpn.vpn.HealthPolicy
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val DAY = 24L * 60 * 60 * 1000

private fun profile(
    id: String = "p1",
    addedAt: Long = 0L,
    tunnel: JsonObject? = null,
    engine: String = "singbox",
) = Profile(id = id, name = "Test", protocol = "ssh", engine = engine, outbound = JsonObject(emptyMap()), addedAt = addedAt, tunnel = tunnel)

class HealthPolicyTest {

    @Test
    fun noHistoryNeverQuarantines() {
        assertFalse(HealthPolicy.shouldQuarantine(emptyList()))
    }

    @Test
    fun fewerFailuresThanThresholdIsNotEnough() {
        val history = (0 until 4).map { Attempt("wifi:$it", HARD_FAIL, it * DAY) }
        assertFalse(HealthPolicy.shouldQuarantine(history))
    }

    @Test
    fun sameNetworkEveryTimeIsNotEnough() {
        // 5 failures, enough time between them, but always the same network.
        val history = (0 until 5).map { Attempt("wifi:home", HARD_FAIL, it * DAY) }
        assertFalse(HealthPolicy.shouldQuarantine(history))
    }

    @Test
    fun enoughFailuresButTooSoonIsNotEnough() {
        // 5 failures across 2 networks, but all within a few minutes.
        val history = (0 until 5).map {
            Attempt(if (it % 2 == 0) "wifi:a" else "cell:1", HARD_FAIL, it * 60_000L)
        }
        assertFalse(HealthPolicy.shouldQuarantine(history))
    }

    @Test
    fun meetingAllThreeConditionsQuarantines() {
        val history = (0 until 5).map {
            Attempt(if (it % 2 == 0) "wifi:a" else "cell:1", HARD_FAIL, it * DAY)
        }
        assertTrue(HealthPolicy.shouldQuarantine(history))
    }

    @Test
    fun aSuccessResetsTheStreak() {
        val oldFailures = (0 until 5).map { Attempt(if (it % 2 == 0) "wifi:a" else "cell:1", HARD_FAIL, it * DAY) }
        val history = oldFailures + Attempt("wifi:a", SUCCESS, 10 * DAY) +
            listOf(Attempt("cell:1", HARD_FAIL, 11 * DAY), Attempt("wifi:a", HARD_FAIL, 12 * DAY))
        assertEquals(2, HealthPolicy.trailingHardFailStreak(history).size)
        assertFalse(HealthPolicy.shouldQuarantine(history))
    }

    @Test
    fun inconclusiveAttemptsAreSkippedNotCounted() {
        val history = listOf(
            Attempt("wifi:a", HARD_FAIL, 0L),
            Attempt("wifi:a", INCONCLUSIVE, 1 * DAY),
            Attempt("cell:1", HARD_FAIL, 2 * DAY),
            Attempt("wifi:b", INCONCLUSIVE, 3 * DAY),
            Attempt("cell:1", HARD_FAIL, 4 * DAY),
            Attempt("wifi:a", HARD_FAIL, 5 * DAY),
            Attempt("cell:1", HARD_FAIL, 6 * DAY),
        )
        // 5 hard fails survive after dropping the 2 inconclusive ones, across 2 distinct networks, over 6 days.
        assertEquals(5, HealthPolicy.trailingHardFailStreak(history).size)
        assertTrue(HealthPolicy.shouldQuarantine(history))
    }

    @Test
    fun customSettingsAreHonored() {
        // 3 failures across 2 networks, spanning the default 3-day minSpanMs exactly (0 .. 3*DAY) -- the earlier
        // version of this test only varied `it * DAY` for 3 iterations (0, DAY, 2*DAY), a 2-day span that fails the
        // *default* Settings' minSpanMs check on its own regardless of failureThreshold, so overriding only
        // failureThreshold here could never pass; the span must also be covered to isolate what this test means to
        // check (that a custom failureThreshold is honored), rather than smuggling in an unmet span requirement too.
        val history = listOf(
            Attempt("wifi:a", HARD_FAIL, 0L),
            Attempt("cell:1", HARD_FAIL, DAY),
            Attempt("wifi:a", HARD_FAIL, 3 * DAY),
        )
        assertFalse(HealthPolicy.shouldQuarantine(history)) // default threshold is 5
        assertTrue(HealthPolicy.shouldQuarantine(history, HealthPolicy.Settings(failureThreshold = 3)))
    }

    @Test
    fun massFailureGuardSuppressesWhenMostOfABatchFailed() {
        val mostlyFailed = List(8) { HARD_FAIL } + List(2) { SUCCESS }
        assertTrue(HealthPolicy.massFailureSuppresses(mostlyFailed))
        val halfFailed = List(5) { HARD_FAIL } + List(5) { SUCCESS }
        assertFalse(HealthPolicy.massFailureSuppresses(halfFailed))
        assertFalse(HealthPolicy.massFailureSuppresses(emptyList()))
    }

    @Test
    fun exemptionsProtectSelectedConnectedRecentTunnelAndCisco() {
        val old = -40 * DAY
        assertTrue(HealthPolicy.isExempt(profile(id = "sel", addedAt = old), selectedId = "sel", connectedId = null))
        assertTrue(HealthPolicy.isExempt(profile(id = "conn", addedAt = old), selectedId = null, connectedId = "conn"))
        assertTrue(HealthPolicy.isExempt(profile(id = "new", addedAt = 0L), selectedId = null, connectedId = null, now = 1000L))
        assertTrue(HealthPolicy.isExempt(profile(id = "t", addedAt = old, tunnel = JsonObject(emptyMap())), selectedId = null, connectedId = null))
        assertTrue(HealthPolicy.isExempt(profile(id = "c", addedAt = old, engine = "cisco"), selectedId = null, connectedId = null))
        assertFalse(HealthPolicy.isExempt(profile(id = "ordinary", addedAt = old), selectedId = "other", connectedId = null))
    }
}
