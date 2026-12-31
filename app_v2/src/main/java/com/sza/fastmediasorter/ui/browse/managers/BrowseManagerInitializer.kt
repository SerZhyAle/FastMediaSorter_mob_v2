package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.cache.VideoPlaybackFailureSessionCache
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.compat.MultiWindowCapabilityDetector
import com.sza.fastmediasorter.core.security.SourcePinProofHost
import com.sza.fastmediasorter.core.storage.RestrictedTreeTargetPolicy
import com.sza.fastmediasorter.core.ui.UiState
import com.sza.fastmediasorter.core.util.AudioMetadataLoader
import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.DropboxClient
import com.sza.fastmediasorter.data.cloud.OneDriveRestClient
import com.sza.fastmediasorter.data.network.SmbClient
import com.sza.fastmediasorter.data.network.glide.NetworkFileDataFetcher
import com.sza.fastmediasorter.data.remote.ftp.FtpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.transfer.CloudFileHandle
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.databinding.ActivityBrowseBinding
import com.sza.fastmediasorter.domain.compare.ComparePhotoPolicy
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.BrowseSwipeAction
import com.sza.fastmediasorter.domain.model.BrowseSwipeDirection
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.PlaybackOrderMode
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.UndoOperation
import com.sza.fastmediasorter.domain.model.allowsChangingListedFiles
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.transfer.WatchFilePath
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.RefreshPickedTransferCountsUseCase
import com.sza.fastmediasorter.ui.autosort.AutoSortRulesActivity
import com.sza.fastmediasorter.ui.browse.BrowseActivity
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.BrowseViewModel
import com.sza.fastmediasorter.ui.browse.MediaFileAdapter
import com.sza.fastmediasorter.ui.browse.helpers.BrowseFileMenuActions
import com.sza.fastmediasorter.ui.browse.helpers.BrowseFileRowTouchCallback
import com.sza.fastmediasorter.ui.browse.helpers.BrowseHelpEntryManager
import com.sza.fastmediasorter.ui.browse.helpers.BrowseSwipeActionResolver
import com.sza.fastmediasorter.ui.browse.normalizeBrowseFolderKey
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferCoordinator
import com.sza.fastmediasorter.ui.common.widget.DimHeadingProvider
import com.sza.fastmediasorter.ui.common.widget.dimclock.di.DimClockEntryPoint
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.dialog.FileOperationDestinationDialog
import com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog
import com.sza.fastmediasorter.ui.main.helpers.ResourcePasswordManager
import com.sza.fastmediasorter.ui.player.PlaybackControlPreferences
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.helpers.BlackScreenOverlayManager
import com.sza.fastmediasorter.ui.player.helpers.SystemBarsManager
import com.sza.fastmediasorter.ui.resourceeditor.ResourceEditorActivity
import com.sza.fastmediasorter.ui.scheduledops.ScheduledOperationsActivity
import com.sza.fastmediasorter.util.LimitedStorageReach
import com.sza.fastmediasorter.util.VirtualPathUtils
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.UserActionLogger
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.Lazy
import dagger.hilt.EntryPoints
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.lang.ref.WeakReference

/**
 * S1269: the 37 host-supplied inputs arrive as six cohesive bundles (see `BrowseInitializerDependencies.kt`)
 * so the constructor stays under the detekt LongParameterList threshold instead of re-freezing the finding
 * in the baseline. Bundles are unpacked into private vals below; the class body is untouched by regrouping.
 */
