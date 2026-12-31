package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S5240: the single place an own Drive device record is completed (contract DEVICE-EXCHANGE 1.30
 * item HI, 1.43 item IX / P23). Every writer keeps the presence and roles it owns; the composer adds
 * `e2eKem` from the device key store, `e2e-v1`, `command-v1`, and `circle-v1` capabilities, and
 * when in `CircleMode.PERSONAL` a `circle` tag computed strictly with `scopeBytes = "drive"`.
 * Clear `access` opt-in (item X) stays outside this class and is never touched here.
 */
@Singleton
class DriveDeviceRecordComposer internal constructor(
    private val keyStore: DeviceExchangeE2eKeyStore,
    private val circleStore: DeviceExchangeCircleStore?,
    private val includeCircleCapability: Boolean,
) {

    @Inject
    constructor(
        keyStore: DeviceExchangeE2eKeyStore,
        circleStore: DeviceExchangeCircleStore,
    ) : this(keyStore, circleStore, includeCircleCapability = true)

    internal constructor(keyStore: DeviceExchangeE2eKeyStore) : this(
        keyStore = keyStore,
        circleStore = null,
        includeCircleCapability = false,
    )

    /** Merges the key, command/circle capabilities, and optional Drive `circle` tag into [record]. */
    suspend fun compose(record: SftpRendezvousDevice): SftpRendezvousDevice {
        val key = keyStore.keyFor(record.deviceId) ?: return record
        val baseCapabilities = record.capabilities +
            SftpRendezvousDevice.CAPABILITY_E2E_V1 +
            SftpRendezvousDevice.CAPABILITY_COMMAND_V1
        val withCapabilities = if (includeCircleCapability) {
            baseCapabilities + SftpRendezvousDevice.CAPABILITY_CIRCLE_V1
        } else {
            baseCapabilities
        }
        val circleState = circleStore?.state(record.deviceId)
        val circleRecord = circleState?.identity
            ?.takeIf { circleState.mode == CircleMode.PERSONAL }
            ?.let { identity ->
                CircleCrypto.record(
                    identity = identity,
                    scope = CircleCrypto.driveScope(),
                    deviceId = record.deviceId,
                    kem = key.publicKey,
                )
            }
        return record.copy(
            capabilities = withCapabilities.distinct(),
            e2eKem = key.kem,
            circle = circleRecord,
        )
    }
}
