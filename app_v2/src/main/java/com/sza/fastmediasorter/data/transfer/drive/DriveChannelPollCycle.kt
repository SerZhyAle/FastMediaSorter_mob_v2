package com.sza.fastmediasorter.data.transfer.drive

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.DriveCircleCarrier
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePayloadKind
import com.sza.fastmediasorter.domain.model.transfer.CrossDeviceQueueSnapshot
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentitySource
import com.sza.fastmediasorter.domain.transfer.CrossDeviceTransferRepository
import com.sza.fastmediasorter.domain.transfer.OwnDriveDevices
import javax.inject.Inject

/**
 * S4231: one poll of the Drive queue - exactly one listing, then the work that listing asks for: answer
 * the requests addressed here, take the sealed commands addressed here, purge what expired on Drive's
 * clock, thin out superseded clipboard values (contract DEVICE-EXCHANGE items CQ, CR, CP and 1.30 HH).
 * The foreground loop and the background worker both run this unit, so the two can never poll differently.
 */
class DriveChannelPollCycle @Inject constructor(
    private val repository: CrossDeviceTransferRepository,
    private val responder: DriveChannelResponder,
    private val clipboard: DriveClipboardChannel,
    private val commands: DriveCommandIntake,
    private val circleCarrier: DriveCircleCarrier,
    private val driveDevices: OwnDriveDevices,
    private val identity: LocalDeviceIdentitySource,
) {

    suspend fun run(): Result<CrossDeviceQueueSnapshot> = repository.listQueue().onSuccess { snapshot ->
        val self = identity.current()
        if (circleCarrier.isAvailable) {
            val secretBoxes = snapshot.entries
                .filter { it.manifest.payloadKind == CrossDevicePayloadKind.CIRCLE_SECRET_BOX }
            if (secretBoxes.isNotEmpty()) {
                val directory = driveDevices.records()
                    .onFailure { it.rethrowIfCancellation() }
                    .getOrDefault(emptyList())
                circleCarrier.processSecretBoxes(self.deviceId, secretBoxes, snapshot.serverNowMs, directory)
                    .onFailure { it.rethrowIfCancellation() }
            }
        }
        snapshot.entries
            .filter { it.manifest.payloadKind == CrossDevicePayloadKind.REQUEST }
            .forEach { responder.handle(it, self, snapshot.serverNowMs) }
        snapshot.entries
            .filter { it.manifest.payloadKind == CrossDevicePayloadKind.COMMAND_REQUEST }
            .forEach { commands.handle(it, self, snapshot.serverNowMs) }
        repository.purgeExpired(snapshot).onFailure { it.rethrowIfCancellation() }
        clipboard.cleanup(snapshot)
    }
}
