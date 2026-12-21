package app.smartvpn

import app.smartvpn.core.ClashApi
import app.smartvpn.core.ConfigBuilder
import app.smartvpn.core.EngineServer
import app.smartvpn.core.LocalProxy
import app.smartvpn.data.Settings
import app.smartvpn.data.usableProfiles
import app.smartvpn.parse.Importer
import app.smartvpn.parse.LinkParser
import app.smartvpn.parse.ParseException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Base64

class TunnelLinksTest {

    private val hexKey = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"

    private fun parseFails(link: String, part: String) {
        try {
            LinkParser.parse(link)
            fail("should not parse: $link")
        } catch (e: ParseException) {
            assertTrue("'${e.message}' should mention '$part'", e.message!!.contains(part))
        }
    }

    // ----------------------------------------------------------------- SSH

    @Test
    fun sshWithPassword() {
        val p = LinkParser.parse("ssh://root:pw%21@203.0.113.5:2222#My%20SSH")
        assertEquals("My SSH", p.name)
        assertEquals("ssh", p.protocol)
        assertNull(p.tunnel)
        assertEquals("ssh", p.outbound["type"]!!.jsonPrimitive.content)
        assertEquals("203.0.113.5", p.outbound["server"]!!.jsonPrimitive.content)
        assertEquals("2222", p.outbound["server_port"]!!.jsonPrimitive.content)
        assertEquals("root", p.outbound["user"]!!.jsonPrimitive.content)
        assertEquals("pw!", p.outbound["password"]!!.jsonPrimitive.content)
    }

    @Test
    fun sshPortDefaultsTo22() {
        val p = LinkParser.parse("ssh://root:pw@example.com")
        assertEquals("22", p.outbound["server_port"]!!.jsonPrimitive.content)
    }

    @Test
    fun sshNeedsAPasswordOrKey() {
        parseFails("ssh://root@example.com", "password or a private key")
        parseFails("ssh://example.com", "user")
    }

    @Test
    fun sshKeyAndHostKey() {
        val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n-----END OPENSSH PRIVATE KEY-----\n"
        val b64 = Base64.getEncoder().encodeToString(pem.toByteArray())
        val p = LinkParser.parse("ssh://root@example.com:22?key=$b64&hostkey=ssh-ed25519%20AAAAC3Nza")
        assertTrue(p.outbound["private_key"]!!.jsonPrimitive.content.contains("PRIVATE KEY"))
        assertEquals("ssh-ed25519 AAAAC3Nza", p.outbound["host_key"]!!.jsonArray[0].jsonPrimitive.content)
        parseFails("ssh://root@example.com?key=bm90IGEga2V5", "private key")
    }

    // --------------------------------------------------------------- dnstt

    private val dnsttLink = "dnstt://tunnel:pw@t.example.com?pubkey=$hexKey&udp=178.22.122.100&upstream=ssh#Blackout"

    @Test
    fun dnsttOverUdpWithSsh() {
        val p = LinkParser.parse(dnsttLink)
        assertEquals("Blackout", p.name)
        assertEquals("dnstt", p.protocol)
        val t = p.tunnel!!
        assertEquals("dnstt", t["kind"]!!.jsonPrimitive.content)
        assertEquals("t.example.com", t["domain"]!!.jsonPrimitive.content)
        assertEquals(hexKey, t["pubkey"]!!.jsonPrimitive.content)
        assertEquals("udp", t["mode"]!!.jsonPrimitive.content)
        assertEquals("178.22.122.100:53", t["resolver"]!!.jsonPrimitive.content)
        assertEquals("ssh", p.outbound["type"]!!.jsonPrimitive.content)
        assertEquals("127.0.0.1", p.outbound["server"]!!.jsonPrimitive.content)
        assertEquals("tunnel", p.outbound["user"]!!.jsonPrimitive.content)
    }

    @Test
    fun dnsttSocksUpstreamAndDoh() {
        val p = LinkParser.parse("dnstt://t.example.com?pubkey=$hexKey&doh=https://1.1.1.1/dns-query&upstream=socks")
        assertEquals("doh", p.tunnel!!["mode"]!!.jsonPrimitive.content)
        assertEquals("socks", p.outbound["type"]!!.jsonPrimitive.content)
        assertEquals("t.example.com", p.name)
    }

