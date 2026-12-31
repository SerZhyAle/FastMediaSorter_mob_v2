package com.sza.fastmediasorter.ui.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.MyDevicesDirectorySnapshot
import com.sza.fastmediasorter.domain.model.MyDevicesLoadState
import com.sza.fastmediasorter.domain.usecase.exchange.ManagePersonalDevicesUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MyDevicesPersonalStateRevokedTest {

    private val entry = DeviceExchangeAccountEntry(
        host = "exchange.example.test",
        port = 8443,
        login = "owner",
        deviceId = "self-device-id-0000001",
        pinnedCertificate = null,
        publicEndpoint = "exchange.example.test:8443",
        features = listOf(
            DeviceExchangeAccountEntry.FEATURE_SEALED,
            DeviceExchangeAccountEntry.FEATURE_CIRCLE,
            DeviceExchangeAccountEntry.FEATURE_COMMAND,
        ),
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )

    private val scopeBytes = CircleCrypto.serverScope("exchange.example.test:8443", "owner")

    @Test
    fun revokedEntryWithOldFeaturesDoesNotTriggerUpdateNoticeAlongsideLiveEntry() {
        val deadOld = entry.copy(
            login = "lab-main",
            deviceId = "dead-device-id-0000001",
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED),
            revoked = true,
        )
        val liveNew = entry.copy(
            login = "sza",
            deviceId = "live-device-id-0000002",
            features = listOf(
                DeviceExchangeAccountEntry.FEATURE_SEALED,
                DeviceExchangeAccountEntry.FEATURE_CIRCLE,
            ),
        )

        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(deadOld, liveNew),
            circleStatesByDeviceId = mapOf(
                deadOld.deviceId to CircleMembershipState.bootstrap(),
                liveNew.deviceId to CircleMembershipState.bootstrap(),
            ),
            directoriesByIdentity = mapOf(
                liveNew.identity to MyDevicesDirectorySnapshot(emptyList(), emptySet()),
            ),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertTrue(ui.isPersonalMode)
        assertFalse(ui.showServerUpdateNotice)
        assertTrue(ui.serverUpdateNames.isEmpty())
        assertFalse(ui.showDroppedOutNotice)
    }

    @Test
    fun revokedOnlyEntryDoesNotOfferUpgradeOrShowServerUpdateNotice() {
        val deadOnly = entry.copy(
            login = "lab-main",
            deviceId = "dead-device-id-0000001",
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED),
            revoked = true,
        )

        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(deadOnly),
            circleStatesByDeviceId = mapOf(deadOnly.deviceId to CircleMembershipState.strict()),
            directoriesByIdentity = emptyMap(),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertFalse(ui.showServerUpdateNotice)
        assertFalse(ui.showUpgradeOffer)
        assertEquals(MyDevicesLoadState.READY, ui.loadState)
    }

    private companion object {
        const val BASE_NOW_MS = 1_760_000_000_000L
    }
}
