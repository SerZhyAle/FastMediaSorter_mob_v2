package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleOwner
import androidx.recyclerview.widget.LinearLayoutManager
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.compat.MultiWindowCapabilityDetector
import com.sza.fastmediasorter.core.ui.UiState
import com.sza.fastmediasorter.databinding.ActivityBrowseBinding
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.BrowseViewModel
import com.sza.fastmediasorter.ui.browse.MediaFileAdapter
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.util.VirtualPathUtils
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import timber.log.Timber

/**
 * Launches and manages all secondary observers in BrowseActivity.observeData():
 * - Inline audio player auto-scroll
 * - Favorites button visibility
 * - hideGridActionButtons setting
 * - Loading/progress state
 * - Settings changes (PDF thumbnails, icon size)
 * - Error state + empty state text
 *
 * Extracted from BrowseActivity (Wave 1.5 decomposition - IV.1).
 */
class BrowseObserverManager(
    private val lifecycleOwner: LifecycleOwner,
    private val activity: Activity,
    private val binding: ActivityBrowseBinding,
    private val viewModel: BrowseViewModel,
    private val adapter: MediaFileAdapter,
    private val onUpdateDisplayMode: suspend (DisplayMode) -> Unit,
    private val onNotifyRangeChanged: (start: Int, count: Int, payload: Any, source: String) -> Unit,
    private val getShowPdfThumbnails: () -> Boolean,
    private val setShowVideoThumbnails: (Boolean) -> Unit,
    private val setShowPdfThumbnails: (Boolean) -> Unit
) {

    internal var onRetryUnreachable: () -> Unit = {}
    internal var onDriveSignIn: () -> Unit = {}

    // S0293: ticker that re-fires the `fileOpsInOverflowMenu` observer when the host Activity
    // enters or leaves a multi-window / DeX container. The runtime capability is not a Flow,
    // so we bump this counter from `notifyMultiWindowModeChanged()` to force `combine` to
    // recompute the OR-composed value against the latest `isMultiWindowActiveNow(activity)`.
    private val multiWindowTick = MutableStateFlow(0)

    private val mediaAccess = BrowseMediaAccessManager(activity) { viewModel.reloadFiles() }

    private val driveScopeBanner = BrowseDriveScopeBannerManager(activity, binding, viewModel)

    private val unreachableBanner = BrowseUnreachableBannerManager(
        context = activity,
        binding = binding,
        onRetry = { onRetryUnreachable() },
        onDismissAlert = viewModel::dismissUnreachableAlert,
        onExpandAlert = viewModel::expandUnreachableAlert,
        onDriveSignIn = { onDriveSignIn() },
    )

    fun startAll() {
        lifecycleOwner.lifecycle.addObserver(mediaAccess)
        observeInlinePlayer()
        observeFavoritesSetting()
        observeHideGridActionButtons()
        observeFileOpsOverflowMenu()
        observeFileListUiState()
        observeSettings()
    }

    private fun observeInlinePlayer() {
        lifecycleOwner.collectOnLifecycle(viewModel.inlinePlayerState) { state ->
            adapter.updateInlinePlayerState(state)
            state.playingPath?.let { path ->
                val position = viewModel.state.value.mediaFiles.indexOfFirst { it.path == path }
                if (position >= 0) {
                    val layoutManager = binding.rvMediaFiles.layoutManager as? LinearLayoutManager
                    layoutManager?.let { lm ->
                        val rvHeight = binding.rvMediaFiles.height
                        val itemHeight = lm.findViewByPosition(position)?.height ?: 80
                        val offset = ((rvHeight - itemHeight) / 2).coerceAtLeast(0)
                        lm.scrollToPositionWithOffset(position, offset)
                        Timber.d("InlinePlayer: auto-scrolled to position=$position offset=$offset")
                    }
                }
            }
        }
    }

    private fun observeFavoritesSetting() {
        // S0730: map to the single consumed field + distinctUntilChanged so an unrelated settings
        // change does not re-run this observer (the shared StateFlow emits the whole AppSettings).
        lifecycleOwner.collectOnLifecycle(
            combine(
                viewModel.settings.map { it.enableFavorites }.distinctUntilChanged(),
                viewModel.state
            ) { enableFavorites, state ->
                enableFavorites || state.resource?.id == -100L
            }
        ) { shouldShow ->
            adapter.setShowFavoriteButton(shouldShow)
        }
    }

    private fun observeHideGridActionButtons() {
        lifecycleOwner.collectOnLifecycle(
            viewModel.settings.map { it.hideGridActionButtons }.distinctUntilChanged()
        ) { hide ->
            adapter.setHideGridActionButtons(hide)
        }
    }

    private fun observeFileOpsOverflowMenu() {
        // S0293: OR-compose persistent preference with runtime multi-window capability so that
        // entering a DeX / desktop container on a phone exposes the per-row `⋮` overflow button
        // (and thereby the per-file "Open in new window" action) without requiring the user to
        // flip `Settings → Playback → "File operations in ⋮ menu"`. Leaving the container hides
        // the button again unless the user enabled it explicitly. The OR-composition is computed
        // here in the observer (single feed point); downstream `MediaFileAdapter` consumes a
        // single Boolean and stays unchanged.
        lifecycleOwner.collectOnLifecycle(
            combine(
                viewModel.settings.map { it.fileOpsInOverflowMenu }.distinctUntilChanged(),
                multiWindowTick
            ) { fileOpsInMenu, _ ->
                fileOpsInMenu || MultiWindowCapabilityDetector.isMultiWindowActiveNow(activity)
            }
        ) { effective ->
            adapter.setFileOpsInOverflowMenu(effective)
        }
    }

    /**
     * S0293: bump the ticker so [observeFileOpsOverflowMenu] re-evaluates the OR-composed
     * overflow-menu flag against the current Activity multi-window state. Called from
     * `BrowseActivity.onMultiWindowModeChanged` / `onConfigurationChanged` via
     * `BrowseManagerInitializer.notifyMultiWindowModeChanged()` after the system has finished
     * the mode transition.
     */
    fun notifyMultiWindowModeChanged() {
        multiWindowTick.value = multiWindowTick.value + 1
    }

    private fun observeFileListUiState() {
        val ctx = binding.root.context
        lifecycleOwner.collectOnLifecycle(
            combine(
                viewModel.fileListUiState,
                viewModel.state,
                viewModel.isDriveScopeNoticeDue
            ) { uiState, state, isDriveNoticeDue -> Triple(uiState, state, isDriveNoticeDue) }
        ) { (uiState, state, isDriveNoticeDue) ->
            val isLoading = uiState == UiState.Loading ||
                (uiState is UiState.Content && uiState.isRefreshing)
            binding.layoutProgress.isVisible = isLoading
            binding.btnStopScan.isVisible = state.isScanCancellable && isLoading

            if (!isLoading) binding.swipeRefreshLayout.isRefreshing = false

            val progressMessage = formatProgressMessage(state)
            binding.tvProgressMessage.text = progressMessage
            binding.tvProgressMessage.contentDescription = progressMessage
            binding.layoutProgress.contentDescription = progressMessage

            // The adapter drops its rows after this state arrives, so an already empty state counts too.
            val shouldShowError = uiState is UiState.Error &&
                (adapter.itemCount == 0 || state.mediaFiles.isEmpty())
            binding.errorStateView.isVisible = shouldShowError

            unreachableBanner.render(
                unreachableState = state.unreachableState,
                hasVisibleList = state.mediaFiles.isNotEmpty() && !shouldShowError,
            )

            val shouldShowEmpty = shouldShowEmptyState(uiState, state)
            binding.emptyStateView.isVisible = shouldShowEmpty

            // The Drive notice explains the empty list on its own; the ordinary reasons would only repeat it.
            if (shouldShowEmpty && !driveScopeBanner.render(isDriveNoticeDue)) {
                renderEmptyState(ctx, state)
            }

            if (shouldShowError && uiState is UiState.Error) {
                binding.tvErrorMessage.text = state.unreachableState?.message ?: uiState.message
            }

            if (!isLoading) {
                val actualItemCount = adapter.itemCount
                val filesStillPending = actualItemCount == 0 && state.mediaFiles.isNotEmpty()
                Timber.d(
                    "File-list uiState=${uiState::class.simpleName} emptyState=$shouldShowEmpty " +
                        "(itemCount=$actualItemCount, filesStillPending=$filesStillPending)"
                )
            }
        }
    }

    private fun formatProgressMessage(state: BrowseState): String {
        val ctx = binding.root.context
        val resource = state.resource
        return when {
            state.isSorting -> ctx.getString(R.string.sorting_in_progress)
            resource?.type == ResourceType.SMB && state.loadingProgress > 0 -> {
                val priorCount = resource.fileCount.takeIf { resource.lastBrowseDate != null && it > 0 }
                val estimatedCount = (state.totalFileCount ?: priorCount)?.takeIf { it > state.loadingProgress }
                val scanCounter = estimatedCount?.let { "${state.loadingProgress} / ~$it" }
                    ?: state.loadingProgress.toString()
                ctx.getString(R.string.scanning_progress, scanCounter)
            }
            else -> ctx.getString(R.string.loading)
        }
    }

    private fun shouldShowEmptyState(uiState: UiState<BrowseState>, state: BrowseState): Boolean {
        val actualIsEmpty = adapter.itemCount == 0
        val filesStillPending = actualIsEmpty && state.mediaFiles.isNotEmpty()
        return uiState === UiState.Empty && actualIsEmpty && !filesStillPending
    }

    private fun renderEmptyState(ctx: android.content.Context, state: BrowseState) {
        binding.tvEmptyStateHint.isClickable = false
        binding.tvEmptyStateHint.isFocusable = false
        binding.tvEmptyStateHint.setOnClickListener(null)
        binding.btnEmptyStateGrantAccess.isVisible = false
        binding.btnEmptyStateEnableSubfolders.isVisible = false
        binding.btnEmptyStateEnableSubfolders.setOnClickListener(null)

        val resource = state.resource
        val isFavorites = resource?.id == -100L
        if (isFavorites) {
            binding.tvEmptyStateMessage.text = ctx.getString(R.string.favorites_empty_title)
            binding.tvEmptyStateHint.isVisible = true
            binding.tvEmptyStateHint.text = ctx.getString(R.string.favorites_empty_hint)
            return
        }

        when (resolveBrowseEmptyStateReason(state, mediaAccess.isAccessMissing(resource))) {
            BrowseEmptyStateReason.NO_MEDIA_ACCESS -> renderNoMediaAccess(ctx)
            BrowseEmptyStateReason.WATCH_EMPTY -> renderWatchEmpty(ctx)
            BrowseEmptyStateReason.SEARCH_NO_MATCH -> {
                val searchQuery = state.filter?.nameContains.orEmpty()
                binding.tvEmptyStateMessage.text = ctx.getString(R.string.browse_empty_search_no_match, searchQuery)
                binding.tvEmptyStateHint.isVisible = true
                binding.tvEmptyStateHint.text = ctx.getString(R.string.browse_empty_search_no_match_hint)
            }
            BrowseEmptyStateReason.SIZE_FILTERED -> {
                binding.tvEmptyStateMessage.text =
                    ctx.getString(R.string.browse_empty_filtered_out, state.filteredOutCount)
                binding.tvEmptyStateHint.isVisible = true
                binding.tvEmptyStateHint.text = ctx.getString(R.string.browse_empty_filtered_out_hint)
                binding.tvEmptyStateHint.isClickable = true
                binding.tvEmptyStateHint.isFocusable = true
                binding.tvEmptyStateHint.setOnClickListener {
                    ctx.startActivity(SettingsActivity.openMediaSectionIntent(ctx))
                }
            }
            BrowseEmptyStateReason.TYPE_GATED -> {
                binding.tvEmptyStateMessage.text =
                    ctx.getString(R.string.browse_empty_type_gated, state.typeGatedOutCount)
                binding.tvEmptyStateHint.isVisible = true
                binding.tvEmptyStateHint.text = ctx.getString(R.string.browse_empty_type_gated_hint)
            }
            BrowseEmptyStateReason.EMPTY -> {
                binding.tvEmptyStateMessage.text = ctx.getString(R.string.no_files_found)
                if (VirtualPathUtils.isAllDocsPath(resource?.path)) {
                    // A MediaStore-wide list has no root folder, so the subfolder advice would mislead.
                    binding.tvEmptyStateHint.isVisible = true
                    binding.tvEmptyStateHint.text = ctx.getString(R.string.browse_empty_all_docs_hint)
                } else if (resource != null && !resource.scanSubdirectories &&
                    // The watch answers with one flat list, so there is no subfolder to switch on.
                    resource.type != ResourceType.WEAR_WATCH
                ) {
                    binding.tvEmptyStateHint.isVisible = true
                    binding.tvEmptyStateHint.text = if (resource.subfolderCount > 0) {
                        ctx.getString(R.string.empty_folder_with_subfolders, resource.subfolderCount)
                    } else {
                        ctx.getString(R.string.empty_folder_hint_subdirectories)
                    }
                    binding.btnEmptyStateEnableSubfolders.isVisible = true
                    binding.btnEmptyStateEnableSubfolders.setOnClickListener {
                        viewModel.enableScanSubdirectoriesAndReload()
                    }
                } else {
                    binding.tvEmptyStateHint.isVisible = false
                }
            }
        }
    }

    private fun renderWatchEmpty(ctx: android.content.Context) {
        binding.tvEmptyStateMessage.text = ctx.getString(R.string.watch_files_empty_title)
        binding.tvEmptyStateHint.isVisible = true
        binding.tvEmptyStateHint.text = ctx.getString(R.string.watch_files_empty_hint)
    }

    private fun renderNoMediaAccess(ctx: android.content.Context) {
        binding.tvEmptyStateMessage.text = ctx.getString(R.string.browse_empty_no_access_title)
        binding.tvEmptyStateHint.isVisible = true
        binding.tvEmptyStateHint.text = ctx.getString(R.string.browse_empty_no_access_hint)
        binding.btnEmptyStateGrantAccess.isVisible = true
        binding.btnEmptyStateGrantAccess.setOnClickListener { mediaAccess.requestAccess() }
    }

    private fun observeSettings() {
        var lastIconSize = 96
        var lastCompactMode = false
        // S0730: multi-field observer keeps the whole AppSettings; the shared StateFlow already
        // dedups identical values, so an unrelated write does not re-run this body.
        lifecycleOwner.collectOnLifecycle(viewModel.settings) { settings ->
            val pdfThumbnailsChanged = getShowPdfThumbnails() != settings.showPdfThumbnails
            setShowVideoThumbnails(settings.showVideoThumbnails)
            setShowPdfThumbnails(settings.showPdfThumbnails)

            if (pdfThumbnailsChanged && adapter.itemCount > 0) {
                onNotifyRangeChanged(0, adapter.itemCount, "LOAD_THUMBNAILS", "settings pdf toggle")
            }

            // Compact elements: always push to adapter (guard against redundant notify is inside)
            adapter.setUseCompactElements(settings.useCompactElements)
            val compactChanged = settings.useCompactElements != lastCompactMode
            if (compactChanged) lastCompactMode = settings.useCompactElements

            val currentResource = viewModel.state.value.resource
            val iconSizeChanged = settings.defaultIconSize != lastIconSize
            if (currentResource != null &&
                currentResource.displayMode == DisplayMode.GRID &&
                !currentResource.isAudioOnly() &&
                (iconSizeChanged || compactChanged)
            ) {
                lastIconSize = settings.defaultIconSize
                Timber.d(
                    "Grid layout update: iconSize=${settings.defaultIconSize} compact=${settings.useCompactElements}"
                )
                onUpdateDisplayMode(DisplayMode.GRID)
            } else if (currentResource != null) {
                lastIconSize = settings.defaultIconSize
            }
        }
    }
}

