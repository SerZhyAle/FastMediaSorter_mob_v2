package com.sza.fastmediasorter.ui.remotecontrol

import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.domain.exchange.AccountDirectoryShareManager
import com.sza.fastmediasorter.domain.exchange.SharedAccountDirectory
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
import com.sza.fastmediasorter.domain.identity.PrimaryGoogleAccount
import com.sza.fastmediasorter.domain.identity.PrimaryGoogleAccountState
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.controller.DriveCommandSendManager
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.domain.transfer.DriveChannelSettings
import com.sza.fastmediasorter.domain.transfer.DrivePollState
import com.sza.fastmediasorter.domain.transfer.DriveQueueSnapshots
import com.sza.fastmediasorter.domain.transfer.OwnDriveDevices
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import com.sza.fastmediasorter.testing.createSftpRendezvousDevice
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlDirectoryManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ExternalControlDirectoryManagerTest {

    private val boundAccount = PrimaryGoogleAccount(
        email = "user@example.com",
        displayName = "User",
        photoUrl = null,
        grantedScopes = emptySet(),
        boundAt = Instant.EPOCH,
    )

    @Test
    fun `observe lists Drive e2e-v1 controllers separately from server and isolates key-changed`() = runTest {
        val sharedId = "shared-dev"
        val driveOnlyId = "drive-only"
        val keyChangedId = "changed-drive"
        val sharedServerDev = device(sharedId, "Home PC", "fms-windows", "kem-server", online = true)
        val manager = buildManager(
            sharedId = sharedId,
            sharedServerDev = sharedServerDev,
            driveRecords = listOf(
                sharedServerDev.copy(e2eKem = "kem-drive"),
                device(driveOnlyId, "Tablet", "fms-android", "kem-tablet"),
                device(keyChangedId, "Old PC", "fms-windows", "kem-rotated"),
                device("no-key-drive", "No Key", "fms-windows", null, caps = emptyList()),
            ),
            sealStates = mapOf(
                (sharedId to "kem-drive") to ExchangeSealState.TRUSTED,
                (driveOnlyId to "kem-tablet") to ExchangeSealState.TRUSTED,
                (keyChangedId to "kem-rotated") to ExchangeSealState.KEY_CHANGED,
            ),
        )

        val snapshot = manager.observe().first { it.checked && it.driveChecked }

        assertEquals(
            listOf(
                RemoteControllerKey(sharedId, RemoteTransport.SERVER),
                RemoteControllerKey(sharedId, RemoteTransport.VIA_GD),
                RemoteControllerKey(driveOnlyId, RemoteTransport.VIA_GD),
            ),
            snapshot.controllers.map { it.key },
        )
        assertTrue(snapshot.driveComplete)
        assertEquals(setOf(keyChangedId), snapshot.driveChangedKeys)
        assertFalse(snapshot.changedKeys.contains(keyChangedId))
    }

    private fun device(
        id: String,
        name: String,
        product: String,
        kem: String?,
        online: Boolean = false,
        caps: List<String> = listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1),
    ) = createSftpRendezvousDevice(
        deviceId = id,
        deviceName = name,
        product = product,
        online = online,
        e2eKem = kem,
        capabilities = caps,
    )

    private fun buildManager(
        sharedId: String,
        sharedServerDev: SftpRendezvousDevice,
        driveRecords: List<SftpRendezvousDevice>,
        sealStates: Map<Pair<String, String>, ExchangeSealState>,
    ): ExternalControlDirectoryManager {
        // A member account on a server that carries sealed commands: acceptsCommands and mayProduce are derived.
        val entry = DeviceExchangeAccountEntry(
            host = "ex.example",
            port = 2222,
            login = "user",
            deviceId = "self-dev",
            pinnedCertificate = null,
            features = listOf(
                DeviceExchangeAccountEntry.FEATURE_COMMAND,
                DeviceExchangeAccountEntry.FEATURE_SEALED,
            ),
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
        val accounts = mockk<ManageExchangeAccountsUseCase> {
            every { entries } returns flowOf(listOf(entry))
            coEvery { sealStates(entry, any()) } returns mapOf(sharedId to ExchangeSealState.TRUSTED)
            every { signInAgainString(entry) } returns null
        }
        val shared = mockk<AccountDirectoryShareManager> {
            every { directories } returns MutableSharedFlow<List<SharedAccountDirectory>>(replay = 1).apply {
                tryEmit(listOf(SharedAccountDirectory.Listed(entry, listOf(sharedServerDev))))
            }
        }
        val driveDevices = mockk<OwnDriveDevices> {
            coEvery { records() } returns Result.success(driveRecords)
        }
        val driveSender = mockk<DriveCommandSendManager> {
            sealStates.forEach { (pair, state) ->
                coEvery { sealState(pair.first, pair.second) } returns state
            }
        }
        return ExternalControlDirectoryManager(
            accounts = accounts,
            shared = shared,
            driveDevices = driveDevices,
            driveSender = driveSender,
            driveSettings = mockk { every { enabled } returns flowOf(true) },
            driveQueue = mockk { every { pollState } returns MutableStateFlow(DrivePollState.Polling(60_000L)) },
            capabilities = mockk { every { isCloudAvailable() } returns true },
            googleIdentity = mockk {
                every { state } returns MutableStateFlow(PrimaryGoogleAccountState.Bound(boundAccount))
            },
        )
    }

    @Test
    fun `observe marks driveComplete when Google identity is Unbound`() = runTest {
        val accounts = mockk<ManageExchangeAccountsUseCase> {
            every { entries } returns flowOf(emptyList())
        }
        val shared = mockk<AccountDirectoryShareManager> {
            every { directories } returns MutableSharedFlow<List<SharedAccountDirectory>>(replay = 1).apply {
                tryEmit(emptyList())
            }
        }
        val driveDevices = mockk<OwnDriveDevices>()
        val driveSender = mockk<DriveCommandSendManager>()
        val driveSettings = mockk<DriveChannelSettings> {
            every { enabled } returns flowOf(true)
        }
        val driveQueue = mockk<DriveQueueSnapshots> {
            every { pollState } returns MutableStateFlow(DrivePollState.SignInRequired)
        }
        val capabilities = mockk<CapabilityAvailability> {
            every { isCloudAvailable() } returns true
        }
        val googleIdentity = mockk<GoogleIdentityRepository> {
            every { state } returns MutableStateFlow(PrimaryGoogleAccountState.Unbound)
        }

        val manager = ExternalControlDirectoryManager(
            accounts = accounts,
            shared = shared,
            driveDevices = driveDevices,
            driveSender = driveSender,
            driveSettings = driveSettings,
            driveQueue = driveQueue,
            capabilities = capabilities,
            googleIdentity = googleIdentity,
        )

        val snapshot = manager.observe().first { it.checked && it.driveChecked }

        assertTrue(snapshot.controllers.isEmpty())
        assertTrue(snapshot.complete)
        assertTrue(snapshot.driveComplete)
    }
}
