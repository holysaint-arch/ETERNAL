package app.smartvpn.vpn

import app.smartvpn.data.Attempt
import app.smartvpn.data.AttemptResult
import app.smartvpn.data.Profile
import app.smartvpn.data.hasTunnel
import app.smartvpn.data.isCisco

/**
 * Decides whether a profile's recent attempts earn automatic quarantine. Pure and side-effect free, so it is
 * covered by HealthPolicyTest without Android.
 *
 * The caller must only ever record a HARD_FAIL when: the phone had working internet before and after the attempt,
 * the attempt ran its full timeout, the network did not change mid-attempt, and the result was a rejected
 * login/handshake, a server unreachable while the internet itself worked, or a connection with no confirmed
 * traffic. A cancelled attempt, a dropped network, or anything inconclusive must be recorded as INCONCLUSIVE (or
 * not recorded at all) -- this policy trusts that distinction completely and cannot see past it.
 */
object HealthPolicy {
    data class Settings(
        /** Consecutive hard failures (ignoring inconclusive attempts) needed before quarantine is even considered. */
        val failureThreshold: Int = 5,
        /** Those failures must span at least this many different networks, so one bad Wi-Fi does not condemn a server. */
        val minDistinctNetworks: Int = 2,
        /** ...and at least this much real time, so a quick burst of retries cannot trigger it by itself. */
        val minSpanMs: Long = 3L * 24 * 60 * 60 * 1000,
        /** If at least this fraction of a tested batch all hard-fail, the network is blamed instead of the servers. */
        val massFailureGuardFraction: Double = 0.8,
    )

    private const val RECENTLY_ADDED_MS = 24L * 60 * 60 * 1000

    /**
     * True when [history] (one profile's attempts, oldest first) earns automatic quarantine under [settings].
     * Looks only at the run of HARD_FAILs since the last SUCCESS (or the start of history) -- any SUCCESS clears it.
     */
    fun shouldQuarantine(history: List<Attempt>, settings: Settings = Settings()): Boolean {
        val streak = trailingHardFailStreak(history)
        if (streak.size < settings.failureThreshold) return false
        if (streak.map { it.networkKey }.toSet().size < settings.minDistinctNetworks) return false
        return streak.last().at - streak.first().at >= settings.minSpanMs
    }

    /** The most recent run of consecutive HARD_FAILs: INCONCLUSIVE entries are skipped over, a SUCCESS stops it. */
    fun trailingHardFailStreak(history: List<Attempt>): List<Attempt> {
        val streak = mutableListOf<Attempt>()
        for (attempt in history.asReversed()) {
            when (attempt.result) {
                AttemptResult.SUCCESS -> break
                AttemptResult.HARD_FAIL -> streak.add(0, attempt)
                AttemptResult.INCONCLUSIVE -> {}
            }
        }
        return streak
    }

    /**
     * A guard for a batch of profiles tested together (several outages in a row, or a manual "check all servers"
     * run): if at least [Settings.massFailureGuardFraction] of [recentOutcomes] are HARD_FAIL, the phone's own
     * network is the likely cause, not the servers, so nothing from that batch should be quarantined.
     */
    fun massFailureSuppresses(recentOutcomes: List<AttemptResult>, settings: Settings = Settings()): Boolean {
        if (recentOutcomes.isEmpty()) return false
        val hardFails = recentOutcomes.count { it == AttemptResult.HARD_FAIL }
        return hardFails.toDouble() / recentOutcomes.size >= settings.massFailureGuardFraction
    }

    /**
     * True when [profile] must never be auto-quarantined on its own merits: it is selected, currently connected,
     * added in the last 24 hours, a DNS-tunnel config (only ever picked by hand, so it is never tested by Smart
     * Connect), or a Cisco AnyConnect entry (this app only hands those to the system client, it never connects
     * them itself). The caller must separately refuse to quarantine the very last remaining profile, since that
     * needs the whole list, not just this one.
     */
    fun isExempt(profile: Profile, selectedId: String?, connectedId: String?, now: Long = System.currentTimeMillis()): Boolean =
        profile.id == selectedId || profile.id == connectedId || profile.hasTunnel || profile.isCisco ||
            now - profile.addedAt < RECENTLY_ADDED_MS
}
