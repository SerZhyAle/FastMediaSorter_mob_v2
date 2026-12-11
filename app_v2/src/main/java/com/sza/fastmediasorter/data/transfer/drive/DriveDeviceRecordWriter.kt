package com.sza.fastmediasorter.data.transfer.drive

import android.os.Build
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.data.cloud.GoogleDriveSftpRendezvousDataSource
import com.sza.fastmediasorter.data.remote.sftp.anywhere.DriveDeviceRecordComposer
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpDriveRendezvousPublisher
import com.sza.fastmediasorter.data.repository.settings.SftpRendezvousIdentityStore
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.transfer.DrivePollState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S5240: keeps this phone's own Drive device record written while the Drive channel runs, share or no
 * share (contract DEVICE-EXCHANGE 1.30 item HI): `online` while the poll loop polls, `offline` when the
 * loop stops, on the publisher's announce/TTL cadence - no faster polling is introduced for this.
 * The composer owns the key and the command capabilities; this writer owns only presence, so it never
 * fights the SFTP publisher over what the record declares, and a stopped loop leaves a record a Drive
 * controller can still read, just offline.
 */
@Singleton
class DriveDeviceRecordWriter @Inject constructor(
    private val store: GoogleDriveSftpRendezvousDataSource,
    private val composer: DriveDeviceRecordComposer,
    private val ids: SftpRendezvousIdentityStore,
) {

    /**
     * Follows [state] for the life of the poll coordinator: announcing `online` on the announce cadence
     * while the loop runs, one `offline` record when it stops. The coordinator's stop states carry no
     * contract offline reason (`offlineReason` keeps only item DC's tokens), so the record says offline plain.
     */
    suspend fun follow(state: StateFlow<DrivePollState>) {
        state.collectLatest { pollState ->
            when (pollState) {
                is DrivePollState.Polling, is DrivePollState.BackingOff, is DrivePollState.DailyLimit -> {
                    while (true) {
                        write(SftpRendezvousDevice.PRESENCE_ONLINE)
                        delay(SftpDriveRendezvousPublisher.ANNOUNCE_INTERVAL_MS)
                    }
                }
                DrivePollState.Off, DrivePollState.SignInRequired, DrivePollState.ConsentRequired ->
                    write(SftpRendezvousDevice.PRESENCE_OFFLINE)
            }
        }
    }

    private suspend fun write(presence: String): Boolean {
        val now = System.currentTimeMillis()
        // Roles stay with the writers that own them; this record says only that the device is up on the channel.
        val device = composer.compose(
            SftpRendezvousDevice(
                deviceId = ids.deviceId(),
                deviceName = Build.MODEL.orEmpty(),
                product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
                productVersion = BuildConfig.VERSION_NAME,
                platform = SftpRendezvousDevice.PLATFORM_ANDROID,
                roles = emptyList(),
                presence = presence,
                updatedAtMs = now,
                writtenAtMs = now,
                ttlSeconds = SftpDriveRendezvousPublisher.RECORD_TTL_SECONDS,
            )
        )
        return store.writeDevice(device)
            .onFailure { Timber.i("DriveDeviceRecordWriter: %s record skipped (%s)", presence, it.message) }
            .isSuccess
    }
}
