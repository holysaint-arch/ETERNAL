package app.smartvpn

import app.smartvpn.vpn.ProofClassification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks in the counts-to-verdict rule boundTunnelProbe() falls back on once no test target was actually answered.
 * This is the rule Round 49's audit flagged as too narrow: a clean sweep of timeouts/no-route against a small, fixed
 * list of public test addresses (addresses a censoring network can filter even through a perfectly healthy tunnel)
 * used to be reported as Proof.NoTraffic -- a real HARD_FAIL against the profile's health -- instead of
 * Proof.CannotVerify, which health tracking treats as INCONCLUSIVE and ignores. These tests pin the widened rule down
 * so it cannot regress back to the narrow one.
 */
class ProofClassificationTest {

    @Test
    fun allBindFailuresIsCannotVerify() {
        val v = ProofClassification.classify(targets = 5, bindFailures = 5, noRoute = 0, timeouts = 0, other = 0)
        assertTrue(v is ProofClassification.Verdict.CannotVerify)
    }

    @Test
    fun bindFailuresPlusNoRouteCoveringEveryTargetIsCannotVerify() {
        val v = ProofClassification.classify(targets = 5, bindFailures = 2, noRoute = 3, timeouts = 0, other = 0)
        assertTrue(v is ProofClassification.Verdict.CannotVerify)
    }

    @Test
    fun allTimeoutsWithNoOtherErrorsIsCannotVerify() {
        // The specific gap Round 49's audit found: a pure timeout sweep (every fixed test address simply never
        // answered -- plausible on a network that filters them) must not be blamed on the server.
        val v = ProofClassification.classify(targets = 5, bindFailures = 0, noRoute = 0, timeouts = 5, other = 0)
        assertTrue(v is ProofClassification.Verdict.CannotVerify)
    }

    @Test
    fun mixedBindFailureNoRouteAndTimeoutWithNoOtherErrorsIsCannotVerify() {
        val v = ProofClassification.classify(targets = 5, bindFailures = 1, noRoute = 2, timeouts = 2, other = 0)
        assertTrue(v is ProofClassification.Verdict.CannotVerify)
    }

    @Test
    fun aSingleGenuineOtherErrorAlongsideTimeoutsIsNoTraffic() {
        // The one case that must still count as real evidence: something beyond "never answered, no route, or
        // couldn't bind" happened -- e.g. a connection was actively torn down in an unrecognized way.
        val v = ProofClassification.classify(targets = 5, bindFailures = 0, noRoute = 0, timeouts = 4, other = 1)
        assertEquals(ProofClassification.Verdict.NoTraffic, v)
    }

    @Test
    fun allOtherErrorsIsNoTraffic() {
        val v = ProofClassification.classify(targets = 3, bindFailures = 0, noRoute = 0, timeouts = 0, other = 3)
        assertEquals(ProofClassification.Verdict.NoTraffic, v)
    }

    @Test
    fun partialCoverageStillCountsAsNoTraffic() {
        // Some targets simply unaccounted-for in these four buckets (e.g. still in flight when counted) must not be
        // silently treated as a clean sweep either; the require() below guards targets <= 0, this guards undercount.
        val v = ProofClassification.classify(targets = 5, bindFailures = 1, noRoute = 1, timeouts = 1, other = 0)
        assertEquals(ProofClassification.Verdict.NoTraffic, v)
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroTargetsIsRejected() {
        ProofClassification.classify(targets = 0, bindFailures = 0, noRoute = 0, timeouts = 0, other = 0)
    }
}