internal enum class BrowseEmptyStateReason {
    NO_MEDIA_ACCESS,
    WATCH_EMPTY,
    SEARCH_NO_MATCH,
    SIZE_FILTERED,
    TYPE_GATED,
    EMPTY
}

/**
 * Classifies the Browse empty state when no items are displayed.
 * A missing read permission outranks every other reason: the scan saw nothing, so its counters and
 * the active filters explain nothing.
 * When scanned files exist (totalFileCount > 0), an active search or session filter explains the
 * empty list before any partial size/type suppression counters.
 */
internal fun resolveBrowseEmptyStateReason(
    state: BrowseState,
    isMediaAccessMissing: Boolean = false,
): BrowseEmptyStateReason {
    val hasSearchQuery = !state.filter?.nameContains.isNullOrBlank()
    val hasUnfilteredFiles = (state.totalFileCount ?: 0) > 0
    val hasOtherSessionFilter = state.filter != null && !state.filter.isEmpty() && !hasSearchQuery
    return when {
        isMediaAccessMissing -> BrowseEmptyStateReason.NO_MEDIA_ACCESS
        hasSearchQuery && hasUnfilteredFiles -> BrowseEmptyStateReason.SEARCH_NO_MATCH
        hasOtherSessionFilter && hasUnfilteredFiles -> BrowseEmptyStateReason.EMPTY
        state.filteredOutCount > 0 -> BrowseEmptyStateReason.SIZE_FILTERED
        state.typeGatedOutCount > 0 -> BrowseEmptyStateReason.TYPE_GATED
        hasSearchQuery -> BrowseEmptyStateReason.SEARCH_NO_MATCH
        state.resource?.type == ResourceType.WEAR_WATCH -> BrowseEmptyStateReason.WATCH_EMPTY
        else -> BrowseEmptyStateReason.EMPTY
    }
}
