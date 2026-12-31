package com.sza.fastmediasorter.ui.main.helpers

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceShareFormat
import com.sza.fastmediasorter.domain.usecase.ExportResourcesToFileUseCase
import com.sza.fastmediasorter.domain.usecase.companion.ExportCompanionConfigUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.OpenLinkedDeviceFilesUseCase
import com.sza.fastmediasorter.ui.main.MainEvent
import com.sza.fastmediasorter.ui.main.MainState
import com.sza.fastmediasorter.ui.main.ResourceTab
import timber.log.Timber
import java.io.File

/**
 * Stateless action helpers extracted from [com.sza.fastmediasorter.ui.main.MainViewModel] to keep
 * the ViewModel below detekt's `LargeClass` ceiling without duplicating repository/data imports.
 */
internal suspend fun exportSingleResourceEvent(
    context: Context,
    resource: MediaResource,
    exportUseCase: ExportResourcesToFileUseCase,
): MainEvent {
    val safeName = resource.name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "resource" }
    val file = File(context.cacheDir, "$safeName.${ResourceShareFormat.EXTENSION}")
    return when (val result = exportUseCase(listOf(resource.id), Uri.fromFile(file))) {
        is ExportResourcesToFileUseCase.ExportResult.Success ->
            if (result.exported > 0) {
                MainEvent.ShareResourceFile(file.absolutePath)
            } else {
                MainEvent.ShowResourceMessage(R.string.resource_share_export_failed)
            }
        is ExportResourcesToFileUseCase.ExportResult.Failure -> {
            Timber.e(result.error, "Per-resource export failed")
            MainEvent.ShowResourceMessage(R.string.resource_share_export_failed)
        }
    }
}

internal suspend fun exportCompanionConfigEvent(
    resource: MediaResource,
    includePassword: Boolean,
    exportUseCase: ExportCompanionConfigUseCase,
): MainEvent = exportUseCase(resource, includePassword).fold(
    onSuccess = { file -> MainEvent.ShareCompanionConfigFile(file.absolutePath) },
    onFailure = { e ->
        Timber.e(e, "SFTP config export failed")
        MainEvent.ShowResourceMessage(shareExportErrorRes(e, exportUseCase))
    },
)

internal suspend fun exportCompanionQrEvent(
    resource: MediaResource,
    includePassword: Boolean,
    exportUseCase: ExportCompanionConfigUseCase,
): MainEvent = exportUseCase.exportQrPayload(resource, includePassword).fold(
    onSuccess = { export ->
        MainEvent.ShowCompanionQr(export.payload, resource.name, export.passwordIncluded)
    },
    onFailure = { e ->
        Timber.e(e, "SFTP QR export failed")
        MainEvent.ShowResourceMessage(shareExportErrorRes(e, exportUseCase))
    },
)

// S4649: the unpinned-server refusal is actionable, so it names its own fix; every other export
// failure keeps the generic share message.
private fun shareExportErrorRes(e: Throwable, exportUseCase: ExportCompanionConfigUseCase): Int =
    if (exportUseCase.isUnpinnedHostKey(e)) {
        R.string.companion_share_unpinned_error
    } else {
        R.string.sftp_share_export_failed
    }

internal suspend fun applyLinkedDeviceFilesOutcome(
    context: Context,
    outcome: OpenLinkedDeviceFilesUseCase.Outcome,
    updateState: ((MainState) -> MainState) -> Unit,
    reloadResources: () -> Unit,
    sendEvent: (MainEvent) -> Unit,
) {
    when (outcome) {
        is OpenLinkedDeviceFilesUseCase.Outcome.OpenSingle -> {
            sendEvent(MainEvent.NavigateToBrowse(outcome.resourceId, skipAvailabilityCheck = true))
        }
        is OpenLinkedDeviceFilesUseCase.Outcome.OpenMultiple -> {
            updateState {
                it.copy(
                    activeResourceTab = ResourceTab.ALL,
                    filterByType = null,
                    filterByMediaType = null,
                    filterByName = null,
                    filterByResourceIds = outcome.resourceIds.toSet(),
                    filterByDeviceLabel = outcome.deviceName,
                )
            }
            reloadResources()
        }
        is OpenLinkedDeviceFilesUseCase.Outcome.Unavailable -> {
            val label = outcome.deviceName?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.add_resource_my_devices)
            updateState {
                it.copy(
                    activeResourceTab = ResourceTab.ALL,
                    filterByType = null,
                    filterByMediaType = null,
                    filterByName = null,
                    filterByResourceIds = emptySet(),
                    filterByDeviceLabel = label,
                )
            }
            reloadResources()
            sendEvent(
                MainEvent.ShowMessage(context.getString(R.string.my_devices_files_not_open_for_device, label)),
            )
        }
    }
}
