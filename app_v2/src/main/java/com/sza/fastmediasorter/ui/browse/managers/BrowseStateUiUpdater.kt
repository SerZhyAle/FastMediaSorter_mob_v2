package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import android.view.View
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.UnitSystemEntryPoint
import com.sza.fastmediasorter.core.util.StoragePermissionRule
import com.sza.fastmediasorter.data.local.LocalMediaScanner
import com.sza.fastmediasorter.databinding.ActivityBrowseBinding
import com.sza.fastmediasorter.domain.compare.ComparePhotoPolicy
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SyntheticResourceIds
import com.sza.fastmediasorter.domain.model.allowsChangingListedFiles
import com.sza.fastmediasorter.domain.model.allowsWriteOperations
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.BrowseViewModel
import com.sza.fastmediasorter.ui.browse.MediaFileAdapter
import com.sza.fastmediasorter.ui.main.helpers.ResourcePasswordManager
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.util.DrawingTargetPolicy
import com.sza.fastmediasorter.util.LimitedStorageReach
import com.sza.fastmediasorter.util.TextNoteTargetPolicy
import com.sza.fastmediasorter.util.VirtualPathUtils
import com.sza.fastmediasorter.utils.bindFoldableText
import com.sza.fastmediasorter.utils.clearBadge
import com.sza.fastmediasorter.utils.setBadgeText
import dagger.hilt.android.EntryPointAccessors

/**
 * Applies BrowseState changes to the UI: filter badge, selection panel, display mode,
 * breadcrumb, and resource action button.
 *
 * Extracted from BrowseActivity.observeData() state collector (Wave 1.5 decomposition - IV.1).
 */
