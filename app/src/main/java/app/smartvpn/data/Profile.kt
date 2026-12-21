package app.smartvpn.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * One server the app can connect to.
 *
 * [engine] says which backend runs it. Right now only "singbox" exists
 * (VLESS, VMess, Trojan, Shadowsocks, Hysteria2). OpenVPN and AnyConnect
 * engines are added in later stages and will use the same Profile list.
 *
 * [outbound] is the sing-box outbound block (without a tag).
 */
@Serializable
data class Profile(
    val id: String,
    val name: String,
    val protocol: String,
    val engine: String = "singbox",
    val outbound: JsonObject,
    val addedAt: Long = System.currentTimeMillis(),
    /** Where it came from: QR scan, File: name, Clipboard, Pasted text. */
    val source: String = "Imported",
    /**
     * For DNS-tunnel servers (dnstt, Soar): how to start the helper program that carries the tunnel. [outbound] then
     * describes what sing-box connects to through that helper (its address is filled in when the tunnel starts).
     */
    val tunnel: JsonObject? = null,
)
