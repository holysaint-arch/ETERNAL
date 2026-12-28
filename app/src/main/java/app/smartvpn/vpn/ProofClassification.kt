package app.smartvpn.vpn

/**
 * The counts-to-verdict rule [boundTunnelProbe] falls back on once no target answered: given how many of the probe's
 * targets ended in each outcome, decide whether that is real evidence the tunnel carries no traffic, or whether it
 * only proves the probe itself could not reach a verdict (and so must not count against a profile's health).
 *
 * Pulled out as a pure function (no Android, no threads, no sockets) purely so this specific rule is directly
 * unit-testable (see ProofClassificationTest) without spinning up real sockets against real VPN networks. The real
 * call site in [SmartVpnService.boundTunnelProbe] computes the same five counts from its own probe threads and asks
 * this function for the verdict instead of repeating the arithmetic inline.
 */
object ProofClassification {

    /** Mirrors [SmartVpnService]'s private `Proof` for exactly the two outcomes this rule can produce. */
    sealed interface Verdict {
        data class CannotVerify(val why: String) : Verdict
        object NoTraffic : Verdict
    }

    /**
     * @param targets total number of addresses the probe attempted (always > 0; [boundTunnelProbe] returns
     *   [Verdict.CannotVerify] directly, without calling this function, when there were no VPN networks to test at all).
     * @param bindFailures could not even bind a socket to the VPN network (the network disappeared mid-probe, etc).
     * @param noRoute the OS reported no route to that address (a split-tunnel config that does not route it).
     * @param timeouts the connection attempt was never answered at all within the probe's deadline.
     * @param refused the connection was actively reset (ECONNREFUSED). This used to count as proof on its own ("the
     *   far end answered"), but it is not reliable: right after a network change, a Network whose kernel-level
     *   route for a VPN is still being rebuilt can bounce a connect() immediately and purely locally, long before
     *   anything reaches the real remote host -- a false reset, indistinguishable from a real one by this API. So a
     *   reset is treated the same as a timeout here: real, but not provable, evidence -- never proof of a working
     *   tunnel, and (bucketed together with the other inconclusive reasons) not proof of a broken one either.
     * @param other every other failure (a genuine, specific network error that neither bind-failure, no-route,
     *   timeout nor refused already accounts for).
     */
    fun classify(targets: Int, bindFailures: Int, noRoute: Int, timeouts: Int, refused: Int, other: Int): Verdict {
        require(targets > 0) { "classify() is only meaningful once at least one target was attempted" }
        if (bindFailures == targets) {
            return Verdict.CannotVerify("bindSocket failed on every attempt")
        }
        if (bindFailures + noRoute == targets) {
            return Verdict.CannotVerify("the tunnel has no route to any test address (split tunnel?)")
        }
        if (other == 0 && bindFailures + noRoute + timeouts + refused == targets) {
            // Every target either could not bind, had no route, simply never answered in time, or was reset -- against
            // a small, fixed list of public addresses that some networks specifically filter even through a healthy
            // tunnel (DNS-over-TLS resolvers are a known target of exactly that kind of filtering), and a reset that
            // can itself be generated locally by a half-rebuilt route, a clean sweep of these four is not solid
            // evidence the tunnel itself is broken. Only a genuine, distinct network error (the "other" bucket) on
            // top of that would point at something more specific.
            return Verdict.CannotVerify(
                "none of the test addresses gave a trustworthy answer (bindFailures=$bindFailures, " +
                    "noRoute=$noRoute, timeouts=$timeouts, refused=$refused); inconclusive rather than blaming the server"
            )
        }
        return Verdict.NoTraffic
    }
}
