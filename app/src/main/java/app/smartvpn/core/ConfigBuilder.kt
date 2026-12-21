package app.smartvpn.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Local loopback proxy that the app uses to test a profile (password protected). */
data class LocalProxy(val port: Int, val user: String, val pass: String)

/** A password-protected proxy open to the hotspot / Wi-Fi network (for other phones). */
data class ShareProxy(val port: Int, val user: String, val pass: String)

/** DNS server and IP preference chosen in Settings. */
data class NetOptions(val dnsAddress: String = "https://1.1.1.1/dns-query", val strategy: String = "ipv4_only")

/** sing-box's local control API (127.0.0.1 only, password protected). Used for ping tests, switching and traffic counters. */
data class ClashApi(val port: Int, val secret: String)

/** One server inside the multi-server engine: its sing-box tag and the outbound/endpoint JSON. */
data class EngineServer(val tag: String, val json: JsonObject) {
    /** WireGuard is an "endpoint" in sing-box 1.11, everything else is an "outbound". */
    val isEndpoint: Boolean get() = (json["type"] as? JsonPrimitive)?.content == "wireguard"
}

/**
 * Builds the full sing-box configuration for one profile.
 *
 * Pure Kotlin so it can be unit tested without a phone.
 * Targets sing-box 1.11.x.
 */
object ConfigBuilder {

    private val pretty = Json { prettyPrint = true }

    fun build(
        outbound: JsonObject,
        local: LocalProxy,
        withTun: Boolean = true,
        logLevel: String = "warn",
    ): String {
        val proxyOutbound = JsonObject(outbound + ("tag" to JsonPrimitive("proxy")))

        val root = buildJsonObject {
            putJsonObject("log") {
                put("level", logLevel)
                put("timestamp", true)
            }

            putJsonObject("dns") {
                putJsonArray("servers") {
                    addJsonObject {
                        put("tag", "dns-remote")
                        put("address", "https://1.1.1.1/dns-query")
                        put("detour", "proxy")
                    }
                    addJsonObject {
                        put("tag", "dns-local")
                        put("address", "local")
                    }
                }
                putJsonArray("rules") {
                    // When sing-box itself needs the proxy server's IP, use the phone's normal DNS.
                    addJsonObject {
                        put("outbound", "any")
                        put("server", "dns-local")
                    }
                }
                put("final", "dns-remote")
                put("strategy", "ipv4_only")
            }

            putJsonArray("inbounds") {
                if (withTun) {
                    addJsonObject {
                        put("type", "tun")
                        put("tag", "tun-in")
                        putJsonArray("address") {
                            add("172.19.0.1/28")
                            add("fdfe:dcba:9876::1/126")
                        }
                        put("mtu", 9000)
                        put("auto_route", true)
                        put("stack", "mixed")
                    }
                }
                addJsonObject {
                    put("type", "mixed")
                    put("tag", "mixed-in")
                    put("listen", "127.0.0.1")
                    put("listen_port", local.port)
                    putJsonArray("users") {
                        addJsonObject {
                            put("username", local.user)
                            put("password", local.pass)
                        }
                    }
                }
            }

            putJsonArray("outbounds") {
                add(proxyOutbound)
                addJsonObject {
                    put("type", "direct")
                    put("tag", "direct")
                }
            }

            putJsonObject("route") {
                putJsonArray("rules") {
                    addJsonObject { put("action", "sniff") }
                    addJsonObject {
                        put("protocol", "dns")
                        put("action", "hijack-dns")
                    }
                    addJsonObject {
                        put("ip_is_private", true)
                        put("outbound", "direct")
                    }
                }
                put("final", "proxy")
                put("auto_detect_interface", true)
            }
        }
        return pretty.encodeToString(JsonObject.serializer(), root)
    }

