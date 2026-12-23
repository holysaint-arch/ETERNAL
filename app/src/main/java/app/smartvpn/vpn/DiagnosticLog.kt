package app.smartvpn.vpn

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The complete diagnostic history, kept on disk so nothing is lost when the list on the screen is cleared, when the
 * VPN engine restarts or when the app is restarted. Every line carries three times: the wall clock, a monotonic
 * clock (milliseconds since the phone started, immune to clock changes) and the time since the session began.
 *
 * Two files of at most 2 MB each are kept (the newest events win), so the log is bounded on disk. Lines are queued
 * and written by one background thread, flushed at most once per second, so logging never blocks the VPN.
 * Secrets are removed by [DiagnosticRedactor] before a line is queued.
 */
object DiagnosticLog {
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024
    private const val CURRENT = "log.txt"
    private const val PREVIOUS = "log.1.txt"

    private sealed interface Cmd
    private class Line(val wallMs: Long, val monoMs: Long, val sessionMs: Long, val text: String) : Cmd
    private class Flush(val done: CompletableDeferred<Unit>) : Cmd

    private val channel = Channel<Cmd>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false
    private var dir: File? = null

    /** Monotonic time when the current session began; 0 before the first one. */
    @Volatile private var sessionStartMono = 0L

    /** Call once as early as possible (activity or service). Lines logged before it are queued, not lost. */
    @Synchronized
    fun init(context: Context) {
        if (started) return
        started = true
        val d = File(context.applicationContext.filesDir, "diagnostics")
        d.mkdirs()
        dir = d
        scope.launch { writerLoop(d) }
        installCrashHandler()
        event("APP", "diagnostic log started")
    }

    /** A new connection by the user begins a new session. Reconnects inside a session never call this. */
    fun beginSession(reason: String) {
        sessionStartMono = SystemClock.elapsedRealtime()
        append("===== SESSION START: $reason =====")
    }

    fun event(tag: String, message: String) = append("[$tag] $message")

    fun error(tag: String, message: String, throwable: Throwable) {
        append("[$tag] $message: ${throwable.javaClass.name}: ${throwable.message}\n${throwable.stackTraceToString()}")
    }

    fun append(message: String) {
        val mono = SystemClock.elapsedRealtime()
        val start = sessionStartMono
        val session = if (start == 0L) -1L else mono - start
        channel.trySend(Line(System.currentTimeMillis(), mono, session, DiagnosticRedactor.redact(message)))
    }

    /** Waits (briefly) until everything queued so far is on disk. */
    suspend fun flush() {
        if (!started) return
        val done = CompletableDeferred<Unit>()
        channel.trySend(Flush(done))
        withTimeoutOrNull(3_000L) { done.await() }
    }

    fun sizeBytes(): Long {
        val d = dir ?: return 0L
        return File(d, PREVIOUS).length() + File(d, CURRENT).length()
    }

