package app.smartvpn

import app.smartvpn.vpn.TunnelVerification
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks in the one rule the whole sing-box/OpenVPN reconnect work in this increment depends on: a local probe
 * (loopback proxy answering, or the engine subprocess reporting CONNECTED) must never, by itself, be allowed to
 * report Connected. See TunnelVerification's doc and SmartVpnService's verifyFixed/chooseFastest/tryOpenVpn, which
 * all follow this exact truth table.
 */
class TunnelVerificationTest {

    @Test
    fun bothChecksPassingReportsConnected() {
        assertTrue(TunnelVerification.shouldReportConnected(localProbeOk = true, endToEndProven = true))
    }

    @Test
    fun localProbeAloneNeverReportsConnected() {
        // This is the exact false-positive this increment's TUN-bound verification exists to prevent: the server
        // answered the local/control-plane probe, but nothing proved the Android VPN network itself carries traffic.
        assertFalse(TunnelVerification.shouldReportConnected(localProbeOk = true, endToEndProven = false))
    }

    @Test
    fun endToEndAloneWithoutALocalProbeNeverReportsConnected() {
        // Should not arise in practice (the end-to-end probe is only run after the local probe succeeds), but the
        // rule itself must not depend on that ordering to be safe.
        assertFalse(TunnelVerification.shouldReportConnected(localProbeOk = false, endToEndProven = true))
    }

    @Test
    fun neitherCheckPassingNeverReportsConnected() {
        assertFalse(TunnelVerification.shouldReportConnected(localProbeOk = false, endToEndProven = false))
    }
}