class BrowseStateUiUpdater(
    private val activity: Activity,
    private val binding: ActivityBrowseBinding,
    private val adapter: MediaFileAdapter,
    private val viewModel: BrowseViewModel,
    private val passwordManager: ResourcePasswordManager,
    private val smallControlsManager: BrowseSmallControlsManager,
    private val onUpdateDisplayMode: suspend (DisplayMode) -> Unit,
    private val onUpdateBreadcrumb: (BrowseState) -> Unit,
    private val onBuildResourceInfo: (BrowseState) -> String,
    private val onLaunchEditResource: (Long) -> Unit,
    private val onUpdateToggleViewAvailability: (Boolean) -> Unit,
    // S0374: report runtime-gated command eligibility + request an overflow recompute.
    private val setCommandEligibility: (Int, Boolean) -> Unit = { _, _ -> },
    private val onRecomputeOverflow: () -> Unit = {}
) {
    /** Cached display mode to avoid redundant updates. */
    var currentDisplayMode: DisplayMode? = null

    /** Cached audio-only mode to force layout refresh when resource changes. */
    var currentAudioOnlyMode: Boolean? = null

    /** Cached no-thumbnail flag - grid span count differs for the no-thumbnail "plank" layout (S0419). */
    private var currentDisableThumbnails: Boolean? = null

    /**
     * Whether this screen shows the limited-reach sentence; null until the first limited folder asks.
     * Decided once per screen, so the sentence that appeared on the first visit stays for that visit
     * while every later visit, to any folder, sees the watermark already set.
     */
    private var reachNoticeOnThisScreen: Boolean? = null

    // S5416: what the user unfolded stays unfolded across the state redraws of this screen.
    private var resourceInfoExpanded = false
    private var filterWarningExpanded = false

    // S2795: built by hand rather than by Hilt, so it reaches the format seam the way the project's
    // other out-of-graph surfaces do. The system itself is read per call, so a switched setting shows
    // the next time the strip is redrawn.
    private val unitSeam: UnitSystemEntryPoint by lazy {
        EntryPointAccessors.fromApplication(activity.applicationContext, UnitSystemEntryPoint::class.java)
    }

    /**
     * Apply all UI changes derived from the current [state].
     * Called from the state collector inside observeData().
     */
    suspend fun onStateChanged(state: BrowseState) {
        updateFilterBadge(state)
        updateSelectionPanel(state)
        updateDisplayModeIfNeeded(state)
        updatePlayRandomButtonVisibility(state)
        adapter.setUseCompactElements(state.useCompactElements)
        applySmallControls(state)
        onUpdateBreadcrumb(state)
        updateCreateFolderButtonVisibility(state)
        updateResourceActionButton(state)
        // S0374: re-partition the bar after every state-driven visibility change (final step).
        onRecomputeOverflow()
    }

    private suspend fun updateFilterBadge(state: BrowseState) {
        val filter = state.filter
        val resource = state.resource

        val isUserFilter = isActiveUserFilter(filter, resource)

        // S1685: `isUserFilter` already requires a non-null filter, so a second null check was dead code
        // the compiler reported on every build; carrying the value instead keeps the non-null type.
        val activeFilter = filter?.takeIf { isUserFilter }

        // S2369: the strip is the only line above the list that can speak, and a folder reached through
        // the narrowed provider has to say so even while a filter is on - the two statements are both
        // true, and dropping either one leaves the screen claiming something it cannot deliver.
        val lines = mutableListOf<String>()
        if (resource != null && LimitedStorageReach.isReachLimited(activity, resource) && claimReachNotice()) {
            // A virtual aggregate is not a folder the user connected, so it gets its own sentence -
            // telling someone to "add this folder again" would name something they never added.
            // For a real folder the advice has to name the cheapest route that exists on THIS build:
            // where S2370's "Reconnect resource" row is offered, sending the user to add the folder
            // again would cost them the favorites, schedules and PIN that reconnecting keeps. The row
            // is keyed off `isDirectFileAccessUnobtainable`, so this asks the same question rather
            // than its own - a warning that named an absent menu item would be the next lie.
            lines.add(
                when {
                    VirtualPathUtils.isVirtualPath(resource.path) ->
                        activity.getString(R.string.storage_reach_limited_virtual)
                    StoragePermissionRule.isDirectFileAccessUnobtainable(activity) ->
                        activity.getString(R.string.storage_reach_limited_browse_reconnect)
                    else -> activity.getString(R.string.storage_reach_limited_browse)
                }
            )
        }
        if (activeFilter != null) {
            // S1272: Browse spells the active filter out under the toolbar, the way Main already does.
            // The badge stays alongside it - a count at a glance, the detail underneath.
            describeFilter(activeFilter).takeIf { it.isNotEmpty() }?.let { summary ->
                lines.add(activity.getString(R.string.filters_active, summary))
            }
            binding.btnFilter.setBadgeText(activeFilter.activeFilterCount().toString())
        } else {
            binding.btnFilter.clearBadge()
        }
        val showSizeHint = state.mediaFiles.isNotEmpty() && state.filteredOutCount > 0
        if (showSizeHint) {
            lines.add(
                activity.resources.getQuantityString(
                    R.plurals.browse_hidden_by_size_filter,
                    state.filteredOutCount,
                    state.filteredOutCount
                )
            )
        }
        applyFilterWarningStrip(lines, showSizeHint)
    }

    private fun applyFilterWarningStrip(lines: List<String>, showSizeHint: Boolean) {
        binding.tvFilterWarning.text = lines.joinToString(separator = "\n")
        binding.tvFilterWarning.isVisible = lines.isNotEmpty()
        val openMediaSettings = { activity.startActivity(SettingsActivity.openMediaSectionIntent(activity)) }
        binding.tvFilterWarning.bindFoldableText(filterWarningExpanded, openMediaSettings.takeIf { showSizeHint }) {
            filterWarningExpanded = it
        }
        BrowseEdgeToEdgeHelper.applyBottomInsets(binding)
    }

    /**
     * The owner wants the limited-reach sentence once per installation, not on every folder it applies
     * to. The watermark is consumed only when a limited folder is actually opened, through the view
     * model so the prefs I/O stays off the main thread (StrictMode DiskRead, S1153).
     */
    private suspend fun claimReachNotice(): Boolean {
        reachNoticeOnThisScreen?.let { return it }
        val show = viewModel.consumeLimitedReachNotice()
        reachNoticeOnThisScreen = show
        return show
    }

    /**
     * Builds the strip's detail from the filter dialog's own labels rather than the hard-coded English
     * ones the Main manager uses, so the sentence stays translated on a RU or UK device.
     */
    private fun describeFilter(filter: FileFilter): String {
        val parts = mutableListOf<String>()
        filter.nameContains?.takeIf { it.isNotBlank() }?.let { parts.add("\"$it\"") }
        filter.minDate?.let { parts.add(label(R.string.min_date, formatDate(it))) }
        filter.maxDate?.let { parts.add(label(R.string.max_date, formatDate(it))) }
        filter.minSizeMb?.let { parts.add(label(R.string.min_size_mb, it.toString())) }
        filter.maxSizeMb?.let { parts.add(label(R.string.max_size_mb, it.toString())) }
        filter.mediaTypes?.takeIf { it.isNotEmpty() }?.let { types ->
            val names = types.mapNotNull { type -> mediaTypeLabel(type)?.let { activity.getString(it) } }
            if (names.isNotEmpty()) parts.add(names.sorted().joinToString(", "))
        }
        if (filter.showSystemFolders) {
            parts.add(activity.getString(R.string.filter_show_system_folders))
        }
        return parts.joinToString(" | ")
    }

    private fun label(@StringRes titleRes: Int, value: String): String =
        activity.getString(titleRes) + ": " + value

    private fun formatDate(timestamp: Long): String =
        unitSeam.quantityFormatter().format(Quantity.Date(timestamp), unitSeam.unitSystemProvider().value)

    /**
     * Only the eight types the filter dialog can actually select carry a translated name; the binary
     * ones are not offered there, so they are omitted rather than shown as a raw enum constant.
     */
    @StringRes
    private fun mediaTypeLabel(type: MediaType): Int? = when (type) {
        MediaType.IMAGE -> R.string.media_type_image
        MediaType.VIDEO -> R.string.media_type_video
        MediaType.AUDIO -> R.string.media_type_audio
        MediaType.GIF -> R.string.media_type_gif
        MediaType.TEXT -> R.string.media_type_text
        MediaType.PDF -> R.string.media_type_pdf
        MediaType.EPUB -> R.string.media_type_epub
        MediaType.OFFICE_DOCUMENT -> R.string.media_type_office_documents
        else -> null
    }

    /**
     * Re-applies the bottom operations bar alone. The Copy/Move switches live in settings, not in
     * [BrowseState], so flipping one emits no state and would otherwise wait for the next selection.
     */
    fun refreshSelectionPanel(state: BrowseState) {
        updateSelectionPanel(state)
        onRecomputeOverflow()
    }

    private fun updateSelectionPanel(state: BrowseState) {
        val hasSelection = state.selectedFiles.isNotEmpty()
        val resource = state.resource
        // S1019: write affordance from the shared policy resolver so it matches the player and the
        // operation-layer guards; clearing "read-only" now enables move/rename/delete for network resources.
        val canWrite = resource?.allowsChangingListedFiles() ?: false

        binding.layoutOperations.isVisible = isOperationsBarVisible(hasSelection)
        binding.btnDeselectAll.isVisible = hasSelection
        setCommandEligibility(R.id.btnDeselectAll, hasSelection)
        // Re-settle the nav-bar insets now that the bottom bar visibility is decided: which strip
        // carries the inset, and whether the list must reserve it itself.
        BrowseEdgeToEdgeHelper.applyBottomInsets(binding)

        // S3249: the operations bar is an ActionBarView, so a control is addressed by its action id.
        val operations = binding.layoutOperations
        val settings = viewModel.settings.value
        val selectedItems = state.mediaFiles.filter { it.path in state.selectedFiles }
        val allowMove = selectedItems.all {
            com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperationPolicy.supports(
                com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperation.MOVE,
                it
            )
        }
        val allowRename = selectedItems.all {
            com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperationPolicy.supports(
                com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperation.RENAME,
                it
            )
        }
        val allowDelete = selectedItems.all {
            com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperationPolicy.supports(
                com.sza.fastmediasorter.ui.browse.helpers.BrowseItemOperation.DELETE,
                it
            )
        }
        operations.setActionVisible(R.id.actionBrowseCopy, isCopyActionVisible(hasSelection, settings))
        operations.setActionVisible(
            R.id.actionBrowseMove,
            isMoveActionVisible(hasSelection, canWrite, settings) && allowMove,
        )
        operations.setActionVisible(R.id.actionBrowseRename, hasSelection && canWrite && allowRename)
        operations.setActionVisible(R.id.actionBrowseDelete, hasSelection && canWrite && allowDelete)
        operations.setActionVisible(R.id.actionBrowseUndo, hasSelection && state.lastOperation != null)
        operations.setActionVisible(R.id.actionBrowseShare, hasSelection)
        val isLocalResource = resource?.type == ResourceType.LOCAL
        operations.setActionVisible(R.id.actionBrowseArchive, hasSelection && isLocalResource)
        val canCompare = ComparePhotoPolicy.selectBrowsePair(state.mediaFiles, state.selectedFiles) != null
        operations.setActionVisible(R.id.actionBrowseCompare, canCompare)
    }

    /**
     * "Play Random" button appears only for single-type libraries (audio / image / video).
     * Hidden for mixed, allFiles, or document-only resources - random play has no meaningful
     * semantics there from a UX perspective.
     */
    private fun updatePlayRandomButtonVisibility(state: BrowseState) {
        val resource = state.resource
        val isPlayableInSequence = resource?.type != ResourceType.WEAR_WATCH
        setCommandEligibility(R.id.btnPlay, isPlayableInSequence)
        // The bar only shows and hides the commands it was told are eligible, so this one is hidden here.
        if (!isPlayableInSequence) binding.btnPlay.isVisible = false
        val isSingleTypeMediaLibrary = resource != null && isPlayableInSequence &&
            (resource.isAudioOnly() || resource.isOnlyImage() || resource.isVideoOnly())
        binding.btnPlayRandom?.isVisible = isSingleTypeMediaLibrary
        setCommandEligibility(R.id.btnPlayRandom, isSingleTypeMediaLibrary)
    }

    private suspend fun updateDisplayModeIfNeeded(state: BrowseState) {
        val shouldDisableToggle = state.resource?.isAudioOnly() == true
        val disableThumbnails = state.resource?.disableThumbnails == true
        onUpdateToggleViewAvailability(shouldDisableToggle)
        // Keep the overflow partition in sync: an audio-only library hides the toggle (GONE), so it
        // must also be ineligible for the command bar - otherwise the adaptive bar re-shows it dimmed.
        setCommandEligibility(R.id.btnToggleView, !shouldDisableToggle)

        if (state.displayMode != currentDisplayMode ||
            shouldDisableToggle != currentAudioOnlyMode ||
            disableThumbnails != currentDisableThumbnails
        ) {
            currentAudioOnlyMode = shouldDisableToggle
            currentDisableThumbnails = disableThumbnails
            currentDisplayMode = state.displayMode
            onUpdateDisplayMode(state.displayMode)
        }
    }

    private fun applySmallControls(state: BrowseState) {
        if (state.useCompactElements) {
            smallControlsManager.applySmallControlsIfNeeded()
        } else {
            smallControlsManager.restoreCommandButtonHeightsIfNeeded()
        }
    }

    private fun updateCreateFolderButtonVisibility(state: BrowseState) {
        val resource = state.resource
        // S2594: writability from the shared policy resolver, so the bar button and the overflow item
        // that carry the same command cannot disagree about who may create a folder.
        val canCreateFolder = resource != null &&
            resource.showSubfoldersAsItems &&
            resource.allowsWriteOperations() &&
            !VirtualPathUtils.isVirtualPath(resource.path)
        binding.btnCreateFolder?.isVisible = canCreateFolder
        setCommandEligibility(R.id.btnCreateFolder, canCreateFolder)

        // S0189: virtual "All Documents" writes new notes to the public Documents folder.
        val canCreateTextNote = TextNoteTargetPolicy.canCreateTextNote(resource)
        binding.btnCreateTextFile?.isVisible = canCreateTextNote
        setCommandEligibility(R.id.btnCreateTextFile, canCreateTextNote)

        // S0363: drawing allowed on real image folders + the virtual "all images" / "camera" resources.
        val canCreateDrawing = DrawingTargetPolicy.canCreateDrawing(resource)
        binding.btnCreateDrawing?.isVisible = canCreateDrawing
        setCommandEligibility(R.id.btnCreateDrawing, canCreateDrawing)
    }

    private fun updateResourceActionButton(state: BrowseState) {
        val stateResource = state.resource ?: return
        binding.tvResourceInfo.text = onBuildResourceInfo(state)
        binding.tvResourceInfo.bindFoldableText(resourceInfoExpanded, action = null) { resourceInfoExpanded = it }

        // Apply compact scaling to resource info text
        if (state.useCompactElements) {
            binding.tvResourceInfo.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f)
        } else {
            binding.tvResourceInfo.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        }

        val isFavorites = stateResource.id == SyntheticResourceIds.FAVORITES
        val isSubfolder = state.isSubfolderMode && state.currentPath != null && state.currentPath != stateResource.path
        if (isFavorites) {
            // Virtual Favorites has no backing resource row to edit.
            binding.btnResourceAction.isClickable = false
            binding.btnResourceAction.isFocusable = false
            binding.btnResourceAction.setOnClickListener(null)
            binding.btnResourceAction.visibility = View.GONE
        } else if (isSubfolder) {
            // The toolbar path button already shows a folder; a second, inert one here only repeats it.
            binding.btnResourceAction.setOnClickListener(null)
            binding.btnResourceAction.visibility = View.GONE
        } else {
            binding.btnResourceAction.setImageResource(R.drawable.ic_edit)
            binding.btnResourceAction.isClickable = true
            binding.btnResourceAction.isFocusable = true
            binding.btnResourceAction.visibility = View.VISIBLE
            binding.btnResourceAction.setOnClickListener {
                if (stateResource.isPinProtected) {
                    passwordManager.checkResourcePin(stateResource) {
                        onLaunchEditResource(stateResource.id)
                    }
                } else {
                    onLaunchEditResource(stateResource.id)
                }
            }
        }
    }

    companion object {
        // Hiding the bottom bar when nothing is selected avoids leaving an empty icon-only undo bar.
        internal fun isOperationsBarVisible(hasSelection: Boolean): Boolean = hasSelection

        // The two switches are screen-wide: the player panel, the per-file menu and the swipes
        // already obey them, so the bar must too or a disabled operation stays one tap away.
        internal fun isCopyActionVisible(hasSelection: Boolean, settings: AppSettings): Boolean =
            hasSelection && settings.enableCopying

        internal fun isMoveActionVisible(hasSelection: Boolean, canWrite: Boolean, settings: AppSettings): Boolean =
            hasSelection && canWrite && settings.enableMoving

        internal fun isCameraCaptureVisible(state: BrowseState, settings: AppSettings): Boolean {
            if (settings.disableCameraCapture) return false
            val resource = state.resource ?: return false
            if (!resource.allowsWriteOperations()) return false
            // S0371 follow-up: the camera command is in-app photo only, so it requires an
            // image-capable resource. Video-only resources expose the dedicated record-video command
            // instead - routing a photo there would save a .jpg the resource filter never shows.
            val supportsImage = resource.allFiles ||
                resource.supportedMediaTypes.any {
                    it == MediaType.IMAGE || it == MediaType.GIF
                }
            if (!supportsImage) return false
            val path = resource.path
            return !VirtualPathUtils.isVirtualPath(path) ||
                path == LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES ||
                path == LocalMediaScanner.VIRTUAL_PATH_CAMERA_PHOTOS
        }

        /**
         * S0371: video-recording command visibility. Mirrors [isCameraCaptureVisible] but is
         * media-type-driven on VIDEO (Strict Rule 14 - no BuildConfig flavor gate): the resource must
         * accept video (or be in all-files mode) and resolve to a writable destination. Virtual
         * aggregates are limited to "All video" and the camera resource, since those route to a real
         * folder; "All images" is excluded as it never holds video.
         */
        internal fun isVideoCaptureVisible(state: BrowseState, settings: AppSettings): Boolean {
            if (settings.disableVideoCapture) return false
            val resource = state.resource ?: return false
            if (!resource.allowsWriteOperations()) return false
            val supportsVideo = resource.allFiles ||
                resource.supportedMediaTypes.any { it == MediaType.VIDEO }
            if (!supportsVideo) return false
            val path = resource.path
            return !VirtualPathUtils.isVirtualPath(path) ||
                path == LocalMediaScanner.VIRTUAL_PATH_ALL_VIDEO ||
                path == LocalMediaScanner.VIRTUAL_PATH_CAMERA_PHOTOS
        }
    }
}
