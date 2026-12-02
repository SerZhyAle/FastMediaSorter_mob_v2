package com.sza.fastmediasorter.ui.cloudfolders

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.AuthResult
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.AddResourceUseCase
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

data class GoogleDriveFolderPickerState(
    val folders: List<CloudFolderItem> = emptyList(),
    val selectedFolders: Set<String> = emptySet(), // IDs of selected folders
    val isLoading: Boolean = false,
    val currentPath: List<PathItem> = listOf(PathItem("root", "My Drive")),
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
    data object FolderSelected : GoogleDriveFolderPickerEvent()
    data class RequiresReAuth(val intent: android.content.Intent) : GoogleDriveFolderPickerEvent()
}

@HiltViewModel
class GoogleDriveFolderPickerViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val googleDriveClient: GoogleDriveRestClient,
    private val resourceRepository: ResourceRepository,
    private val addResourceUseCase: AddResourceUseCase,
    private val settingsRepository: com.sza.fastmediasorter.domain.repository.SettingsRepository,
    private val savedStateHandle: SavedStateHandle
) : ViewModel() {

    /** Account email passed from AddResourceActivity - stored as credentialsId in the resource */
    private val accountEmail: String? = savedStateHandle["extra_account_email"]

    private val _state = MutableStateFlow(GoogleDriveFolderPickerState())
    val state: StateFlow<GoogleDriveFolderPickerState> = _state.asStateFlow()

    private val _events = Channel<GoogleDriveFolderPickerEvent>()
    val events = _events.receiveAsFlow()

    private var loadJob: Job? = null

    fun loadFolders() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _state.update { it.copy(isLoading = true) }

            val currentFolderId = _state.value.currentPath.lastOrNull()?.id
                .takeIf { it != "root" && !it.isNullOrEmpty() }
            try {
                // Initialize access token before making API calls
                val authResult = googleDriveClient.authenticate()
                if (authResult is AuthResult.Error) {
                    Timber.e("Authentication failed: ${authResult.message}")
                    _events.send(GoogleDriveFolderPickerEvent.ShowError(authFailedMessage()))
                    _state.update { it.copy(isLoading = false) }
                    return@launch
                }

                when (val result = googleDriveClient.listFolders(currentFolderId)) {
                    is CloudResult.Success -> {
                        val folders = result.data.map { cloudFile ->
                            CloudFolderItem(
                                id = cloudFile.id,
                                name = cloudFile.name,
                                mimeType = cloudFile.mimeType,
                                isSelected = false
                            )
                        }
                        _state.update { currentState ->
                            val activeFolderId = currentState.currentPath.lastOrNull()?.id
                                .takeIf { it != "root" && !it.isNullOrEmpty() }
                            if (activeFolderId == currentFolderId) {
                                currentState.copy(folders = folders, isLoading = false)
                            } else {
                                currentState
                            }
                        }
                    }
                    is CloudResult.Error -> {
                        Timber.e("Failed to load folders: ${result.message}")
                        // Keep provider details in Timber; the picker should stay user-friendly.
                        _events.send(GoogleDriveFolderPickerEvent.ShowError(genericErrorMessage()))
                        _state.update { it.copy(isLoading = false) }
                    }
                }
            } catch (e: Exception) {
                handleFolderFailure(e, "Error loading folders")
            }
        }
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

                result.onSuccess {
                    _events.send(GoogleDriveFolderPickerEvent.FolderSelected)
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

    private fun alreadyAddedMessage(): String = context.getString(R.string.virtual_resource_already_added)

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
