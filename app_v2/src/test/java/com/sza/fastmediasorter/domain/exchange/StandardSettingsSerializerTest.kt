package com.sza.fastmediasorter.domain.exchange

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.usecase.SharedSettingsKeyRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The local-isolation half of contract DEVICE-EXCHANGE proposal app-settings-exchange-standard: vector 07 lists
 * the keys that never leave the device and the groups that may, and a read must change only the selected groups.
 */
class StandardSettingsSerializerTest {

    @Test
    fun `every vector 07 exclusion is a mandatory local exclusion`() {
        VECTOR_07_EXCLUSIONS.forEach { key ->
            assertTrue(key, StandardSettingsSerializer.isMandatoryExcluded(key))
        }
    }

    @Test
    fun `prefixed device secrets are excluded`() {
        listOf(
            "device_exchange_token_abc",
            "exchange_resource_pin_42",
            "exchange_grant_password_7",
            "network_credential_smb",
            "auth_session_1",
        ).forEach { key -> assertTrue(key, StandardSettingsSerializer.isMandatoryExcluded(key)) }
        assertFalse(StandardSettingsSerializer.isMandatoryExcluded("colorTheme"))
    }

    @Test
    fun `exchangeable groups match vector 07`() {
        assertEquals(VECTOR_07_GROUPS, StandardSettingsSerializer.ALL_GROUPS)
    }

    @Test
    fun `serialized payload carries no excluded key at any depth`() {
        val payload = JsonParser.parseString(StandardSettingsSerializer.serialize(AppSettings())).asJsonObject

        collectKeys(payload).forEach { key ->
            assertFalse(key, StandardSettingsSerializer.isMandatoryExcluded(key))
        }
        assertEquals(1, payload.get("version").asInt)
        assertEquals(VECTOR_07_GROUPS, payload.getAsJsonObject("groups").keySet())
    }

    @Test
    fun `serialize writes only the selected groups`() {
        val selected = setOf(StandardSettingsSerializer.GROUP_APPEARANCE, StandardSettingsSerializer.GROUP_PLAYBACK)
        val payload = JsonParser.parseString(StandardSettingsSerializer.serialize(AppSettings(), selected))
            .asJsonObject

        assertEquals(selected, payload.getAsJsonObject("groups").keySet())
    }

    @Test
    fun `inspect tells a readable payload from a newer one and from a damaged one`() {
        val ok = StandardSettingsSerializer.Inspection.OK
        val unsupported = StandardSettingsSerializer.Inspection.UNSUPPORTED
        val malformed = StandardSettingsSerializer.Inspection.MALFORMED

        assertEquals(ok, StandardSettingsSerializer.inspect(StandardSettingsSerializer.serialize(AppSettings())))
        assertEquals(ok, StandardSettingsSerializer.inspect("""{"version":1,"groups":{}}"""))
        assertEquals(unsupported, StandardSettingsSerializer.inspect("""{"version":2,"groups":{}}"""))
        assertEquals(malformed, StandardSettingsSerializer.inspect("""{"version":1,"groups":[]}"""))
        assertEquals(malformed, StandardSettingsSerializer.inspect("""{"version":1}"""))
        assertEquals(malformed, StandardSettingsSerializer.inspect("""{"groups":{}}"""))
        assertEquals(malformed, StandardSettingsSerializer.inspect("""{"version":"x","groups":{}}"""))
        assertEquals(malformed, StandardSettingsSerializer.inspect("[]"))
        assertEquals(malformed, StandardSettingsSerializer.inspect("not json"))
    }

    @Test
    fun `the clear payload bound is 65536 bytes of UTF-8 inclusive`() {
        val bound = 65_536
        val prefix = """{"version":1,"groups":{"general":{"k":""""
        val suffix = """"}}}"""
        val filler = bound - prefix.length - suffix.length

        assertTrue(StandardSettingsSerializer.fitsClearBound(prefix + "a".repeat(filler) + suffix))
        assertFalse(StandardSettingsSerializer.fitsClearBound(prefix + "a".repeat(filler + 1) + suffix))
        assertFalse(StandardSettingsSerializer.fitsClearBound(prefix + "é".repeat(filler / 2 + 1) + suffix))
    }

    @Test
    fun `round trip restores every exchangeable value`() {
        val source = changedSettings()
        val payload = StandardSettingsSerializer.serialize(source)

        val applied = StandardSettingsSerializer.deserializeAndApply(AppSettings(), payload)

        assertEquals(source, applied)
    }

    @Test
    fun `apply leaves unselected groups untouched`() {
        val payload = StandardSettingsSerializer.serialize(changedSettings())
        val local = AppSettings()

        val applied = StandardSettingsSerializer.deserializeAndApply(
            local,
            payload,
            setOf(StandardSettingsSerializer.GROUP_APPEARANCE)
        )

        assertEquals(CHANGED_THEME, applied.colorTheme)
        assertEquals(local.language, applied.language)
        assertEquals(local.slideshowInterval, applied.slideshowInterval)
        assertEquals(local.enableCalculator, applied.enableCalculator)
        assertEquals(local.stopwatchVolumeKeysControl, applied.stopwatchVolumeKeysControl)
    }

