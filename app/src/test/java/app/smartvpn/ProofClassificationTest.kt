package app.smartvpn

import app.smartvpn.vpn.ProofClassification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks in the counts-to-verdict rule boundTunnelProbe() falls back on once no test target was actually answered,
 * and the separate question of which outcomes even count as "not actually answered". Two regressions this guards:
 *
 * 1. (Round 49's audit) A clean sweep of timeouts/no-route against a small, fixed list of public test addresses
 *    (addresses a censoring network can filter even through a perfectly healthy tunnel) used to be reported as
 *    Proof.NoTraffic -- a real HARD_FAIL against the profile's health -- instead of Proof.CannotVerify, which health
 *    tracking treats as INCONCLUSIVE and ignores.
 * 2. (Round 52) A TCP reset (ECONNREFUSED) used to count as Proof.Ok on its own, on the theory that something at the
 *    far end must have answered to send it. That is unsafe: right after a network change, a Network whose VPN route
 *    is still being rebuilt can generate a reset immediately and purely locally -- a false "proof", distinguishable
 *    from a real one only by its suspiciously low latency, that let Smart Connect/OpenVPN's reconnect path report a
 *    false Connected state exactly in the reconnect-after-outage window users actually hit this in. A reset is now
 *    folded into the same "inconclusive" bucket as a timeout.
 */
class ProofClassificationTest {

    @Test
    fun allBindFailuresIsCannotVerify() {
        val v = ProofClassification.classify(targets = 5, bindFailures = 5, noRoute = 0, timeouts = 0, refused = 0, other = 0)
        assertTrue(v is ProofClassification.Verdict.CannotVerify)
    }

    @Test
    fun bindFailuresPlusNoRouteCoveringEveryTargetIsCannotVerify() {
        val v = ProofClassification.classify(targets = 5, bindFailures = 2, noRoute = 3, timeouts = 0, refused = 0, other = 0)
        assertTrue(v is ProofClassification.Verdict.CannotVerify)
    }

    @Test
    fun allTimeoutsWithNoOtherErrorsIsCannotVerify() {
        // The specific gap Round 49's audit found: a pure timeout sweep (every fixed test address simply never
        // answered -- plausible on a network that filters them) must not be blamed on the server.
        val v = ProofClassification.classify(targets = 5, bindFailures = 0, noRoute = 0, timeouts = 5, refused = 0, other = 0)
        assertTrue(v is ProofClassification.Verdict.CannotVerify)
    }

    @Test
    fun mixedBindFailureNoRouteAndTimeoutWithNoOtherErrorsIsCannotVerify() {
        val v = ProofClassification.classify(targets = 5, bindFailures = 1, noRoute = 2, timeouts = 2, refused = 0, other = 0)
        assertTrue(v is ProofClassification.Verdict.CannotVerify)
    }

    @Test
    fun aSingleGenuineOtherErrorAlongsideTimeoutsIsNoTraffic() {
        // The one case that must still count as real evidence: something beyond "never answered, no route, or
        // couldn't bind" happened -- e.g. a connection was actively torn down in an unrecognized way.
        val v = ProofClassification.classify(targets = 5, bindFailures = 0, noRoute = 0, timeouts = 4, refused = 0, other = 1)
        assertEquals(ProofClassification.Verdict.NoTraffic, v)
    }

    @Test
    fun allOtherErrorsIsNoTraffic() {
        val v = ProofClassification.classify(targets = 3, bindFailures = 0, noRoute = 0, timeouts = 0, refused = 0, other = 3)
        assertEquals(ProofClassification.Verdict.NoTraffic, v)
    }

    @Test
    fun partialCoverageStillCountsAsNoTraffic() {
        // Some targets simply unaccounted-for in these buckets (e.g. still in flight when counted) must not be
        // silently treated as a clean sweep either; the require() below guards targets <= 0, this guards undercount.
        val v = ProofClassification.classify(targets = 5, bindFailures = 1, noRoute = 1, timeouts = 1, refused = 0, other = 0)
        assertEquals(ProofClassification.Verdict.NoTraffic, v)
    }

    @Test
    fun allResetsWithNoOtherErrorsIsCannotVerify() {
        // The regression this test exists to pin down: a TCP reset used to count as Proof.Ok on its own ("the far
        // end answered"). It cannot be trusted that way -- right after a network change, a Network whose VPN route
        // is still being rebuilt can bounce a connect() attempt immediately and purely locally, before anything
        // ever leaves the device. That false reset is what let a profile show Connected (often with a suspiciously
        // low "latency") immediately after an internet drop/restore even though the tunnel carried nothing. A clean
        // sweep of resets must now be inconclusive, the same as a clean sweep of timeouts.
        val v = ProofClassification.classify(targets = 5, bindFailures = 0, noRoute = 0, timeouts = 0, refused = 5, other = 0)
        assertTrue(v is ProofClassification.Verdict.CannotVerify)
    }

    @Test
    fun mixedTimeoutNoRouteAndRefusedWithNoOtherErrorsIsCannotVerify() {
        val v = ProofClassification.classify(targets = 6, bindFailures = 1, noRoute = 1, timeouts = 2, refused = 2, other = 0)
        assertTrue(v is ProofClassification.Verdict.CannotVerify)
    }

    @Test
    fun aGenuineOtherErrorAlongsideRefusedIsNoTraffic() {
        val v = ProofClassification.classify(targets = 5, bindFailures = 0, noRoute = 0, timeouts = 0, refused = 4, other = 1)
        assertEquals(ProofClassification.Verdict.NoTraffic, v)
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroTargetsIsRejected() {
        ProofClassification.classify(targets = 0, bindFailures = 0, noRoute = 0, timeouts = 0, refused = 0, other = 0)
    }
}
