package app.smartvpn.parse

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URLDecoder
import java.util.Base64

class ParseException(message: String) : Exception(message)

/** The result of reading one share link: a display name and a sing-box outbound block. */
data class ParsedLink(
    val name: String,
    val protocol: String,
    val outbound: JsonObject,
    val engine: String = "singbox",
    /** Set for DNS-tunnel servers: the helper program and its settings (see Profile.tunnel). */
    val tunnel: JsonObject? = null,
)

/**
 * Turns share links (vless://, vmess://, trojan://, ss://, hysteria2://)
 * into sing-box outbound JSON. Pure Kotlin, no Android classes, so it can
 * be unit tested on a normal computer.
 */
object LinkParser {

    fun parse(rawLink: String): ParsedLink {
        val link = rawLink.trim()
        val schemeEnd = link.indexOf("://")
        if (schemeEnd <= 0) throw ParseException("not a link")
        return when (val scheme = link.substring(0, schemeEnd).lowercase()) {
            "vless" -> parseVless(link)
            "vmess" -> parseVmess(link)
            "trojan" -> parseTrojan(link)
            "ss" -> parseShadowsocks(link)
            "hysteria2", "hy2" -> parseHysteria2(link)
            "wireguard", "wg" -> WireGuardParser.parseLink(link)
            "ssh" -> parseSsh(link)
            "dnstt" -> parseDnstt(link)
            "soar" -> parseSoar(link)
            else -> throw ParseException("unsupported link type: $scheme")
        }
    }

    // ------------------------------------------------------------------ VLESS

    private fun parseVless(link: String): ParsedLink {
        val u = splitUrl(link)
        val uuid = u.userInfo?.let { decode(it) }?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("vless: missing user id")

        val flowRaw = u.q("flow")
        val flow = when {
            flowRaw.isNullOrEmpty() -> null
            flowRaw.contains("vision") -> "xtls-rprx-vision"
            else -> throw ParseException("vless: unsupported flow '$flowRaw'")
        }

        val security = (u.q("security") ?: "none").lowercase()
        val tls = when (security) {
            "tls", "reality" -> buildTls(
                security = security,
                sni = u.q("sni") ?: u.q("peer"),
                alpn = u.q("alpn"),
                fingerprint = u.q("fp"),
                insecure = isTrue(u.q("allowinsecure")) || isTrue(u.q("insecure")),
                publicKey = u.q("pbk"),
                shortId = u.q("sid"),
            )
            "none", "" -> null
            else -> throw ParseException("vless: unsupported security '$security'")
        }

        val transport = buildTransport(
            type = u.q("type") ?: "tcp",
            host = u.q("host"),
            path = u.q("path"),
            serviceName = u.q("servicename"),
        )

        val outbound = buildJsonObject {
            put("type", "vless")
            put("server", u.host)
            put("server_port", u.port)
            put("uuid", uuid)
            if (flow != null) put("flow", flow)
            if (tls != null) put("tls", tls)
            if (transport != null) put("transport", transport)
        }
        return ParsedLink(displayName(u), "vless", outbound)
    }

    // ------------------------------------------------------------------ VMess

