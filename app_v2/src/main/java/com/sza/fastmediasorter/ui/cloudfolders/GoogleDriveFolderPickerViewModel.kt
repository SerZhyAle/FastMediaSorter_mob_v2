package com.sza.fastmediasorter.ui.cloudfolders

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.model.DriveFolder
import com.sza.fastmediasorter.domain.model.DriveFoldersResult
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.AddResourceUseCase
import com.sza.fastmediasorter.domain.usecase.ManageDriveFoldersUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

const val DRIVE_ROOT_ID = "root"

data class GoogleDriveFolderPickerState(
    val folders: List<CloudFolderItem> = emptyList(),
    val selectedFolders: Set<String> = emptySet(), // IDs of selected folders
    val isLoading: Boolean = false,
    // The root carries no name here: the Activity titles it in the UI language.
    val currentPath: List<PathItem> = listOf(PathItem(DRIVE_ROOT_ID, "")),
    val isOffline: Boolean = false,
    val canGoBack: Boolean = false,
    val addAsDestination: Boolean = false, // Flag to mark resources as destinations
    val scanSubdirectories: Boolean = true // Flag to scan subdirectories
) {
    val selectedCount: Int get() = selectedFolders.size
    val hasSelection: Boolean get() = selectedFolders.isNotEmpty()
}

data class PathItem(
    val id: String,
    val name: String
)

sealed class GoogleDriveFolderPickerEvent {
    data class ShowError(val message: String) : GoogleDriveFolderPickerEvent()
    data class FolderSelected(val createdResourceIds: List<Long> = emptyList()) : GoogleDriveFolderPickerEvent()
    data class RequiresReAuth(val intent: android.content.Intent) : GoogleDriveFolderPickerEvent()
}

