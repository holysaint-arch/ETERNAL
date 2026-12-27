package app.smartvpn.vpn

/**
 * The one decision rule behind every "show Connected" check in SmartVpnService (verifyFixed, chooseFastest,
 * watchSingbox's recovery branches, tryOpenVpn): a successful local/control-plane probe (sing-box's loopback proxy
 * answering, or the OpenVPN subprocess reporting CONNECTED) is necessary but never sufficient by itself. Connected
 * may only be reported once a second, independent, end-to-end check -- a real socket bound to the actual Android VPN
 * network (see SmartVpnService.confirmTunnelTraffic/tunnelProvenEndToEnd) -- also succeeded.
 *
 * Pulled out as a pure function (no Android, no coroutines) purely so this rule itself is directly unit-testable
 * (see TunnelVerificationTest) without needing a real VpnService, engine or network. The real call sites still do
 * the two checks with a short-circuit (the expensive end-to-end probe is skipped once the cheap local probe has
 * already failed) rather than calling this function directly, but they implement exactly this truth table.
 */
object TunnelVerification {
    /**
     * @param localProbeOk the server/engine itself answered (a loopback proxy probe, or "CONNECTED" from the engine).
     * @param endToEndProven a socket bound to the real VPN network was answered (see confirmTunnelTraffic).
     * @return true only when BOTH are true -- a false-connected state can never come from [localProbeOk] alone.
     */
    fun shouldReportConnected(localProbeOk: Boolean, endToEndProven: Boolean): Boolean =
        localProbeOk && endToEndProven
}