    /**
     * One engine holding ALL servers behind a selector called "proxy".
     * The app can then ping every server and switch between them without restarting the tunnel.
     */
    fun buildMulti(
        servers: List<EngineServer>,
        selectedTag: String,
        local: LocalProxy,
        clash: ClashApi,
        withTun: Boolean = true,
        logLevel: String = "warn",
        share: ShareProxy? = null,
        net: NetOptions = NetOptions(),
        excludePackage: String? = null,
    ): String {
        require(servers.isNotEmpty()) { "no servers" }
        val outbounds = servers.filter { !it.isEndpoint }
        val endpoints = servers.filter { it.isEndpoint }
        val default = servers.firstOrNull { it.tag == selectedTag }?.tag ?: servers.first().tag

        val root = buildJsonObject {
            putJsonObject("log") {
                put("level", logLevel)
                put("timestamp", true)
            }
            put("dns", dnsBlock(net))
            putJsonArray("inbounds") { inboundItems(withTun, local, share, excludePackage).forEach { add(it) } }

            putJsonArray("outbounds") {
                outbounds.forEach { add(JsonObject(it.json + ("tag" to JsonPrimitive(it.tag)))) }
                addJsonObject {
                    put("type", "selector")
                    put("tag", "proxy")
                    putJsonArray("outbounds") { servers.forEach { add(it.tag) } }
                    put("default", default)
                    put("interrupt_exist_connections", true)
                }
                addJsonObject {
                    put("type", "direct")
                    put("tag", "direct")
                }
            }
            if (endpoints.isNotEmpty()) {
                putJsonArray("endpoints") {
                    endpoints.forEach { add(JsonObject(it.json + ("tag" to JsonPrimitive(it.tag)))) }
                }
            }

            put("route", routeBlock())
            putJsonObject("experimental") {
                putJsonObject("clash_api") {
                    put("external_controller", "127.0.0.1:${clash.port}")
                    put("secret", clash.secret)
                }
            }
        }
        return pretty.encodeToString(JsonObject.serializer(), root)
    }

    private fun dnsBlock(net: NetOptions): JsonObject = buildJsonObject {
        putJsonArray("servers") {
            addJsonObject {
                put("tag", "dns-remote")
                put("address", net.dnsAddress)
                put("detour", "proxy")
            }
            addJsonObject {
                put("tag", "dns-local")
                put("address", "local")
            }
        }
        putJsonArray("rules") {
            // When sing-box itself needs a proxy server's IP, use the phone's normal DNS.
            addJsonObject {
                put("outbound", "any")
                put("server", "dns-local")
            }
        }
        put("final", "dns-remote")
        put("strategy", net.strategy)
    }

    private fun inboundItems(withTun: Boolean, local: LocalProxy, share: ShareProxy?, excludePackage: String? = null): List<JsonObject> = buildList {
        if (withTun) {
            add(
                buildJsonObject {
                    put("type", "tun")
                    put("tag", "tun-in")
                    putJsonArray("address") {
                        add("172.19.0.1/28")
                        add("fdfe:dcba:9876::1/126")
                    }
                    put("mtu", 9000)
                    put("auto_route", true)
                    put("stack", "mixed")
                    // A DNS-tunnel helper runs as part of this app; its own traffic must not go into the tunnel it carries.
                    if (excludePackage != null) putJsonArray("exclude_package") { add(excludePackage) }
                },
            )
        }
        add(
            buildJsonObject {
                put("type", "mixed")
                put("tag", "mixed-in")
                put("listen", "127.0.0.1")
                put("listen_port", local.port)
                putJsonArray("users") {
                    addJsonObject {
                        put("username", local.user)
                        put("password", local.pass)
                    }
                }
            },
        )
        if (share != null) {
            add(
                buildJsonObject {
                    put("type", "mixed")
                    put("tag", "share-in")
                    put("listen", "0.0.0.0")
                    put("listen_port", share.port)
                    putJsonArray("users") {
                        addJsonObject {
                            put("username", share.user)
                            put("password", share.pass)
                        }
                    }
                },
            )
        }
    }

    private fun routeBlock(): JsonObject = buildJsonObject {
        putJsonArray("rules") {
            addJsonObject { put("action", "sniff") }
            addJsonObject {
                put("protocol", "dns")
                put("action", "hijack-dns")
            }
            addJsonObject {
                put("ip_is_private", true)
                put("outbound", "direct")
            }
        }
        put("final", "proxy")
        put("auto_detect_interface", true)
    }
}
