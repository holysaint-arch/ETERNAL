package app.smartvpn.vpn

import app.smartvpn.core.ClashApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Talks to sing-box's local control API (127.0.0.1). Blocking calls: run them off the main thread. */
class ClashClient(private val api: ClashApi) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private fun builder(path: String, query: Map<String, String> = emptyMap()): Request.Builder {
        val url = "http://127.0.0.1:${api.port}$path".toHttpUrl().newBuilder().apply {
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        return Request.Builder().url(url).header("Authorization", "Bearer ${api.secret}")
    }

    /** Pings every server through itself. Returns tag -> milliseconds; servers that failed are missing. */
    fun testAll(timeoutMs: Int = 5000): Map<String, Int> {
        val request = builder(
            "/group/proxy/delay",
            mapOf("url" to "https://www.gstatic.com/generate_204", "timeout" to timeoutMs.toString()),
        ).get().build()
        val client = http.newBuilder().readTimeout(timeoutMs + 5000L, TimeUnit.MILLISECONDS).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw java.io.IOException("ping test: HTTP ${response.code}")
            val body = response.body?.string().orEmpty()
            val obj = Json.parseToJsonElement(body).jsonObject
            return obj.mapNotNull { (tag, value) ->
                val ms = (value as? JsonPrimitive)?.content?.toIntOrNull() ?: return@mapNotNull null
                if (ms > 0) tag to ms else null
            }.toMap()
        }
    }

    /** Makes the selector "proxy" use this server. */
    fun select(tag: String) {
        val body = """{"name":${JsonPrimitive(tag)}}""".toRequestBody("application/json".toMediaType())
        val request = builder("/proxies/proxy").put(body).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw java.io.IOException("select: HTTP ${response.code}")
        }
    }

    /** Total bytes (upload, download) since the engine started. */
    fun totals(): Pair<Long, Long>? = try {
        http.newCall(builder("/connections").get().build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val obj: JsonObject = Json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
            val up = obj["uploadTotal"]?.jsonPrimitive?.long ?: return null
            val down = obj["downloadTotal"]?.jsonPrimitive?.long ?: return null
            up to down
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Follows the engine's /traffic stream: one short line per second with the speed of the last second, however many
     * connections are open. /connections lists every open connection each time, and a download manager opens dozens.
     * [onSample] gets (upload, download) in bytes for that second and returns false to stop listening.
     * Suspends until the stream ends or the caller is cancelled.
     */
    suspend fun streamTraffic(onSample: (up: Long, down: Long) -> Boolean) {
        val client = http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val call = client.newCall(builder("/traffic").get().build())
        suspendCancellableCoroutine<Unit> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.use {
                        try {
                            val source = it.body?.source()
                            if (it.isSuccessful && source != null) {
                                while (true) {
                                    val line = source.readUtf8Line() ?: break
                                    val up = UP.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: continue
                                    val down = DOWN.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: continue
                                    if (!onSample(up, down)) break
                                }
                            }
                        } catch (e: java.io.IOException) {
                            // The stream was closed or cancelled.
                        }
                    }
                    if (cont.isActive) cont.resume(Unit)
                }
            })
        }
    }

    private companion object {
        val UP = Regex("\"up\"\\s*:\\s*(\\d+)")
        val DOWN = Regex("\"down\"\\s*:\\s*(\\d+)")
    }
}
