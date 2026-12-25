package com.sza.fastmediasorter.ui.settings

import android.app.Activity
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
import com.sza.fastmediasorter.domain.identity.IdentityFailureReason
import com.sza.fastmediasorter.domain.identity.IdentitySignInResult
import com.sza.fastmediasorter.domain.model.FavoritesConflictStrategy
import com.sza.fastmediasorter.domain.model.FavoritesExportResult
import com.sza.fastmediasorter.domain.model.FavoritesImportPreview
import com.sza.fastmediasorter.domain.model.FavoritesImportResult
import com.sza.fastmediasorter.domain.model.SettingsRestoreMode
import com.sza.fastmediasorter.domain.model.SettingsRestorePreview
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.BackupToGoogleDriveUseCase
import com.sza.fastmediasorter.domain.usecase.ExportResourcesToFileUseCase
import com.sza.fastmediasorter.domain.usecase.RestoreFromGoogleDriveUseCase
import com.sza.fastmediasorter.ui.settings.helpers.SzaResourcesImporter
import com.sza.fastmediasorter.ui.settings.helpers.settingsRestoreMessage
import com.sza.fastmediasorter.util.VirtualPathUtils
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject

// ── Favorites export/import UI state ─────────────────────────────────────────

sealed class FavoritesExportUiState {
    object Idle : FavoritesExportUiState()
    object Loading : FavoritesExportUiState()
    data class Success(val result: FavoritesExportResult) : FavoritesExportUiState()
    data class Error(val message: String) : FavoritesExportUiState()
}

sealed class FavoritesImportUiState {
    object Idle : FavoritesImportUiState()
    object LoadingPreview : FavoritesImportUiState()
    data class Preview(val preview: FavoritesImportPreview, val uri: Uri) : FavoritesImportUiState()
    object Importing : FavoritesImportUiState()
    data class Success(val result: FavoritesImportResult) : FavoritesImportUiState()
    data class Error(val message: String) : FavoritesImportUiState()
}

// ── Resource share (S0422) export/import UI state ────────────────────────────

sealed interface ResourceShareExportUiState {
    object Idle : ResourceShareExportUiState
    object Loading : ResourceShareExportUiState
    data class Success(val exported: Int, val skipped: Int) : ResourceShareExportUiState
    data class Error(val message: String) : ResourceShareExportUiState
}

sealed interface ResourceShareImportUiState {
    object Idle : ResourceShareImportUiState
    object LoadingPreview : ResourceShareImportUiState
    data class Preview(
        val toCreate: Int,
        val toUpdate: Int,
        val containsCredentials: Boolean,
        val uri: Uri
    ) : ResourceShareImportUiState
    object Importing : ResourceShareImportUiState
    data class Success(val created: Int, val updated: Int, val skipped: Int) : ResourceShareImportUiState
    data class Error(val message: String) : ResourceShareImportUiState
}

// ── Google Drive backup/restore UI state ─────────────────────────────────────

sealed class BackupRestoreUiState {
    object Idle : BackupRestoreUiState()
    object Authenticating : BackupRestoreUiState()
    object NeedsSignIn : BackupRestoreUiState()
    object BackingUp : BackupRestoreUiState()
    object Restoring : BackupRestoreUiState()
    object FetchingInfo : BackupRestoreUiState()
    data class BackupSuccess(val resourceCount: Int, val favoritesCount: Int, val accountEmail: String) : BackupRestoreUiState()
    data class RestoreSuccess(val result: RestoreFromGoogleDriveUseCase.RestoreResult) : BackupRestoreUiState()
    data class BackupInfoReady(val info: SettingsRestorePreview) : BackupRestoreUiState()
    data class Error(val message: String) : BackupRestoreUiState()
}

