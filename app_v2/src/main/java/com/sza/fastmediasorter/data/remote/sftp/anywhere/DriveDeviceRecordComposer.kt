package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S5240: the single place an own Drive device record is completed (contract DEVICE-EXCHANGE 1.30
 * item HI). Every writer keeps the presence and roles it owns; the composer adds the two members the
 * command carrier depends on - `e2eKem` from the device key store, the same key the server enrollment
 * publishes, and `capabilities` with `e2e-v1` beside the key and `command-v1` only when both stand,
 * mirroring the server-side rule so a keyless device is never asked for a command. The policy is
 * `listed`: declared at every write, exactly as the server half declares it at every enrollment.
 */
@Singleton
class DriveDeviceRecordComposer @Inject constructor(
    private val keyStore: DeviceExchangeE2eKeyStore,
) {

    /** Merges the key and the command capabilities into [record]; a device without a key gains neither. */
    suspend fun compose(record: SftpRendezvousDevice): SftpRendezvousDevice {
        val key = keyStore.keyFor(record.deviceId) ?: return record
        val withCommand = record.capabilities + SftpRendezvousDevice.CAPABILITY_E2E_V1 +
            SftpRendezvousDevice.CAPABILITY_COMMAND_V1
        return record.copy(capabilities = withCommand.distinct(), e2eKem = key.kem)
    }
}