    private fun parseVmess(link: String): ParsedLink {
        val payload = link.substring("vmess://".length).trim()
        val decoded = decodeBase64(payload)
        if (decoded == null || !decoded.trimStart().startsWith("{")) {
            return parseVmessUrl(link)
        }
        val j = try {
            Json.parseToJsonElement(decoded).jsonObject
        } catch (e: Exception) {
            throw ParseException("vmess: link content is not valid JSON")
        }

        val server = j.str("add") ?: throw ParseException("vmess: missing server address")
        val port = j.str("port")?.toIntOrNull() ?: throw ParseException("vmess: missing port")
        val id = j.str("id") ?: throw ParseException("vmess: missing user id")
        val alterId = j.str("aid")?.toIntOrNull() ?: 0
        val cipher = j.str("scy")?.takeIf { it.isNotEmpty() } ?: "auto"
        val net = j.str("net")?.takeIf { it.isNotEmpty() } ?: "tcp"
        val host = j.str("host")?.takeIf { it.isNotEmpty() }
        val path = j.str("path")?.takeIf { it.isNotEmpty() }
        val tlsOn = j.str("tls")?.lowercase() == "tls"

        val tls = if (tlsOn) {
            buildTls(
                security = "tls",
                sni = j.str("sni")?.takeIf { it.isNotEmpty() } ?: host,
                alpn = j.str("alpn"),
                fingerprint = j.str("fp"),
                insecure = isTrue(j.str("allowinsecure")) || isTrue(j.str("insecure")),
                publicKey = null,
                shortId = null,
            )
        } else {
            null
        }

        val transport = buildTransport(
            type = net,
            host = host,
            path = if (net.lowercase() == "grpc") null else path,
            serviceName = if (net.lowercase() == "grpc") path else null,
        )

        val outbound = buildJsonObject {
            put("type", "vmess")
            put("server", server)
            put("server_port", port)
            put("uuid", id)
            put("security", cipher)
            put("alter_id", alterId)
            if (tls != null) put("tls", tls)
            if (transport != null) put("transport", transport)
        }
        val name = j.str("ps")?.takeIf { it.isNotEmpty() } ?: "$server:$port"
        return ParsedLink(name, "vmess", outbound)
    }

    /** vmess://uuid@host:port?type=ws&security=tls... (newer URL style) */
    private fun parseVmessUrl(link: String): ParsedLink {
        val u = splitUrl(link)
        val uuid = u.userInfo?.let { decode(it) }?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("vmess: unrecognised link format")
        val security = (u.q("security") ?: "none").lowercase()
        val tls = if (security == "tls") {
            buildTls(
                security = "tls",
                sni = u.q("sni") ?: u.q("host"),
                alpn = u.q("alpn"),
                fingerprint = u.q("fp"),
                insecure = isTrue(u.q("allowinsecure")) || isTrue(u.q("insecure")),
                publicKey = null,
                shortId = null,
            )
        } else {
            null
        }
        val transport = buildTransport(
            type = u.q("type") ?: "tcp",
            host = u.q("host"),
            path = u.q("path"),
            serviceName = u.q("servicename"),
        )
        val outbound = buildJsonObject {
            put("type", "vmess")
            put("server", u.host)
            put("server_port", u.port)
            put("uuid", uuid)
            put("security", u.q("encryption")?.takeIf { it.isNotEmpty() } ?: "auto")
            put("alter_id", 0)
            if (tls != null) put("tls", tls)
            if (transport != null) put("transport", transport)
        }
        return ParsedLink(displayName(u), "vmess", outbound)
    }

    // ----------------------------------------------------------------- Trojan

    private fun parseTrojan(link: String): ParsedLink {
        val u = splitUrl(link)
        val password = u.userInfo?.let { decode(it) }?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("trojan: missing password")
        val security = (u.q("security") ?: "tls").lowercase()
        val tls = when (security) {
            "tls", "reality" -> buildTls(
                security = security,
                sni = u.q("sni") ?: u.q("peer"),
                alpn = u.q("alpn"),
                fingerprint = u.q("fp"),
                insecure = isTrue(u.q("allowinsecure")) || isTrue(u.q("insecure")),
                publicKey = u.q("pbk"),
                shortId = u.q("sid"),
            )
            "none" -> null
            else -> throw ParseException("trojan: unsupported security '$security'")
        }
        val transport = buildTransport(
            type = u.q("type") ?: "tcp",
            host = u.q("host"),
            path = u.q("path"),
            serviceName = u.q("servicename"),
        )
        val outbound = buildJsonObject {
            put("type", "trojan")
            put("server", u.host)
            put("server_port", u.port)
            put("password", password)
            if (tls != null) put("tls", tls)
            if (transport != null) put("transport", transport)
        }
        return ParsedLink(displayName(u), "trojan", outbound)
    }

    // ------------------------------------------------------------ Shadowsocks

