package app.smartvpn.vpn

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.Os
import app.smartvpn.data.Profile
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.TimeUnit

/**
 * Runs one OpenVPN connection.
 *
 * The real OpenVPN program (the same one the "OpenVPN for Android" app uses) is started as a
 * child process. We talk to it over its "management" socket: it asks us for the network settings
 * the server pushed, we build the Android VPN interface and hand the file descriptor back.
 */
class OpenVpnEngine(
    private val context: Context,
    private val profile: Profile,
    private val newBuilder: () -> VpnService.Builder,
    private val protectSocket: (Int) -> Boolean,
    private val onBytes: (inBytes: Long, outBytes: Long) -> Unit,
    private val onReconnecting: () -> Unit = {},
    private val onState: (String) -> Unit = {},
) {
    @Volatile
    var connected = false
        private set

    /** Set when something went wrong; shown to the user. */
    /** True while OpenVPN reports that the link to the server is down and it is trying again by itself. */
    @Volatile
    var reconnecting = false
        private set

    @Volatile
    var failure: String? = null
        private set

    @Volatile
    var ended = false
        private set

    @Volatile
    private var stopping = false

    private var process: Process? = null
    private var server: LocalServerSocket? = null
    private var serverSocket: LocalSocket? = null
    private var socket: LocalSocket? = null
    private val socketFile = File(context.cacheDir, "ovpn-mgmt.sock")
    private val receivedFds = ArrayDeque<FileDescriptor>()

    // Settings collected from the NEED-OK requests, applied when OpenVPN asks to open the tunnel.
    private var ip4: String? = null
    private var prefix4 = 32
    private var mtu = 1500
    private val ip6 = mutableListOf<Pair<String, Int>>()
    private val dns = mutableListOf<String>()
    private val domains = mutableListOf<String>()
    private val routes4 = mutableListOf<Pair<String, Int>>()
    private val routes6 = mutableListOf<Pair<String, Int>>()

    private fun text(key: String): String = (profile.outbound[key] as? JsonPrimitive)?.content.orEmpty()

    companion object {
        /** Last good answers for server names, so a reconnect never has to wait for a DNS lookup. */
        private val resolved = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
        private val remoteLine = Regex("""^\s*remote\s+(\S+)\s+(\d+)(\s+\S+)?\s*$""")
        private val ipLiteral = Regex("""^[0-9.]+$|^[0-9a-fA-F:]+$""")

        fun isAvailable(context: Context): Boolean =
            File(context.applicationInfo.nativeLibraryDir, "libovpnexec.so").exists()
    }

    /** Looks the name up with a short limit; falls back to the last good answer. Empty when neither exists. */
    private fun lookup(host: String): List<String> {
        val found = java.util.concurrent.atomic.AtomicReference<List<String>>(emptyList())
        val worker = Thread {
            try {
                found.set(
                    java.net.InetAddress.getAllByName(host)
                        .filterIsInstance<java.net.Inet4Address>()
                        .mapNotNull { it.hostAddress }
                        .distinct()
                        .take(6),
                )
            } catch (e: Exception) {
                // no answer: the last good one is used below
            }
        }
        worker.isDaemon = true
        worker.start()
        worker.join(2_500)
        val fresh = found.get()
        if (fresh.isNotEmpty()) {
            resolved[host] = fresh
            return fresh
        }
        return resolved[host].orEmpty()
    }

    /**
     * Replaces each "remote <name> <port>" by the addresses behind the name. OpenVPN then never asks DNS while it
     * reconnects (that lookup is what stalled for seconds right after the internet came back). Names that cannot
     * be resolved stay as they are.
     */
    private fun withResolvedRemotes(config: String): String {
        val out = StringBuilder()
        for (raw in config.split("\n")) {
            val line = raw.trimEnd('\r')
            val match = remoteLine.matchEntire(line)
            val host = match?.groupValues?.get(1)
            val proto = match?.groupValues?.get(3).orEmpty()
            if (match == null || host == null || ipLiteral.matches(host) || proto.contains("6")) {
                out.append(line).append('\n')
                continue
            }
            val addresses = lookup(host)
            if (addresses.isEmpty()) {
                out.append(line).append('\n')
            } else {
                for (address in addresses) out.append("remote $address ${match.groupValues[2]}$proto\n")
            }
        }
        return out.toString()
    }

    /** Tells OpenVPN to try the server again right now instead of waiting for its own retry timer. */
    fun reconnectNow() {
        DiagnosticLog.event("CMD", "management: signal SIGUSR1 (reconnect now)")
        try { write("signal SIGUSR1\n") } catch (e: Exception) { /* the control link is closed */ }
    }

    fun start() {
        DiagnosticLog.event("ENGINE", "OpenVPN start requested")
        val libDir = context.applicationInfo.nativeLibraryDir
        val exe = File(libDir, "libovpnexec.so")
        if (!exe.exists()) {
            fail("The OpenVPN engine is not included in this build")
            return
        }
        try {
            socketFile.delete()
            val ls = LocalSocket()
            ls.bind(LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            serverSocket = ls
            server = LocalServerSocket(ls.fileDescriptor)

            val config = buildString {
                append("management ${socketFile.absolutePath} unix\n")
                append("management-client\n")
                append("management-query-passwords\n")
                append("management-hold\n")
                append("machine-readable-output\n")
                append("allow-recursive-routing\n")
                append("ifconfig-nowarn\n")
                append("verb 3\n")
                append("connect-retry 1 5\n")
                append("resolv-retry 60\n")
                append("dev tun\n")
                append(withResolvedRemotes(text("config")))
            }

            val builder = ProcessBuilder(listOf(exe.absolutePath, "--config", "stdin"))
            builder.environment()["LD_LIBRARY_PATH"] =
                libDir + (System.getenv("LD_LIBRARY_PATH")?.let { ":$it" } ?: "")
            builder.environment()["TMPDIR"] = context.cacheDir.absolutePath
            builder.redirectErrorStream(true)
            val p = builder.start()
            process = p
            p.outputStream.use { it.write(config.toByteArray()) }

            Thread({ readOutput(p) }, "ovpn-output").start()
            Thread({ acceptAndManage() }, "ovpn-manage").start()
        } catch (e: Throwable) {
            DiagnosticLog.error("ERROR", "OpenVPN start failed", e)
            fail("Could not start OpenVPN: ${e.message ?: e.javaClass.simpleName}")
            cleanup()
        }
    }

    /**
     * Ends the OpenVPN program. [fast]: the network is gone, so there is nobody to say goodbye to.
     * The program is always killed for real in the end and we wait until it is gone: a program that is still half alive
     * (stuck waiting for a DNS answer) keeps the old VPN interface open, and that blocks the next connection.
     */
    fun stop(fast: Boolean = false) {
        DiagnosticLog.event("ENGINE", "OpenVPN stop requested (fast=$fast)")
        stopping = true
        val p = process
        if (!fast) {
            try {
                write("signal SIGINT\n")
            } catch (e: Exception) {
                // not connected to the management socket
            }
            if (p != null) {
                try { p.waitFor(400, TimeUnit.MILLISECONDS) } catch (e: Exception) { }
            }
        }
        if (p != null) {
            try {
                if (p.isAlive) p.destroyForcibly()
                p.waitFor(1000, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                // already gone
            }
        }
        cleanup()
        ended = true
    }

    private fun fail(message: String) {
        if (failure == null) failure = message
        VpnStatus.log(message)
    }

    private fun cleanup() {
        try { socket?.close() } catch (e: Exception) { }
        try { server?.close() } catch (e: Exception) { }
        try { serverSocket?.close() } catch (e: Exception) { }
        socketFile.delete()
    }

    // ------------------------------------------------------------ Process output

    private fun readOutput(p: Process) {
        try {
            p.inputStream.bufferedReader().forEachLine { raw ->
                // "sec.usec FLAGS message"
                val m = Regex("^\\d+\\.\\d+ [0-9a-f]+ (.*)$").find(raw)
                val msg = (m?.groupValues?.get(1) ?: raw).trim()
                if (msg.isNotEmpty() && !msg.startsWith("MANAGEMENT:")) VpnStatus.log("openvpn: $msg")
                if (msg.contains("AUTH_FAILED") && failure == null) failure = "Wrong username or password"
                if (msg.contains("Exiting due to fatal error") && failure == null) failure = "OpenVPN stopped: see Log"
            }
        } catch (e: Exception) {
            // process closed
        }
        val code = try { p.waitFor() } catch (e: Exception) { -1 }
        if (!stopping && !connected && failure == null) fail("OpenVPN stopped (code $code)")
        ended = true
        cleanup()
    }

    // ----------------------------------------------------------- Management socket

    private fun acceptAndManage() {
        try {
            val s = server?.accept() ?: return
            socket = s
            try { server?.close() } catch (e: Exception) { }
            write("version 3\n")

            val input = s.inputStream
            val buffer = ByteArray(4096)
            val pending = StringBuilder()
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                s.ancillaryFileDescriptors?.let { receivedFds.addAll(it) }
                pending.append(String(buffer, 0, n, Charsets.UTF_8))
                while (true) {
                    val i = pending.indexOf("\n")
                    if (i < 0) break
                    val line = pending.substring(0, i).trimEnd('\r')
                    pending.delete(0, i + 1)
                    handle(line)
                }
            }
        } catch (e: Exception) {
            if (!stopping && !ended) VpnStatus.log("OpenVPN control link closed: ${e.message}")
        }
    }

    /** How often OpenVPN reports traffic totals. 0 switches the reports off (screen off: nobody reads them). */
    fun setByteCount(seconds: Int) {
        DiagnosticLog.event("CMD", "management: bytecount $seconds")
        try { write("bytecount $seconds\n") } catch (e: Exception) { /* the control link is closed, nothing to tell */ }
    }

    @Synchronized
    private fun write(text: String) {
        val s = socket ?: return
        s.outputStream.write(text.toByteArray(Charsets.UTF_8))
        s.outputStream.flush()
    }

    private fun handle(line: String) {
        if (line.startsWith("PROTECTFD:")) {
            protectNextFd()
            return
        }
        if (!line.startsWith(">")) return
        val parts = line.substring(1).split(":", limit = 2)
        val command = parts[0]
        val argument = parts.getOrElse(1) { "" }
        when (command) {
            "HOLD" -> {
                DiagnosticLog.event("CMD", "management: hold release, bytecount, state on")
                write("hold release\nbytecount ${if (context.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false) 2 else 0}\nstate on\n")
            }
            "PASSWORD" -> handlePassword(argument)
            "NEED-OK" -> handleNeedOk(argument)
            "BYTECOUNT" -> {
                val v = argument.split(",")
                val a = v.getOrNull(0)?.trim()?.toLongOrNull()
                val b = v.getOrNull(1)?.trim()?.toLongOrNull()
                if (a != null && b != null) onBytes(a, b)
            }
            "STATE" -> {
                val v = argument.split(",", limit = 3)
                val state = v.getOrNull(1) ?: return
                VpnStatus.log("OpenVPN: $state ${v.getOrNull(2).orEmpty()}".trim())
                onState(state)
                if (state == "CONNECTED") { val wasDown = reconnecting; connected = true; reconnecting = false; if (wasDown) onReconnecting() }
                if (state == "RECONNECTING" && connected) { reconnecting = true; onReconnecting() }
                if (state == "EXITING") ended = true
                if (state == "AUTH_FAILED" && failure == null) failure = "Wrong username or password"
            }
            "FATAL" -> fail("OpenVPN: $argument")
        }
    }

    private fun handlePassword(argument: String) {
        when {
            argument.startsWith("Verification Failed") -> {
                fail("Wrong username or password")
            }
            argument.contains("Need 'Auth'") -> {
                val user = text("username")
                val pass = text("password")
                if (user.isEmpty()) {
                    fail("This server needs a username and password. Tap Login on it.")
                    return
                }
                write("username 'Auth' ${escape(user)}\n")
                write("password 'Auth' ${escape(pass)}\n")
            }
            argument.contains("Need 'Private Key'") -> {
                fail("Encrypted private keys are not supported yet")
            }
        }
    }

    private fun escape(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun handleNeedOk(argument: String) {
        val first = argument.indexOf('\'')
        val second = if (first >= 0) argument.indexOf('\'', first + 1) else -1
        if (first < 0 || second < 0) return
        val needed = argument.substring(first + 1, second)
        val extra = argument.split(":", limit = 2).getOrElse(1) { "" }

        when (needed) {
            "PROTECTFD" -> {
                protectNextFd()
                write("needok 'PROTECTFD' ok\n")
            }
            "DNSSERVER", "DNS6SERVER" -> {
                dns.add(extra.trim())
                write("needok '$needed' ok\n")
            }
            "DNSDOMAIN" -> {
                domains.add(extra.trim())
                write("needok 'DNSDOMAIN' ok\n")
            }
            "IFCONFIG" -> {
                val v = extra.trim().split(" ")
                if (v.size >= 4) {
                    ip4 = v[0]
                    prefix4 = maskToPrefix(v[1])
                    mtu = v[2].toIntOrNull() ?: 1500
                    val mode = v[3]
                    if (prefix4 == 32 && mode == "net30") prefix4 = 30
                    if (prefix4 == 32 && mode == "p2p") prefix4 = 31
                    if (prefix4 <= 31) networkOf(v[0], prefix4)?.let { routes4.add(it to prefix4) }
                }
                write("needok 'IFCONFIG' ok\n")
            }
            "IFCONFIG6" -> {
                val v = extra.trim().split(" ")
                val a = v.getOrNull(0)?.split("/")
                if (a != null && a.size == 2) ip6.add(a[0] to (a[1].toIntOrNull() ?: 64))
                v.getOrNull(1)?.toIntOrNull()?.let { mtu = it }
                write("needok 'IFCONFIG6' ok\n")
            }
            "ROUTE" -> {
                val v = extra.trim().split(" ")
                if (v.size >= 3) {
                    val dev = v.getOrNull(4)
                    val viaTunnel = dev == null || dev.startsWith("tun") || dev == "(null)"
                    if (viaTunnel) routes4.add(v[0] to maskToPrefix(v[1]))
                }
                write("needok 'ROUTE' ok\n")
            }
            "ROUTE6" -> {
                val v = extra.trim().split(" ")
                val dev = v.getOrNull(1)
                val net = v.getOrNull(0)?.split("/")
                if (net != null && net.size == 2 && (dev == null || dev.startsWith("tun") || dev == "(null)")) {
                    routes6.add(net[0] to (net[1].toIntOrNull() ?: 128))
                }
                write("needok 'ROUTE6' ok\n")
            }
            "PERSIST_TUN_ACTION" -> write("needok 'PERSIST_TUN_ACTION' OPEN_BEFORE_CLOSE\n")
            "OPENTUN" -> openTun()
            else -> write("needok '$needed' ok\n")
        }
    }

    private fun openTun() {
        val s = socket ?: return
        try {
            val b = newBuilder().setSession(profile.name).setMtu(mtu)
            ip4?.let { b.addAddress(it, prefix4) }
            ip6.forEach { b.addAddress(it.first, it.second) }
            if (dns.isEmpty()) dns.add("1.1.1.1")
            dns.forEach { runCatching { b.addDnsServer(it) } }
            domains.forEach { runCatching { b.addSearchDomain(it) } }
            if (routes4.none { it.second == 0 || it.second == 1 } && routes4.size <= 1 && routes6.isEmpty()) {
                // The server pushed no routes: send everything through the VPN.
                b.addRoute("0.0.0.0", 0)
            }
            routes4.forEach { runCatching { b.addRoute(it.first, it.second) } }
            routes6.forEach { runCatching { b.addRoute(it.first, it.second) } }
            if (ip6.isEmpty() && routes6.isEmpty()) {
                // The server gives no IPv6. Capture IPv6 anyway so it dies inside the tunnel and cannot leave
                // around the VPN (a site that shows "your IP" would otherwise show the real IPv6 address).
                runCatching {
                    b.addAddress("fdfe:dcba:9876::1", 126)
                    b.addRoute("::", 0)
                }
            }

            val pfd = b.establish()
            if (pfd == null) {
                fail("Android did not allow the VPN (permission?)")
                write("needok 'OPENTUN' cancel\n")
                return
            }
            VpnStatus.log("Tunnel opened: ${ip4 ?: "no address"}/$prefix4, ${routes4.size} routes, ${dns.size} DNS")
            // Send the tunnel to OpenVPN together with the "ok" (the descriptor travels with this write).
            s.setFileDescriptorsForSend(arrayOf(pfd.fileDescriptor))
            write("needok 'OPENTUN' ok\n")
            s.setFileDescriptorsForSend(null)
            pfd.close()
        } catch (e: Throwable) {
            fail("Could not open the tunnel: ${e.message ?: e.javaClass.simpleName}")
            runCatching { write("needok 'OPENTUN' cancel\n") }
        }
    }

    private fun protectNextFd() {
        val fd = receivedFds.removeFirstOrNull() ?: return
        try {
            val dup = ParcelFileDescriptor.dup(fd)
            protectSocket(dup.fd)
            dup.close()
        } catch (e: Exception) {
            VpnStatus.log("protect failed: ${e.message}")
        }
        try { Os.close(fd) } catch (e: Exception) { }
    }

    private fun maskToPrefix(mask: String): Int {
        val p = mask.split(".").mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return 32
        return p.sumOf { Integer.bitCount(it) }
    }

    private fun networkOf(ip: String, prefix: Int): String? {
        val p = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return null
        var v = (p[0] shl 24) or (p[1] shl 16) or (p[2] shl 8) or p[3]
        val mask = if (prefix == 0) 0 else -1 shl (32 - prefix)
        v = v and mask
        return "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"
    }
}
