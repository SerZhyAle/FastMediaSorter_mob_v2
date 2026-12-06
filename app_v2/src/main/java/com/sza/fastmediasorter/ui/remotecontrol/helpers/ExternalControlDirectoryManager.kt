package com.sza.fastmediasorter.ui.remotecontrol.helpers

import com.sza.fastmediasorter.domain.exchange.AccountDirectoryShareManager
import com.sza.fastmediasorter.domain.exchange.SharedAccountDirectory
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.controller.DriveCommandSendManager
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.domain.transfer.OwnDriveDevices
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

/**
 * A device that accepts commands, reached over [transport]; asked only while its key is trusted. [entryIdentity] is
 * the exchange account entry that sees it, null for a device reached only through its Drive device record.
 */
internal data class RemoteControlTarget(
    val entryIdentity: String?,
    val device: SftpRendezvousDevice,
    val sealState: ExchangeSealState,
    val transport: RemoteTransport = RemoteTransport.SERVER,
)

internal data class ExternalControlDirectory(
    val devices: List<SftpRendezvousDevice> = emptyList(),
    val checked: Boolean = false,
    val reachable: Boolean = false,
    val supported: Boolean = false,
    val complete: Boolean = false,
    val changedKeys: Set<String> = emptySet(),
    val signInAgain: String? = null,
    val targets: List<RemoteControlTarget> = emptyList(),
)

internal class ExternalControlDirectoryManager @Inject constructor(
    private val accounts: ManageExchangeAccountsUseCase,
    private val shared: AccountDirectoryShareManager,
    private val driveDevices: OwnDriveDevices,
    private val driveSender: DriveCommandSendManager,
) {
    fun observe(): Flow<ExternalControlDirectory> = combine(accounts.entries, shared.directories) { held, parts ->
        if (parts.isEmpty()) {
            ExternalControlDirectory(checked = true)
        } else {
            merge(parts.map { read(it) }, held.mapTo(HashSet(), DeviceExchangeAccountEntry::deviceId))
        }
    }

    /** The controller's view (C1): the server directory plus the devices only a Drive device record reaches. */
    fun observeTargets(): Flow<ExternalControlDirectory> =
        combine(observe(), accounts.entries, driveTargets()) { server, held, drive ->
            val ownIds = held.mapTo(HashSet(), DeviceExchangeAccountEntry::deviceId)
            withDrive(server, drive.filterNot { it.device.deviceId in ownIds })
        }

    // The Drive records are read once per subscription; an empty start keeps the server rows from waiting on Drive.
    private fun driveTargets(): Flow<List<RemoteControlTarget>> = flow {
        emit(emptyList())
        val records = driveDevices.records()
            .onFailure { Timber.d(it, "Drive device records not read; no Drive target listed") }
            .getOrNull().orEmpty()
        Timber.d("S5240: Drive device records read for the C1 targets")
        emit(
            records.filter { COMMAND_V1 in it.capabilities }.map { device ->
                RemoteControlTarget(
                    entryIdentity = null,
                    device = device,
                    sealState = driveSender.sealState(device.deviceId, device.e2eKem),
                    transport = RemoteTransport.VIA_GD,
                )
            }
        )
    }.catch { error ->
        // The pinned keys live in settings storage; an unreadable store lists no Drive target instead of
        // ending the whole window state, and the server rows stay.
        if (error !is IOException) throw error
        Timber.w(error, "Drive command keys unreadable; no Drive target listed")
        emit(emptyList())
    }

    // Rule 25: a device both carriers reach is asked over the server, the faster one, and is listed once.
    private fun withDrive(
        server: ExternalControlDirectory,
        drive: List<RemoteControlTarget>,
    ): ExternalControlDirectory {
        val serverIds = server.targets.mapTo(HashSet()) { it.device.deviceId }
        val driveOnly = drive.filterNot { it.device.deviceId in serverIds }
        if (driveOnly.isEmpty()) return server
        return server.copy(
            targets = (server.targets + driveOnly)
                .distinctBy { it.device.deviceId }
                .sortedBy { it.device.deviceName.lowercase() },
        )
    }

    private suspend fun read(part: SharedAccountDirectory): AccountDirectory? = when (part) {
        is SharedAccountDirectory.Checking -> null
        is SharedAccountDirectory.Unreachable -> AccountDirectory.UNREACHABLE
        is SharedAccountDirectory.Listed -> listed(part.entry, part.devices)
    }

    private suspend fun listed(
        entry: DeviceExchangeAccountEntry,
        devices: List<SftpRendezvousDevice>,
    ): AccountDirectory {
        val sealStates = accounts.sealStates(entry, devices)
        val self = devices.firstOrNull { it.deviceId == entry.deviceId }
        val needsSignIn = self != null && (COMMAND_V1 !in self.capabilities || !self.canReceiveSealed)
        return AccountDirectory(
            devices = devices.filter { it.canReceiveSealed && sealStates[it.deviceId] == ExchangeSealState.TRUSTED },
            targets = devices.filter { COMMAND_V1 in it.capabilities }.map { device ->
                val state = sealStates[device.deviceId] ?: ExchangeSealState.E2E_MISSING
                RemoteControlTarget(entry.identity, device, state)
            },
            changedKeys = sealStates.filterValues { it == ExchangeSealState.KEY_CHANGED }.keys,
            needsSignIn = needsSignIn,
            signInAgain = accounts.signInAgainString(entry).takeIf { needsSignIn },
        )
    }

    private fun merge(parts: List<AccountDirectory?>, ownIds: Set<String>): ExternalControlDirectory {
        val reachable = parts.filterNotNull().filter { it !== AccountDirectory.UNREACHABLE }
        val changed = reachable.flatMap(AccountDirectory::changedKeys).toSet()
        return ExternalControlDirectory(
            devices = reachable.flatMap(AccountDirectory::devices)
                .filterNot { it.deviceId in ownIds || it.deviceId in changed }
                .distinctBy(SftpRendezvousDevice::deviceId)
                .sortedBy { it.deviceName.lowercase() },
            checked = parts.none { it == null },
            reachable = reachable.isNotEmpty(),
            supported = true,
            complete = reachable.size == parts.size,
            changedKeys = changed,
            signInAgain = reachable.firstOrNull { it.needsSignIn }?.signInAgain,
            // A changed key stays listed here: the controller shows why that device cannot be asked (item GD).
            targets = reachable.flatMap(AccountDirectory::targets)
                .filterNot { it.device.deviceId in ownIds }
                .distinctBy { it.device.deviceId }
                .sortedBy { it.device.deviceName.lowercase() },
        )
    }

    private data class AccountDirectory(
        val devices: List<SftpRendezvousDevice>,
        val targets: List<RemoteControlTarget>,
        val changedKeys: Set<String>,
        val needsSignIn: Boolean,
        val signInAgain: String?,
    ) {
        companion object {
            val UNREACHABLE = AccountDirectory(emptyList(), emptyList(), emptySet(), false, null)
        }
    }

    private companion object {
        const val COMMAND_V1 = SftpRendezvousDevice.CAPABILITY_COMMAND_V1
    }
}