    private fun parseShadowsocks(link: String): ParsedLink {
        var rest = link.substring("ss://".length)
        var name = ""
        val hash = rest.indexOf('#')
        if (hash >= 0) {
            name = decode(rest.substring(hash + 1))
            rest = rest.substring(0, hash)
        }
        var queryString = ""
        val qm = rest.indexOf('?')
        if (qm >= 0) {
            queryString = rest.substring(qm + 1)
            rest = rest.substring(0, qm)
        }
        rest = rest.trimEnd('/')

        val method: String
        val password: String
        val host: String
        val port: Int

        val at = rest.lastIndexOf('@')
        if (at >= 0) {
            // ss://BASE64(method:password)@host:port   or   ss://method:password@host:port
            val userPart = rest.substring(0, at)
            val hostPart = rest.substring(at + 1)
            val credentials = if (userPart.contains(':')) {
                decode(userPart)
            } else {
                decodeBase64(userPart) ?: throw ParseException("shadowsocks: cannot read credentials")
            }
            val colon = credentials.indexOf(':')
            if (colon <= 0) throw ParseException("shadowsocks: credentials must be method:password")
            method = credentials.substring(0, colon)
            password = credentials.substring(colon + 1)
            val hp = splitHostPort(hostPart)
            host = hp.first
            port = hp.second
        } else {
            // ss://BASE64(method:password@host:port)
            val all = decodeBase64(rest) ?: throw ParseException("shadowsocks: cannot read link")
            val at2 = all.lastIndexOf('@')
            if (at2 < 0) throw ParseException("shadowsocks: cannot read link")
            val credentials = all.substring(0, at2)
            val colon = credentials.indexOf(':')
            if (colon <= 0) throw ParseException("shadowsocks: credentials must be method:password")
            method = credentials.substring(0, colon)
            password = credentials.substring(colon + 1)
            val hp = splitHostPort(all.substring(at2 + 1))
            host = hp.first
            port = hp.second
        }

        val query = parseQuery(queryString)
        val pluginRaw = query["plugin"]?.takeIf { it.isNotEmpty() }
        var pluginName: String? = null
        var pluginOpts: String? = null
        if (pluginRaw != null) {
            val semi = pluginRaw.indexOf(';')
            val rawName = if (semi >= 0) pluginRaw.substring(0, semi) else pluginRaw
            pluginOpts = if (semi >= 0) pluginRaw.substring(semi + 1) else ""
            pluginName = when (rawName) {
                "simple-obfs", "obfs-local", "obfs" -> "obfs-local"
                "v2ray-plugin" -> "v2ray-plugin"
                else -> throw ParseException("shadowsocks: unsupported plugin '$rawName'")
            }
        }

        val outbound = buildJsonObject {
            put("type", "shadowsocks")
            put("server", host)
            put("server_port", port)
            put("method", method)
            put("password", password)
            if (pluginName != null) {
                put("plugin", pluginName)
                put("plugin_opts", pluginOpts ?: "")
            }
        }
        return ParsedLink(name.ifEmpty { "$host:$port" }, "shadowsocks", outbound)
    }

    // -------------------------------------------------------------- Hysteria2

    private fun parseHysteria2(link: String): ParsedLink {
        val u = splitUrl(link, allowPortList = true)
        val password = u.userInfo?.let { decode(it) }?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("hysteria2: missing password")

        val tls = buildTls(
            security = "tls",
            sni = u.q("sni"),
            alpn = u.q("alpn"),
            fingerprint = null,
            insecure = isTrue(u.q("insecure")) || isTrue(u.q("allowinsecure")),
            publicKey = null,
            shortId = null,
        )
        val obfsType = u.q("obfs")?.takeIf { it.isNotEmpty() && it != "none" }
        val obfsPassword = u.q("obfs-password")
        if (obfsType != null && obfsType != "salamander") {
            throw ParseException("hysteria2: unsupported obfs '$obfsType'")
        }
        val up = u.q("up")?.takeWhile { it.isDigit() }?.toIntOrNull()
        val down = u.q("down")?.takeWhile { it.isDigit() }?.toIntOrNull()

        val outbound = buildJsonObject {
            put("type", "hysteria2")
            put("server", u.host)
            put("server_port", u.port)
            put("password", password)
            if (up != null && up > 0) put("up_mbps", up)
            if (down != null && down > 0) put("down_mbps", down)
            if (obfsType != null) {
                putJsonObject("obfs") {
                    put("type", "salamander")
                    put("password", obfsPassword ?: "")
                }
            }
            put("tls", tls)
        }
        return ParsedLink(displayName(u), "hysteria2", outbound)
    }

