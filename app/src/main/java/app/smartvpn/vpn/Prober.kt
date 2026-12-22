package app.smartvpn.vpn

import android.os.SystemClock
import app.smartvpn.core.LocalProxy
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Checks that a profile really carries traffic: sends a tiny HTTPS request
 * through the local proxy that sing-box opens on 127.0.0.1.
 */
object Prober {
    /** An HTTP client that sends everything through the local proxy (so it goes through the VPN server). */
    fun clientThrough(local: LocalProxy?, timeoutMs: Long): OkHttpClient =
        OkHttpClient.Builder()
            .apply {
                // null = no local proxy: the app's own traffic already goes through the tunnel (OpenVPN mode)
                if (local != null) {
                    proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", local.port)))
                    proxyAuthenticator { _, response ->
                        response.request.newBuilder()
                            .header("Proxy-Authorization", Credentials.basic(local.user, local.pass))
                            .build()
                    }
                }
            }
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()

    private val urls = listOf(
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
    )

    /**
     * Returns the round-trip time in milliseconds, or null if nothing got through.
     * Every test address is asked at the same moment and the first answer wins, so one blocked or slow address
     * (a common case) no longer adds its whole timeout before the next one is tried.
     */
    fun probe(local: LocalProxy?, timeoutMs: Long = 7000, budgetMs: Long = Long.MAX_VALUE): Long? {
        val client = clientThrough(local, timeoutMs)
        val started = SystemClock.elapsedRealtime()
        val bounded = budgetMs != Long.MAX_VALUE
        val pool = java.util.concurrent.Executors.newFixedThreadPool(urls.size)
        val done = java.util.concurrent.ExecutorCompletionService<Long?>(pool)
        try {
            for (url in urls) done.submit(java.util.concurrent.Callable<Long?> { tryOne(client, url) })
            var left = urls.size
            while (left > 0) {
                val finished = if (bounded) {
                    val wait = budgetMs - (SystemClock.elapsedRealtime() - started)
                    if (wait <= 0) return null
                    done.poll(wait, TimeUnit.MILLISECONDS) ?: return null
                } else {
                    done.take()
                }
                left--
                val ms = try { finished.get() } catch (e: Exception) { null }
                if (ms != null) return ms
            }
            return null
        } catch (e: InterruptedException) {
            return null
        } finally {
            pool.shutdownNow()
        }
    }

    private fun tryOne(client: OkHttpClient, url: String): Long? {
        val started = SystemClock.elapsedRealtime()
        try {
            val request = Request.Builder().url(url).header("Cache-Control", "no-cache").build()
            client.newCall(request).execute().use { response ->
                if (response.code == 204) return SystemClock.elapsedRealtime() - started
            }
        } catch (e: Exception) {
            // A request that lost the race is cancelled on purpose; only a real failure is worth a log line.
            if (!Thread.currentThread().isInterrupted) {
                val site = url.substringAfter("://").substringBefore('/')
                VpnStatus.log("probe failed ($site): ${e.javaClass.simpleName}")
            }
        }
        return null
    }

    /**
     * Rough download speed through the proxy in kilobits per second, from a short download of at most [maxMs].
     * Returns null when too little arrived to say anything. Used only to choose between servers with similar ping.
     */
    fun speedKbps(local: LocalProxy?, maxMs: Long = 2500): Long? {
        val client = clientThrough(local, maxMs + 2000)
        val started = SystemClock.elapsedRealtime()
        var bytes = 0L
        try {
            val request = Request.Builder()
                .url("https://speed.cloudflare.com/__down?bytes=3000000")
                .header("Cache-Control", "no-cache")
                .build()
            client.newCall(request).execute().use { response ->
                val body = response.body
                if (!response.isSuccessful || body == null) return null
                val input = body.byteStream()
                val buffer = ByteArray(16 * 1024)
                while (SystemClock.elapsedRealtime() - started < maxMs) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    bytes += n
                }
            }
        } catch (e: Exception) {
            // keep what arrived before the error
        }
        val ms = maxOf(1L, SystemClock.elapsedRealtime() - started)
        return if (bytes < 50_000L) null else bytes * 8L / ms
    }
}
