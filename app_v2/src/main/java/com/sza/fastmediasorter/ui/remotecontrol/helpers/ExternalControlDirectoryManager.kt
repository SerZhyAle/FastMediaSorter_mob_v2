package com.sza.fastmediasorter.ui.remotecontrol.helpers

import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.domain.exchange.AccountDirectoryShareManager
import com.sza.fastmediasorter.domain.exchange.SharedAccountDirectory
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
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

/**
 * An eligible controller in T3, scoped by [transport] (REMOTE-CONTROL 0.18 rule 9).
 */
internal data class RemoteControlController(
    val device: SftpRendezvousDevice,
    val transport: RemoteTransport = RemoteTransport.SERVER,
) {
    val key: RemoteControllerKey get() = RemoteControllerKey(device.deviceId, transport)
}

/** Whether this device has an account that C1 can speak of (WINDOW.md section 4 C1, "No account"). */
internal enum class ControllerAccount {
    IN_USE,
    NONE,

    /** No account, in a build that also has the Google Drive carrier. */
    NONE_WITH_CHANNEL,
}

internal data class ExternalControlDirectory(
    val devices: List<SftpRendezvousDevice> = emptyList(),
    val controllers: List<RemoteControlController> = devices.map {
        RemoteControlController(it, RemoteTransport.SERVER)
    },
    val checked: Boolean = false,
    val reachable: Boolean = false,
    val supported: Boolean = false,
    val complete: Boolean = false,
    val changedKeys: Set<String> = emptySet(),
    val signInAgain: String? = null,
    val targets: List<RemoteControlTarget> = emptyList(),
    val drive: DriveCarrierState = DriveCarrierState.ABSENT,
    val driveChecked: Boolean = true,
    val driveComplete: Boolean = false,
    val driveChangedKeys: Set<String> = emptySet(),
    val controllerAccount: ControllerAccount = ControllerAccount.IN_USE,
)

