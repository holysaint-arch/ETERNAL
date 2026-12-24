package app.smartvpn.vpn

/**
 * How long OpenVPN waits at its management hold before the next try, by how many tries in a row have failed.
 * The first try after a drop is never delayed; a server that keeps refusing is not hammered (and the battery is spared).
 */
object ReconnectBackoff {
    private val STEPS_MS = longArrayOf(0L, 250L, 500L, 1_000L, 2_000L, 3_000L)

    fun delayFor(failedTries: Int): Long = STEPS_MS[failedTries.coerceIn(0, STEPS_MS.size - 1)]
}