@HiltViewModel
@Suppress("LongParameterList") // Coordinates backup, restore, favorites, resources, and Drive scope policy.
class BackupRestoreViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val backupUseCase: BackupToGoogleDriveUseCase,
    private val restoreUseCase: RestoreFromGoogleDriveUseCase,
    private val googleDriveClient: GoogleDriveRestClient,
    private val favoritesTransfer: FavoritesTransferUseCases,
    // S0422 - resource share export/import.
    private val exportResourcesToFileUseCase: ExportResourcesToFileUseCase,
    private val szaResourcesImporter: SzaResourcesImporter,
    private val resourceRepository: ResourceRepository,
    // S0200 Phase 04b - direct identity-domain access for the new sign-in path.
    private val identityRepository: GoogleIdentityRepository,
    private val scopePolicy: GoogleDriveScopePolicy
) : ViewModel() {

    private val _exportResState = MutableStateFlow<ResourceShareExportUiState>(ResourceShareExportUiState.Idle)
    val exportResState: StateFlow<ResourceShareExportUiState> = _exportResState.asStateFlow()

    private val _importResState = MutableStateFlow<ResourceShareImportUiState>(ResourceShareImportUiState.Idle)
    val importResState: StateFlow<ResourceShareImportUiState> = _importResState.asStateFlow()

    private val _uiState = MutableStateFlow<BackupRestoreUiState>(BackupRestoreUiState.Idle)
    val uiState: StateFlow<BackupRestoreUiState> = _uiState.asStateFlow()

    private val _exportFavState = MutableStateFlow<FavoritesExportUiState>(FavoritesExportUiState.Idle)
    val exportFavState: StateFlow<FavoritesExportUiState> = _exportFavState.asStateFlow()

    private val _importFavState = MutableStateFlow<FavoritesImportUiState>(FavoritesImportUiState.Idle)
    val importFavState: StateFlow<FavoritesImportUiState> = _importFavState.asStateFlow()

    /** Pending action after auth completes: "backup" or "restore" */
    private var pendingAction: String? = null

    // S3792: gmsOnlyMode is ambient state on the GoogleDriveRestClient singleton. The suspending
    // wrapper hands that mode across arbitrary suspensions, so two concurrent backup/restore runs
    // would each restore the mode they saw and leave the other half running in the wrong one. One
    // mutex serializes every section, which keeps the flip and its restore a closed pair. The
    // non-suspending wrapper below never suspends inside its window, so it cannot interleave.
    private val gmsOnlyMutex = Mutex()

    // Backup/restore stays on the identity-domain backend; S0294 browser sessions are resource-scoped.
    private fun <T> withGoogleDriveGmsOnly(block: () -> T): T {
        val previousMode = googleDriveClient.setGmsOnlyMode(true)
        return try {
            block()
        } finally {
            googleDriveClient.setGmsOnlyMode(previousMode)
        }
    }

    private suspend fun <T> withGoogleDriveGmsOnlySuspending(block: suspend () -> T): T =
        gmsOnlyMutex.withLock {
            val previousMode = googleDriveClient.setGmsOnlyMode(true)
            try {
                block()
            } finally {
                googleDriveClient.setGmsOnlyMode(previousMode)
            }
        }

    /**
     * S0200 Phase 04b: launch Credential Manager sign-in via the identity domain.
     * On success, continues any [pendingAction] (backup / restore). On cancellation or failure,
     * surfaces a user-facing error via [_uiState].
     */
    fun startSignIn(activity: Activity) {
        viewModelScope.launch {
            _uiState.value = BackupRestoreUiState.Authenticating
            val result = identityRepository.signInPrimary(
                activity,
                scopePolicy.signInScopes,
                preferAccountChooser = true
            )
            when (result) {
                is IdentitySignInResult.Success -> {
                    when (pendingAction) {
                        "backup" -> performBackup()
                        "restore" -> fetchBackupInfo()
                        else -> _uiState.value = BackupRestoreUiState.Idle
                    }
                    pendingAction = null
                }
                IdentitySignInResult.Cancelled -> {
                    _uiState.value = BackupRestoreUiState.Error(
                        context.getString(R.string.google_sign_in_cancelled)
                    )
                    pendingAction = null
                }
                is IdentitySignInResult.Failed -> {
                    val message = when (result.reason) {
                        IdentityFailureReason.UserCancelled ->
                            context.getString(R.string.google_sign_in_cancelled)
                        IdentityFailureReason.NetworkError ->
                            context.getString(R.string.no_internet_connection)
                        IdentityFailureReason.PlayServicesUnavailable ->
                            context.getString(R.string.s5596_google_sign_in_unavailable_summary)
                        else ->
                            context.getString(R.string.google_drive_authentication_failed)
                    }
                    _uiState.value = BackupRestoreUiState.Error(message)
                    pendingAction = null
                }
            }
        }
    }

    fun isAuthenticated(): Boolean = withGoogleDriveGmsOnly {
        googleDriveClient.isAuthenticated()
    }

    fun getAccountEmail(): String? = withGoogleDriveGmsOnly {
        googleDriveClient.getAccountEmail()
    }

    /**
     * Called when user taps Backup button.
     * If authenticated, backs up immediately. Otherwise, triggers sign-in.
     */
    fun startBackup() {
        viewModelScope.launch {
            if (withGoogleDriveGmsOnly { googleDriveClient.isAuthenticated() }) {
                performBackup()
            } else {
                // Try silent auth first
                _uiState.value = BackupRestoreUiState.Authenticating
                val restored = withGoogleDriveGmsOnlySuspending {
                    googleDriveClient.tryRestoreFromStorage()
                }
                if (restored) {
                    performBackup()
                } else {
                    pendingAction = "backup"
                    _uiState.value = BackupRestoreUiState.NeedsSignIn
                }
            }
        }
    }

    /**
     * Called when user taps Restore button.
     * Fetches backup info first for confirmation dialog.
     */
    fun startRestore() {
        viewModelScope.launch {
            if (withGoogleDriveGmsOnly { googleDriveClient.isAuthenticated() }) {
                fetchBackupInfo()
            } else {
                _uiState.value = BackupRestoreUiState.Authenticating
                val restored = withGoogleDriveGmsOnlySuspending {
                    googleDriveClient.tryRestoreFromStorage()
                }
                if (restored) {
                    fetchBackupInfo()
                } else {
                    pendingAction = "restore"
                    _uiState.value = BackupRestoreUiState.NeedsSignIn
                }
            }
        }
    }

    /** After user confirms restore in dialog */
    fun confirmRestore(mode: SettingsRestoreMode = SettingsRestoreMode.REPLACE) {
        viewModelScope.launch {
            performRestore(mode)
        }
    }

    /** Whether we need the caller to launch sign-in intent */
    fun needsSignIn(): Boolean = pendingAction != null && !isAuthenticated()

    fun resetState() {
        _uiState.value = BackupRestoreUiState.Idle
    }

    private fun getRestoreFailureMessage(error: Throwable): String {
        val errorMessage = error.message
        // Keep the missing-backup guidance specific without surfacing raw backend text.
        return if (
            errorMessage?.contains("no backup", ignoreCase = true) == true ||
            errorMessage?.contains("not found", ignoreCase = true) == true
        ) {
            context.getString(R.string.restore_no_backup)
        } else {
            context.getString(settingsRestoreMessage(error) ?: R.string.restore_failed)
        }
    }

    private suspend fun performBackup() {
        _uiState.value = BackupRestoreUiState.BackingUp
        val result = withGoogleDriveGmsOnlySuspending {
            backupUseCase()
        }
        result.onSuccess { backupResult ->
            _uiState.value = BackupRestoreUiState.BackupSuccess(
                backupResult.resourceCount,
                backupResult.favoritesCount,
                backupResult.accountEmail
            )
        }.onFailure { error ->
            Timber.e(error, "Backup failed")
            _uiState.value = BackupRestoreUiState.Error(
                context.getString(R.string.backup_failed)
            )
        }
    }

    private suspend fun fetchBackupInfo() {
        _uiState.value = BackupRestoreUiState.FetchingInfo
        val result = withGoogleDriveGmsOnlySuspending {
            restoreUseCase.getBackupInfo()
        }
        result.onSuccess { info ->
            _uiState.value = BackupRestoreUiState.BackupInfoReady(info)
        }.onFailure { error ->
            Timber.e(error, "Failed to fetch backup info")
            _uiState.value = BackupRestoreUiState.Error(
                getRestoreFailureMessage(error)
            )
        }
    }

    private suspend fun performRestore(mode: SettingsRestoreMode) {
        _uiState.value = BackupRestoreUiState.Restoring
        val result = withGoogleDriveGmsOnlySuspending {
            restoreUseCase(mode)
        }
        result.onSuccess { restoreResult ->
            _uiState.value = BackupRestoreUiState.RestoreSuccess(restoreResult)
        }.onFailure { error ->
            Timber.e(error, "Restore failed")
            _uiState.value = BackupRestoreUiState.Error(
                context.getString(settingsRestoreMessage(error) ?: R.string.restore_failed)
            )
        }
    }

    // ── Favorites Export ──────────────────────────────────────────────────────

    fun exportFavorites() {
        viewModelScope.launch {
            _exportFavState.value = FavoritesExportUiState.Loading
            val result = favoritesTransfer.exportFavorites()
            _exportFavState.value = if (result.isSuccess) {
                FavoritesExportUiState.Success(result)
            } else {
                FavoritesExportUiState.Error(
                    context.getString(R.string.export_fav_failed)
                )
            }
        }
    }

    fun resetExportFavState() {
        _exportFavState.value = FavoritesExportUiState.Idle
    }

    // ── Favorites Import ──────────────────────────────────────────────────────

    fun previewFavoritesImport(uri: Uri) {
        viewModelScope.launch {
            _importFavState.value = FavoritesImportUiState.LoadingPreview
            favoritesTransfer.importFavorites.preview(uri)
                .onSuccess { preview ->
                    _importFavState.value = FavoritesImportUiState.Preview(preview, uri)
                }
                .onFailure { error ->
                    Timber.e(error, "Import preview failed")
                    _importFavState.value = FavoritesImportUiState.Error(
                        context.getString(R.string.import_fav_invalid_file)
                    )
                }
        }
    }

    fun confirmFavoritesImport(uri: Uri, strategy: FavoritesConflictStrategy) {
        viewModelScope.launch {
            _importFavState.value = FavoritesImportUiState.Importing
            val result = favoritesTransfer.importFavorites(uri, strategy)
            _importFavState.value = if (result.isSuccess) {
                FavoritesImportUiState.Success(result)
            } else {
                FavoritesImportUiState.Error(
                    context.getString(R.string.import_fav_failed)
                )
            }
        }
    }

    fun resetImportFavState() {
        _importFavState.value = FavoritesImportUiState.Idle
    }

    // ── Resource share export/import (S0422) ────────────────────────────────────

    fun exportAllResources(target: Uri) {
        viewModelScope.launch {
            _exportResState.value = ResourceShareExportUiState.Loading
            val ids = resourceRepository.getAllResourcesSync()
                .filter { !VirtualPathUtils.isVirtualPath(it.path) }
                .map { it.id }
            _exportResState.value = when (val result = exportResourcesToFileUseCase(ids, target)) {
                is ExportResourcesToFileUseCase.ExportResult.Success ->
                    ResourceShareExportUiState.Success(result.exported, result.skipped)
                is ExportResourcesToFileUseCase.ExportResult.Failure -> {
                    Timber.e(result.error, "Resource export failed")
                    ResourceShareExportUiState.Error(context.getString(R.string.resource_share_export_failed))
                }
            }
        }
    }

    fun previewResourceImport(uri: Uri) {
        viewModelScope.launch {
            _importResState.value = ResourceShareImportUiState.LoadingPreview
            _importResState.value = when (val preview = szaResourcesImporter.preview(uri)) {
                is SzaResourcesImporter.PreviewResult.Valid ->
                    ResourceShareImportUiState.Preview(
                        preview.toCreate,
                        preview.toUpdate,
                        preview.containsCredentials,
                        uri
                    )
                is SzaResourcesImporter.PreviewResult.Invalid ->
                    ResourceShareImportUiState.Error(context.getString(R.string.resource_share_invalid_file))
            }
        }
    }

    fun confirmResourceImport(uri: Uri) {
        viewModelScope.launch {
            _importResState.value = ResourceShareImportUiState.Importing
            _importResState.value = when (val result = szaResourcesImporter.importFromUri(uri)) {
                is SzaResourcesImporter.ImportResult.Success ->
                    ResourceShareImportUiState.Success(result.imported, result.updated, result.skipped)
                is SzaResourcesImporter.ImportResult.Failure -> {
                    Timber.e(result.error, "Resource import failed")
                    ResourceShareImportUiState.Error(context.getString(R.string.resource_share_import_failed))
                }
            }
        }
    }

    fun resetExportResState() {
        _exportResState.value = ResourceShareExportUiState.Idle
    }

    fun resetImportResState() {
        _importResState.value = ResourceShareImportUiState.Idle
    }
}
