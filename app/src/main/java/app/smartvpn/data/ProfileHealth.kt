package app.smartvpn.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * One real connection attempt's outcome, used to judge whether a saved server is actually dead -- never a user
 * cancel, a dropped network, or an inconclusive probe. See HealthPolicy for how these are read.
 */
enum class AttemptResult { SUCCESS, HARD_FAIL, INCONCLUSIVE }

@Serializable
data class Attempt(val networkKey: String, val result: AttemptResult, val at: Long)

/**
 * A short history of real connection attempts per profile, used only to judge whether a config is actually dead
 * (see HealthPolicy). Separate from NetworkMemory, which only ranks Smart Connect's try order and counts "no ping
 * result" the same as "server refused the login" -- too blunt a signal to decide whether to remove a server.
 */
object ProfileHealth {
    private const val PREFS = "smartvpn_health"
    private const val KEY = "attempts"
    private const val MAX_PER_PROFILE = 20

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), ListSerializer(Attempt.serializer()))

    private var appContext: Context? = null
    private var data: MutableMap<String, MutableList<Attempt>> = mutableMapOf()

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val raw = prefs().getString(KEY, null) ?: return
        data = try {
            json.decodeFromString(serializer, raw).mapValues { it.value.toMutableList() }.toMutableMap()
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    /** Records one real attempt and keeps only the most recent [MAX_PER_PROFILE] entries for that profile. */
    @Synchronized
    fun record(profileId: String, networkKey: String, result: AttemptResult, at: Long = System.currentTimeMillis()) {
        val list = data.getOrPut(profileId) { mutableListOf() }
        list.add(Attempt(networkKey, result, at))
        while (list.size > MAX_PER_PROFILE) list.removeAt(0)
        save()
    }

    /** The attempts recorded for one profile, oldest first. */
    @Synchronized
    fun history(profileId: String): List<Attempt> = data[profileId]?.toList() ?: emptyList()

    /** Clears a profile's history (used when it is deleted, or restored from quarantine for a clean slate). */
    @Synchronized
    fun forget(profileId: String) {
        data.remove(profileId)
        save()
    }

    private fun save() {
        val ctx = appContext ?: return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, json.encodeToString(serializer, data))
            .apply()
    }

    private fun prefs() = (appContext ?: error("ProfileHealth.init() was not called"))
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