    @Test
    fun `excluded keys in a server payload never reach local settings`() {
        val local = AppSettings()
        val hostile = """{"version":1,"groups":{"general":{"defaultUser":"intruder",""" +
            """"defaultPassword":"secret","lastUsedResourceId":99,"language":"$CHANGED_LANGUAGE"}}}"""

        val applied = StandardSettingsSerializer.deserializeAndApply(local, hostile)

        assertEquals(local.copy(language = CHANGED_LANGUAGE), applied)
    }

    @Test
    fun `malformed payload keeps local settings`() {
        val local = changedSettings()

        assertEquals(local, StandardSettingsSerializer.deserializeAndApply(local, "not json"))
        assertEquals(local, StandardSettingsSerializer.deserializeAndApply(local, """{"version":1}"""))
    }

    @Test
    fun `every numeric member clamps values below and above its allowed range`() {
        val local = AppSettings()
        val belowCases = listOf(BELOW_MIN_NEGATIVE, BELOW_MIN_ZERO)
        val aboveCases = listOf(ABOVE_MAX_ONE, ABOVE_MAX_LARGE)

        belowCases.forEach { raw ->
            val payload = """{"version":1,"groups":{"playback":{"slideshowIntervalSeconds":$raw}}}"""
            val applied = StandardSettingsSerializer.deserializeAndApply(local, payload)
            assertEquals(SharedSettingsKeyRegistry.SLIDESHOW_MIN_SEC, applied.slideshowInterval)
        }
        aboveCases.forEach { raw ->
            val payload = """{"version":1,"groups":{"playback":{"slideshowIntervalSeconds":$raw}}}"""
            val applied = StandardSettingsSerializer.deserializeAndApply(local, payload)
            assertEquals(SharedSettingsKeyRegistry.SLIDESHOW_MAX_SEC, applied.slideshowInterval)
        }

        val minSec = SharedSettingsKeyRegistry.SLIDESHOW_MIN_SEC
        val maxSec = SharedSettingsKeyRegistry.SLIDESHOW_MAX_SEC
        val atMin = """{"version":1,"groups":{"playback":{"slideshowIntervalSeconds":$minSec}}}"""
        val atMax = """{"version":1,"groups":{"playback":{"slideshowIntervalSeconds":$maxSec}}}"""
        assertEquals(minSec, StandardSettingsSerializer.deserializeAndApply(local, atMin).slideshowInterval)
        assertEquals(maxSec, StandardSettingsSerializer.deserializeAndApply(local, atMax).slideshowInterval)

        val serializedBelow = JsonParser.parseString(
            StandardSettingsSerializer.serialize(local.copy(slideshowInterval = BELOW_MIN_NEGATIVE))
        ).asJsonObject.getAsJsonObject("groups").getAsJsonObject("playback").get("slideshowIntervalSeconds").asInt
        val serializedAbove = JsonParser.parseString(
            StandardSettingsSerializer.serialize(local.copy(slideshowInterval = ABOVE_MAX_LARGE))
        ).asJsonObject.getAsJsonObject("groups").getAsJsonObject("playback").get("slideshowIntervalSeconds").asInt
        assertEquals(SharedSettingsKeyRegistry.SLIDESHOW_MIN_SEC, serializedBelow)
        assertEquals(SharedSettingsKeyRegistry.SLIDESHOW_MAX_SEC, serializedAbove)
    }

    private fun collectKeys(json: JsonObject): List<String> = json.entrySet().flatMap { (key, value) ->
        listOf(key) + if (value.isJsonObject) collectKeys(value.asJsonObject) else emptyList()
    }

    private fun changedSettings(): AppSettings {
        val defaults = AppSettings()
        return defaults.copy(
            language = CHANGED_LANGUAGE,
            isResourceGridMode = !defaults.isResourceGridMode,
            disableAnimations = !defaults.disableAnimations,
            colorTheme = CHANGED_THEME,
            slideshowInterval = CHANGED_INTERVAL,
            openVideoInFullscreen = !defaults.openVideoInFullscreen,
            stopwatchVolumeKeysControl = !defaults.stopwatchVolumeKeysControl,
        ).withPrograms {
            copy(
                showProgramsPanelInMainWindow = !defaults.showProgramsPanelInMainWindow,
                enableCalculator = !defaults.enableCalculator,
                mirrorEnabled = !defaults.mirrorEnabled,
            )
        }
    }

    private companion object {
        const val CHANGED_LANGUAGE = "uk"
        const val CHANGED_THEME = "DARK"
        const val CHANGED_INTERVAL = 42
        const val BELOW_MIN_NEGATIVE = -5
        const val BELOW_MIN_ZERO = 0
        const val ABOVE_MAX_ONE = 3601
        const val ABOVE_MAX_LARGE = 99_999

        val VECTOR_07_EXCLUSIONS = listOf(
            "device_key",
            "private_key",
            "auth_tokens",
            "passwords",
            "hardware_paths",
            "drive_letters",
            "port_bindings",
            "loopback_ip",
            "window_bounds",
            "window_state",
            "screen_dpi",
        )

        val VECTOR_07_GROUPS = setOf("general", "appearance", "playback", "shortcuts", "behavior")
    }
}