    /** Copies the whole retained history, oldest first, to [out]. */
    suspend fun copyTo(out: OutputStream) {
        flush()
        val d = dir ?: return
        for (name in listOf(PREVIOUS, CURRENT)) {
            val file = File(d, name)
            if (file.exists()) file.inputStream().use { it.copyTo(out) }
        }
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                error("CRASH", "Uncaught exception in thread ${thread.name}", throwable)
                runBlocking { flush() }
            } catch (e: Throwable) {
                // never let logging hide the real crash
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun open(file: File): BufferedWriter? = try {
        BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8))
    } catch (e: Exception) {
        null
    }

    private suspend fun writerLoop(dir: File) {
        val current = File(dir, CURRENT)
        val previous = File(dir, PREVIOUS)
        var writer: BufferedWriter? = open(current)
        var size = current.length()
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        var dirty = false
        var lastFlush = SystemClock.elapsedRealtime()
        while (true) {
            val cmd: Cmd? = if (dirty) withTimeoutOrNull(1_000L) { channel.receive() } else channel.receive()
            if (cmd == null) {
                try { writer?.flush() } catch (e: Exception) { }
                dirty = false
                lastFlush = SystemClock.elapsedRealtime()
                continue
            }
            when (cmd) {
                is Line -> {
                    val session = if (cmd.sessionMs < 0) "-" else "+${cmd.sessionMs}"
                    val text = format.format(Date(cmd.wallMs)) + " | mono=" + cmd.monoMs + " ms | session=" + session +
                        " ms | " + cmd.text.replace("\n", "\n\t") + "\n"
                    try {
                        writer?.write(text)
                        size += text.length
                        dirty = true
                        if (size > MAX_FILE_BYTES) {
                            writer?.close()
                            previous.delete()
                            current.renameTo(previous)
                            writer = open(current)
                            size = 0L
                        }
                    } catch (e: Exception) {
                        // disk full or unavailable: drop this line, keep the app running
                    }
                }
                is Flush -> {
                    try { writer?.flush() } catch (e: Exception) { }
                    dirty = false
                    lastFlush = SystemClock.elapsedRealtime()
                    cmd.done.complete(Unit)
                }
            }
            if (dirty && SystemClock.elapsedRealtime() - lastFlush >= 1_000L) {
                try { writer?.flush() } catch (e: Exception) { }
                dirty = false
                lastFlush = SystemClock.elapsedRealtime()
            }
        }
    }
}

/**
 * Removes secrets from a log line before it is stored or shared: passwords and keys, tokens, credentials inside links
 * and long opaque strings. Server addresses and ports are kept on purpose.
 */
object DiagnosticRedactor {
    private const val MARK = "[redacted]"

    private val privateKey = Regex("""-----BEGIN [A-Z ]*PRIVATE KEY[A-Z ]*-----""")
    private val authHeader = Regex("""(?i)\b(proxy-authorization|authorization)["']?\s*[=:]\s*.*""")
    private val linkUser = Regex("""(?i)\b([a-z][a-z0-9+.\-]*)://[^/\s@]+@""")
    private val linkParam = Regex(
        """(?i)([?&](?:pbk|sid|password|pass|token|key|psk|obfs-password|obfs|auth|uuid|id|secret)=)[^&#\s]*""",
    )
    private val namedSecret = Regex(
        """(?i)\b(password|passwd|pwd|secret|token|api[_-]?key|private[_-]?key|psk|pbk)["']?\s*[=:]\s*("[^"]*"|'[^']*'|[^\s,;&}]+)""",
    )
    private val assignedSecret = Regex(
        """(?i)\b(key|pass|auth)["']?\s*=\s*("[^"]*"|'[^']*'|[^\s,;&}]+)""",
    )
    private val scheme = Regex("""(?i)\b(basic|bearer)\s+[A-Za-z0-9+/=._\-]{8,}""")
    private val longToken = Regex("""(?<![A-Za-z0-9+_=\-])[A-Za-z0-9+/_=\-]{32,}(?![A-Za-z0-9+_=\-])""")

    fun redact(line: String): String {
        var s = line
        s = privateKey.replace(s, "[private key removed]")
        s = authHeader.replace(s) { "${it.groupValues[1]}=$MARK" }
        s = linkUser.replace(s) { "${it.groupValues[1]}://$MARK@" }
        s = linkParam.replace(s) { "${it.groupValues[1]}$MARK" }
        s = namedSecret.replace(s) { "${it.groupValues[1]}=$MARK" }
        s = assignedSecret.replace(s) { "${it.groupValues[1]}=$MARK" }
        s = scheme.replace(s) { "${it.groupValues[1]} $MARK" }
        s = longToken.replace(s) { if (looksLikeName(it.value)) it.value else MARK }
        return s
    }

    /** Cipher and option names are long but harmless: all capitals, or all lower case without digits. */
    private fun looksLikeName(token: String): Boolean =
        token.all { it.isUpperCase() || it.isDigit() || it == '_' } ||
            token.all { it.isLowerCase() || it == '_' || it == '-' }
}