class BrowseManagerInitializer(
    hostUi: BrowseHostUi,
    remoteClients: BrowseRemoteClients,
    domainServices: BrowseDomainServices,
    hostManagers: BrowseHostManagers,
    uiHooks: BrowseUiHooks,
    flavorHooks: BrowseFlavorHooks,
    private val refreshPickedTransferCounts: Lazy<RefreshPickedTransferCountsUseCase>,
) {
    private val activity: BrowseActivity = hostUi.activity
    private val binding: ActivityBrowseBinding = hostUi.binding
    private val viewModel: BrowseViewModel = hostUi.viewModel
    private val lifecycleScope: LifecycleCoroutineScope = hostUi.lifecycleScope
    private val passwordManager: ResourcePasswordManager = hostManagers.passwordManager
    private val fileOperationUseCase: FileOperationUseCase = domainServices.fileOperationUseCase
    private val getDestinationsUseCase: GetDestinationsUseCase = domainServices.getDestinationsUseCase
    private val settingsRepository: SettingsRepository = domainServices.settingsRepository
    private val smbClient: Lazy<SmbClient> = remoteClients.smbClient
    private val sftpClient: Lazy<SftpClient> = remoteClients.sftpClient
    private val ftpClient: Lazy<FtpClient> = remoteClients.ftpClient
    private val dropboxClient: Lazy<DropboxClient> = remoteClients.dropboxClient
    private val oneDriveClient: Lazy<OneDriveRestClient> = remoteClients.oneDriveClient
    private val credentialsRepository: Lazy<NetworkCredentialsRepository> = domainServices.credentialsRepository
    private val unifiedFileOperationHandler: UnifiedFileOperationHandler = domainServices.unifiedFileOperationHandler
    private val audioMetadataLoader: AudioMetadataLoader = domainServices.audioMetadataLoader
    private val unifiedFileCache = domainServices.unifiedFileCache
    private val resourceOpsMenuManager: ResourceOpsMenuManager = hostManagers.resourceOpsMenuManager
    private val browseFileOverflowMenuManager = hostManagers.browseFileOverflowMenuManager
    private val launcherManager: BrowseLauncherManager = hostManagers.launcherManager
    private val showVideoThumbnailsGetter: () -> Boolean = uiHooks.showVideoThumbnailsGetter
    private val showPdfThumbnailsGetter: () -> Boolean = uiHooks.showPdfThumbnailsGetter
    private val updateShowVideoThumbnails: (Boolean) -> Unit = uiHooks.updateShowVideoThumbnails
    private val updateShowPdfThumbnails: (Boolean) -> Unit = uiHooks.updateShowPdfThumbnails
    private val isSkipAvailabilityCheck: Boolean = flavorHooks.isSkipAvailabilityCheck
    private val passthroughProvider: BrowsePassthroughCaptureProvider? = flavorHooks.passthroughProvider
    private val binaryFileMenuActions: Set<BrowseBinaryFileMenuAction> = flavorHooks.binaryFileMenuActions
    private val browseApkTileBadgeBinder: BrowseApkTileBadgeBinder = hostManagers.browseApkTileBadgeBinder
    private val browseFdSecManager: BrowseFdSecManager = hostManagers.browseFdSecManager

    // S2533: pure decision logic, no Android types - constructed here rather than injected.
    private val browseSwipeActionResolver = BrowseSwipeActionResolver()
    private val reviewRequestManager = hostManagers.reviewRequestManager
    private val browseTransferCoordinator: BrowseFileTransferCoordinator = hostManagers.browseTransferCoordinator
    private val restrictedTreeTargetPolicy: RestrictedTreeTargetPolicy = domainServices.restrictedTreeTargetPolicy
    private val mediaCapabilities: MediaCapabilities = domainServices.mediaCapabilities
    private val recoveryPrompters = domainServices.recoveryPrompters
    private val sendToMenuManager = hostManagers.sendToMenuManager
    private val openInShareTargetHandler = hostManagers.openInShareTargetHandler
    private val faviconResolver: (String) -> Int? = uiHooks.faviconResolver
    private val faviconTileLoader: suspend (Int) -> android.graphics.Bitmap? = uiHooks.faviconTileLoader

    // Cached settings and destinations - populated via collectors in initialize().
    // Used synchronously in onOverflowMenuClick to avoid coroutine overhead on tap.
    private var latestSettings: AppSettings? = null
    private var latestHasDestinations: Boolean = false

    lateinit var mediaFileAdapter: MediaFileAdapter
    lateinit var dialogHelper: BrowseDialogHelper
    private lateinit var operationDialogRestoreManager: BrowseOperationDialogRestoreManager
    lateinit var mediaStoreObserver: BrowseMediaStoreObserver
    lateinit var recyclerViewManager: BrowseRecyclerViewManager
    lateinit var keyboardNavigationManager: KeyboardNavigationManager
    lateinit var fileOperationsManager: BrowseFileOperationsManager
    lateinit var smallControlsManager: BrowseSmallControlsManager
    lateinit var cloudAuthManager: BrowseCloudAuthManager
    lateinit var utilityManager: BrowseUtilityManager
    lateinit var stateManager: BrowseStateManager
    lateinit var sortMenuManager: BrowseSortMenuManager
    lateinit var archiveDialogManager: BrowseArchiveDialogManager
    lateinit var binaryFileHandler: BrowseBinaryFileHandler
    lateinit var errorDisplayManager: BrowseErrorDisplayManager
    lateinit var scrollButtonManager: BrowseScrollButtonManager
    lateinit var eventHandler: BrowseEventHandler
    lateinit var stateUiUpdater: BrowseStateUiUpdater
    lateinit var buttonSetupHelper: BrowseButtonSetupHelper
    lateinit var lifecycleHelper: BrowseLifecycleHelper
    lateinit var folderPickerHandler: BrowseFolderPickerHandler
    lateinit var observerManager: BrowseObserverManager
    lateinit var listSubmitManager: BrowseListSubmitManager
    // S0512: mouse band / touch drag multi-select over the media list.
    lateinit var dragSelectManager: BrowseDragSelectManager
    // S0096: black screen overlay for audio libraries
    internal lateinit var blackScreenManager: BlackScreenOverlayManager
    // S0374: adaptive priority+overflow controller for the top command bar.
    lateinit var commandOverflowManager: BrowseCommandOverflowManager
    private val pathMenuManager = BrowsePathMenuManager(activity)
    private lateinit var buttonCallbacks: BrowseButtonSetupHelper.ButtonCallbacks

    fun onFolderPicked(uri: Uri?) {
        folderPickerHandler.onFolderPicked(uri) { pickedUri, destinationPath, movedFromResourceId ->
            refreshPickedTransferCounts.get().invoke(pickedUri, destinationPath, movedFromResourceId)
        }
    }

    fun initialize() {
        dialogHelper = BrowseDialogHelper(
            activity = activity,
            callbacks = BrowseDialogCallbacksImpl(
                viewModel = viewModel,
                context = activity,
                lifecycleOwner = activity,
                onLaunchGoogleSignIn = { cloudAuthManager.launchGoogleSignIn() },
                getCloudAuthManager = { cloudAuthManager }
            ),
            mediaCapabilities = mediaCapabilities
        )
        operationDialogRestoreManager = BrowseOperationDialogRestoreManager(activity.savedStateRegistry)
        // A rename dialog saved before process death can only reopen once the reloaded list holds its files.
        activity.collectOnLifecycle(viewModel.state) { dialogHelper.restoreRenameDialog(it.mediaFiles) }

        // S3382: the only backstop after a power loss - a decrypted copy left in the private cache
        // by a killed process is swept before this screen can make another one.
        browseFdSecManager.sweepWorkspace(lifecycleScope)

        mediaStoreObserver = BrowseMediaStoreObserver(
            activity,
            object : BrowseMediaStoreObserver.MediaStoreCallbacks {
                // S5258: a background transfer deletes sources one by one and each delete would
                // re-read the whole list; the terminal event already reloads once, so mid-operation
                // observer reloads are suppressed while the transfer is active.
                override fun onMediaStoreChanged() {
                    if (!viewModel.isIgnoringFileChanges() && !viewModel.backgroundTransferActive.value) {
                        viewModel.reloadFiles(syncMediaStore = false)
                    }
                }
            }
        )

        mediaFileAdapter = MediaFileAdapter(
            onFileClick = { file ->
                UserActionLogger.logItemClick(file.name, context = "File click")
                viewModel.saveLastViewedFile(file.path); openFileRespectingContainers(file)
            },
            onFileLongClick = { file -> UserActionLogger.logItemLongClick(file.name, context = "Range selection"); viewModel.selectFileRange(file.path) },
            onContextMenuRequest = { anchor, file ->
                UserActionLogger.logItemLongClick(file.name, context = "Mouse context menu")
                showPerFileOverflowMenu(anchor, file)
            },
            onSelectionChanged = { file, selected ->
                UserActionLogger.logSelection(file.name, selected, context = "Checkbox click")
                viewModel.selectFile(file.path)
                if (selected) viewModel.saveLastViewedFile(file.path)
            },
            onSelectionRangeRequested = { file -> UserActionLogger.logItemLongClick(file.name, context = "Checkbox long click - range"); viewModel.selectFileRange(file.path) },
            onPlayClick = { file ->
                UserActionLogger.logButtonClick("InlinePlay", "File: ${file.name}")
                viewModel.saveLastViewedFile(file.path); viewModel.inlinePlayToggle(file)
            },
            onFavoriteClick = { file -> UserActionLogger.logButtonClick("Favorite", "File: ${file.name}"); viewModel.toggleFavorite(file) },
            onCopyClick = { file ->
                UserActionLogger.logButtonClick("Copy", "File: ${file.name}")
                viewModel.selectFile(file.path); showCopyDialog()
            },
            onMoveClick = { file ->
                UserActionLogger.logButtonClick("Move", "File: ${file.name}")
                viewModel.selectFile(file.path); showMoveDialog()
            },
            onRenameClick = { file ->
                UserActionLogger.logButtonClick("Rename", "File: ${file.name}")
                viewModel.selectFile(file.path); showRenameDialog()
            },
            onDeleteClick = { file ->
                UserActionLogger.logButtonClick("Delete", "File: ${file.name}")
                viewModel.selectFile(file.path); showDeleteConfirmation()
            },
            onFolderClick = { folder ->
                UserActionLogger.logItemClick(folder.name, context = "Folder click")
                if (viewModel.state.value.resource?.isAudioOnly() != true) viewModel.inlineStop()
                viewModel.navigateToFolder(folder, stateManager.captureScrollPosition())
            },
            onBinaryFileClick = { file ->
                UserActionLogger.logItemClick(file.name, context = "Binary file click")
                // S3382: a FileDO container lists as a binary, yet a tap on it opens what it holds.
                if (browseFdSecManager.isContainer(file)) {
                    openFileRespectingContainers(file)
                } else {
                    binaryFileHandler.showBinaryFileMenu(file)
                }
            },
            onOverflowMenuClick = { file, anchor -> showPerFileOverflowMenu(anchor, file) },
            apkTileBadgeBinder = browseApkTileBadgeBinder,
            getShowVideoThumbnails = showVideoThumbnailsGetter,
            getShowPdfThumbnails = showPdfThumbnailsGetter,
            faviconResolver = faviconResolver,
            faviconTileLoader = faviconTileLoader,
            faviconScope = lifecycleScope
        )

        mediaFileAdapter.setBinaryThumbnailGenerator(com.sza.fastmediasorter.util.BinaryFileThumbnailGenerator(activity))
        mediaFileAdapter.setAudioMetadataLoader(audioMetadataLoader)

        commandOverflowManager = BrowseCommandOverflowManager(binding)
        commandOverflowManager.onOverflowChanged = { activity.restitchBrowseControlChain() }

        stateUiUpdater = BrowseStateUiUpdater(
            activity = activity,
            binding = binding,
            adapter = mediaFileAdapter,
            viewModel = viewModel,
            passwordManager = passwordManager,
            smallControlsManager = BrowseSmallControlsManager(binding),
            onUpdateDisplayMode = { mode -> updateDisplayMode(mode) },
            onUpdateBreadcrumb = { state -> updatePathButton(state) },
            onBuildResourceInfo = { state -> BrowseUtilityManager(activity).buildResourceInfo(state) },
            onLaunchEditResource = { id -> launchEditResource(id) },
            onUpdateToggleViewAvailability = { disable -> updateToggleViewAvailability(disable) },
            // S0374: report runtime-gated command eligibility + trigger overflow recompute.
            setCommandEligibility = { id, eligible -> commandOverflowManager.setFeatureEligibility(id, eligible) },
            onRecomputeOverflow = { commandOverflowManager.recompute() }
        )

        recyclerViewManager = BrowseRecyclerViewManager(
            recyclerView = binding.rvMediaFiles,
            adapter = mediaFileAdapter,
            resources = activity.resources,
            callbacks = object : BrowseRecyclerViewManager.RecyclerViewCallbacks {
                override fun onDisplayModeChanged(displayMode: DisplayMode) { stateUiUpdater.currentDisplayMode = displayMode }
                override fun updateToggleButton(iconResId: Int, descriptionResId: Int) {
                    binding.btnToggleView.setIconResource(iconResId)
                    binding.btnToggleView.contentDescription = activity.getString(descriptionResId)
                }
            }
        )

        scrollButtonManager = BrowseScrollButtonManager(
            activity = activity,
            recyclerView = binding.rvMediaFiles,
            adapter = mediaFileAdapter,
            barScrollTop = binding.barScrollTop,
            barScrollBottom = binding.barScrollBottom
        )

        binding.rvMediaFiles.addOnScrollListener(
            BrowseScrollThumbnailListener(
                adapter = mediaFileAdapter,
                onScrollButtonsUpdate = { scrollButtonManager.updateScrollButtonsVisibility(it) },
                onScrollStateChanged = { newState, count ->
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) saveCurrentFolderScrollPosition()
                    scrollButtonManager.onScrollStateChanged(newState, count)
                },
                onScrolledDelta = { dy, count -> scrollButtonManager.onScrolled(dy, count) },
                onVisibleRangeChanged = { first, last -> viewModel.onVisibleRangeChanged(first, last) },
            )
        )

        stateManager = BrowseStateManager(
            recyclerView = binding.rvMediaFiles,
            adapter = mediaFileAdapter,
            callbacks = object : BrowseStateManager.StateCallbacks {
                override fun saveLastViewedFile(filePath: String) { viewModel.saveLastViewedFile(filePath) }
                override fun saveScrollPosition(position: Int) { viewModel.saveScrollPosition(position) }
            }
        )

        keyboardNavigationManager = KeyboardNavigationManager(
            recyclerView = binding.rvMediaFiles,
            callbacks = object : KeyboardNavigationManager.KeyboardNavigationCallbacks {
                override fun getCurrentFocusPosition(): Int = stateManager.getCurrentFocusPosition()
                override fun getMediaFilesCount(): Int = viewModel.state.value.mediaFiles.size
                override fun getSelectedFilesCount(): Int = viewModel.state.value.selectedFiles.size
                override fun toggleCurrentItemSelection(position: Int) = this@BrowseManagerInitializer.toggleCurrentItemSelection(position)
                override fun playCurrentOrSelected(position: Int) = this@BrowseManagerInitializer.playCurrentOrSelected(position)
                @Suppress("DEPRECATION")
                override fun onBackPressed() = activity.onBackPressed()
                override fun showDeleteConfirmation() = this@BrowseManagerInitializer.showDeleteConfirmation()
                override fun showCopyDialog() = this@BrowseManagerInitializer.showCopyDialog()
                override fun showMoveDialog() = this@BrowseManagerInitializer.showMoveDialog()
                override fun selectAllFiles() { performSelectAllWithToast() }
                override fun showRenameDialog() {
                    val s = viewModel.state.value.selectedFiles
                    if (s.size == 1) dialogHelper.showRenameDialog(viewModel.state.value.mediaFiles.filter { it.path in s })
                }
                override fun refreshFiles() = viewModel.reloadFiles()
                override fun clearSelection() = viewModel.clearSelection()
                override fun navigateUp() {
                    if (viewModel.state.value.resource?.isAudioOnly() != true) viewModel.inlineStop()
                    viewModel.navigateUp()
                }
                override fun showCreateFolderDialog() = resourceOpsMenuManager.showCreateFolderDialog(viewModel)
                override fun showCreateTextNoteDialog() = resourceOpsMenuManager.showCreateTextNoteDialog(viewModel)
                override fun showCreateDrawingDialog() = resourceOpsMenuManager.showCreateDrawingDialog(viewModel)
                override fun showHelp() = BrowseHelpEntryManager.open(activity)
                override fun showContextMenu() {
                    val anchor = binding.rvMediaFiles.findViewHolderForAdapterPosition(stateManager.getCurrentFocusPosition())
                        ?.itemView ?: binding.rvMediaFiles
                    showBrowseResourceOpsMenu(anchor)
                }
                override fun extendSelectionUp() {
                    val pos = (stateManager.getCurrentFocusPosition() - 1).coerceAtLeast(0)
                    viewModel.state.value.mediaFiles.getOrNull(pos)?.let { viewModel.selectFileRange(it.path) }
                }
                override fun extendSelectionDown() {
                    val pos = (stateManager.getCurrentFocusPosition() + 1).coerceAtMost(viewModel.state.value.mediaFiles.size - 1)
                    viewModel.state.value.mediaFiles.getOrNull(pos)?.let { viewModel.selectFileRange(it.path) }
                }
                override fun undoLastOperation() = viewModel.undoLastOperation()
                override fun playRandomFiles() = startRandomPlay()
            }
        )

        cloudAuthManager = BrowseCloudAuthManager(
            context = activity,
            coroutineScope = lifecycleScope,
            dropboxClient = dropboxClient,
            oneDriveClient = oneDriveClient,
            callbacks = object : BrowseCloudAuthManager.CloudAuthCallbacks {
                override fun onAuthenticationSuccess() = viewModel.reloadFiles()
                override fun onAuthenticationFailure() {}
            }
        )

        fileOperationsManager = BrowseFileOperationsManager(
            context = activity,
            coroutineScope = lifecycleScope,
            lifecycleOwner = activity,
            fileOperationUseCase = fileOperationUseCase,
            getDestinationsUseCase = getDestinationsUseCase,
            browseTransferCoordinator = browseTransferCoordinator,
            sendToMenuManager = sendToMenuManager,
            dirOperationHandler = unifiedFileOperationHandler,
            callbacks = object : BrowseFileOperationsManager.FileOperationCallbacks {
                override fun onOperationCompleted() = viewModel.reloadFiles()
                override fun saveUndoOperation(undoOp: UndoOperation) = viewModel.saveUndoOperation(undoOp)
                override fun clearUndoOperation() = viewModel.clearUndoOperation()
                override fun clearSelection() = viewModel.clearSelection()
                override fun getCacheDir(): File? = activity.cacheDir
                override fun getExternalCacheDir(): File? = activity.externalCacheDir
                override fun getCurrentResource(): MediaResource? = viewModel.state.value.resource
                override fun getCurrentBrowsePath(): String? = viewModel.state.value.currentPath
                override fun navigateToFolder(path: String) =
                    viewModel.navigateToFolder(path, stateManager.captureScrollPosition())
                override fun onAuthRequest(provider: String) = when (provider) {
                    "dropbox" -> cloudAuthManager.launchDropboxSignIn()
                    "google_drive" -> cloudAuthManager.launchGoogleSignIn()
                    else -> cloudAuthManager.launchOneDriveSignIn()
                }
                override fun onPermissionRequired(
                    pendingIntent: android.app.PendingIntent,
                    operationType: FileOperationType,
                    grantOnly: Boolean,
                    copies: List<String>,
                ) {
                    viewModel.onConsentRequested(operationType, grantOnly, copies)
                    try { launcherManager.permissionRequestLauncher.launch(IntentSenderRequest.Builder(pendingIntent).build()) }
                    catch (e: Exception) { Toast.makeText(activity, R.string.failed_to_request_permission, Toast.LENGTH_SHORT).show() }
                }
                override fun onShowMessage(message: String) { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show() }
                override fun onDestinationDialogShown(
                    dialog: Dialog,
                    operationType: FileOperationType,
                    paths: List<String>
                ) = operationDialogRestoreManager.attach(dialog, operationType, paths)
                override fun onShowReadableError(title: String, message: String, technicalDetails: String) {
                    ScrollableTextDialog.show(activity, title, message, technicalDetails)
                }
                override fun onShowError(message: String, details: String?) {
                    if (details != null) {
                        val errorDialog = MaterialAlertDialogBuilder(activity)
                            .setTitle(message)
                            .setMessage(details)
                            .setPositiveButton(R.string.ok, null)
                            .create()
                        DialogKeyboardDelegate.applyTo(errorDialog) {
                            errorDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
                        }
                        errorDialog.showBoundToHost(activity)
                    } else {
                        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                    }
                }
                override fun onHostKeyMismatch(expected: String, actual: String, onDeclined: () -> Unit): Boolean {
                    recoveryPrompters.hostKey.offer(activity, lifecycleScope, expected, actual, onDeclined)
                    return true
                }
                override fun onResourcePinRefused(
                    resourceId: Long?,
                    onAccepted: () -> Unit,
                    onDeclined: () -> Unit,
                ): Boolean = recoveryPrompters.resourcePin.offer(
                    activity = activity,
                    scope = lifecycleScope,
                    resourceId = resourceId,
                    onAccepted = onAccepted,
                    onCancelled = {
                        Toast.makeText(activity, R.string.error_network_pin_refused, Toast.LENGTH_LONG).show()
                    },
                    onUnavailable = onDeclined,
                )
                override fun onFolderPickerRequested(
                    operationType: FileOperationType, sourceFiles: List<File>, sourceCredentialsId: String?,
                    resourceType: ResourceType, resource: MediaResource, dirItems: List<MediaFile>
                ) = folderPickerHandler.requestFolderPick(operationType, sourceFiles, sourceCredentialsId, resourceType, resource, dirItems)
                override fun onSortOperationSuccess(count: Int) {
                    reviewRequestManager.onSortOperationSuccess(activity, count)
                }
                override fun onBackgroundTransferProgress(label: String?) {
                    binding.tvTransferIndicator.isVisible = label != null
                    if (label != null) {
                        binding.tvTransferIndicator.text = label
                        // The label already states operation, percent and file, so the description
                        // wraps it rather than replacing it - TalkBack reads only the description.
                        binding.tvTransferIndicator.contentDescription =
                            activity.getString(R.string.browse_transfer_indicator_action, label)
                    }
                    BrowseEdgeToEdgeHelper.applyBottomInsets(binding)
                }
            }
        )
        binding.tvTransferIndicator.setOnClickListener { fileOperationsManager.reattachTransferDialog() }

        // S1326: the undo path runs in the ViewModel but the transfer coordinator is Activity-scoped.
        // A function closes that gap without the ViewModel holding the Activity-bound manager itself.
        viewModel.directoryUndoTransfer = { treePaths, destinationParent ->
            fileOperationsManager.enqueueDirectoryUndoTransfer(treePaths, destinationParent)
        }

        folderPickerHandler = BrowseFolderPickerHandler(
            activity = activity,
            coroutineScope = lifecycleScope,
            settingsRepository = settingsRepository,
            fileOperationsManager = fileOperationsManager,
            unifiedFileOperationHandler = unifiedFileOperationHandler,
            restrictedTreeTargetPolicy = restrictedTreeTargetPolicy,
            onLaunchPicker = { initialUri -> launcherManager.folderPickerLauncher.launch(initialUri) }
        )

        utilityManager = BrowseUtilityManager(activity)
        smallControlsManager = BrowseSmallControlsManager(binding)

        sortMenuManager = BrowseSortMenuManager(
            context = activity,
            onSortModeSelected = { viewModel.setSortMode(it) },
            onRandomReshuffle = { viewModel.reshuffleRandom() },
            getCurrentSortMode = { viewModel.state.value.sortMode },
            getCurrentResource = { viewModel.state.value.resource }
        )

        archiveDialogManager = BrowseArchiveDialogManager(
            context = activity,
            onArchiveRequested = { name, dir -> viewModel.archiveSelectedFiles(name, dir) },
            onCancelArchive = { viewModel.cancelArchive() },
            onExtractArchive = { viewModel.extractArchive(it) },
            onExtractArchiveWithPassword = { file, password -> viewModel.extractArchiveWithPassword(file, password) },
            onCancelExtraction = { viewModel.cancelExtraction() },
            onNavigateToFolder = { viewModel.navigateToFolder(it, stateManager.captureScrollPosition()) }
        )

        binaryFileHandler = BrowseBinaryFileHandler(
            activity = activity,
            sendToMenuManager = sendToMenuManager,
            openInHandler = openInShareTargetHandler,
            getSettings = { latestSettings },
            onSelectFile = { viewModel.selectFile(it) },
            onPrepareExtraction = { viewModel.prepareExtraction(it) },
            onShowCopyDialog = { showCopyDialog() },
            onShowMoveDialog = { showMoveDialog() },
            onShowRenameDialog = { showRenameDialog() },
            onShowDeleteConfirmation = { showDeleteConfirmation() },
            binaryFileMenuActions = binaryFileMenuActions,
        )
        // S0183: registerLaunchers MUST run before STARTED; BrowseActivity.onCreate handles it
        // synchronously (this initialize() is invoked from binding.root.post, after RESUMED).

        errorDisplayManager = BrowseErrorDisplayManager(
            activity = activity,
            rootView = binding.root,
            anchorView = binding.layoutOperations,
            settingsRepository = settingsRepository,
            coroutineScope = lifecycleScope,
            onShowCloudAuthDialog = { p -> dialogHelper.showCloudAuthenticationDialog(p,
                viewModel.state.value.resource?.name ?: "", onRemoveResource = { activity.finish() }) },
            onUndoRequested = { viewModel.undoLastOperation() },
            getCurrentCloudProvider = { viewModel.state.value.resource?.cloudProvider },
            recoveryPrompters = recoveryPrompters
        )

        listSubmitManager = BrowseListSubmitManager(
            activity = activity,
            recyclerView = binding.rvMediaFiles,
            adapter = mediaFileAdapter,
            emptyStateView = binding.emptyStateView,
            scrollButtonManager = scrollButtonManager,
            shouldShowEmptyProvider = { viewModel.fileListUiState.value === UiState.Empty },
            savedFolderScrollProvider = { viewModel.getSavedFolderScrollPosition() }
        )
        listSubmitManager.onVisibleRangeChanged = { first, last ->
            viewModel.onVisibleRangeChanged(first, last)
        }
        listSubmitManager.pendingRevealName =
            activity.intent.getStringExtra(BrowseActivity.EXTRA_REVEAL_FILE_NAME)
        listSubmitManager.onRevealed = { file ->
            // Removed once shown, so a recreated screen does not reselect what the user let go of.
            activity.intent.removeExtra(BrowseActivity.EXTRA_REVEAL_FILE_NAME)
            if (file.path !in viewModel.currentSelectedPaths()) viewModel.selectFile(file.path)
        }

        setupRowTouchHandling()

        dragSelectManager = BrowseDragSelectManager(
            recyclerView = binding.rvMediaFiles,
            adapter = mediaFileAdapter,
            viewModel = viewModel,
        ).also { it.setup() }

        lifecycleHelper = BrowseLifecycleHelper(activity = activity, recyclerView = binding.rvMediaFiles,
            adapter = mediaFileAdapter, listSubmitManager = listSubmitManager)

        observerManager = BrowseObserverManager(
            lifecycleOwner = activity,
            activity = activity,
            binding = binding,
            viewModel = viewModel,
            adapter = mediaFileAdapter,
            onUpdateDisplayMode = { mode -> updateDisplayMode(mode) },
            onNotifyRangeChanged = { start, count, payload, source -> scrollButtonManager.notifyItemRangeChangedSafely(start, count, payload, source) },
            getShowPdfThumbnails = showPdfThumbnailsGetter,
            setShowVideoThumbnails = updateShowVideoThumbnails,
            setShowPdfThumbnails = updateShowPdfThumbnails
        ).apply {
            onRetryUnreachable = { buttonCallbacks.onRefreshClicked() }
            onDriveSignIn = { cloudAuthManager.launchGoogleSignIn() }
        }

        eventHandler = BrowseEventHandler(
            activity = activity,
            viewModel = viewModel,
            errorDisplayManager = errorDisplayManager,
            archiveDialogManager = archiveDialogManager,
            resourceOpsMenuManager = resourceOpsMenuManager,
            permissionRequestLauncher = launcherManager.permissionRequestLauncher,
            playerActivityLauncher = launcherManager.playerActivityLauncher,
            onShowCloudAuthDialog = { p -> dialogHelper.showCloudAuthenticationDialog(p,
                viewModel.state.value.resource?.name ?: "", onRemoveResource = { activity.finish() }) },
            skipAvailabilityCheck = isSkipAvailabilityCheck,
            onScrollToFile = { fileName ->
                val idx = viewModel.state.value.mediaFiles.indexOfFirst { it.name == fileName }
                if (idx >= 0) binding.rvMediaFiles.post { binding.rvMediaFiles.scrollToPosition(idx) }
            }
        )

        blackScreenManager = BlackScreenOverlayManager(
            WeakReference(activity),
            SystemBarsManager(activity),
            headingProviderLazy = object : Lazy<DimHeadingProvider> {
                override fun get(): DimHeadingProvider =
                    EntryPoints.get(activity.applicationContext, DimClockEntryPoint::class.java)
                        .dimHeadingProvider()
            },
        )

        buttonSetupHelper = BrowseButtonSetupHelper(
            binding = binding,
            adapter = mediaFileAdapter,
            scrollButtonManager = scrollButtonManager
        )
        eventHandler.onBeforeLaunchPlayer = { buttonSetupHelper.dismissSearchKeyboard() }

        updateSortButton(viewModel.state.value.sortMode)
        binding.btnSort.setOnClickListener { UserActionLogger.logButtonClick("SortButton", "BrowseActivity"); sortMenuManager.showSortPopupMenu(binding.btnSort) }

        buttonCallbacks = object : BrowseButtonSetupHelper.ButtonCallbacks {
            override fun onFilterClicked() = dialogHelper.showFilterDialog(
                viewModel.state.value.filter,
                allowedFilterTypes(),
                viewModel.state.value.filteredOutCount
            )

            // S2171 §5.2: live in-memory narrowing on the value already used by the extended
            // filter dialog - one input, no second re-read of the resource (BrowseSortFilterManager
            // fast-paths setFilter through the in-memory cache).
            override fun onSearchQueryChanged(query: String) {
                val updated = (viewModel.state.value.filter ?: FileFilter()).copy(nameContains = query.ifBlank { null })
                viewModel.setFilter(if (updated.isEmpty()) null else updated)
            }
            override fun onRefreshClicked() {
                // S1323: sole owner of the failure-cache reset. The refresh button and the
                // pull-to-refresh gesture both land here, and only an explicit gesture means
                // "re-check the files that failed" - an observer-driven reload does not.
                saveCurrentFolderScrollPosition()
                VideoPlaybackFailureSessionCache.clearAll()
                NetworkFileDataFetcher.clearFailedVideoCache()
                mediaFileAdapter.incrementRefreshVersion(); viewModel.reloadFiles()
            }
            override fun onToggleViewClicked() = viewModel.toggleDisplayMode()
            override fun onSelectAllClicked() = performSelectAllWithToast()
            override fun onDeselectAllClicked() = viewModel.clearSelection()
            override fun onCopyClicked() = showCopyDialog()
            override fun onMoveClicked() = showMoveDialog()
            override fun onRenameClicked() = showRenameDialog()
            override fun onDeleteClicked() = showDeleteConfirmation()
            override fun onUndoClicked() = viewModel.undoLastOperation()
            override fun onShareClicked() {
                val state = viewModel.state.value
                val resource = state.resource ?: return
                val settings = latestSettings ?: return
                fileOperationsManager.sendFilesToMenu(
                    state.mediaFiles.filter { it.path in state.selectedFiles }, resource, settings
                )
            }
            override fun onArchiveClicked() {
                val state = viewModel.state.value
                val currentDir = state.currentPath ?: state.resource?.path ?: ""
                // A virtual:// aggregate has no folder to write into; offer the registered destinations instead.
                if (VirtualPathUtils.isVirtualPath(currentDir)) {
                    showArchiveDestinationPicker()
                } else {
                    archiveDialogManager.showArchiveConfigurationDialog(
                        currentDir, state.selectedFiles, state.mediaFiles
                    )
                }
            }
            override fun onCompareClicked() {
                val state = viewModel.state.value
                val pair = ComparePhotoPolicy.selectBrowsePair(state.mediaFiles, state.selectedFiles)
                if (pair == null) {
                    Toast.makeText(activity, R.string.compare_requires_two_images, Toast.LENGTH_SHORT).show()
                    return
                }
                val intent = com.sza.fastmediasorter.ui.compare.PhotoCompareActivity.createIntent(
                    context = activity,
                    first = pair.first,
                    second = pair.second,
                    fallbackResourceId = state.resource?.id,
                )
                activity.startActivity(intent)
            }
            override fun onPlayClicked() = startSlideshow()
            override fun onPlayRandomClicked() = startRandomPlay()
            override fun onRetryClicked() {
                saveCurrentFolderScrollPosition()
                viewModel.clearError()
                viewModel.reloadFiles()
            }
            override fun onStopScanClicked() {
                viewModel.cancelScan(forceCancel = true)
                Toast.makeText(activity, activity.getString(R.string.scan_stopped, viewModel.state.value.mediaFiles.size), Toast.LENGTH_SHORT).show()
            }
            override fun onCreateFolderClicked() {
                resourceOpsMenuManager.showCreateFolderDialog(viewModel)
            }
            override fun onCreateTextNoteClicked() {
                resourceOpsMenuManager.showCreateTextNoteDialog(viewModel)
            }
            override fun onCreateDrawingClicked() {
                resourceOpsMenuManager.showCreateDrawingDialog(viewModel)
            }
            override fun isAudioOnlyResource() = viewModel.state.value.resource?.isAudioOnly() == true
            override fun onMicRecordTouchDown() = activity.onMicRecordTouchDown()
            override fun onMicRecordTouchUp() = activity.onMicRecordTouchUp()
            override fun onMicRecordSingleTap() = activity.onMicRecordSingleTap()
            override fun onResourceOpsClicked(anchor: android.view.View) {
                showBrowseResourceOpsMenu(anchor)
            }
        }
        buttonSetupHelper.setupAllButtons(buttonCallbacks)

        // Warm up the cache used by onOverflowMenuClick for synchronous access. Bound to the STARTED
        // lifecycle so the DataStore/Room upstreams stop collecting while BrowseActivity sits stopped in
        // the back stack (they re-collect and refresh on restart).
        activity.collectOnLifecycle(settingsRepository.getSettings()) { latestSettings = it }
        activity.collectOnLifecycle(getDestinationsUseCase()) { latestHasDestinations = it.isNotEmpty() }
        activity.collectOnLifecycle(
            viewModel.settings.map { it.enableCopying to it.enableMoving }.distinctUntilChanged()
        ) { (copyEnabled, moveEnabled) ->
            mediaFileAdapter.setTransferEnabled(copyEnabled, moveEnabled)
            stateUiUpdater.refreshSelectionPanel(viewModel.state.value)
        }

        buttonSetupHelper.updateToolbarButtonLabels(activity.resources.configuration)

        // S0189: wire notifyCreatedForOpen so the editor opens immediately after text note creation
        viewModel.setOpenNoteCallback { createdPath ->
            viewModel.openTextNoteInEditor(createdPath)
        }
        viewModel.setOpenDrawingCallback { createdPath ->
            viewModel.openDrawingInEditor(createdPath)
        }

        // Last on purpose: setupViews() runs after RESUMED, so this collector fires at once and the
        // reopened dialog needs the managers built above.
        activity.collectOnLifecycle(viewModel.state) { restoreOperationDialog(it.mediaFiles) }
    }

    /**
     * S2369: the types the extended filter dialog may offer for the open resource. A folder reached
     * through the permission-narrowed provider cannot return documents at all, so offering their boxes
     * - ticked, as the dialog does by default - makes the control promise what the list then denies.
     */
    private fun allowedFilterTypes(): Set<MediaType>? {
        val resource = viewModel.state.value.resource ?: return null
        return when {
            LimitedStorageReach.isReachLimited(activity, resource) -> {
                LimitedStorageReach.narrowToReachable(resource.supportedMediaTypes)
            }
            else -> resource.supportedMediaTypes
        }
    }

    /**
     * S0293 Bug A: single delegation point for the per-row ⋮ overflow menu, called both by
     * tap on the row's overflow button and by mouse-context-menu (right click) on the row.
     * Previously the latter routed into [resourceOpsMenuManager] without per-file callbacks,
     * hiding the "Open in new window" action and showing resource-level items unrelated to
     * the clicked file.
     *
     * First-frame edge case (settings cache not yet populated): silently skip the tap.
     */
    fun dispatchBrowserCommandId(commandId: String, focused: android.view.View?): Boolean =
        if (commandId == "browser.context_menu") {
            showFocusedFileContextMenu(focused)
        } else {
            keyboardNavigationManager.dispatchCommandId(commandId)
        }

    /**
     * INPUT-PARITY `context` for gamepad Y and TV remote Menu: long-click on a row means range
     * selection here, so the menu is opened directly for the row that contains [focused].
     */
    fun showFocusedFileContextMenu(focused: android.view.View?): Boolean {
        val recycler = binding.rvMediaFiles
        val row = focused?.let { recycler.findContainingItemView(it) }
        val file = row?.let { mediaFileAdapter.currentList.getOrNull(recycler.getChildAdapterPosition(it)) }
        if (row != null && file != null) showPerFileOverflowMenu(row, file)
        return file != null
    }

    private fun showPerFileOverflowMenu(anchor: android.view.View, file: MediaFile) {
        val settings = latestSettings ?: return
        val currentState = viewModel.state.value
        // S0293: OR-compose persistent preference with runtime capability so DeX entry on phones
        // exposes the per-file "Open in new window" without requiring the user to flip the setting.
        val effectiveSettings = if (settings.allowSeparateWindow) {
            settings
        } else if (MultiWindowCapabilityDetector.isMultiWindowActiveNow(activity)) {
            settings.copy(allowSeparateWindow = true)
        } else {
            settings
        }
        // S1019/S2566: resolve through the shared write-policy helper, never `isReadOnly` alone.
        // The bare flag drops the probe half, so an unwritable local/cloud folder and every
        // stream offered move/rename/delete here while the row's own buttons, already resolved
        // through the helper, correctly hid them.
        val canWrite = currentState.resource?.allowsChangingListedFiles() == true
        browseFileOverflowMenuManager.showFor(
            anchor = anchor,
            menuContext = com.sza.fastmediasorter.ui.browse.helpers.BrowseFileMenuContext(
                file = file,
                siblings = currentState.mediaFiles,
                resourceId = currentState.resource?.id,
                appSettings = effectiveSettings,
                isWritable = canWrite,
                hasDestinations = latestHasDestinations,
                isGridMode = mediaFileAdapter.isInGridMode,
            ),
            actions = buildFileMenuActions(currentState, effectiveSettings),
        )
    }

    /**
     * S2533: the row's callback set, built outside the function that shows the menu so the swipe
     * gesture can invoke the same named callback the matching menu item invokes (ADR-1) - the delete
     * confirmation and the «Send to..» receiver menu stay single-sourced.
     */
    private fun buildFileMenuActions(
        currentState: BrowseState,
        effectiveSettings: AppSettings,
    ): BrowseFileMenuActions =
        BrowseFileMenuActions(
            onCopy = { f -> showCopyDialog(setOf(f.path)) },
            onMove = { f -> showMoveDialog(setOf(f.path)) },
            onRename = { f -> showRenameDialog(setOf(f.path)) },
            onDelete = { f -> showDeleteConfirmation(setOf(f.path)) },
            onMoveUp = if (currentState.sortMode == SortMode.MANUAL) {
                { f -> viewModel.moveFileUp(f) }
            } else null,
            onMoveDown = if (currentState.sortMode == SortMode.MANUAL) {
                { f -> viewModel.moveFileDown(f) }
            } else null,
            onExtractArchive = { f -> viewModel.prepareExtraction(f) },
            onFavorite = { f -> viewModel.toggleFavorite(f) },
            onSendTo = { f ->
                val resource = viewModel.state.value.resource
                if (resource != null) {
                    fileOperationsManager.sendFilesToMenu(listOf(f), resource, effectiveSettings)
                }
            },
            onInfo = { f -> showFileInfoDialog(f) },
            onEditMetadata = { f -> showMetadataEditDialog(listOf(f)) },
            onDrawOverlay = { f -> launchPlayerWithDrawOverlay(f) },
            onSearchYoutubeMusic = { f -> searchYoutubeMusicForFile(f) },
            onOpenInPlayer = { f -> openFileRespectingContainers(f) },
            onOpenInNewWindow = { f -> eventHandler.openPlayerInNewWindow(f) },
            onEncryptFileDo = { f ->
                val state = viewModel.state.value
                val folder = state.currentPath ?: state.resource?.path
                browseFdSecManager.encrypt(lifecycleScope, f, folder) {
                    viewModel.clearUndoOperation()
                    viewModel.reloadFiles()
                }
            },
            onDecryptFileDo = { f ->
                val state = viewModel.state.value
                val folder = state.currentPath ?: state.resource?.path
                browseFdSecManager.decrypt(lifecycleScope, f, folder) {
                    viewModel.clearUndoOperation()
                    viewModel.reloadFiles()
                }
            },
        )

    /**
     * S3382: a `.fd-sec` file opens as the media it holds - password, decrypt into the app's private
     * cache, then a one-file viewer over the recovered copy. Anything else goes straight through, so
     * nothing changes for a file that is not a container.
     */
    fun openFileRespectingContainers(file: MediaFile) {
        if (browseFdSecManager.isContainer(file)) {
            browseFdSecManager.openAsMedia(lifecycleScope, file)
        } else {
            viewModel.openFile(file)
        }
    }

    fun dropViewedFdSecCopies() = browseFdSecManager.dropViewedCopies(lifecycleScope)

    /**
     * S0293: re-render the file adapter rows so any `allowSeparateWindow`-gated UI picks up the
     * new runtime capability flag after a multi-window / desktop-mode transition. The dropdown
     * menus already resolve the OR-composition on tap; the observer is also poked so the
     * per-row `⋮` button visibility (gated on `fileOpsInOverflowMenu`) is recomputed with the
     * OR-composed value `persisted || isMultiWindowActiveNow(activity)`.
     */
    fun notifyMultiWindowModeChanged() {
        if (::observerManager.isInitialized) {
            observerManager.notifyMultiWindowModeChanged()
        }
        if (::mediaFileAdapter.isInitialized) {
            mediaFileAdapter.notifyAllItemsChanged()
        }
    }

    private fun showBrowseResourceOpsMenu(anchor: android.view.View) {
        val isScheduleEnabled = isBrowseAutomationSettingsEnabled()
        lifecycleScope.launch {
            val isDestinationsFull = runCatching { getDestinationsUseCase.isDestinationsFull() }
                .onFailure { it.warnUnlessCancellation("showBrowseResourceOpsMenu: isDestinationsFull failed") }
                .getOrDefault(false)
            val settings = settingsRepository.getSettings().first()
            val isCameraVisible = BrowseStateUiUpdater.isCameraCaptureVisible(viewModel.state.value, settings) &&
                (passthroughProvider?.isAvailable(activity) == true ||
                    BrowseCameraCaptureManager.hasCameraHandler(activity))
            // S0371: video-capture command - media-type gate AND a system video-capture handler.
            val isVideoVisible = BrowseStateUiUpdater.isVideoCaptureVisible(viewModel.state.value, settings) &&
                BrowseCameraCaptureManager.hasVideoCaptureHandler(activity)
            val resourceId = viewModel.state.value.resource?.id
            resourceOpsMenuManager.onEditMetadata = {
                val state = viewModel.state.value
                val selected = state.mediaFiles.filter { it.path in state.selectedFiles }
                if (selected.isNotEmpty()) {
                    showMetadataEditDialog(selected)
                }
            }
            resourceOpsMenuManager.onAutoSortRules = if (resourceId != null) {
                { openAutoSortRules(resourceId) }
            } else null
            resourceOpsMenuManager.showMenu(
                anchor = anchor,
                viewModel = viewModel,
                isScheduleEnabled = isScheduleEnabled,
                onAutomateSource = if (isScheduleEnabled && resourceId != null) {
                    { openLegacyBrowseSettings(resourceId) }
                } else null,
                onAddToDestinations = { viewModel.addCurrentResourceAsDestination() },
                onArchive = { showArchiveDestinationPicker() },
                isDestinationsFull = isDestinationsFull,
                onCameraCapture = { activity.onCameraCaptureClicked() },
                isCameraVisible = isCameraVisible,
                onVideoCapture = { activity.onVideoCaptureClicked() },
                isVideoVisible = isVideoVisible,
                allowSeparateWindow = settings.allowSeparateWindow || MultiWindowCapabilityDetector.isMultiWindowActiveNow(activity),
                openBrowseInNewWindow = if (settings.allowSeparateWindow || MultiWindowCapabilityDetector.isMultiWindowActiveNow(activity)) {
                    { id -> eventHandler.openBrowseInNewWindow(id) }
                } else null,
                isAudioOnly = viewModel.state.value.resource?.isAudioOnly() == true,
                onBlackScreenClicked = if (mediaCapabilities.supportsAudio) { { blackScreenManager.show() } } else null,
                // S0374: surface top-bar commands that overflowed off the bar, routed to their actions.
                isOverflowed = { id -> commandOverflowManager.isOverflowed(id) },
                callbacks = buttonCallbacks,
                onSortClicked = { sortMenuManager.showSortPopupMenu(binding.btnSort) }
            )
        }
    }

    private fun isBrowseAutomationSettingsEnabled(): Boolean {
        return BuildConfig.ENABLE_SCHEDULED_OPERATIONS && viewModel.scheduledOperationsEnabled
    }

    private fun openLegacyBrowseSettings(resourceId: Long) {
        // S3365: the create-from-Browse action opens the program screen, which consumes the same
        // source-resource extra the settings activity used to.
        activity.startActivity(
            Intent(activity, ScheduledOperationsActivity::class.java).apply {
                putExtra(ScheduledOperationsActivity.EXTRA_SOURCE_RESOURCE_ID, resourceId)
            }
        )
    }

    private fun openAutoSortRules(resourceId: Long) {
        val proof = (activity as? SourcePinProofHost)?.sourcePinProofFor(resourceId)
        activity.startActivity(
            AutoSortRulesActivity.createIntent(
                context = activity,
                sourceResourceId = resourceId,
                pinProof = proof,
            )
        )
    }

    private fun setupRowTouchHandling() {
        val callback = BrowseFileRowTouchCallback(
            adapter = mediaFileAdapter,
            onDragComplete = { orderedPaths -> viewModel.saveManualOrder(orderedPaths) },
            fileAt = { position -> mediaFileAdapter.currentList.getOrNull(position) },
            resolveSwipe = { file, direction -> resolveRowSwipe(file, direction) },
            onSwipeAction = { file, action -> dispatchRowSwipe(file, action) },
        )
        val touchHelper = ItemTouchHelper(callback).also { it.attachToRecyclerView(binding.rvMediaFiles) }
        mediaFileAdapter.setDragStartListener(object : MediaFileAdapter.DragStartListener {
            override fun onStartDrag(viewHolder: RecyclerView.ViewHolder) { touchHelper.startDrag(viewHolder) }
        })
        updateDragHandleVisibility(viewModel.state.value.sortMode)
    }

    /**
     * S2533: the layout question is asked of the live layout manager rather than of `DisplayMode`,
     * because a LIST resource is laid out multi-column on wide screens, tablets and TV, where drag
     * already owns all four directions (ADR-3). The test is the manager's type and not its span,
     * because [BrowseFileRowTouchCallback] hands drag all four directions under any
     * `GridLayoutManager` - a one-column grid included, which GRID mode reaches on a narrow phone.
     */
    private fun resolveRowSwipe(
        file: MediaFile,
        direction: BrowseSwipeDirection,
    ): BrowseSwipeAction? {
        val settings = latestSettings ?: return null
        val state = viewModel.state.value
        val resolved = browseSwipeActionResolver.resolve(
            file = file,
            direction = direction,
            settings = settings,
            resource = state.resource,
            hasDestinations = latestHasDestinations,
            isHorizontalAxisFree = binding.rvMediaFiles.layoutManager !is GridLayoutManager,
            isSelectionActive = state.selectedFiles.isNotEmpty(),
        )
        return resolved
    }

    /** ADR-1: the gesture runs the row menu's own callback, never a second path to the operation. */
    private fun dispatchRowSwipe(
        file: MediaFile,
        action: BrowseSwipeAction,
    ) {
        val settings = latestSettings ?: return
        val actions = buildFileMenuActions(viewModel.state.value, settings)
        when (action) {
            BrowseSwipeAction.COPY -> actions.onCopy(file)
            BrowseSwipeAction.MOVE -> actions.onMove(file)
            BrowseSwipeAction.RENAME -> actions.onRename(file)
            BrowseSwipeAction.DELETE -> actions.onDelete(file)
            BrowseSwipeAction.FAVORITE -> actions.onFavorite?.invoke(file)
            BrowseSwipeAction.SEND_TO -> actions.onSendTo?.invoke(file)
            BrowseSwipeAction.INFO -> actions.onInfo?.invoke(file)
            BrowseSwipeAction.OPEN_IN_PLAYER ->
                actions.onOpenInPlayer?.invoke(file)
            BrowseSwipeAction.EXTRACT_ARCHIVE ->
                actions.onExtractArchive?.invoke(file)
            BrowseSwipeAction.NONE -> Unit
        }
    }

    fun updateSortButton(sortMode: SortMode) {
        val tintColor = binding.btnSort.currentTextColor
        val sortIconRes = BrowseSortMenuManager.getSortModeIconRes(sortMode) ?: 0
        binding.btnSort.text = sortMenuManager.getSortModeShortName(sortMode)
        binding.btnSort.setCompoundDrawablesRelativeWithIntrinsicBounds(sortIconRes, 0, R.drawable.ic_arrow_drop_down, 0)
        binding.btnSort.compoundDrawablePadding =
            if (sortIconRes != 0) activity.resources.getDimensionPixelSize(R.dimen.layout_spacing_normal) else 0
        TextViewCompat.setCompoundDrawableTintList(binding.btnSort, ColorStateList.valueOf(tintColor))
    }

    fun updateDragHandleVisibility(sortMode: SortMode) {
        mediaFileAdapter.showDragHandles(sortMode == SortMode.MANUAL)
    }

    private fun performSelectAllWithToast() {
        val n = viewModel.state.value.mediaFiles.size
        viewModel.selectAll()
        if (n > 0) Toast.makeText(activity,
            activity.resources.getQuantityString(R.plurals.selected_n_files, n, n), Toast.LENGTH_SHORT).show()
    }

    /**
     * @param overridePaths When non-null, operates on this exact set instead of the current
     *   selection. Used by the per-file overflow menu to target a single file without
     *   mutating the shared multiselect state.
     */
    private fun showRenameDialog(overridePaths: Set<String>? = null) {
        val state = viewModel.state.value
        if (state.resource?.isReadOnly == true) return Toast.makeText(activity, R.string.error_read_only, Toast.LENGTH_SHORT).show()
        val selectedPaths = overridePaths ?: viewModel.currentSelectedPaths()
        val targets = state.mediaFiles.filter { it.path in selectedPaths }
        if (targets.any {
                !com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperationPolicy.supports(
                    com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperation.RENAME,
                    it
                )
            }
        ) {
            Timber.i("showRenameDialog: refused for system folder")
            return
        }
        dialogHelper.showRenameDialog(targets)
    }

    /**
     * @param overridePaths When non-null, operates on this exact set instead of the current
     *   selection. Used by the per-file overflow menu to target a single file without
     *   mutating the shared multiselect state.
     */
    private fun showDeleteConfirmation(overridePaths: Set<String>? = null, restoring: Boolean = false) {
        val state = viewModel.state.value
        val resource = state.resource
        if (resource?.isReadOnly == true) return Toast.makeText(activity, R.string.error_read_only, Toast.LENGTH_SHORT).show()
        val selectedPaths = overridePaths ?: viewModel.currentSelectedPaths()
        val sel = state.mediaFiles.filter { it.path in selectedPaths }
        if (sel.any {
                !com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperationPolicy.supports(
                    com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperation.DELETE,
                    it
                )
            }
        ) {
            Timber.i("showDeleteConfirmation: refused for system folder")
            return
        }
        // Forward overridePaths so the dialog callback can target exactly these files
        // without touching the global multiselect (per-file overflow menu use case).
        lifecycleScope.launch {
            val saved = viewModel.getSettings()
            // A restored dialog must come back as a question: the no-confirmation path would delete without a tap.
            val settings = if (restoring) saved.copy(enableSafeMode = true, confirmDelete = true) else saved
            dialogHelper.showDeleteConfirmation(sel, resource, settings, overridePaths)
                ?.let { operationDialogRestoreManager.attach(it, FileOperationType.DELETE, selectedPaths) }
        }
    }

    private fun restoreOperationDialog(listedFiles: List<MediaFile>) {
        val draft = operationDialogRestoreManager.takeRestorable(listedFiles) ?: return
        val paths = draft.paths.toSet()
        when (draft.operation) {
            FileOperationType.COPY -> showCopyDialog(paths)
            FileOperationType.MOVE -> showMoveDialog(paths)
            // A null override means "the current selection", which the confirmed delete then also clears.
            FileOperationType.DELETE ->
                showDeleteConfirmation(paths.takeIf { it != viewModel.currentSelectedPaths() }, restoring = true)
            else -> Timber.w("restoreOperationDialog: no dialog to restore for %s", draft.operation)
        }
    }

    /**
     * @param overridePaths When non-null, operates on this exact set instead of the current
     *   selection. Used by the per-file overflow menu to target a single file without
     *   mutating the shared multiselect state.
     */
    private fun showCopyDialog(overridePaths: Set<String>? = null) {
        val state = viewModel.state.value
        val resource = state.resource ?: return Toast.makeText(activity, R.string.toast_resource_not_loaded, Toast.LENGTH_SHORT).show()
        // The single funnel for keyboard, row, binary-file and bar entries, so one check covers them all.
        if (!viewModel.settings.value.enableCopying) return Timber.i("showCopyDialog: refused, copying is disabled")
        val selectedPaths = overridePaths ?: viewModel.currentSelectedPaths()
        lifecycleScope.launch {
            fileOperationsManager.showCopyDialog(selectedPaths.toList(), state.mediaFiles, resource, viewModel.getSettings())
        }
    }

    /**
     * @param overridePaths When non-null, operates on this exact set instead of the current
     *   selection. Used by the per-file overflow menu to target a single file without
     *   mutating the shared multiselect state.
     */
    private fun showMoveDialog(overridePaths: Set<String>? = null) {
        val state = viewModel.state.value
        val resource = state.resource ?: return Toast.makeText(activity, R.string.toast_resource_not_loaded, Toast.LENGTH_SHORT).show()
        when {
            resource.isReadOnly -> Toast.makeText(activity, R.string.error_read_only, Toast.LENGTH_SHORT).show()
            !viewModel.settings.value.enableMoving -> Timber.i("showMoveDialog: refused, moving is disabled")
            else -> {
                val selectedPaths = overridePaths ?: viewModel.currentSelectedPaths()
                val targets = state.mediaFiles.filter { it.path in selectedPaths }
                if (targets.any {
                        !com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperationPolicy.supports(
                            com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperation.MOVE,
                            it
                        )
                    }
                ) {
                    Timber.i("showMoveDialog: refused for system folder")
                    return
                }
                lifecycleScope.launch {
                    fileOperationsManager.showMoveDialog(
                        selectedPaths.toList(),
                        state.mediaFiles,
                        resource,
                        viewModel.getSettings(),
                    )
                }
            }
        }
    }

    /** Picks destination folder via ARCHIVE-mode picker, then delegates to archiveDialogManager for name prompt + operation. */
    private fun showArchiveDestinationPicker() {
        val state = viewModel.state.value
        val resource = state.resource ?: return Toast.makeText(activity, R.string.toast_resource_not_loaded, Toast.LENGTH_SHORT).show()
        val selectedPaths = state.selectedFiles.toList()
        if (selectedPaths.isEmpty()) return Toast.makeText(activity, R.string.no_files_selected, Toast.LENGTH_SHORT).show()
        // S0266: cloud paths build CloudFileHandle so the display-name (e.g. "MyVideo.mp4") survives into the copy/move operation.
        val mediaFilesByPath = state.mediaFiles.associateBy { it.path }
        val sourceFiles: List<File> = selectedPaths.map { path ->
            val mf = mediaFilesByPath[path]
            if (path.startsWith("cloud://") && mf != null) {
                CloudFileHandle(cloudPath = path, displayName = mf.name, size = mf.size)
            } else {
                File(path)
            }
        }
        lifecycleScope.launch {
            val settings = viewModel.getSettings()
            FileOperationDestinationDialog(
                context = activity,
                operationType = FileOperationType.ARCHIVE,
                sourceFiles = sourceFiles,
                sourceFolderName = resource.name,
                currentResourceId = resource.id,
                currentBrowsePath = state.currentPath,
                sourceCredentialsId = resource.credentialsId,
                fileOperationUseCase = fileOperationUseCase,
                getDestinationsUseCase = getDestinationsUseCase,
                overwriteFiles = false,
                showDetailedErrors = settings.showDetailedErrors,
                onDestinationSelected = { destination ->
                    archiveDialogManager.showArchiveConfigurationDialog(destination.path, state.selectedFiles, state.mediaFiles)
                },
                onComplete = {}
            ).show()
        }
    }

    private fun startSlideshow() {
        val state = viewModel.state.value
        val resource = state.resource
        if (state.mediaFiles.isEmpty()) { Toast.makeText(activity, R.string.toast_no_files_to_play, Toast.LENGTH_SHORT).show(); return }
        val startIndex = when {
            resource?.lastViewedFile != null -> state.mediaFiles.indexOfFirst { it.path == resource.lastViewedFile }
            state.selectedFiles.isNotEmpty() -> state.mediaFiles.indexOfFirst { it.path == state.selectedFiles.first() }
            else -> -1
        }
        val actualIndex = maxOf(0, startIndex)
        val file = state.mediaFiles[actualIndex]
        if (WatchFilePath.isWatchFile(file.path)) {
            // Reached by a key or a gamepad only: the button is hidden for a watch, whose files the browse
            // player cannot walk through.
            viewModel.openFile(file)
            return
        }
        val isDoc = file.type == MediaType.TEXT || file.type == MediaType.PDF || file.type == MediaType.EPUB
        // S0241: VR stack removed - every flavor now routes to the flat PlayerActivity directly
        // via createPanelIntent. The doc branch stays so non-doc media can still pick up the
        // slideshow_mode extra; both branches share the same target activity.
        val intent = if (isDoc) {
            PlayerActivity.createPanelIntent(
                context = activity,
                resourceId = resource?.id ?: 0L,
                initialIndex = actualIndex,
                skipAvailabilityCheck = isSkipAvailabilityCheck,
            ).apply { PlayerActivity.putFileFilterExtras(this, state.filter) }
        } else {
            PlayerActivity.createPanelIntent(
                context = activity,
                resourceId = resource?.id ?: 0L,
                initialIndex = actualIndex,
                skipAvailabilityCheck = isSkipAvailabilityCheck,
            ).apply {
                putExtra("slideshow_mode", true)
                PlayerActivity.putFileFilterExtras(this, state.filter)
            }
        }
        buttonSetupHelper.dismissSearchKeyboard()
        activity.startActivity(intent)
    }

    private fun startRandomPlay() {
        val state = viewModel.state.value
        if (state.mediaFiles.isEmpty()) {
            Toast.makeText(activity, R.string.toast_no_files_to_play, Toast.LENGTH_SHORT).show()
            return
        }
        viewModel.reshuffleRandom()
        val resource = viewModel.state.value.resource
        val intent = PlayerActivity.createPanelIntent(
            context = activity,
            resourceId = resource?.id ?: 0L,
            initialIndex = 0,
            skipAvailabilityCheck = isSkipAvailabilityCheck,
            shuffleOnStart = true,
        ).apply {
            putExtra(
                PlaybackControlPreferences.EXTRA_PLAYBACK_ORDER_OVERRIDE,
                PlaybackOrderMode.SHUFFLE.toPrefsString()
            )
            PlayerActivity.putFileFilterExtras(this, state.filter)
        }
        buttonSetupHelper.dismissSearchKeyboard()
        activity.startActivity(intent)
    }

    /**
     * S0159: Show FileInfoDialog directly from Browse without opening the player.
     * Uses available file metadata; ExoPlayer-enriched duration/resolution are unavailable here.
     */
    private fun showFileInfoDialog(file: MediaFile) {
        val dialog = com.sza.fastmediasorter.ui.dialog.FileInfoDialog(
            context = activity,
            mediaFile = file,
            smbClient = smbClient.get(),
            sftpClient = sftpClient.get(),
            ftpClient = ftpClient.get(),
            credentialsRepository = credentialsRepository.get(),
            unifiedCache = unifiedFileCache,
            audioMetadataLoader = audioMetadataLoader,
        ).apply {
            onMetadataChanged = { viewModel.reloadFiles() }
        }
        dialog.showBoundTo(activity)
    }

    private fun showMetadataEditDialog(files: List<MediaFile>) {
        val resource = viewModel.state.value.resource
        // For local resources, let MediaMetadataRepositoryImpl inspect actual file writability
        // so missing storage access is not masked as an explicitly read-only resource.
        val isReadOnly = if (resource?.type == ResourceType.LOCAL) {
            resource.isReadOnly
        } else {
            !(resource?.allowsChangingListedFiles() ?: true)
        }
        com.sza.fastmediasorter.ui.dialog.MediaMetadataEditDialog(
            context = activity,
            files = files,
            isResourceReadOnly = isReadOnly,
            onSaved = { viewModel.reloadFiles() },
        ).showBoundTo(activity)
    }

    /**
     * S0159: Search YouTube Music directly from Browse using the filename (without extension)
     * as the query - same fallback the player uses when iTunes metadata cache is empty.
     */
    private fun searchYoutubeMusicForFile(file: MediaFile) {
        val query = file.name.substringBeforeLast(".")
        val uri = android.net.Uri.parse("https://music.youtube.com/search?q=${android.net.Uri.encode(query)}")
        val intent = Intent(Intent.ACTION_VIEW, uri)
        try {
            activity.startActivity(intent)
        } catch (e: android.content.ActivityNotFoundException) {
            Toast.makeText(activity, R.string.search_in_youtube_music_no_app, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * S0159: Launch PlayerActivity for a file and immediately activate draw overlay mode.
     * PlayerActivity reads EXTRA_ACTIVATE_DRAW_MODE and calls enterDrawMode() after init.
     */
    private fun launchPlayerWithDrawOverlay(file: MediaFile) {
        val state = viewModel.state.value
        val resource = state.resource ?: return
        if (WatchFilePath.isWatchFile(file.path)) {
            viewModel.openFile(file)
            return
        }
        val index = state.mediaFiles.indexOfFirst { it.path == file.path }.coerceAtLeast(0)
        val intent = PlayerActivity.createPanelIntent(
            context = activity,
            resourceId = resource.id,
            initialIndex = index,
            skipAvailabilityCheck = isSkipAvailabilityCheck,
        ).apply {
            putExtra(PlayerActivity.EXTRA_ACTIVATE_DRAW_MODE, true)
            PlayerActivity.putFileFilterExtras(this, state.filter)
        }
        buttonSetupHelper.dismissSearchKeyboard()
        activity.startActivity(intent)
    }

    private fun toggleCurrentItemSelection(position: Int) {
        if (position in 0 until viewModel.state.value.mediaFiles.size)
            viewModel.selectFile(viewModel.state.value.mediaFiles[position].path)
    }

    private fun playCurrentOrSelected(position: Int) {
        val state = viewModel.state.value
        if (state.selectedFiles.isNotEmpty())
            state.mediaFiles.firstOrNull { it.path in state.selectedFiles }?.let { viewModel.openFile(it) }
        else if (position in 0 until state.mediaFiles.size)
            viewModel.openFile(state.mediaFiles[position])
    }

    /** Saves the current viewport scroll position for the active folder when list contents match it. */
    internal val saveCurrentFolderScrollPosition: () -> Unit = {
        val ready = ::stateManager.isInitialized &&
            ::listSubmitManager.isInitialized &&
            !listSubmitManager.isRestoringFolderScroll
        if (ready) {
            val currentState = viewModel.state.value
            val activeKey = normalizeBrowseFolderKey(currentState.currentPath ?: currentState.resource?.path)
            val matchesListing = currentState.mediaFilesPath == null || activeKey == currentState.mediaFilesPath
            if (currentState.mediaFiles.isNotEmpty() && matchesListing) {
                stateManager.captureScrollPosition()?.let { viewModel.saveFolderScrollPosition(it) }
            }
        }
    }

    private fun updateDisplayMode(mode: DisplayMode) {
        lifecycleScope.launch {
            val settings = settingsRepository.getSettings().first()
            val currentState = viewModel.state.value
            val resource = currentState.resource
            val shouldForceList = resource?.isAudioOnly() == true
            val effectiveMode = if (shouldForceList) DisplayMode.LIST else mode
            val noThumbnails = resource?.disableThumbnails == true
            val iconSize = if (shouldForceList) 48 else if (noThumbnails) 32 else settings.defaultIconSize
            val returnedKey = normalizeBrowseFolderKey(currentState.returnedFolderPath)
            val returnedPos = if (returnedKey != null) {
                currentState.mediaFiles.indexOfFirst {
                    it.isDirectory && normalizeBrowseFolderKey(it.path) == returnedKey
                }
            } else {
                RecyclerView.NO_POSITION
            }
            val fallbackPos = viewModel.getSavedFolderScrollPosition()?.firstVisiblePosition
                ?: RecyclerView.NO_POSITION
            recyclerViewManager.updateDisplayMode(
                mode = effectiveMode,
                iconSize = iconSize,
                showVideoThumbnails = showVideoThumbnailsGetter(),
                isCompactMode = settings.useCompactElements,
                disableThumbnails = noThumbnails,
                fallbackScrollPosition = fallbackPos,
                returnedFolderPosition = returnedPos
            )
            stateUiUpdater.currentDisplayMode = effectiveMode
            updateToggleViewAvailability(shouldForceList)
            scrollButtonManager.scheduleVisibilityUpdate(mediaFileAdapter.itemCount)
        }
    }

    private fun updateToggleViewAvailability(shouldDisable: Boolean) {
        binding.btnToggleView.apply {
            isEnabled = !shouldDisable
            alpha = if (shouldDisable) 0.4f else 1.0f
            // Showing the toggle belongs to the overflow pass alone: un-hiding it here after a pass had
            // moved it into the menu widened the bar and cut the Help button off the screen edge.
            if (shouldDisable) visibility = android.view.View.GONE
        }
        commandOverflowManager.setFeatureEligibility(R.id.btnToggleView, !shouldDisable)
        commandOverflowManager.recompute()
    }

    private fun updatePathButton(state: com.sza.fastmediasorter.ui.browse.BrowseState) {
        val sub = state.isSubfolderMode && state.currentPath != null
        binding.btnPath.visibility = if (sub) android.view.View.VISIBLE else android.view.View.GONE
        if (sub) {
            // The listener re-reads the path on tap instead of closing over `state`: emissions that
            // only toggle visibility must not leave the menu showing a path the user has left.
            binding.btnPath.setOnClickListener {
                val (resourceName, folders) = viewModel.getBreadcrumbParts()
                pathMenuManager.showPathMenu(binding.btnPath, resourceName, folders) { depth ->
                    viewModel.navigateToDepth(depth)
                }
            }
        }
    }

    private fun launchEditResource(resourceId: Long) {
        launcherManager.editResourceLauncher.launch(ResourceEditorActivity.createEditIntent(activity, resourceId))
    }

    fun forceUpdateDisplayMode(mode: DisplayMode) = updateDisplayMode(mode)
}
