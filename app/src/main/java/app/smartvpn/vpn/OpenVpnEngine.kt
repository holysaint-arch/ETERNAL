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

    /** How many times OpenVPN has reported CONNECTED. Lets the caller wait for a NEW connection, not the old one. */
    @Volatile
    var connectCount = 0
        private set

    /**
     * Asked every time OpenVPN stops at its management hold (start and after each restart). While it says false there
     * is no usable network, so the hold is kept: releasing it would only make OpenVPN fail again at once, hundreds
     * of times a second. Set by the service; the default never waits.
     */
    @Volatile
    var networkReady: () -> Boolean = { true }

    // Everything about the management hold is changed only while holding [holdLock], so a network callback, the retry
    // timer and the management thread can never release the same hold twice or miss one.
    private val holdLock = Any()
    private var holdPending = false
    private var holdWaitsForNetwork = false
    private var holdGeneration = 0
    private var lastHoldReleaseAt = 0L
    private var connectCountAtRelease = 0
    private var failedTries = 0

    /** When the last soft restart (SIGUSR1) was requested; 0 once OpenVPN has reacted to it. */
    private var restartRequestedAt = 0L

    /** When OpenVPN last told us anything (a state change or a stop at the hold). Tells "busy" from "stuck". */
    @Volatile
    private var lastEventAt = android.os.SystemClock.elapsedRealtime()

    private val holdTimer = java.util.concurrent.ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "ovpn-hold").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    /** The IP address OpenVPN's own socket uses on the phone, from its CONNECTED report. Null until connected. */
    @Volatile
    var localSocketIp: String? = null
        private set

    /** The server address OpenVPN is really connected to, from its CONNECTED report. */
    @Volatile
    var remoteSocketIp: String? = null
        private set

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

        /** After this long a soft restart that OpenVPN never answered no longer blocks a new one. */
        private const val RESTART_GUARD_MS = 5_000L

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

    /**
     * Soft restart: tells the running OpenVPN program to drop its (possibly dead) connection and connect again, which
     * keeps the process and is much faster than starting a new one. Returns true only when the signal was really sent.
     * It is refused (and says why in the log) when the program is not alive or never connected, when it already knows
     * the link is down and reconnects by itself, when it waits at the hold (releasing that is the restart), or when a
     * restart it has not yet answered is under way. So one outage can never produce two signals.
     */
    fun requestSoftRestart(why: String, stalledForMs: Long = Long.MAX_VALUE, onlyWhileReconnecting: Boolean = false): Boolean {
        var refusal: String? = null
        var queued: QueuedCommand? = null
        synchronized(holdLock) {
            // Everything the decision depends on is read inside the lock, where the CONNECTED/RECONNECTING handler and the
            // hold release also change it, so the decision sees one consistent moment.
            val now = android.os.SystemClock.elapsedRealtime()
            val quietFor = now - lastEventAt
            refusal = when {
                !isAlive() -> "the program is not running"
                !connected -> "it never connected"
                onlyWhileReconnecting && !reconnecting -> "it is connected again"
                // OpenVPN that reconnects by itself is left alone, unless it has said nothing for [stalledForMs]: then it
                // is stuck inside its own connection wait (for TCP that can last two minutes) and one restart frees it.
                reconnecting && quietFor < stalledForMs -> "it already reconnects by itself (last news $quietFor ms ago)"
                holdPending -> "it waits at the hold, releasing the hold restarts it"
                restartRequestedAt != 0L && now - restartRequestedAt < RESTART_GUARD_MS -> "a restart is already under way"
                else -> null
            }
            if (refusal == null) {
                restartRequestedAt = now
                queued = enqueueCommand("signal SIGUSR1\n", "signal SIGUSR1 ($why)") {
                    synchronized(holdLock) { restartRequestedAt = 0L }
                }
                if (queued == null) {
                    restartRequestedAt = 0L
                    refusal = "the engine is shutting down"
                }
            }
        }
        val refused = refusal
        val task = queued
        if (refused != null || task == null) {
            DiagnosticLog.event("CMD", "management: SIGUSR1 not sent ($why): ${refused ?: "the engine is shutting down"}")
            return false
        }
        DiagnosticLog.event("CMD", "management: signal SIGUSR1 ($why), queued")
        val delivered = awaitDelivery(task)
        // Abandoned = it never started and never will, so nothing was sent and a new request may follow. A write that failed
        // reset the guard itself. If the outcome is unknown (it started but did not finish in time) the guard stays set, so no
        // second signal can follow within 5 s.
        if (!delivered && task.phase.get() == QueuedCommand.ABANDONED) synchronized(holdLock) { restartRequestedAt = 0L }
        return delivered
    }

    /**
     * Queues one management command on the single command thread. The caller must hold [holdLock] while it decides and queues:
     * the order on the wire is then exactly the order of the decisions, and the caller never touches the socket, so a network
     * callback cannot wait for I/O. Returns null when the engine is shutting down. [onFailure] runs on the command thread after
     * a write that did not succeed.
     */
    private fun enqueueCommand(text: String, label: String, onFailure: () -> Unit): QueuedCommand? {
        val phase = java.util.concurrent.atomic.AtomicInteger(QueuedCommand.PENDING)
        val task = java.util.concurrent.FutureTask(java.util.concurrent.Callable {
            // The caller may have given up while this waited in the queue. Whoever wins this switch decides: either the command
            // is written, or it is dropped here, never both.
            if (!phase.compareAndSet(QueuedCommand.PENDING, QueuedCommand.STARTED)) return@Callable false
            val ok = writeChecked(text)
            DiagnosticLog.event("CMD", if (ok) "management: $label written" else "management: $label NOT delivered (control link closed or engine stopping)")
            if (!ok) onFailure()
            ok
        })
        return try {
            holdTimer.execute(task)
            QueuedCommand(phase, task)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            null
        }
    }

    /** A queued command: [phase] says whether it is still waiting, has started writing, or was abandoned before it started. */
    private class QueuedCommand(val phase: java.util.concurrent.atomic.AtomicInteger, val task: java.util.concurrent.FutureTask<Boolean>) {
        companion object {
            const val PENDING = 0
            const val STARTED = 1
            const val ABANDONED = 2
        }
    }

    /** Waits for the command thread's answer: true only when the bytes were really written. Never waits more than 4 s. */
    private fun awaitDelivery(q: QueuedCommand): Boolean = try {
        q.task.get(2, TimeUnit.SECONDS)
    } catch (e: java.util.concurrent.TimeoutException) {
        // Still waiting in the queue (or the queue was dropped by a shutdown): abandon it, so it can never be written later.
        // Already writing: give it a moment more, its answer is the truth.
        if (q.phase.compareAndSet(QueuedCommand.PENDING, QueuedCommand.ABANDONED)) false
        else try { q.task.get(2, TimeUnit.SECONDS) } catch (e2: Exception) { false }
    } catch (e: Exception) {
        false
    }

    /** Writes a command and says whether it went out. Same monitor as [write], so commands never interleave. */
    @Synchronized
    private fun writeChecked(text: String): Boolean {
        val s = socket ?: return false
        return try {
            s.outputStream.write(text.toByteArray(Charsets.UTF_8))
            s.outputStream.flush()
            true
        } catch (e: Exception) {
            false
        }
    }

    /** True while the OpenVPN program is running and has not been told to stop or failed. */
    fun isAlive(): Boolean = process?.isAlive == true && !ended && failure == null && !stopping

    /** True while OpenVPN is stopped at the hold. */
    val holdWaiting: Boolean get() = synchronized(holdLock) { holdPending }

    /** Milliseconds since OpenVPN last said anything or was last released from the hold. */
    fun silentForMs(): Long = android.os.SystemClock.elapsedRealtime() - lastEventAt

    /** How long OpenVPN has been stopped at the hold, 0 when it is not. */
    val holdWaitingMs: Long
        get() = synchronized(holdLock) { if (holdPending) android.os.SystemClock.elapsedRealtime() - holdSince else 0L }

    /** One line with everything that decides what recovery may do, for the log. */
    fun describeState(): String = synchronized(holdLock) {
        val now = android.os.SystemClock.elapsedRealtime()
        "alive=${isAlive()} connected=$connected reconnecting=$reconnecting holdPending=$holdPending " +
            "holdWaitsForNetwork=$holdWaitsForNetwork failedTries=$failedTries connects=$connectCount " +
            "lastNews=${now - lastEventAt} ms ago restartUnderWay=${restartRequestedAt != 0L && now - restartRequestedAt < RESTART_GUARD_MS}"
    }

    /**
     * A network just became available: OpenVPN may go on at once, whatever the reason it waits (no network, or a pause
     * after failed tries), and the pause schedule starts again from zero. Safe to call at any time, from any thread.
     */
    fun onNetworkAvailable() {
        val waiting = synchronized(holdLock) {
            failedTries = 0
            holdPending
        }
        if (waiting) releaseHold("a network is available")
    }

    /** Lets OpenVPN go on if it waits at the hold only because there was no network. Never cuts a retry pause short. */
    fun releasePendingHold() {
        val release = synchronized(holdLock) {
            if (holdPending && holdWaitsForNetwork) {
                failedTries = 0
                true
            } else false
        }
        if (release) releaseHold("network is ready")
    }

    /**
     * Releases the hold exactly once, whoever asks first. Returns false when there was nothing to release. The command is only
     * queued here (callers include network callbacks); the command thread writes it and logs "written" or "NOT delivered".
     */
    private fun releaseHold(why: String): Boolean {
        val bytecount = if (context.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false) 2 else 0
        synchronized(holdLock) {
            if (!holdPending) return false
            holdPending = false
            holdWaitsForNetwork = false
            val generation = ++holdGeneration
            val now = android.os.SystemClock.elapsedRealtime()
            val waited = now - holdSince
            // The release starts a new attempt, so "OpenVPN has been silent" must count from here, not from the old HOLD line.
            lastEventAt = now
            lastHoldReleaseAt = now
            connectCountAtRelease = connectCount
            val queued = enqueueCommand(
                "hold release\nbytecount $bytecount\nstate on\n",
                "hold release ($why), held $waited ms, bytecount, state on",
            ) { holdReleaseFailed(generation) }
            if (queued == null) DiagnosticLog.event("CMD", "management: hold release ($why) NOT delivered, the engine is shutting down")
        }
        return true
    }

    /** A hold release did not arrive. The command thread has logged it; here the hold is put back so the state tells the truth. */
    private fun holdReleaseFailed(generation: Int) {
        synchronized(holdLock) {
            // Not when the engine is ending, and not when a newer HOLD or release has taken over since.
            if (stopping || ended || holdPending || holdGeneration != generation) return
            holdPending = true
            holdWaitsForNetwork = true
            holdSince = android.os.SystemClock.elapsedRealtime()
        }
        DiagnosticLog.event("CMD", "management: OpenVPN is still held, the release did not arrive (the next network event or the recovery deadline decides)")
    }

    private var holdSince = 0L

    /**
     * OpenVPN stops here at the start and after every internal restart. The pending flag is set BEFORE the network is
     * looked at, and the network is looked at again after the flag is visible to the callbacks: whichever happens
     * last (the network arriving or the hold starting) sees the other and releases. A release cannot be missed.
     */
    private fun onHold() {
        val now = android.os.SystemClock.elapsedRealtime()
        val generation: Int
        val pause: Long
        synchronized(holdLock) {
            restartRequestedAt = 0L
            if (lastHoldReleaseAt != 0L && connectCount == connectCountAtRelease) failedTries++ else failedTries = 0
            pause = ReconnectBackoff.delayFor(failedTries)
            holdPending = true
            holdWaitsForNetwork = true
            holdSince = now
            generation = ++holdGeneration
        }
        if (!networkReady()) {
            DiagnosticLog.event("CMD", "management: hold kept, there is no usable network yet (failed tries in a row: $failedTries)")
            // A network that arrives now finds holdPending set and releases; one that arrived just before the line
            // above is caught by this second look.
            if (networkReady()) releasePendingHold()
            return
        }
        if (pause == 0L) {
            releaseHold("network is ready, no pause (failed tries in a row: $failedTries)")
            return
        }
        synchronized(holdLock) {
            if (generation != holdGeneration || !holdPending) return
            holdWaitsForNetwork = false
        }
        DiagnosticLog.event("CMD", "management: hold kept for $pause ms, $failedTries failed tries in a row")
        try {
            holdTimer.schedule(Runnable {
                if (stopping || ended) return@Runnable
                val stillMine = synchronized(holdLock) { holdPending && generation == holdGeneration }
                if (!stillMine) return@Runnable
                if (networkReady()) {
                    releaseHold("pause of $pause ms is over")
                } else {
                    synchronized(holdLock) { if (generation == holdGeneration) holdWaitsForNetwork = true }
                    DiagnosticLog.event("CMD", "management: pause over but there is no usable network, waiting for it")
                    if (networkReady()) releasePendingHold()
                }
            }, pause, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // the engine is being stopped
        }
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
        holdTimer.shutdownNow()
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
        if (command == "HOLD" || command == "STATE") lastEventAt = android.os.SystemClock.elapsedRealtime()
        when (command) {
            "HOLD" -> onHold()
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
                if (state == "CONNECTED") {
                    // v[2] = "SUCCESS,<tunnel ip>,<server ip>,<server port>,<local ip>,<local port>"
                    val f = v.getOrNull(2).orEmpty().split(",")
                    remoteSocketIp = f.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
                    localSocketIp = f.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() }
                    DiagnosticLog.event("ENGINE", "OpenVPN socket: local ${localSocketIp ?: "?"} to server ${remoteSocketIp ?: "?"}:${f.getOrNull(3)?.trim() ?: "?"}")
                    // One step under the lock: a restart decision sees either "reconnecting, old count" or "connected, new count".
                    var wasDown = false
                    synchronized(holdLock) {
                        wasDown = reconnecting
                        restartRequestedAt = 0L
                        lastEventAt = android.os.SystemClock.elapsedRealtime()
                        connected = true; connectCount++; reconnecting = false
                    }
                    if (wasDown) onReconnecting()
                }
                if (state == "RECONNECTING") {
                    var nowDown = false
                    synchronized(holdLock) {
                        restartRequestedAt = 0L
                        if (connected) { reconnecting = true; nowDown = true }
                    }
                    if (nowDown) onReconnecting()
                }
                if (state == "EXITING") ended = true
                if (state == "AUTH_FAILED" && failure == null) failure = "Wrong username or password"
                // Told last: every flag above is already final, so whoever wakes up on this sees the new state.
                onState(state)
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
