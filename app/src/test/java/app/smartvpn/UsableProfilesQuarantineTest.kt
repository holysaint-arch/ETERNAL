package app.smartvpn

import app.smartvpn.data.Profile
import app.smartvpn.data.Settings
import app.smartvpn.data.usableProfiles
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

private fun vless(id: String) = Profile(
    id = id,
    name = id,
    protocol = "vless",
    engine = "singbox",
    outbound = buildJsonObject { put("type", JsonPrimitive("vless")) },
)

/**
 * Covers this increment's change to usableProfiles: Smart Connect must skip whatever HealthPolicy has quarantined,
 * but a quarantined id is the only new thing excluded -- everything usableProfiles already filtered (switched off,
 * Cisco, tunnel-only) keeps working exactly as before, and omitting the parameter must behave as if nothing is
 * quarantined (so existing callers/tests that do not pass it are unaffected).
 */
class UsableProfilesQuarantineTest {

    @Test
    fun quarantinedProfileIsExcludedFromThePool() {
        val profiles = listOf(vless("a"), vless("b"), vless("c"))
        val result = usableProfiles(profiles, Settings(), quarantined = setOf("b"))
        assertEquals(listOf("a", "c"), result.map { it.id })
    }

    @Test
    fun noQuarantineParameterKeepsEveryoneUsable() {
        val profiles = listOf(vless("a"), vless("b"))
        assertEquals(listOf("a", "b"), usableProfiles(profiles, Settings()).map { it.id })
    }

    @Test
    fun quarantineAndSwitchedOffCombineCorrectly() {
        val profiles = listOf(vless("a"), vless("b"), vless("c"))
        val settings = Settings(excluded = setOf("a"))
        val result = usableProfiles(profiles, settings, quarantined = setOf("b"))
        assertEquals(listOf("c"), result.map { it.id })
    }

    @Test
    fun quarantiningEveryProfileLeavesAnEmptyPoolNotACrash() {
        val profiles = listOf(vless("a"), vless("b"))
        val result = usableProfiles(profiles, Settings(), quarantined = setOf("a", "b"))
        assertEquals(emptyList<Profile>(), result)
    }
}