@HiltViewModel
class GoogleDriveFolderPickerViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val manageDriveFoldersUseCase: ManageDriveFoldersUseCase,
    driveScopePolicy: GoogleDriveScopePolicy,
    private val resourceRepository: ResourceRepository,
    private val addResourceUseCase: AddResourceUseCase,
    private val settingsRepository: com.sza.fastmediasorter.domain.repository.SettingsRepository,
    private val savedStateHandle: SavedStateHandle
) : ViewModel() {

    /** Account email passed from AddResourceActivity - stored as credentialsId in the resource */
    private val accountEmail: String? = savedStateHandle["extra_account_email"]

    /** True when this build sees only what the app itself created in Drive, so a folder has to be made here first. */
    val appFoldersOnly: Boolean = !driveScopePolicy.supportsArbitraryFolderBrowse

    private val _state = MutableStateFlow(GoogleDriveFolderPickerState())
    val state: StateFlow<GoogleDriveFolderPickerState> = _state.asStateFlow()

    private val _events = Channel<GoogleDriveFolderPickerEvent>()
    val events = _events.receiveAsFlow()

    private var loadJob: Job? = null
    private var createJob: Job? = null

    fun loadFolders() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            runFolderRequest("Error loading folders") {
                val currentFolderId = _state.value.openFolderId()
                when (val result = manageDriveFoldersUseCase.list(accountEmail, currentFolderId)) {
                    is DriveFoldersResult.Success -> showFolders(currentFolderId, result.value)
                    DriveFoldersResult.SignInRequired -> reportFailure(authFailedMessage())
                    DriveFoldersResult.Failed -> reportFailure(genericErrorMessage())
                    DriveFoldersResult.Offline -> reportOffline()
                }
            }
        }
    }

    private fun showFolders(parentId: String?, folders: List<DriveFolder>) {
        val items = folders.map { it.toFolderItem() }
        _state.update {
            if (it.openFolderId() == parentId) it.copy(folders = items, isLoading = false) else it
        }
    }

    /**
     * Creates [name] in the folder on screen and adds it as a resource in the same step. A listed folder
     * of that name is added instead: Drive would accept a twin the user could not tell apart.
     */
    fun createAppFolder(name: String) {
        // The dialog can be confirmed again while Drive still answers; a second request would make the twin.
        if (createJob?.isActive == true) return
        val parentId = _state.value.openFolderId()
        createJob = viewModelScope.launch {
            // A name confirmed before the folder list has arrived would be compared with nothing.
            loadJob?.join()
            val listed = _state.value.takeIf { it.openFolderId() == parentId }
                ?.folders?.firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (listed != null) {
                selectFolder(listed)
            } else {
                runFolderRequest("Error creating a Google Drive folder") { requestAppFolder(name, parentId) }
            }
        }
    }

    private suspend fun requestAppFolder(name: String, parentId: String?) {
        when (val result = manageDriveFoldersUseCase.create(accountEmail, name, parentId)) {
            is DriveFoldersResult.Success -> {
                val created = result.value.toFolderItem()
                // Listed at once, so it stays selectable by hand if adding the resource fails.
                _state.update {
                    val folders = if (it.openFolderId() == parentId) it.folders + created else it.folders
                    it.copy(folders = folders, isLoading = false)
                }
                selectFolder(created)
            }
            DriveFoldersResult.SignInRequired -> reportFailure(authFailedMessage())
            DriveFoldersResult.Failed -> reportFailure(createFailedMessage())
            DriveFoldersResult.Offline -> reportOffline()
        }
    }

    private suspend fun reportOffline() {
        _state.update { it.copy(isOffline = true) }
        reportFailure(context.getString(R.string.error_network_phone_offline))
    }

    private suspend fun runFolderRequest(failureLog: String, request: suspend () -> Unit) {
        _state.update { it.copy(isLoading = true, isOffline = false) }
        try {
            request()
        } catch (e: Exception) {
            handleFolderFailure(e, failureLog)
        }
    }

    private suspend fun reportFailure(message: String) {
        _events.send(GoogleDriveFolderPickerEvent.ShowError(message))
        _state.update { it.copy(isLoading = false) }
    }

    fun toggleDestinationFlag() {
        _state.update { it.copy(addAsDestination = !it.addAsDestination) }
    }

    fun toggleScanSubdirectoriesFlag() {
        _state.update { it.copy(scanSubdirectories = !it.scanSubdirectories) }
    }

    fun selectFolder(folder: CloudFolderItem) {
        viewModelScope.launch {
            val isDestination = _state.value.addAsDestination
            val scanSubdirectories = _state.value.scanSubdirectories

            try {
                // Deduplication check: bind uniqueness to (provider, accountId, folderId) tuple.
                val existingResources = resourceRepository.getAllResourcesSync()
                val duplicate = existingResources.find {
                    val sameAccount = accountEmail == null ||
                        it.credentialsId == null ||
                        it.credentialsId.equals(accountEmail, ignoreCase = true)
                    it.cloudProvider == CloudProvider.GOOGLE_DRIVE &&
                        it.cloudFolderId == folder.id &&
                        sameAccount
                }
                if (duplicate != null) {
                    Timber.w("GoogleDriveFolderPicker: folder ${folder.id} already added as '${duplicate.name}'")
                    _events.send(GoogleDriveFolderPickerEvent.ShowError(alreadyAddedMessage()))
                    return@launch
                }

                // Get globally enabled media types from settings
                val settings = settingsRepository.getSettings().first()
                val supportedTypes = settings.getGloballyEnabledMediaTypes()

                val resource = com.sza.fastmediasorter.domain.model.MediaResource(
                    id = 0,
                    type = ResourceType.CLOUD,
                    path = "cloud://google_drive/${folder.id}",
                    name = folder.name,
                    isDestination = isDestination,
                    scanSubdirectories = scanSubdirectories,
                    displayOrder = 0,
                    cloudProvider = CloudProvider.GOOGLE_DRIVE,
                    cloudFolderId = folder.id,
                    credentialsId = accountEmail, // Links resource to the authenticated Google account
                    isWritable = true, // Cloud storage is writable
                    supportedMediaTypes = supportedTypes
                )

                val result = addResourceUseCase.addMultiple(listOf(resource))

                result.onSuccess { addResult ->
                    _events.send(GoogleDriveFolderPickerEvent.FolderSelected(addResult.createdResourceIds))
                }.onFailure { e ->
                    Timber.e(e, "Failed to add folder")
                    _events.send(GoogleDriveFolderPickerEvent.ShowError(genericErrorMessage()))
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to add folder")
                _events.send(GoogleDriveFolderPickerEvent.ShowError(genericErrorMessage()))
            }
        }
    }

    /**
     * Navigate into a folder to see its subfolders
     */
    fun navigateIntoFolder(folder: CloudFolderItem) {
        _state.update { currentState ->
            currentState.copy(
                currentPath = currentState.currentPath + PathItem(folder.id, folder.name),
                canGoBack = true
            )
        }
        loadFolders()
    }

    /**
     * Navigate back to parent folder
     */
    fun navigateBack(): Boolean {
        val currentPath = _state.value.currentPath
        return if (currentPath.size > 1) {
            _state.update {
                it.copy(
                    currentPath = currentPath.dropLast(1),
                    canGoBack = currentPath.size > 2
                )
            }
            loadFolders()
            true
        } else {
            false
        }
    }

    /** Id of the folder on screen, or null at the top level - the way the Drive client addresses My Drive. */
    private fun GoogleDriveFolderPickerState.openFolderId(): String? =
        currentPath.lastOrNull()?.id.takeIf { it != DRIVE_ROOT_ID && !it.isNullOrEmpty() }

    private fun DriveFolder.toFolderItem() =
        CloudFolderItem(id = id, name = name, mimeType = mimeType, isSelected = false)

    private fun alreadyAddedMessage(): String = context.getString(R.string.virtual_resource_already_added)

    private fun createFailedMessage(): String = context.getString(R.string.cloud_create_folder_failed)

    /**
     * S0403: the three folder-browsing calls used to catch `UserRecoverableAuthException` inline,
     * which was this ViewModel's only tie to a proprietary SDK. [GoogleAuthRecoveryIntent] answers
     * the one question that needed it - "is there a consent intent to hand back?" - and has a copy
     * per source set, so the picker itself stays in `src/main`.
     */
    private suspend fun handleFolderFailure(error: Exception, logMessage: String) {
        error.rethrowIfCancellation()
        val recoveryIntent = GoogleAuthRecoveryIntent.from(error)
        if (recoveryIntent != null) {
            Timber.w("User consent required for new permissions")
            _events.send(GoogleDriveFolderPickerEvent.RequiresReAuth(recoveryIntent))
        } else {
            Timber.e(error, logMessage)
            _events.send(GoogleDriveFolderPickerEvent.ShowError(genericErrorMessage()))
        }
        _state.update { it.copy(isLoading = false) }
    }

    private fun authFailedMessage(): String = context.getString(R.string.friendly_copy_error_auth_failed)

    private fun genericErrorMessage(): String = context.getString(R.string.friendly_copy_error_generic)
}
