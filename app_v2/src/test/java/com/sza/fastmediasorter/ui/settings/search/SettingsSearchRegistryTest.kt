package com.sza.fastmediasorter.ui.settings.search

import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.ui.settings.SettingsSearchDestination
import com.sza.fastmediasorter.ui.settings.SettingsSearchIndex
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsSearchRegistryTest {

    @Test
    fun `suppresses duplicate btnSftpExchangeMyDevices entry`() {
        val registry = registryWith(
            entry(key = "btnSftpExchangeMyDevices", title = "My devices", keywords = listOf("my devices")),
            entry(key = "row_my_devices", title = "My devices", keywords = listOf("my devices"))
        )

        val results = registry.search("devices")

        assertEquals(listOf("row_my_devices"), results.map { it.key })
    }

    @Test
    fun `ranks title match ahead of earlier keyword-only match`() {
        val registry = registryWith(
            entry(
                key = "rowSftpServerEnabled",
                title = "Share folders from this phone",
                keywords = listOf("other devices on your network can open the folders")
            ),
            entry(
                key = "row_my_devices",
                title = "My devices",
                keywords = listOf("my devices")
            )
        )

        val results = registry.search("devices")

        assertEquals(listOf("row_my_devices", "rowSftpServerEnabled"), results.map { it.key })
    }

    @Test
    fun `orders exact title before prefix before substring before keyword match`() {
        val registry = registryWith(
            entry(key = "keyword", title = "Share folders", keywords = listOf("devices")),
            entry(key = "contains", title = "My devices", keywords = listOf("my devices")),
            entry(key = "prefix", title = "Devices list", keywords = listOf("devices list")),
            entry(key = "exact", title = "Devices", keywords = listOf("devices"))
        )

        val results = registry.search("devices")

        assertEquals(listOf("exact", "prefix", "contains", "keyword"), results.map { it.key })
    }

    private fun registryWith(vararg items: SettingsSearchIndex): SettingsSearchRegistry {
        val rawEntries = items.mapIndexed { index, item ->
            RawSettingsSearchEntry(
                viewId = index + 1,
                layoutResId = 1,
                kind = EntryKind.SELECTION_ROW
            ) to item
        }
        val source = mockk<SettingsSearchSource> {
            every { collect() } returns rawEntries.map { it.first }
        }
        val collector = mockk<SettingsSearchKeywordCollector> {
            every { displayLanguage() } returns "en"
            for ((raw, item) in rawEntries) {
                every { enrich(raw, "en") } returns item
            }
        }
        val availability = mockk<SettingsSearchAvailability> {
            every { isAvailable(any()) } returns true
        }
        val capabilityGate = mockk<SettingsSearchCapabilityGate> {
            every { isAvailable(any()) } returns true
        }
        val deviceFeatureGate = mockk<SettingsSearchDeviceFeatureGate> {
            every { isAvailable(any()) } returns true
        }
        return SettingsSearchRegistry(
            source = source,
            collector = collector,
            availability = availability,
            capabilityGate = capabilityGate,
            deviceFeatureGate = deviceFeatureGate,
            mediaCapabilities = mediaCaps()
        )
    }

    private fun entry(
        key: String,
        title: String,
        keywords: List<String>
    ) = SettingsSearchIndex(
        key = key,
        title = title,
        keywords = keywords,
        sectionId = "general",
        destination = SettingsSearchDestination.GENERAL,
        viewId = 1
    )

    private fun mediaCaps(): MediaCapabilities = MediaCapabilities(
        supportsVideo = true,
        supportsAudio = true,
        supportsImages = true,
        supportsDocuments = true,
        supportsEpub = true,
        supportsCloud = true,
        supportsLocalNetworkSources = true,
        supportsDefaultPlayer = true,
        supportsCast = true,
        supportsMicRecording = true,
        supportsVrPlayer = false,
        supportsWearCompanion = true
    )
}
