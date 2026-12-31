package com.sza.fastmediasorter.ui.exchange.helpers

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.remote.sftp.server.SftpServedRoots
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeListedResource
import com.sza.fastmediasorter.domain.model.LinkedComputerCardUi
import com.sza.fastmediasorter.domain.model.LinkedDeviceRowUi
import com.sza.fastmediasorter.domain.model.MyDevicesPersonalUiState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.ui.exchange.ExchangeDirectoryRow
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteDeviceWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class MyDevicesDeviceListFormattingTest {

    @Test
    fun `devicesDialogTitleArg uses login instead of host and port`() {
        val entry = sampleEntry(host = "192.168.1.10", port = 8443, login = "alice")

        val arg = MyDevicesDialogManager.devicesDialogTitleArg(entry)

        assertEquals("alice", arg)
        assertFalse(arg.contains("192.168.1.10"))
        assertFalse(arg.contains("8443"))
    }

    @Test
    fun `devicesDialogTitleArg falls back to host without port when login is blank`() {
        val entry = sampleEntry(host = "exchange.example", port = 8443, login = "   ")

        val arg = MyDevicesDialogManager.devicesDialogTitleArg(entry)

        assertEquals("exchange.example", arg)
        assertFalse(arg.contains(":8443"))
    }

    @Test
    fun `programNameRes maps all known wire product ids and falls back on unknown`() {
        val expected = mapOf(
            "fms-android" to R.string.external_control_program_fms_android,
            "fms-wear" to R.string.external_control_program_fms_wear,
            "fms-windows" to R.string.external_control_program_fms_windows,
            "fms-web" to R.string.external_control_program_fms_web,
            "streamsplayer-android" to R.string.external_control_program_streamsplayer_android,
            "streamsplayer-wear" to R.string.external_control_program_streamsplayer_wear,
            "streamsplayer-windows" to R.string.external_control_program_streamsplayer_windows,
            "cyrflip-windows" to R.string.external_control_program_cyrflip_windows,
            "filedo-windows" to R.string.external_control_program_filedo_windows,
            "unknown-client" to R.string.external_control_program_other,
            "" to R.string.external_control_program_other,
        )

        expected.forEach { (product, resId) ->
            assertEquals(product, resId, RemoteDeviceWords.programNameRes(product))
        }
    }

    @Test
    fun `offlineSeenMs uses lastSeenMs and never falls back to updatedAtMs`() {
        val seenAt = LAST_SEEN_SAMPLE_MS
        val updatedOnly = offlineDevice(lastSeenMs = null, updatedAtMs = UPDATED_AT_SAMPLE_MS)
        val withLastSeen = offlineDevice(lastSeenMs = seenAt, updatedAtMs = UPDATED_AT_SAMPLE_MS)

        assertNull(RemoteDeviceWords.offlineSeenMs(updatedOnly))
        assertEquals(seenAt, RemoteDeviceWords.offlineSeenMs(withLastSeen))
    }

    @Test
    fun `entryLabel joins login and server address and falls back when login is blank`() {
        val withLogin = sampleEntry(host = "192.168.1.10", port = 8443, login = "lab-main")
        val blankLogin = sampleEntry(host = "192.168.1.10", port = 8443, login = "   ")

        assertEquals("lab-main - 192.168.1.10:8443", ExchangeServerCardAdapter.entryLabel(withLogin))
        assertEquals("192.168.1.10:8443", ExchangeServerCardAdapter.entryLabel(blankLogin))
    }

    @Test
    fun `fallbackFolderName extracts shared folder name from SAF tree URI`() {
        val nested = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2Flab-family"
        val topLevel = "content://com.android.externalstorage.documents/tree/primary%3Alab-family"

        assertEquals("lab-family", SftpServedRoots.fallbackFolderName(nested))
        assertEquals("lab-family", SftpServedRoots.fallbackFolderName(topLevel))
    }

    @Test
    fun `resourceText reports offline before no access for offline server records`() {
        val record = SftpRendezvousResource(
            resourceId = "r1",
            deviceId = "dev-1",
            kind = SftpRendezvousResource.KIND_SFTP_SHARE,
            name = "lab-family",
            descriptor = null,
            updatedAtMs = 0L,
            writtenAtMs = 0L,
            ttlSeconds = 0L,
        )
        val offlineRow = ExchangeDirectoryRow.Resource(
            item = ExchangeListedResource("srv", record, online = false),
            attached = false,
            checked = false,
        )
        val onlineNoAccessRow = ExchangeDirectoryRow.Resource(
            item = ExchangeListedResource("srv", record, online = true),
            attached = false,
            checked = false,
        )

        assertEquals(R.string.exchange_directory_resource_offline, ExchangeDirectoryAdapter.resourceText(offlineRow))
        assertEquals(
            R.string.exchange_directory_resource_no_access,
            ExchangeDirectoryAdapter.resourceText(onlineNoAccessRow),
        )
    }

    @Test
    fun `offlinePresenceStringRes uses last_seen without command-v1 and offline_since with it`() {
        val controllerOnly = offlineDevice(
            lastSeenMs = LAST_SEEN_SAMPLE_MS,
            updatedAtMs = UPDATED_AT_SAMPLE_MS,
        )
        val targetCapable = controllerOnly.copy(
            capabilities = listOf(SftpRendezvousDevice.CAPABILITY_COMMAND_V1),
        )

        assertEquals(
            R.string.external_control_last_seen,
            RemoteDeviceWords.offlinePresenceStringRes(controllerOnly),
        )
        assertEquals(
            R.string.external_control_offline_since,
            RemoteDeviceWords.offlinePresenceStringRes(targetCapable),
        )
    }

    @Test
    fun `linkedDeviceAdapter buildItems splits active computers from old records`() {
        val activeCard = sampleComputerCard(index = 1, name = "W25", isOld = false)
        val oldCard = sampleComputerCard(index = 2, name = "STAGING", isOld = true)
        val legacyRow = sampleLinkedRow(index = 3, deviceId = "legacy-1", name = "Old Tablet")
        val state = MyDevicesPersonalUiState(
            linkedComputers = listOf(activeCard),
            oldComputerRecords = listOf(oldCard),
            legacyDevices = listOf(legacyRow),
        )

        val activeItems = LinkedDeviceAdapter.buildItems(state, LinkedDeviceAdapter.Section.ACTIVE)
        assertEquals(
            listOf(LinkedDeviceAdapter.ListItem.Computer(activeCard, expanded = false)),
            activeItems,
        )

        val collapsedOld = LinkedDeviceAdapter.buildItems(
            state = state,
            section = LinkedDeviceAdapter.Section.OLD_RECORDS,
            oldRecordsExpanded = false,
        )
        assertEquals(
            listOf(LinkedDeviceAdapter.ListItem.OldRecordsHeader(count = 2, expanded = false)),
            collapsedOld,
        )

        val expandedOld = LinkedDeviceAdapter.buildItems(
            state = state,
            section = LinkedDeviceAdapter.Section.OLD_RECORDS,
            oldRecordsExpanded = true,
        )
        assertEquals(
            listOf(
                LinkedDeviceAdapter.ListItem.OldRecordsHeader(count = 2, expanded = true),
                LinkedDeviceAdapter.ListItem.Computer(oldCard, expanded = false),
                LinkedDeviceAdapter.ListItem.Legacy(legacyRow),
            ),
            expandedOld,
        )
    }

    @Test
    fun `computerNoticeRes shows files not open when no storage program and prioritizes key changed`() {
        val noShareCard = sampleComputerCard(index = 1, name = "Galaxy S21+", isOld = false)
        val keyChangedCard = noShareCard.copy(hasKeyChanged = true)
        val sharingCard = noShareCard.copy(
            primaryStorageProgram = sampleLinkedRow(index = 1, deviceId = "dev-share", name = "SZAMEDIA")
                .copy(offersStorage = true),
        )

        assertEquals(
            R.string.my_devices_files_not_open,
            LinkedDeviceAdapter.computerNoticeRes(noShareCard),
        )
        assertEquals(
            R.string.my_devices_key_changed,
            LinkedDeviceAdapter.computerNoticeRes(keyChangedCard),
        )
        assertNull(LinkedDeviceAdapter.computerNoticeRes(sharingCard))
    }

    private fun sampleLinkedRow(index: Int, deviceId: String, name: String) = LinkedDeviceRowUi(
        oneBasedIndex = index,
        entryIdentity = "srv",
        deviceId = deviceId,
        deviceName = name,
        product = "fms-windows",
        platform = "windows",
        isOnline = false,
        lastSeenMs = LAST_SEEN_SAMPLE_MS,
        supportsCommandV1 = false,
        supportsCircleV1 = false,
        offersStorage = false,
        keyChanged = false,
        needsProgramUpdate = true,
    )

    private fun sampleComputerCard(index: Int, name: String, isOld: Boolean) = LinkedComputerCardUi(
        oneBasedIndex = index,
        entryIdentity = "srv",
        computerName = name,
        isOnline = !isOld,
        lastSeenMs = LAST_SEEN_SAMPLE_MS,
        driveCount = 0,
        primaryStorageProgram = null,
        primaryControlProgram = null,
        hasKeyChanged = false,
        isOldRecord = isOld,
        programs = emptyList(),
    )

    private fun offlineDevice(lastSeenMs: Long?, updatedAtMs: Long) = SftpRendezvousDevice(
        deviceId = "dev-offline",
        deviceName = "Offline PC",
        product = "fms-windows",
        productVersion = "1.0.0",
        platform = "windows",
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_OFFLINE,
        updatedAtMs = updatedAtMs,
        writtenAtMs = 0L,
        ttlSeconds = 0L,
        lastSeenMs = lastSeenMs,
    )

    private fun sampleEntry(host: String, port: Int, login: String) = DeviceExchangeAccountEntry(
        host = host,
        port = port,
        login = login,
        deviceId = "dev-1",
        pinnedCertificate = null,
    )

    private companion object {
        const val LAST_SEEN_SAMPLE_MS = 1_700_000_000_000L
        const val UPDATED_AT_SAMPLE_MS = 1_700_000_123_000L
    }
}