internal class ExternalControlDirectoryManager @Inject constructor(
    private val accounts: ManageExchangeAccountsUseCase,
    private val shared: AccountDirectoryShareManager,
    private val driveDevices: OwnDriveDevices,
    private val driveSender: DriveCommandSendManager,
    private val driveSettings: DriveChannelSettings,
    private val driveQueue: DriveQueueSnapshots,
    private val capabilities: CapabilityAvailability,
    private val googleIdentity: GoogleIdentityRepository,
) {
    /**
     * The target's view: server controllers, trusted Google Drive controllers (e2e-v1 + e2eKey),
     * and whether Google Drive carries commands to this device.
     */
    fun observe(): Flow<ExternalControlDirectory> =
        combine(serverDirectory(), driveCarrier(), driveControllers()) { server, drive, drivePart ->
            val mergedControllers = ExternalControlUiPolicy.sortControllers(
                server.controllers + drivePart.controllers,
            )
            server.copy(
                controllers = mergedControllers,
                drive = drive,
                driveChecked = drivePart.checked,
                driveComplete = drivePart.complete,
                driveChangedKeys = drivePart.changedKeys,
            )
        }

    private fun serverDirectory(): Flow<ExternalControlDirectory> =
        combine(accounts.entries, shared.directories) { held, parts ->
            if (parts.isEmpty()) {
                ExternalControlDirectory(
                    checked = true,
                    complete = held.none(DeviceExchangeAccountEntry::acceptsCommands),
                )
            } else {
                merge(parts.map { read(it) }, held.mapTo(HashSet(), DeviceExchangeAccountEntry::deviceId))
            }
        }

    // The poll ticks with every listing; only a change of the carrier itself may redraw the window.
    private fun driveCarrier(): Flow<DriveCarrierState> =
        combine(driveSettings.enabled, driveQueue.pollState) { enabled, poll ->
            ExternalControlConnectionPolicy.driveState(capabilities.isCloudAvailable(), enabled, poll)
        }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun driveControllers(): Flow<DriveControllersSnapshot> =
        combine(driveSettings.enabled, driveQueue.pollState, googleIdentity.state) { enabled, poll, identity ->
            when {
                !capabilities.isCloudAvailable() -> DriveControllerTrigger.OFF
                identity is PrimaryGoogleAccountState.Unbound ||
                    poll is DrivePollState.SignInRequired ||
                    poll is DrivePollState.ConsentRequired -> DriveControllerTrigger.SIGNED_OUT
                !enabled -> DriveControllerTrigger.OFF
                poll is DrivePollState.BackingOff -> DriveControllerTrigger.UNREACHABLE
                else -> DriveControllerTrigger.ACTIVE
            }
        }
            .distinctUntilChanged()
            .flatMapLatest { trigger ->
                when (trigger) {
                    DriveControllerTrigger.OFF ->
                        flowOf(DriveControllersSnapshot(checked = true, complete = false))
                    DriveControllerTrigger.SIGNED_OUT ->
                        flowOf(DriveControllersSnapshot(checked = true, complete = true))
                    DriveControllerTrigger.UNREACHABLE ->
                        flowOf(DriveControllersSnapshot(checked = true, complete = false))
                    DriveControllerTrigger.ACTIVE -> flow {
                        emit(DriveControllersSnapshot(checked = false, complete = false))
                        emit(readDriveControllers())
                    }
                }
            }

    private suspend fun readDriveControllers(): DriveControllersSnapshot {
        val records = driveDevices.records()
            .onFailure { Timber.d(it, "Drive device records not read; no Drive controller listed") }
            .getOrNull()
        return if (records == null) {
            DriveControllersSnapshot(checked = true, complete = false)
        } else {
            collectTrustedDriveControllers(records)
        }
    }

    private suspend fun collectTrustedDriveControllers(records: List<SftpRendezvousDevice>): DriveControllersSnapshot {
        val trusted = LinkedHashMap<String, RemoteControlController>()
        val changed = LinkedHashSet<String>()
        for (device in records) {
            if (!device.canReceiveSealed) continue
            val state = try {
                driveSender.sealState(device.deviceId, device.e2eKem)
            } catch (error: IOException) {
                Timber.w(error, "Drive controller keys unreadable; keeping Drive grants unchanged")
                return DriveControllersSnapshot(checked = true, complete = false)
            }
            when (state) {
                ExchangeSealState.TRUSTED ->
                    trusted.putIfAbsent(device.deviceId, RemoteControlController(device, RemoteTransport.VIA_GD))
                ExchangeSealState.KEY_CHANGED -> changed += device.deviceId
                ExchangeSealState.E2E_MISSING -> Unit
            }
        }
        return DriveControllersSnapshot(
            controllers = trusted.values.toList(),
            checked = true,
            complete = true,
            changedKeys = changed,
        )
    }

    /** The controller's view (C1): the server directory plus the devices only a Drive device record reaches. */
    fun observeTargets(): Flow<ExternalControlDirectory> =
        combine(observe(), accounts.entries, driveTargets(), driveSignedIn()) { server, held, drive, signedIn ->
            val ownIds = held.mapTo(HashSet(), DeviceExchangeAccountEntry::deviceId)
            withDrive(server, drive.filterNot { it.device.deviceId in ownIds })
                .copy(controllerAccount = controllerAccount(held, signedIn))
        }

    private fun driveSignedIn(): Flow<Boolean> =
        combine(driveQueue.pollState, googleIdentity.state) { poll, identity ->
            capabilities.isCloudAvailable() &&
                identity !is PrimaryGoogleAccountState.Unbound &&
                poll !is DrivePollState.SignInRequired &&
                poll !is DrivePollState.ConsentRequired
        }.distinctUntilChanged()

    private fun controllerAccount(
        held: List<DeviceExchangeAccountEntry>,
        driveSignedIn: Boolean,
    ): ControllerAccount {
        val inUse = held.any { it.accountKind != DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST }
        return when {
            inUse || driveSignedIn -> ControllerAccount.IN_USE
            capabilities.isCloudAvailable() -> ControllerAccount.NONE_WITH_CHANNEL
            else -> ControllerAccount.NONE
        }
    }

    // The Drive records are read once per subscription; an empty start keeps the server rows from waiting on Drive.
    private fun driveTargets(): Flow<List<RemoteControlTarget>> = flow {
        emit(emptyList())
        val records = driveDevices.records()
            .onFailure { Timber.d(it, "Drive device records not read; no Drive target listed") }
            .getOrNull().orEmpty()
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
            targets = ExternalControlUiPolicy.sortTargets(
                (server.targets + driveOnly).distinctBy { it.device.deviceId }
            ),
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
        val serverDevices = ExternalControlUiPolicy.sortDevices(
            reachable.flatMap(AccountDirectory::devices)
                .filterNot { it.deviceId in ownIds || it.deviceId in changed }
                .distinctBy(SftpRendezvousDevice::deviceId),
        )
        return ExternalControlDirectory(
            devices = serverDevices,
            controllers = serverDevices.map { RemoteControlController(it, RemoteTransport.SERVER) },
            checked = parts.none { it == null },
            reachable = reachable.isNotEmpty(),
            supported = true,
            complete = reachable.size == parts.size,
            changedKeys = changed,
            signInAgain = reachable.firstOrNull { it.needsSignIn }?.signInAgain,
            // A changed key stays listed here: the controller shows why that device cannot be asked (item GD).
            targets = ExternalControlUiPolicy.sortTargets(
                reachable.flatMap(AccountDirectory::targets)
                    .filterNot { it.device.deviceId in ownIds }
                    .distinctBy { it.device.deviceId }
            ),
        )
    }

    private data class DriveControllersSnapshot(
        val controllers: List<RemoteControlController> = emptyList(),
        val checked: Boolean = false,
        val complete: Boolean = false,
        val changedKeys: Set<String> = emptySet(),
    )

    private enum class DriveControllerTrigger {
        OFF,
        SIGNED_OUT,
        UNREACHABLE,
        ACTIVE,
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
