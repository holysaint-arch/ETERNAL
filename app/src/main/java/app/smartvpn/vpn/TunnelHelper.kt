package app.smartvpn.vpn

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedDeque
import kotlin.concurrent.thread

/**
 * A small helper program that carries a DNS tunnel (dnstt or Soar) and listens on a local port. The VPN engine
 * connects to that port, so the tunnel looks like any other server to the rest of the app.
 *
 * The programs ship inside the app as native files (libdnstt.so, libsoar.so) and run as child processes, the same way
 * OpenVPN does. A build that lacks one of them says so instead of pretending.
 */
class TunnelHelper private constructor(
    private val process: Process,
    val port: Int,
    /** User name and password of the helper's local SOCKS5 proxy (Soar only). */
    val socksUser: String?,
    val socksPass: String?,
    private val tempFiles: List<File>,
) {
    fun isAlive(): Boolean = process.isAlive

    fun stop() {
        try { process.destroy() } catch (e: Exception) { }
        try { process.destroyForcibly() } catch (e: Exception) { }
        tempFiles.forEach { try { it.delete() } catch (e: Exception) { } }
    }

    companion object {
        private const val START_WAIT_MS = 45_000L

        private fun executable(context: Context, kind: String): File = File(
            context.applicationInfo.nativeLibraryDir,
            when (kind) {
                "dnstt" -> "libdnstt.so"
                "soar" -> "libsoar.so"
                else -> "lib$kind.so"
            },
        )

        fun available(context: Context, kind: String): Boolean = executable(context, kind).exists()

        private fun JsonObject.text(key: String): String =
            this[key]?.jsonPrimitive?.content ?: throw IOException("the tunnel settings lack '$key'")

        private fun token(length: Int): String {
            val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
            val random = SecureRandom()
            return buildString { repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) } }
        }

        private fun canConnect(port: Int): Boolean = try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300) }
            true
        } catch (e: Exception) {
            false
        }

        /** Starts the helper for [tunnel] on [port] and waits until it listens. Throws when it cannot. */
        suspend fun start(context: Context, tunnel: JsonObject, port: Int): TunnelHelper {
            val kind = tunnel.text("kind")
            val exe = executable(context, kind)
            if (!exe.exists()) throw IOException("this build of ETERNAL does not include the $kind component")

            val files = mutableListOf<File>()
            val command = mutableListOf(exe.absolutePath)
            val env = HashMap<String, String>()
            var user: String? = null
            var pass: String? = null
            when (kind) {
                "dnstt" -> {
                    val keyFile = File(context.cacheDir, "dnstt-$port.pub")
                    keyFile.writeText(tunnel.text("pubkey") + "\n")
                    files += keyFile
                    command += when (tunnel.text("mode")) {
                        "doh" -> "-doh"
                        "dot" -> "-dot"
                        else -> "-udp"
                    }
                    command += tunnel.text("resolver")
                    command += listOf("-pubkey-file", keyFile.absolutePath, tunnel.text("domain"), "127.0.0.1:$port")
                }
                "soar" -> {
                    user = token(8)
                    pass = token(20)
                    command += listOf("-zone", tunnel.text("zone"), "-key", tunnel.text("key"), "-listen", "127.0.0.1:$port")
                    val resolvers = tunnel["resolvers"]?.jsonArray?.joinToString(",") { it.jsonPrimitive.content }.orEmpty()
                    if (resolvers.isNotEmpty()) command += listOf("-resolvers", resolvers)
                    val discovery = tunnel["discovery"]?.jsonPrimitive?.content.orEmpty()
                    if (discovery.isNotEmpty()) command += listOf("-discovery", discovery)
                    // Passed in the environment, not on the command line.
                    env["ETERNAL_SOCKS_USER"] = user
                    env["ETERNAL_SOCKS_PASS"] = pass
                }
                else -> throw IOException("unknown tunnel type '$kind'")
            }

            val builder = ProcessBuilder(command).redirectErrorStream(true).directory(context.cacheDir)
            builder.environment().putAll(env)
            builder.environment()["HOME"] = context.cacheDir.absolutePath
            builder.environment()["TMPDIR"] = context.cacheDir.absolutePath
            val process = builder.start()

            val lastLines = ConcurrentLinkedDeque<String>()
            thread(isDaemon = true, name = "tunnel-$kind-log") {
                var shown = 0
                try {
                    process.inputStream.bufferedReader().forEachLine { raw ->
                        val line = raw.trim().take(300)
                        if (line.isEmpty()) return@forEachLine
                        lastLines.addLast(line)
                        while (lastLines.size > 5) lastLines.pollFirst()
                        if (shown++ < 300) VpnStatus.log("[$kind] $line")
                    }
                } catch (e: IOException) {
                    // the process ended
                }
            }

            val deadline = SystemClock.elapsedRealtime() + START_WAIT_MS
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (!process.isAlive) throw IOException("the $kind component stopped: ${lastLines.peekLast() ?: "no message"}")
                    if (canConnect(port)) break
                    if (SystemClock.elapsedRealtime() > deadline) throw IOException("the $kind component did not start in time")
                    delay(150)
                }
            } catch (e: Throwable) {
                try { process.destroyForcibly() } catch (x: Exception) { }
                files.forEach { try { it.delete() } catch (x: Exception) { } }
                throw e
            }
            return TunnelHelper(process, port, user, pass, files)
        }
    }
}