    // ---------------------------------------------------------------- Helpers

    private fun buildTls(
        security: String,
        sni: String?,
        alpn: String?,
        fingerprint: String?,
        insecure: Boolean,
        publicKey: String?,
        shortId: String?,
    ): JsonObject {
        val isReality = security == "reality"
        if (isReality && publicKey.isNullOrEmpty()) {
            throw ParseException("reality: missing public key (pbk)")
        }
        val fp = fingerprint?.takeIf { it.isNotEmpty() } ?: if (isReality) "chrome" else null
        val alpnList = alpn?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        return buildJsonObject {
            put("enabled", true)
            if (!sni.isNullOrEmpty()) put("server_name", sni)
            if (insecure) put("insecure", true)
            if (alpnList.isNotEmpty()) {
                putJsonArray("alpn") { alpnList.forEach { add(it) } }
            }
            if (fp != null) {
                putJsonObject("utls") {
                    put("enabled", true)
                    put("fingerprint", fp)
                }
            }
            if (isReality) {
                putJsonObject("reality") {
                    put("enabled", true)
                    put("public_key", publicKey)
                    put("short_id", shortId ?: "")
                }
            }
        }
    }

    private fun buildTransport(
        type: String,
        host: String?,
        path: String?,
        serviceName: String?,
    ): JsonObject? {
        val cleanHost = host?.takeIf { it.isNotEmpty() }
        return when (val t = type.lowercase()) {
            "", "tcp", "raw", "none" -> null
            "ws", "websocket" -> {
                val (cleanPath, earlyData) = splitEarlyData(path?.takeIf { it.isNotEmpty() } ?: "/")
                buildJsonObject {
                    put("type", "ws")
                    put("path", cleanPath)
                    if (cleanHost != null) {
                        putJsonObject("headers") { put("Host", cleanHost) }
                    }
                    if (earlyData != null) {
                        put("max_early_data", earlyData)
                        put("early_data_header_name", "Sec-WebSocket-Protocol")
                    }
                }
            }
            "grpc" -> buildJsonObject {
                put("type", "grpc")
                put("service_name", serviceName ?: "")
            }
            "httpupgrade" -> buildJsonObject {
                put("type", "httpupgrade")
                if (cleanHost != null) put("host", cleanHost)
                put("path", path?.takeIf { it.isNotEmpty() } ?: "/")
            }
            "h2", "http" -> buildJsonObject {
                put("type", "http")
                if (cleanHost != null) {
                    putJsonArray("host") {
                        cleanHost.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
                    }
                }
                put("path", path?.takeIf { it.isNotEmpty() } ?: "/")
            }
            "xhttp", "splithttp", "kcp", "mkcp", "quic" ->
                throw ParseException("transport '$t' is not supported by sing-box")
            else -> throw ParseException("unknown transport '$t'")
        }
    }

    /** "/path?ed=2048" -> ("/path", 2048) */
    private fun splitEarlyData(path: String): Pair<String, Int?> {
        val q = path.indexOf('?')
        if (q < 0) return path to null
        val base = path.substring(0, q)
        var earlyData: Int? = null
        val rest = mutableListOf<String>()
        for (part in path.substring(q + 1).split('&')) {
            if (part.startsWith("ed=")) {
                earlyData = part.substring(3).toIntOrNull()
            } else if (part.isNotEmpty()) {
                rest.add(part)
            }
        }
        val cleaned = if (rest.isEmpty()) base else base + "?" + rest.joinToString("&")
        return cleaned to earlyData
    }

