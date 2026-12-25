package com.sza.fastmediasorter.ui.cloudfolders

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.AuthResult
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.DropboxClient
import com.sza.fastmediasorter.data.cloud.helpers.DropboxAccountKeys
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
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

data class DropboxFolderPickerState(
    val folders: List<CloudFolderItem> = emptyList(),
    val selectedFolders: Set<String> = emptySet(),
    val isLoading: Boolean = false,
    val currentPath: List<PathItem> = emptyList(),
    val canGoBack: Boolean = false,
    val addAsDestination: Boolean = false,
    val scanSubdirectories: Boolean = true
) {
    val selectedCount: Int get() = selectedFolders.size
    val hasSelection: Boolean get() = selectedFolders.isNotEmpty()
}

sealed class DropboxFolderPickerEvent {
    data class ShowError(val message: String) : DropboxFolderPickerEvent()
    data class FolderSelected(val createdResourceIds: List<Long> = emptyList()) : DropboxFolderPickerEvent()
}

@HiltViewModel
class DropboxFolderPickerViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val dropboxClient: DropboxClient,
    private val resourceRepository: ResourceRepository,
    private val settingsRepository: SettingsRepository,
    private val addResourceUseCase: AddResourceUseCase,
    private val networkStateMonitor: NetworkStateMonitor,
    private val savedStateHandle: SavedStateHandle
) : ViewModel() {

    /**
     * The account passed from AddResourceActivity: an account id, or the e-mail an older build filed
     * it under; `null` lists whichever account is signed in.
     */
    private val accountKey: String? = savedStateHandle[DropboxFolderPickerActivity.EXTRA_ACCOUNT_KEY]

    private val _state = MutableStateFlow(
        DropboxFolderPickerState(
            currentPath = listOf(PathItem("", context.getString(R.string.dropbox)))
        )
    )
    val state: StateFlow<DropboxFolderPickerState> = _state.asStateFlow()

    private val _events = Channel<DropboxFolderPickerEvent>()
    val events = _events.receiveAsFlow()

    private var loadJob: Job? = null

    fun loadFolders() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _state.update { it.copy(isLoading = true) }

            try {
                val authError = signInError()
                if (authError != null) {
                    Timber.e("Dropbox authentication failed: $authError")
                    _events.send(DropboxFolderPickerEvent.ShowError(offlineOr(authError)))
                    _state.update { it.copy(isLoading = false) }
                    return@launch
                }

                val currentFolderId = _state.value.currentPath.lastOrNull()?.id
                when (val result = dropboxClient.listFolders(currentFolderId)) {
                    is CloudResult.Success -> {
                        val folders = result.data.map { cloudFile ->
                            CloudFolderItem(
                                id = cloudFile.id,
                                name = cloudFile.name,
                                mimeType = cloudFile.mimeType,
                                isSelected = cloudFile.id in _state.value.selectedFolders
                            )
                        }
                        _state.update { currentState ->
                            val activeFolderId = currentState.currentPath.lastOrNull()?.id
                            if (activeFolderId == currentFolderId) {
                                currentState.copy(folders = folders, isLoading = false)
                            } else {
                                currentState
                            }
                        }
                    }
                    is CloudResult.Error -> {
                        Timber.e("Failed to load Dropbox folders: ${result.message}")
                        val errorMessage = result.message.takeIf { it.isNotBlank() } ?: genericErrorMessage()
                        _events.send(DropboxFolderPickerEvent.ShowError(offlineOr(errorMessage)))
                        _state.update { it.copy(isLoading = false) }
                    }
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error loading Dropbox folders")
                _events.send(DropboxFolderPickerEvent.ShowError(offlineOr(genericErrorMessage())))
                _state.update { it.copy(isLoading = false) }
            }
        }
    }

    /**
     * Open the account the picker was opened for (FMSAND-5673): listing whichever account happens to be
     * live would bind its folders to another account. `null` when the listing may proceed.
     */
    private suspend fun signInError(): String? = when (val key = accountKey) {
        null -> (dropboxClient.authenticate() as? AuthResult.Error)?.let { error ->
            error.message.takeIf { it.isNotBlank() } ?: authFailedMessage()
        }
        else -> if (dropboxClient.tryRestoreForAccount(key)) null else authFailedMessage()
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
                // FMSAND-5673: the folder belongs to the account that listed it, so a legacy e-mail key
                // is replaced by that account's id.
                val boundAccount = accountKey?.takeIf(DropboxAccountKeys::isAccountId)
                    ?: dropboxClient.getAccountId()
                    ?: accountKey
                val accountKeys = setOfNotNull(accountKey, boundAccount)

                // Deduplication check: bind uniqueness to (provider, accountId, folderId) tuple.
                val existingResources = resourceRepository.getAllResourcesSync()
                val duplicate = existingResources.find {
                    val sameAccount = accountKeys.isEmpty() ||
                        it.credentialsId == null ||
                        accountKeys.any { key -> it.credentialsId.equals(key, ignoreCase = true) }
                    it.cloudProvider == CloudProvider.DROPBOX &&
                        it.cloudFolderId == folder.id &&
                        sameAccount
                }
                if (duplicate != null) {
                    Timber.w("DropboxFolderPicker: folder ${folder.id} already added as '${duplicate.name}'")
                    _events.send(DropboxFolderPickerEvent.ShowError(alreadyAddedMessage()))
                    return@launch
                }

                // Read globally enabled media types from settings (same logic as GoogleDrive picker)
                val settings = settingsRepository.getSettings().first()
                val supportedTypes = settings.getGloballyEnabledMediaTypes()

                val resource = com.sza.fastmediasorter.domain.model.MediaResource(
                    id = 0,
                    type = ResourceType.CLOUD,
                    path = "cloud://dropbox${folder.id}",
                    name = folder.name,
                    isDestination = isDestination,
                    scanSubdirectories = scanSubdirectories,
                    displayOrder = 0,
                    cloudProvider = CloudProvider.DROPBOX,
                    cloudFolderId = folder.id,
                    credentialsId = boundAccount, // Links resource to the authenticated Dropbox account
                    isWritable = true, // Cloud storage is writable
                    supportedMediaTypes = supportedTypes
                )

                val result = addResourceUseCase.addMultiple(listOf(resource))

                result.onSuccess { addResult ->
                    _events.send(DropboxFolderPickerEvent.FolderSelected(addResult.createdResourceIds))
                }.onFailure { e ->
                    Timber.e(e, "Failed to add folder")
                    _events.send(DropboxFolderPickerEvent.ShowError(genericErrorMessage()))
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to add folder")
                _events.send(DropboxFolderPickerEvent.ShowError(genericErrorMessage()))
            }
        }
    }

    fun navigateIntoFolder(folder: CloudFolderItem) {
        viewModelScope.launch {
            _state.update { currentState ->
                currentState.copy(
                    currentPath = currentState.currentPath + PathItem(folder.id, folder.name),
                    canGoBack = true
                )
            }
            loadFolders()
        }
    }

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

    // Judged after the failure: a token cached earlier may still authenticate with the network off.
    private fun offlineOr(failureMessage: String): String =
        if (networkStateMonitor.isInternetAvailable()) failureMessage else offlineMessage()

    private fun offlineMessage(): String = context.getString(R.string.error_network_phone_offline)

    private fun alreadyAddedMessage(): String = context.getString(R.string.virtual_resource_already_added)

    private fun authFailedMessage(): String = context.getString(R.string.friendly_copy_error_auth_failed)

    private fun genericErrorMessage(): String = context.getString(R.string.friendly_copy_error_generic)
}
