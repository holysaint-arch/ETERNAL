package app.smartvpn.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** One server that automatic or manual cleanup judged not working. */
@Serializable
data class QuarantineEntry(
    val profileId: String,
    val profileName: String,
    val reason: String,
    val quarantinedAt: Long,
)

/**
 * Servers judged dead are moved here instead of deleted, so a wrong call never costs the user a server for good.
 * An entry can be undone by hand at any time (restore); left alone, it drops out on its own after 30 days. Nothing
 * here ever touches ProfileStore -- a quarantined profile is still saved, [isQuarantined] just says Smart Connect
 * and the server list should treat it as "not working" until it is restored.
 */
object QuarantineStore {
    private const val PREFS = "smartvpn_quarantine"
    private const val KEY = "entries"
    const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(QuarantineEntry.serializer())

    private var appContext: Context? = null
    private var entries: MutableList<QuarantineEntry> = mutableListOf()

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val raw = prefs().getString(KEY, null) ?: return
        entries = try {
            json.decodeFromString(serializer, raw).toMutableList()
        } catch (e: Exception) {
            mutableListOf()
        }
        dropExpired()
    }

    /** Quarantines a profile. Replaces any existing entry for it, so the reason and timestamp stay current. */
    @Synchronized
    fun add(profileId: String, profileName: String, reason: String, at: Long = System.currentTimeMillis()) {
        entries.removeAll { it.profileId == profileId }
        entries.add(QuarantineEntry(profileId, profileName, reason, at))
        save()
    }

    /** Undoes a quarantine: the entry is dropped, nothing else about the profile changes. */
    @Synchronized
    fun restore(profileId: String) {
        entries.removeAll { it.profileId == profileId }
        save()
    }

    @Synchronized
    fun isQuarantined(profileId: String): Boolean = entries.any { it.profileId == profileId }

    /** All current entries, oldest first; expired ones (30+ days) are dropped first. */
    @Synchronized
    fun all(): List<QuarantineEntry> {
        dropExpired()
        return entries.toList()
    }

    private fun dropExpired() {
        val cutoff = System.currentTimeMillis() - RETENTION_MS
        val before = entries.size
        entries.removeAll { it.quarantinedAt < cutoff }
        if (entries.size != before) save()
    }

    private fun save() {
        val ctx = appContext ?: return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, json.encodeToString(serializer, entries))
            .apply()
    }

    private fun prefs() = (appContext ?: error("QuarantineStore.init() was not called"))
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