    @Test
    fun dnsttRejectsBadInput() {
        parseFails("dnstt://u:p@t.example.com?udp=1.1.1.1", "pubkey")
        parseFails("dnstt://u:p@t.example.com?pubkey=abc&udp=1.1.1.1", "64 hex")
        parseFails("dnstt://u:p@t.example.com?pubkey=$hexKey", "exactly one resolver")
        parseFails("dnstt://u:p@t.example.com?pubkey=$hexKey&udp=1.1.1.1&dot=1.1.1.1", "exactly one resolver")
        parseFails("dnstt://u:p@t.example.com?pubkey=$hexKey&udp=dns.example.net", "IP address")
        parseFails("dnstt://u:p@t.example.com?pubkey=$hexKey&doh=https://dns.google/dns-query", "IP address")
        parseFails("dnstt://u:p@t.example.com?pubkey=$hexKey&doh=http://1.1.1.1/dns-query", "https")
        parseFails("dnstt://u:p@nodots?pubkey=$hexKey&udp=1.1.1.1", "domain")
        parseFails("dnstt://u:p@t.example.com?pubkey=$hexKey&udp=1.1.1.1&upstream=vless", "ssh or socks")
    }

    // ---------------------------------------------------------------- Soar

    @Test
    fun soarWithResolversAndDiscovery() {
        val p = LinkParser.parse("soar://t.example.com?key=$hexKey&resolvers=10.0.0.1:53,10.0.0.2&discovery=ir#Soar%20IR")
        assertEquals("Soar IR", p.name)
        assertEquals("soar", p.protocol)
        val t = p.tunnel!!
        assertEquals("t.example.com", t["zone"]!!.jsonPrimitive.content)
        val resolvers = t["resolvers"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("10.0.0.1:53", "10.0.0.2:53"), resolvers)
        assertEquals("IR", t["discovery"]!!.jsonPrimitive.content)
        assertEquals("socks", p.outbound["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun soarAcceptsBase64KeyAndRejectsBadOnes() {
        val raw = ByteArray(32) { it.toByte() }
        val b64 = Base64.getEncoder().encodeToString(raw)
        assertNotNull(LinkParser.parse("soar://t.example.com?key=${b64.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D")}&discovery=IR"))
        parseFails("soar://t.example.com?key=short&discovery=IR", "32 bytes")
        parseFails("soar://t.example.com?key=$hexKey", "resolvers")
        parseFails("soar://t.example.com?key=$hexKey&discovery=Iran", "country code")
    }

    // -------------------------------------------------------- Integration

    @Test
    fun tunnelServersAreNeverUsedBySmartConnect() {
        val outcome = Importer.fromText(dnsttLink + "\nssh://root:pw@203.0.113.5:22#plain")
        assertEquals(2, outcome.profiles.size)
        val tunnel = outcome.profiles.first { it.protocol == "dnstt" }
        val ssh = outcome.profiles.first { it.protocol == "ssh" }
        assertNotNull(tunnel.tunnel)
        assertNull(ssh.tunnel)
        val usable = usableProfiles(outcome.profiles, Settings())
        assertEquals(listOf(ssh.id), usable.map { it.id })
    }

    /** Real configs for the workflow's `sing-box check`: SSH, and a tunnel server with the app excluded from the VPN. */
    @Test
    fun writesTunnelConfigs() {
        val dir = File("build/test-configs").apply { mkdirs() }
        val proxy = LocalProxy(port = 20808, user = "u", pass = "p")
        val ssh = LinkParser.parse("ssh://root:pw@203.0.113.5:22#plain").outbound
        File(dir, "ssh.json").writeText(ConfigBuilder.build(ssh, proxy))

        val tunnel = LinkParser.parse(dnsttLink).outbound
        val multi = ConfigBuilder.buildMulti(
            listOf(EngineServer("s0", tunnel)), "s0", proxy, ClashApi(9090, "secret"),
            withTun = true, excludePackage = "app.smartvpn",
        )
        val json = Json.parseToJsonElement(multi).jsonObject
        val tun = json["inbounds"]!!.jsonArray.map { it.jsonObject }.first { it["type"]!!.jsonPrimitive.content == "tun" }
        assertEquals("app.smartvpn", tun["exclude_package"]!!.jsonArray[0].jsonPrimitive.content)
        File(dir, "dnstt-ssh-multi.json").writeText(multi)

        val soar = LinkParser.parse("soar://t.example.com?key=$hexKey&discovery=IR").outbound
        File(dir, "soar-socks.json").writeText(ConfigBuilder.build(soar, proxy))
    }

    @Test
    fun noExcludePackageUnlessAskedFor() {
        val ssh = LinkParser.parse("ssh://root:pw@203.0.113.5:22").outbound
        val multi = ConfigBuilder.buildMulti(
            listOf(EngineServer("s0", ssh)), "s0", LocalProxy(1, "u", "p"), ClashApi(2, "s"), withTun = true,
        )
        val tun = Json.parseToJsonElement(multi).jsonObject["inbounds"]!!.jsonArray.map { it.jsonObject }
            .first { it["type"]!!.jsonPrimitive.content == "tun" }
        assertNull(tun["exclude_package"])
    }
}
