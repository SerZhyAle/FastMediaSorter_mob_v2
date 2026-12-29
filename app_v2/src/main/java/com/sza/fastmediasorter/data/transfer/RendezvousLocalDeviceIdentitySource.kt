package com.sza.fastmediasorter.data.transfer

import com.sza.fastmediasorter.data.repository.settings.SftpRendezvousIdentityStore
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentity
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentitySource
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S4231 + FMSAND-6055: shares the same `deviceId` and stable `deviceName` as the Drive device record
 * (`SftpRendezvousIdentityStore`, DEVICE-EXCHANGE 1.44 section 68 item JA DN-6).
 */
@Singleton
class RendezvousLocalDeviceIdentitySource @Inject constructor(
    private val identityStore: SftpRendezvousIdentityStore,
) : LocalDeviceIdentitySource {

    override suspend fun current(): LocalDeviceIdentity =
        LocalDeviceIdentity(deviceId = identityStore.deviceId(), displayName = identityStore.deviceName())
}
