package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.core.exchange.offered.DeviceStorage
import com.sza.core.exchange.offered.MutationOrigin
import com.sza.core.exchange.offered.OfferedEntry
import com.sza.core.exchange.offered.OfferedMutation
import com.sza.core.exchange.offered.OfferedState
import com.sza.fastmediasorter.data.remote.sftp.server.OfferedStorageManager
import com.sza.fastmediasorter.data.remote.sftp.server.SftpServedRoots
import com.sza.fastmediasorter.data.remote.sftp.server.StoragePermissionRequirement
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** Domain projection of storage permission posture for P10a `offered-screen` (`ui/` never imports `data/`). */
enum class OfferedStoragePermissionRequirement {
    GRANTED,
    NEEDS_ALL_FILES_ACCESS,
    NEEDS_RUNTIME_STORAGE,
    SAF_ONLY,
}

/**
 * Local-only P10a use case mediating between `OfferedStoragesViewModel` and [OfferedStorageManager]
 * (`REMOTE-CONTROL` 0.29 rule 33 P10a/P11). Enforces [MutationOrigin.LOCAL] on every edit.
 */
class ManageOfferedStoragesUseCase @Inject constructor(
    private val offeredStorageManager: OfferedStorageManager,
) {
    val changes: StateFlow<Long> get() = offeredStorageManager.changes

    val state: OfferedState get() = offeredStorageManager.state

    val entries: List<OfferedEntry> get() = offeredStorageManager.entries

    val isEmpty: Boolean get() = offeredStorageManager.isEmpty

    fun offeredToAdd(): List<DeviceStorage> = offeredStorageManager.offeredToAdd()

    fun canAddAllStorages(): Boolean = offeredStorageManager.canAddAllStorages()

    fun hasPreLinkCustomShare(): Boolean = offeredStorageManager.hasPreLinkCustomShare()

    fun storagePermissionRequirement(): OfferedStoragePermissionRequirement =
        when (offeredStorageManager.storagePermissionRequirement()) {
            StoragePermissionRequirement.GRANTED -> OfferedStoragePermissionRequirement.GRANTED
            StoragePermissionRequirement.NEEDS_ALL_FILES_ACCESS ->
                OfferedStoragePermissionRequirement.NEEDS_ALL_FILES_ACCESS
            StoragePermissionRequirement.NEEDS_RUNTIME_STORAGE ->
                OfferedStoragePermissionRequirement.NEEDS_RUNTIME_STORAGE
            StoragePermissionRequirement.SAF_ONLY -> OfferedStoragePermissionRequirement.SAF_ONLY
        }

    fun add(path: String, name: String): OfferedMutation =
        offeredStorageManager.add(MutationOrigin.LOCAL, path, name, false)

    fun rename(id: String, name: String): OfferedMutation =
        offeredStorageManager.rename(MutationOrigin.LOCAL, id, name)

    fun setReadOnly(id: String, readOnly: Boolean): OfferedMutation =
        offeredStorageManager.setReadOnly(MutationOrigin.LOCAL, id, readOnly)

    fun remove(id: String): OfferedMutation =
        offeredStorageManager.remove(MutationOrigin.LOCAL, id)

    fun addAllStorages(): OfferedMutation =
        offeredStorageManager.addAllStorages(MutationOrigin.LOCAL)

    fun showAllStorages(): OfferedMutation =
        offeredStorageManager.showAllStorages(MutationOrigin.LOCAL)

    fun notifyStoragesChanged() {
        offeredStorageManager.notifyStoragesChanged()
    }

    fun fallbackFolderName(uri: String): String? = SftpServedRoots.fallbackFolderName(uri)
}