    private class Url(
        val userInfo: String?,
        val host: String,
        val port: Int,
        val query: Map<String, String>,
        val fragment: String,
    ) {
        fun q(key: String): String? = query[key]
    }

    private fun splitUrl(link: String, allowPortList: Boolean = false, defaultPort: Int? = null): Url {
        val schemeEnd = link.indexOf("://")
        var rest = link.substring(schemeEnd + 3)

        var fragment = ""
        val hash = rest.indexOf('#')
        if (hash >= 0) {
            fragment = decode(rest.substring(hash + 1))
            rest = rest.substring(0, hash)
        }
        var queryString = ""
        val qm = rest.indexOf('?')
        if (qm >= 0) {
            queryString = rest.substring(qm + 1)
            rest = rest.substring(0, qm)
        }
        val slash = rest.indexOf('/')
        if (slash >= 0) rest = rest.substring(0, slash)

        var userInfo: String? = null
        val at = rest.lastIndexOf('@')
        if (at >= 0) {
            userInfo = rest.substring(0, at)
            rest = rest.substring(at + 1)
        }
        val (host, port) = splitHostPort(rest, allowPortList, defaultPort)
        return Url(userInfo, host, port, parseQuery(queryString), fragment)
    }

    private fun splitHostPort(value: String, allowPortList: Boolean = false, defaultPort: Int? = null): Pair<String, Int> {
        val v = value.trim()
        val host: String
        var portText: String
        if (v.startsWith("[")) {
            val close = v.indexOf(']')
            if (close < 0) throw ParseException("bad IPv6 address")
            host = v.substring(1, close)
            portText = v.substring(close + 1).removePrefix(":")
        } else {
            val colon = v.lastIndexOf(':')
            if (colon < 0) {
                if (defaultPort == null) throw ParseException("missing port")
                host = v
                portText = defaultPort.toString()
            } else {
                host = v.substring(0, colon)
                portText = v.substring(colon + 1)
            }
        }
        if (portText.isEmpty() && defaultPort != null) portText = defaultPort.toString()
        if (host.isEmpty()) throw ParseException("missing server address")
        val digits = if (allowPortList) portText.takeWhile { it.isDigit() } else portText
        val port = digits.toIntOrNull() ?: throw ParseException("bad port '$portText'")
        if (port !in 1..65535) throw ParseException("port out of range: $port")
        return host to port
    }

    private fun parseQuery(query: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (query.isEmpty()) return map
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = decode(if (eq >= 0) pair.substring(0, eq) else pair).lowercase()
            val value = if (eq >= 0) decode(pair.substring(eq + 1)) else ""
            map[key] = value
        }
        return map
    }

    // ------------------------------------------------------- SSH and DNS tunnels

    private val hostNamePattern = Regex("""^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)+$""")
    private val ipv4Pattern = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val hexKeyPattern = Regex("""^[0-9a-fA-F]{64}$""")

    private fun isIpLiteral(host: String): Boolean {
        if (ipv4Pattern.matches(host)) return host.split('.').all { it.toInt() in 0..255 }
        return host.contains(':') && host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    }

    /** An address with a port, where the address must be an IP (the helper programs cannot look up names on a phone). */
    private fun ipHostPort(value: String, defaultPort: Int, what: String): String {
        val (host, port) = try {
            splitHostPort(value, false, defaultPort)
        } catch (e: ParseException) {
            throw ParseException("$what: ${e.message}")
        }
        if (!isIpLiteral(host)) throw ParseException("$what must be an IP address, for example 1.1.1.1:$defaultPort")
        return if (host.contains(':')) "[$host]:$port" else "$host:$port"
    }

    /** User name and password from user:pass@host or the user= and pass= options. */
    private fun userAndPassword(u: Url): Pair<String?, String?> {
        var user = u.q("user")
        var password = u.q("pass") ?: u.q("password")
        val info = u.userInfo
        if (info != null) {
            val colon = info.indexOf(':')
            if (colon >= 0) {
                if (user == null) user = decode(info.substring(0, colon))
                if (password == null) password = decode(info.substring(colon + 1))
            } else if (user == null) {
                user = decode(info)
            }
        }
        return user?.takeIf { it.isNotEmpty() } to password?.takeIf { it.isNotEmpty() }
    }

    private fun readPrivateKey(value: String, what: String): String {
        val text = value.trim()
        val pem = if (text.contains("PRIVATE KEY")) {
            text.replace("\\n", "\n")
        } else {
            decodeBase64(text) ?: throw ParseException("$what: the key must be the private key text, or that text in base64")
        }
        if (!pem.contains("PRIVATE KEY")) throw ParseException("$what: that is not a private key")
        return pem.trim() + "\n"
    }

    private fun sshOutbound(host: String, port: Int, u: Url, what: String): JsonObject {
        val (userOrNull, passwordOrNull) = userAndPassword(u)
        val user = userOrNull ?: throw ParseException("$what: missing user name")
        val keyText = u.q("key")?.let { readPrivateKey(it, what) }
        if (passwordOrNull == null && keyText == null) throw ParseException("$what: needs a password or a private key")
        val passphrase = u.q("passphrase")?.takeIf { it.isNotEmpty() }
        val hostKey = u.q("hostkey")?.trim()?.takeIf { it.isNotEmpty() }
        return buildJsonObject {
            put("type", "ssh")
            put("server", host)
            put("server_port", port)
            put("user", user)
            if (passwordOrNull != null) put("password", passwordOrNull)
            if (keyText != null) {
                put("private_key", keyText)
                if (passphrase != null) put("private_key_passphrase", passphrase)
            }
            // Without a host key the server's identity is not checked.
            if (hostKey != null) putJsonArray("host_key") { add(hostKey) }
        }
    }

    private fun parseSsh(link: String): ParsedLink {
        val u = splitUrl(link, defaultPort = 22)
        return ParsedLink(displayName(u), "ssh", sshOutbound(u.host, u.port, u, "ssh"))
    }

    /** dnstt://user:pass@t.example.com?pubkey=HEX&udp=IP:53 (or doh= / dot=)&upstream=ssh|socks#Name */
    private fun parseDnstt(link: String): ParsedLink {
        val u = splitUrl(link, defaultPort = 1)
        val domain = u.host.lowercase()
        if (!hostNamePattern.matches(domain)) throw ParseException("dnstt: the tunnel domain looks wrong ('$domain')")
        val pubkey = u.q("pubkey")?.trim()?.lowercase() ?: throw ParseException("dnstt: missing pubkey")
        if (!hexKeyPattern.matches(pubkey)) throw ParseException("dnstt: the pubkey must be 64 hex characters")

        val given = listOfNotNull(
            u.q("udp")?.let { "udp" to it },
            u.q("doh")?.let { "doh" to it },
            u.q("dot")?.let { "dot" to it },
        )
        if (given.size != 1) throw ParseException("dnstt: give exactly one resolver (udp=, doh= or dot=)")
        val (mode, raw) = given[0]
        val resolver = when (mode) {
            "udp" -> ipHostPort(raw, 53, "dnstt resolver")
            "dot" -> ipHostPort(raw, 853, "dnstt resolver")
            else -> {
                if (!raw.startsWith("https://")) throw ParseException("dnstt: doh must be an https:// address")
                val hostPart = raw.removePrefix("https://").substringBefore('/').substringBefore('?')
                ipHostPort(hostPart, 443, "dnstt resolver")
                raw
            }
        }

        val outbound = when ((u.q("upstream") ?: "ssh").lowercase()) {
            "ssh" -> sshOutbound("127.0.0.1", 1, u, "dnstt")
            "socks" -> {
                val (user, password) = userAndPassword(u)
                buildJsonObject {
                    put("type", "socks")
                    put("server", "127.0.0.1")
                    put("server_port", 1)
                    put("version", "5")
                    if (user != null && password != null) {
                        put("username", user)
                        put("password", password)
                    }
                }
            }
            else -> throw ParseException("dnstt: upstream must be ssh or socks")
        }
        val tunnel = buildJsonObject {
            put("kind", "dnstt")
            put("domain", domain)
            put("pubkey", pubkey)
            put("mode", mode)
            put("resolver", resolver)
        }
        return ParsedLink(u.fragment.ifEmpty { domain }, "dnstt", outbound, tunnel = tunnel)
    }

    /** soar://t.example.com?key=HEX_OR_BASE64&resolvers=IP:53,IP:53&discovery=IR#Name */
    private fun parseSoar(link: String): ParsedLink {
        val u = splitUrl(link, defaultPort = 1)
        val zone = u.host.lowercase()
        if (!hostNamePattern.matches(zone)) throw ParseException("soar: the tunnel domain looks wrong ('$zone')")
        val key = u.q("key")?.trim() ?: throw ParseException("soar: missing key")
        if (decodeKey32(key) == null) throw ParseException("soar: the key must be 32 bytes, written in hex or base64")
        val resolvers = (u.q("resolvers") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .map { ipHostPort(it, 53, "soar resolver") }
        val discovery = (u.q("discovery") ?: "").trim().uppercase()
        if (discovery.isNotEmpty() && !Regex("^[A-Z]{2}$").matches(discovery)) {
            throw ParseException("soar: discovery must be a two-letter country code, for example IR")
        }
        if (resolvers.isEmpty() && discovery.isEmpty()) throw ParseException("soar: give resolvers=IP:53,... or discovery=<country code>")

        // The helper offers a password-protected local SOCKS5 proxy; the real port and password are set when it starts.
        val outbound = buildJsonObject {
            put("type", "socks")
            put("server", "127.0.0.1")
            put("server_port", 1)
            put("version", "5")
            put("username", "x")
            put("password", "x")
        }
        val tunnel = buildJsonObject {
            put("kind", "soar")
            put("zone", zone)
            put("key", key)
            putJsonArray("resolvers") { resolvers.forEach { add(it) } }
            put("discovery", discovery)
        }
        return ParsedLink(u.fragment.ifEmpty { zone }, "soar", outbound, tunnel = tunnel)
    }

    /** A 32-byte key written as 64 hex characters or as base64. */
    fun decodeKey32(value: String): ByteArray? {
        val v = value.trim()
        if (hexKeyPattern.matches(v)) return ByteArray(32) { v.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val body = v.trimEnd('=')
        val padded = body + "=".repeat((4 - body.length % 4) % 4)
        for (decoder in listOf(Base64.getDecoder(), Base64.getUrlDecoder())) {
            try {
                val raw = decoder.decode(padded)
                if (raw.size == 32) return raw
            } catch (e: IllegalArgumentException) {
                // try the next alphabet
            }
        }
        return null
    }

    private fun displayName(u: Url): String = u.fragment.ifEmpty { "${u.host}:${u.port}" }

    private fun isTrue(value: String?): Boolean =
        value != null && (value == "1" || value.equals("true", ignoreCase = true))

    /** Percent-decoding that keeps '+' as '+'. */
    private fun decode(value: String): String = try {
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    } catch (e: Exception) {
        value
    }

    private fun JsonObject.str(key: String): String? {
        val element = this[key] ?: return null
        if (element is JsonNull) return null
        return (element as? JsonPrimitive)?.content
    }

    /** Base64 decoding that accepts URL-safe letters, spaces and missing padding. */
    fun decodeBase64(value: String): String? {
        val cleaned = value.trim()
            .replace('-', '+')
            .replace('_', '/')
            .filterNot { it.isWhitespace() || it == '=' }
        if (cleaned.isEmpty()) return null
        if (!cleaned.all { it.isLetterOrDigit() || it == '+' || it == '/' }) return null
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        return try {
            String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
