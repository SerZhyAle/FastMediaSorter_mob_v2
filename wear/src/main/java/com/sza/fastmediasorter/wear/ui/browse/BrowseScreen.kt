package com.sza.fastmediasorter.wear.ui.browse

import android.app.Activity
import android.app.RemoteInput
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.browse.BrowseCategoryCatalog
import com.sza.fastmediasorter.wear.domain.browse.BrowseRefineState
import com.sza.fastmediasorter.wear.domain.browse.BrowseSortOrder
import com.sza.fastmediasorter.wear.domain.model.MAX_COUNTER_DISPLAY_COUNT
import com.sza.fastmediasorter.wear.domain.model.MediaType
import com.sza.fastmediasorter.wear.domain.model.WearFdSecMode
import com.sza.fastmediasorter.wear.domain.model.WearFileOperation
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationKind
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationOutcome
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationResult
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.WearSendToReceiverEntry
import com.sza.fastmediasorter.wear.domain.model.WearThumbnail
import com.sza.fastmediasorter.wear.domain.model.WearViewMode
import com.sza.fastmediasorter.wear.ui.common.ReceiverListDialog
import com.sza.fastmediasorter.wear.ui.common.SERVER_CLIPBOARD_DETAILS_RES
import com.sza.fastmediasorter.wear.ui.common.ScreenTitle
import com.sza.fastmediasorter.wear.ui.common.StandardWearAlertDialog
import com.sza.fastmediasorter.wear.ui.common.WEAR_LIST_NO_ANCHOR
import com.sza.fastmediasorter.wear.ui.common.WEAR_SEARCH_INPUT_KEY
import com.sza.fastmediasorter.wear.ui.common.WearListColumn
import com.sza.fastmediasorter.wear.ui.common.WearListSnapToTop
import com.sza.fastmediasorter.wear.ui.common.WearRefineControlHeader
import com.sza.fastmediasorter.wear.ui.common.WearRefineHeaderActions
import com.sza.fastmediasorter.wear.ui.common.WearRefineHeaderHeight
import com.sza.fastmediasorter.wear.ui.common.WearRefineHeaderLabels
import com.sza.fastmediasorter.wear.ui.common.WearRefineHeaderState
import com.sza.fastmediasorter.wear.ui.common.WearRefineMenuActions
import com.sza.fastmediasorter.wear.ui.common.WearRefineMenuScreen
import com.sza.fastmediasorter.wear.ui.common.WearRefineMenuState
import com.sza.fastmediasorter.wear.ui.common.WearScreenScaffold
import com.sza.fastmediasorter.wear.ui.common.WearScreenScrolls
import com.sza.fastmediasorter.wear.ui.common.WearStateBlock
import com.sza.fastmediasorter.wear.ui.common.WearStateKind
import com.sza.fastmediasorter.wear.ui.common.launchWearSearchInput
import com.sza.fastmediasorter.wear.ui.common.messageRes
import com.sza.fastmediasorter.wear.ui.common.playerRouteFor
import com.sza.fastmediasorter.wear.ui.common.rememberOverlayVisibleOnIdle
import com.sza.fastmediasorter.wear.ui.common.rememberWearListState
import com.sza.fastmediasorter.wear.ui.common.rememberWearRenameInput
import com.sza.fastmediasorter.wear.ui.common.wearListContentPadding
import com.sza.fastmediasorter.wear.ui.common.wearListRowWidth
import com.sza.fastmediasorter.wear.ui.common.wearScreenInsets
import com.sza.fastmediasorter.wear.ui.navigation.WearRoutes
import com.sza.fastmediasorter.wear.ui.player.common.VolumeIndicatorSideBar
import com.sza.fastmediasorter.wear.ui.player.common.VolumeIndicatorViewModel
import com.sza.fastmediasorter.wear.ui.player.common.VolumeReadout
import com.sza.fastmediasorter.wear.util.GridColumnFit
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber

private val PROGRESS_INDICATOR_SIZE = 24.dp
private val PROGRESS_INDICATOR_STROKE = 2.dp

/**
 * Browse screen for displaying media files.
 * Shows a scrollable list of files based on media type (music, videos, photos).
 */
@Composable
fun BrowseScreen(
    navController: NavController,
    backStackEntry: NavBackStackEntry,
    viewModel: BrowseViewModel = hiltViewModel()
) {
    // S2028: read the arguments off this destination's own entry, never off
    // navController.currentBackStackEntry - that property tracks the TOP of the back stack, so
    // every navigation away from Browse (and the pop back into it) recomposes this screen while
    // the top entry belongs to another destination and carries no mediaType. The argument then
    // read as null, the branch below fell back to MUSIC, and the LaunchedEffect keyed on it
    // reloaded the wrong library under the user.
    val mediaTypeArg = backStackEntry.arguments?.getString(WearRoutes.ARG_MEDIA_TYPE)
    val sourceId = backStackEntry.arguments?.getString(WearRoutes.ARG_SOURCE_ID)
    val sourceName = backStackEntry.arguments?.getString(WearRoutes.ARG_SOURCE_NAME)

    val mediaType = parseMediaType(mediaTypeArg)

    BrowseLoadEffect(viewModel, BrowseNavigationArgs(mediaType, mediaTypeArg, sourceId, sourceName))

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val fileListViewMode by viewModel.fileListViewMode.collectAsStateWithLifecycle()
    val thumbnails by viewModel.thumbnails.collectAsStateWithLifecycle()
    val operations = rememberBrowseOperationsUi(viewModel.fileOperations, viewModel.browsedSourceReadOnly)
    // S2140: its own holder, not a field on BrowseViewModel - the reading belongs to the indicator, so
    // another screen adopting the bar needs this one line and no edit to its state holder.
    val volumeViewModel: VolumeIndicatorViewModel = hiltViewModel()
    val volume by volumeViewModel.readout.collectAsStateWithLifecycle()
    val title = viewModel.getScreenTitle().resolveText()

    var showActions by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showReceivers by remember { mutableStateOf(false) }
    val requestRename = rememberWearRenameInput { newName ->
        viewModel.fileOperations.runOperation(WearFileOperation.Rename(newName))
    }

    Timber.d("BrowseScreen composing with state: ${uiState.summarize()}")

    // Selection mode owns back first: leaving the screen with a selection still armed would strand
    // the user's choice on a list they can no longer see.
    BackHandler(enabled = operations.selectedIds.isNotEmpty()) {
        showActions = false
        showDeleteConfirm = false
        showReceivers = false
        viewModel.fileOperations.clearFileSelection()
    }

    // FMSAND-5951: no opening anchor - centring a later row pushes the first file under the overlaid header.
    val listState = rememberWearListState(WEAR_LIST_NO_ANCHOR, "browse/$mediaTypeArg/$sourceId")
    val scrolls = WearScreenScrolls(list = listState, stateBlock = rememberScrollState())

    val refineState by viewModel.refineState.collectAsStateWithLifecycle()
    val refineUi = rememberBrowseRefineUi(viewModel, refineState)

    BrowseScaffold(
        uiState = uiState,
        scrolls = scrolls,
        refine = refineUi,
        presentation = BrowseListPresentation(
            title = title,
            thumbnails = thumbnails,
            mediaType = mediaType,
            viewMode = fileListViewMode,
            volume = volume
        ),
        selection = MediaSelectionState(
            selectedIds = operations.selectedIds,
            onSelectAll = viewModel.fileOperations::selectAll,
            onActionsClick = { showActions = true }
        ),
        actions = browseFileActions(
            viewModel = viewModel,
            navController = navController,
            mediaType = mediaType,
            running = operations.run.running,
            onShowActions = { showActions = true }
        ),
        stateActions = BrowseStateActions(
            onRetry = viewModel::loadMediaFiles,
            onBack = { navController.popBackStack() }
        )
    )

    BrowseScreenDialogs(
        uiState = uiState,
        operations = operations,
        visibilities = BrowseDialogVisibilities(
            showActions = showActions,
            showDeleteConfirm = showDeleteConfirm,
            showReceivers = showReceivers,
            onActionsVisibilityChange = { showActions = it },
            onDeleteVisibilityChange = { showDeleteConfirm = it },
            onReceiversVisibilityChange = { showReceivers = it }
        ),
        viewModel = viewModel,
        requestRename = { initialName -> requestRename(initialName) },
        requestFileDo = fileDoNavigator(viewModel, navController)
    )

    BrowseRefineMenuHost(refine = refineState, viewModel = viewModel)

    MediaStoreConsentPrompt(viewModel = viewModel)
}

private data class BrowseNavigationArgs(
    val mediaType: MediaType,
    val rawMediaType: String?,
    val sourceId: String?,
    val sourceName: String?
)

/** Hands the navigation arguments to the ViewModel and loads the list for them. */
@Composable
private fun BrowseLoadEffect(viewModel: BrowseViewModel, args: BrowseNavigationArgs) {
    LaunchedEffect(args.rawMediaType, args.sourceId) {
        // S2130: the raw token travels too. Documents, "all" and "recents" carry no MediaType, so
        // collapsing the argument into one would hand the ViewModel a music request for all three.
        viewModel.setNavigationArgs(args.mediaType, args.sourceId, args.sourceName, args.rawMediaType)
        viewModel.loadMediaFiles()
        // S3383: this effect runs again whenever the list returns to the screen, which is the moment
        // a container's viewer has been left and its recovered plaintext must go.
        viewModel.fileOperations.discardOpenedContainers()
    }
}

/**
 * S3383: the file is published first - the credential screen resolves its target through the
 * selected-media manager, exactly as every player screen does, so no path travels in a route.
 */
private fun fileDoNavigator(
    viewModel: BrowseViewModel,
    navController: NavController
): (WearMediaFile, WearFdSecMode) -> Unit = { file, mode ->
    viewModel.selectFile(file)
    navController.navigate(WearRoutes.fdSecCredential(file.id, mode))
}

private data class BrowseDialogVisibilities(
    val showActions: Boolean,
    val showDeleteConfirm: Boolean,
    val showReceivers: Boolean,
    val onActionsVisibilityChange: (Boolean) -> Unit,
    val onDeleteVisibilityChange: (Boolean) -> Unit,
    val onReceiversVisibilityChange: (Boolean) -> Unit
)

@Composable
private fun BrowseScreenDialogs(
    uiState: BrowseUiState,
    operations: BrowseOperationsUi,
    visibilities: BrowseDialogVisibilities,
    viewModel: BrowseViewModel,
    requestRename: (String?) -> Unit,
    requestFileDo: (WearMediaFile, WearFdSecMode) -> Unit
) {
    val totalCount = (uiState as? BrowseUiState.Success)?.files?.size ?: 0
    val selectedFile = (uiState as? BrowseUiState.Success)
        ?.files
        ?.firstOrNull { it.id in operations.selectedIds }
    val selectedFileName = selectedFile?.name

    BrowseDialogsHost(
        state = BrowseDialogsState(
            showActions = visibilities.showActions && operations.selectedIds.isNotEmpty(),
            showDeleteConfirm = visibilities.showDeleteConfirm && operations.selectedIds.isNotEmpty(),
            showReceivers = visibilities.showReceivers && operations.selectedIds.isNotEmpty(),
            selectedCount = operations.selectedIds.size,
            totalCount = totalCount,
            selectedFileName = selectedFileName,
            allowedOperations = operations.allowedOperations,
            receivers = operations.receivers,
            run = operations.run
        ),
        viewModel = viewModel,
        onActionsVisibilityChange = visibilities.onActionsVisibilityChange,
        onDeleteVisibilityChange = visibilities.onDeleteVisibilityChange,
        onReceiversVisibilityChange = visibilities.onReceiversVisibilityChange,
        onRequestRename = requestRename,
        onRequestFileDo = { mode -> selectedFile?.let { requestFileDo(it, mode) } }
    )
}

/**
 * S2142: shows the system's write confirmation for a MediaStore row the app does not own.
 *
 * The dialog belongs here rather than in `BrowseDialogsHost` because it is not one of the screen's
 * own dialogs: the system owns and draws it, and this side only starts it and reports the answer.
 *
 * [launched] survives Activity recreation, which is the case this guard exists for: the request is
 * deliberately kept in the ViewModel so it outlives the screen, so without the flag a recreation
 * while the system dialog is already up re-enters composition on the same non-null request and
 * stacks a second confirmation on the first. The result callback is re-registered by
 * [rememberLauncherForActivityResult] either way, so the answer still arrives.
 */
@Composable
private fun MediaStoreConsentPrompt(viewModel: BrowseViewModel) {
    val consentRequest by viewModel.fileOperations.consentRequest.collectAsStateWithLifecycle()
    var launched by rememberSaveable { mutableStateOf(false) }
    val consentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        viewModel.fileOperations.onConsentAnswered(result.resultCode == Activity.RESULT_OK)
    }
    LaunchedEffect(consentRequest) {
        val request = consentRequest
        when {
            request == null -> launched = false
            !launched -> {
                launched = true
                consentLauncher.launch(IntentSenderRequest.Builder(request).build())
            }
        }
    }
}

/**
 * S2070: the state's kind, and for Success the file count only.
 *
 * Never interpolate the state itself. [BrowseUiState.Success] wraps a list of data classes, so a
 * full `toString()` walks every [WearMediaFile] on every recomposition - and the call site builds
 * that string before any planted `Timber.Tree` gets to filter it by priority.
 */
private fun BrowseUiState.summarize(): String = when (this) {
    is BrowseUiState.Success -> "Success(files=${files.size})"
    else -> javaClass.simpleName
}

/**
 * S2136: binds the refine header to the ViewModel that answers it.
 *
 * S2473: the search icon no longer opens anything - it starts the watch's text input directly, so
 * the launcher and the animation preference are gathered here rather than in the screen, which was
 * already at its length limit and gained nothing by holding two values it never read itself.
 */
@Composable
private fun rememberBrowseRefineUi(
    viewModel: BrowseViewModel,
    refineState: BrowseRefineState
): BrowseRefineUi {
    // The launcher lives here rather than in the screen: it belongs to the search icon, and the
    // dialog that used to remember it no longer exists.
    val launchSearchInput = rememberBrowseSearchInput(viewModel)
    return BrowseRefineUi(
        state = refineState,
        onSearchClick = {
            // A new attempt retires the previous refusal, so the notice does not outlive the
            // condition it reported.
            viewModel.setSearchInputUnavailable(false)
            launchSearchInput()
        },
        onRefineClick = { viewModel.setShowRefineMenu(true) }
    )
}

/** S2136: what the refine header needs from the screen's state, in one carrier. */
private data class BrowseRefineUi(
    val state: BrowseRefineState,
    val onSearchClick: () -> Unit,
    val onRefineClick: () -> Unit
)

/**
 * S2136: hands the watch's input result back to the ViewModel as a search query.
 *
 * The fallback over the whole bundle is the streams screen's, kept because some input activities
 * answer under a key of their own rather than the one the request named, and a query that arrived
 * but was read under the wrong key looks exactly like a query the user never typed.
 */
@Composable
private fun rememberBrowseSearchInput(viewModel: BrowseViewModel): () -> Unit {
    val searchHint = stringResource(R.string.wear_browse_search_hint)
    val searchLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val results = result.data?.let { RemoteInput.getResultsFromIntent(it) }
        val query = results?.let { bundle ->
            bundle.getCharSequence(WEAR_SEARCH_INPUT_KEY)?.toString()
                ?: bundle.keySet().firstNotNullOfOrNull { key ->
                    bundle.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }
                }
        }
        if (!query.isNullOrBlank()) {
            viewModel.setSearchQuery(query)
        }
    }
    return {
        launchWearSearchInput(
            searchHint = searchHint,
            onUnavailable = { viewModel.setSearchInputUnavailable(true) },
            launch = { searchLauncher.launch(it) }
        )
    }
}

/**
 * S2473: the one surface behind the refine icon.
 *
 * Where three dialogs stood - search, sort, filter - there is now one menu and no search dialog at
 * all. The type-filter rule is unchanged and still read off the loaded list rather than off the
 * route (ADR-2); what changed is that a list with one type now says so inside the menu instead of
 * silently dropping a control the wearer was looking for.
 */
@Composable
private fun BrowseRefineMenuHost(
    refine: BrowseRefineState,
    viewModel: BrowseViewModel
) {
    if (!refine.showRefineMenu) return
    WearRefineMenuScreen(
        state = WearRefineMenuState(
            sortOptions = viewModel.availableSortOrders(),
            sortSelected = refine.sortOrder,
            filterOptions = viewModel.presentContentTypes(),
            filterSelected = refine.contentTypes.singleOrNull(),
            searchQuery = refine.searchQuery
        ),
        actions = WearRefineMenuActions(
            onSortSelected = viewModel::setSortOrder,
            // A null type is the "all types" row, which clears the set rather than naming one.
            onFilterSelected = { type ->
                viewModel.setContentTypes(if (type == null) emptySet() else setOf(type))
            },
            onClearSearch = { viewModel.setSearchQuery("") },
            onDismiss = { viewModel.setShowRefineMenu(false) }
        )
    )
}

/**
 * The progress of a run, then its per-file answer - one dialog because the second is what the first
 * turns into, and a user who looked away must still find the outcome where the progress was.
 */
@Composable
internal fun OperationRunDialog(
    run: WearFileOperationRunState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    if (run.running) {
        // Strategic 3.2 requires the copy to be cancellable, and a batch waiting on an absent
        // phone blocks for ten seconds per file - long enough to own the watch outright. Cancel is
        // the run's only answer, so it is the alert's single action rather than its negative one.
        StandardWearAlertDialog(
            show = true,
            title = stringResource(R.string.wear_file_op_progress, run.completed, run.total),
            onConfirm = onCancel,
            onDismissRequest = onCancel,
            confirmLabel = stringResource(R.string.cancel),
            cancelLabel = null,
            content = {
                CircularProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .size(PROGRESS_INDICATOR_SIZE),
                    strokeWidth = PROGRESS_INDICATOR_STROKE
                )
            }
        )
    } else {
        StandardWearAlertDialog(
            show = true,
            title = stringResource(R.string.wear_file_op_results_title),
            onConfirm = onDismiss,
            onDismissRequest = onDismiss,
            confirmLabel = stringResource(R.string.done),
            cancelLabel = null,
            content = {
                run.results.forEach { result ->
                    OperationResultRow(result = result)
                }
            }
        )
    }
}

/** The file, then what happened to it - and the name it actually landed under when that differs. */
@Composable
private fun OperationResultRow(result: WearFileOperationResult) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = result.fileName,
            style = MaterialTheme.typography.body2,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        val outcomeText = when {
            result.destination != null && result.outcome == WearFileOperationOutcome.SUCCEEDED ->
                stringResource(R.string.wear_file_op_outcome_saved_to, result.destination)
            result.destination != null && result.outcome == WearFileOperationOutcome.QUEUED_ON_PHONE ->
                stringResource(R.string.wear_file_op_outcome_queued_on_phone, result.destination)
            result.destination != null && result.outcome == WearFileOperationOutcome.SENT_TO_SERVER_CLIPBOARD_PARTLY ->
                stringResource(R.string.wear_server_clipboard_sent_partly, result.destination)
            // S4230: the resource's name when it took the file, the one reason when it did not.
            result.destination != null && result.outcome == WearFileOperationOutcome.SENT_TO_RESOURCE ->
                stringResource(R.string.wear_resource_send_sent_to, result.destination)
            result.resourceSendFailure != null -> stringResource(result.resourceSendFailure.messageRes())
            // S4227, contract 25 item DA: what happened, then the one fixed line pointing at the phone.
            result.serverClipboardFailure != null -> stringResource(result.serverClipboardFailure.messageRes()) +
                "\n" + stringResource(SERVER_CLIPBOARD_DETAILS_RES)
            else -> stringResource(result.outcome.messageRes())
        }
        Text(
            text = outcomeText,
            style = MaterialTheme.typography.caption2,
            color = MaterialTheme.colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
        result.finalName?.let { finalName ->
            Text(
                text = stringResource(R.string.wear_file_op_renamed_to, finalName),
                style = MaterialTheme.typography.caption2,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun WearFileOperationOutcome.messageRes(): Int = when (this) {
    WearFileOperationOutcome.SUCCEEDED -> R.string.wear_file_op_outcome_succeeded
    WearFileOperationOutcome.QUEUED_ON_PHONE -> R.string.wear_file_op_outcome_succeeded
    WearFileOperationOutcome.NO_DESTINATION -> R.string.wear_file_op_outcome_no_destination
    WearFileOperationOutcome.UNCONFIRMED -> R.string.wear_file_op_outcome_unconfirmed
    WearFileOperationOutcome.REFUSED_UNSUPPORTED -> R.string.wear_file_op_outcome_unsupported
    WearFileOperationOutcome.NEEDS_CONSENT -> R.string.wear_file_op_outcome_needs_consent
    WearFileOperationOutcome.REFUSED_TOO_LARGE -> R.string.wear_file_op_outcome_too_large
    WearFileOperationOutcome.REFUSED_NO_SPACE -> R.string.wear_file_op_outcome_no_space
    WearFileOperationOutcome.COPIED_SOURCE_KEPT -> R.string.wear_file_op_outcome_copied_source_kept
    WearFileOperationOutcome.PHONE_UNREACHABLE -> R.string.wear_file_op_outcome_phone_unreachable
    WearFileOperationOutcome.OPENED_ON_PHONE -> R.string.wear_open_on_phone_shown
    WearFileOperationOutcome.NOTIFIED_ON_PHONE -> R.string.wear_open_on_phone_notified
    WearFileOperationOutcome.REFUSED_PHONE_NOTIFICATIONS_OFF ->
        R.string.wear_open_on_phone_no_notifications
    WearFileOperationOutcome.AWAITING_PHONE_ACTION -> R.string.wear_send_to_awaiting_phone
    WearFileOperationOutcome.FAILED -> R.string.wear_file_op_outcome_failed
    WearFileOperationOutcome.CANCELLED -> R.string.wear_file_op_outcome_cancelled
    WearFileOperationOutcome.SENT_TO_SERVER_CLIPBOARD,
    WearFileOperationOutcome.SENT_TO_SERVER_CLIPBOARD_PARTLY,
    WearFileOperationOutcome.NOT_SENT_TO_SERVER_CLIPBOARD,
    WearFileOperationOutcome.SENT_TO_RESOURCE,
    WearFileOperationOutcome.NOT_SENT_TO_RESOURCE -> watchServedMessageRes()
}

// The sends the watch serves itself, kept apart so the table above stays under the complexity ceiling (S4227,
// S4230): each is its own receiver, with its own sentence for sent and for not sent.
private fun WearFileOperationOutcome.watchServedMessageRes(): Int = when (this) {
    WearFileOperationOutcome.SENT_TO_SERVER_CLIPBOARD,
    WearFileOperationOutcome.SENT_TO_SERVER_CLIPBOARD_PARTLY -> R.string.wear_server_clipboard_sent
    WearFileOperationOutcome.SENT_TO_RESOURCE -> R.string.wear_resource_send_sent
    WearFileOperationOutcome.NOT_SENT_TO_RESOURCE -> R.string.wear_resource_send_not_sent
    else -> R.string.wear_server_clipboard_not_sent
}

/**
 * S1829: three callers now pass this argument instead of one hard-coded value, so a route that
 * spells the type wrong is a real possibility rather than a theoretical one. The default stays - a
 * browse screen must still open - but it stops being silent: a wrong route used to be
 * indistinguishable from a deliberate music request.
 *
 * S2130: a token the catalog knows but no MediaType covers - documents, "all", "recents" - is not a
 * spelling mistake. The ViewModel routes those three by token and never reads this value for them,
 * so they take the default without the error line that a genuinely unknown token still earns.
 */
private fun parseMediaType(mediaTypeArg: String?): MediaType = when (mediaTypeArg) {
    BrowseCategoryCatalog.TOKEN_MUSIC -> MediaType.MUSIC
    BrowseCategoryCatalog.TOKEN_VIDEOS -> MediaType.VIDEO
    BrowseCategoryCatalog.TOKEN_PHOTOS -> MediaType.PHOTO
    else -> {
        if (BrowseCategoryCatalog.categoryForToken(mediaTypeArg) == null) {
            Timber.e("Browse: unknown media type argument '%s'; falling back to MUSIC", mediaTypeArg)
        }
        MediaType.MUSIC
    }
}

@Composable
private fun ScreenTitle.resolveText(): String = when (this) {
    is ScreenTitle.Text -> value
    is ScreenTitle.Resource -> stringResource(id)
}

@Composable
private fun LoadingContent() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(wearScreenInsets()),
        contentAlignment = Alignment.Center
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(48.dp)
        )
    }
}

/** The selection travels as one value because its ids and its bulk control are never useful apart. */
internal data class MediaSelectionState(
    val selectedIds: Set<Long>,
    val onSelectAll: () -> Unit,
    val onActionsClick: () -> Unit
)

/** What the list draws: the files, the pictures they resolved to, and the library they came from. */
internal data class MediaListData(
    val files: List<WearMediaFile>,
    val thumbnails: Map<Long, WearThumbnail>,
    val mediaType: MediaType
)

@Composable
private fun MediaListContent(
    title: String,
    data: MediaListData,
    listState: ScalingLazyListState,
    viewMode: WearViewMode,
    selection: MediaSelectionState,
    actions: MediaFileActions,
    volume: VolumeReadout
) {
    // The column count comes from the width this composable actually gets, never from the mode name -
    // the same rule the Resources page applies, so the two lists cannot drift apart.
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val columns = GridColumnFit.columnsFor(viewMode, wearListRowWidth(maxWidth).value.toInt())
        val screenInsets = wearScreenInsets()
        WearListSnapToTop(state = listState, active = true)
        WearListColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            // S2136: the refine header is laid over this list rather than in it, so the list has to
            // give back the height it covers - otherwise the first row starts under the icons.
            contentPadding = wearListContentPadding(
                top = screenInsets.calculateTopPadding() + WearRefineHeaderHeight
            )
        ) {
            item {
                val formattedCount = if (data.files.size > MAX_COUNTER_DISPLAY_COUNT) {
                    "###"
                } else {
                    data.files.size.toString()
                }
                val headerTitle = if (data.files.isNotEmpty()) "$title ($formattedCount)" else title
                Text(
                    text = headerTitle,
                    style = MaterialTheme.typography.title2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    textAlign = TextAlign.Center
                )
            }

            // Offered only once a selection exists: on an untouched list they would be controls with
            // nothing to act on.
            mediaFileItems(
                files = data.files,
                columns = columns,
                thumbnails = data.thumbnails,
                mediaType = data.mediaType,
                selectedIds = selection.selectedIds,
                actions = actions
            )
        }

        // S2477: Volume side bar fixed at right edge instead of taking a row in the list
        if (volume.max > 0) {
            VolumeIndicatorSideBar(level = volume.level, max = volume.max)
        }
    }
}

private fun navigateToPlayer(
    navController: NavController,
    file: WearMediaFile,
    mediaType: MediaType
) {
    // The file's own mime type decides; the screen's media type answers only for an unknown one.
    val route = playerRouteFor(file.id, file.mimeType, mediaType, file.name)
    Timber.d("Navigating to: $route for file: ${file.name} (mimeType: ${file.mimeType})")
    navController.navigate(route)
}

/**
 * S2444: everything [BrowseFileOperationsManager] publishes, collected once.
 *
 * The four flows are read together or not at all - the selection decides which dialogs may open, and
 * each of them draws from one of the other three - so collecting them at four separate call sites
 * only spread one concern across the screen function.
 */
private data class BrowseOperationsUi(
    /** Collected beside the ui state rather than inside it, so a tap does not re-emit the whole list. */
    val selectedIds: Set<Long>,
    val allowedOperations: Set<WearFileOperationKind>,
    /** Already narrowed to what this selection can be handed to, so the dialog draws what it is given. */
    val receivers: List<WearSendToReceiverEntry>,
    val run: WearFileOperationRunState
)

@Composable
private fun rememberBrowseOperationsUi(
    operations: BrowseFileOperationsManager,
    sourceReadOnly: StateFlow<Boolean>
): BrowseOperationsUi {
    val selectedIds by operations.selectedFileIds.collectAsStateWithLifecycle()
    val allowedOperations by operations.allowedOperations.collectAsStateWithLifecycle()
    val readOnly by sourceReadOnly.collectAsStateWithLifecycle()
    val receivers by operations.sendToReceivers.collectAsStateWithLifecycle()
    val run by operations.operationRun.collectAsStateWithLifecycle()
    // S4228: a read-only folder offers no deletion; the use case refuses it as well, this only hides the action.
    val offered = if (readOnly) allowedOperations - WearFileOperationKind.DELETE else allowedOperations
    return BrowseOperationsUi(selectedIds, offered, receivers, run)
}

/** What the browse dialogs draw. */
private data class BrowseDialogsState(
    val showActions: Boolean,
    val showDeleteConfirm: Boolean,
    val showReceivers: Boolean,
    val selectedCount: Int,
    val totalCount: Int,
    val selectedFileName: String?,
    val allowedOperations: Set<WearFileOperationKind>,
    val receivers: List<WearSendToReceiverEntry>,
    val run: WearFileOperationRunState
)

/**
 * Every dialog the browse screen can raise, kept together so the screen itself stays readable.
 *
 * Follows `StreamsDialogsHost`: the host owns which dialog is up and what each answer does, and the
 * screen passes only the state and the two visibility setters it holds.
 */
@Composable
private fun BrowseDialogsHost(
    state: BrowseDialogsState,
    viewModel: BrowseViewModel,
    onActionsVisibilityChange: (Boolean) -> Unit,
    onDeleteVisibilityChange: (Boolean) -> Unit,
    onReceiversVisibilityChange: (Boolean) -> Unit,
    onRequestRename: (String?) -> Unit,
    onRequestFileDo: (WearFdSecMode) -> Unit
) {
    fun closeAndRun(operation: WearFileOperation): () -> Unit = {
        onActionsVisibilityChange(false)
        viewModel.fileOperations.runOperation(operation)
    }

    if (state.showActions) {
        FileActionsDialog(
            state = FileActionsDialogState(
                selectedCount = state.selectedCount,
                totalCount = state.totalCount,
                allowedOperations = state.allowedOperations
            ),
            callbacks = FileActionsCallbacks(
                onSelectAllRequested = {
                    viewModel.fileOperations.selectAll()
                },
                onSendToRequested = {
                    onActionsVisibilityChange(false)
                    onReceiversVisibilityChange(true)
                },
                onSendToPhone = closeAndRun(WearFileOperation.SendToPhone),
                onMoveToPhone = closeAndRun(WearFileOperation.MoveToPhone),
                onCopyToWatch = closeAndRun(WearFileOperation.CopyToWatch),
                onMoveToWatch = closeAndRun(WearFileOperation.MoveToWatch),
                onRenameRequested = {
                    onActionsVisibilityChange(false)
                    onRequestRename(state.selectedFileName)
                },
                onEncryptFileDo = {
                    onActionsVisibilityChange(false)
                    onRequestFileDo(WearFdSecMode.ENCRYPT)
                },
                onDecryptFileDo = {
                    onActionsVisibilityChange(false)
                    onRequestFileDo(WearFdSecMode.DECRYPT)
                },
                onDeleteRequested = {
                    onActionsVisibilityChange(false)
                    onDeleteVisibilityChange(true)
                },
                // Closes the menu and leaves the selection standing: the set was gathered one file
                // at a time, and a touch near the rim that meant "not this operation" must not cost
                // it. The screen's own BackHandler still clears it on the next back.
                onDismiss = { onActionsVisibilityChange(false) }
            )
        )
    }

    if (state.showReceivers) {
        ReceiverListDialog(
            receivers = state.receivers,
            onPick = { entry ->
                onReceiversVisibilityChange(false)
                viewModel.fileOperations.runOperation(WearFileOperation.SendToReceiver(entry.id))
            },
            onDismiss = { onReceiversVisibilityChange(false) }
        )
    }

    if (state.showDeleteConfirm) {
        FileDeleteConfirmDialog(
            selectedCount = state.selectedCount,
            onConfirm = {
                onDeleteVisibilityChange(false)
                viewModel.fileOperations.runOperation(WearFileOperation.Delete)
            },
            onDismiss = { onDeleteVisibilityChange(false) }
        )
    }

    if (!state.run.isIdle) {
        OperationRunDialog(
            run = state.run,
            onCancel = viewModel.fileOperations::cancelOperation,
            onDismiss = viewModel.fileOperations::dismissOperationResults
        )
    }
}

/**
 * What a tap on a file means, which depends on whether a batch is running and whether a selection
 * is already open.
 */
private fun browseFileActions(
    viewModel: BrowseViewModel,
    navController: NavController,
    mediaType: MediaType,
    running: Boolean,
    onShowActions: () -> Unit
): MediaFileActions = MediaFileActions(
    // A run in flight owns the list: letting a tap re-select or open a player while files are being
    // moved would act on rows that are already gone.
    onFileClick = { file ->
        if (running) {
            Timber.d("Browse: tap ignored while a file operation is running")
        } else if (viewModel.fileOperations.selectedFileIds.value.isEmpty()) {
            viewModel.selectFile(file)
            // S3383: a container is opened like any other file, only it asks for a credential first.
            // Recognised here, at the point of opening, because it is not media until it is opened -
            // and this entrance is never behind the settings switch, which governs only writing one.
            if (viewModel.fileOperations.isContainer(file)) {
                navController.navigate(WearRoutes.fdSecCredential(file.id, WearFdSecMode.OPEN))
            } else {
                navigateToPlayer(navController, file, mediaType)
            }
        } else {
            viewModel.fileOperations.toggleSelection(file)
        }
    },
    onFileLongClick = { file ->
        if (!running) {
            viewModel.fileOperations.enterSelection(file)
            if (viewModel.fileOperations.selectedFileIds.value.isNotEmpty()) {
                onShowActions()
            }
        }
    },
    onThumbnailNeeded = viewModel::thumbnailFor
)

/** The parts of the list's appearance that do not depend on which files the state carries. */
private data class BrowseListPresentation(
    val title: String,
    val thumbnails: Map<Long, WearThumbnail>,
    val mediaType: MediaType,
    val viewMode: WearViewMode,
    val volume: VolumeReadout
)

/** What a stateless branch offers: repeat the load that failed, or leave the screen. */
private data class BrowseStateActions(
    val onRetry: () -> Unit,
    val onBack: () -> Unit
)

/** Picks the branch for the current state and gives only the list branch a position indicator. */
@Composable
private fun BrowseScaffold(
    uiState: BrowseUiState,
    scrolls: WearScreenScrolls,
    refine: BrowseRefineUi,
    presentation: BrowseListPresentation,
    selection: MediaSelectionState,
    actions: MediaFileActions,
    stateActions: BrowseStateActions
) {
    WearScreenScaffold(
        contentPadding = PaddingValues(0.dp),
        scrollState = scrolls.list,
        // S2754: the list branch is not the only one that scrolls - the state block replacing it
        // carries its own scroll, and leaving that one unmarked is what Play rejected.
        positionIndicator = {
            if (uiState is BrowseUiState.Success) {
                PositionIndicator(scrolls.list)
            } else {
                PositionIndicator(scrolls.stateBlock)
            }
        }
    ) {
        // The header sits over the list rather than inside it (strategic 5.3): as a list item it
        // would scroll away, and it has to stay reachable in exactly the states that need it - a
        // search that emptied the list is undone from this row and nowhere else.
        val overlayVisible = rememberOverlayVisibleOnIdle(scrolls.list)
        Box(modifier = Modifier.fillMaxSize()) {
            BrowseStateBranch(
                uiState = uiState,
                scrolls = scrolls,
                presentation = presentation,
                selection = selection,
                actions = actions,
                stateActions = stateActions
            )

            // S2471: the refine header is only shown when there is content to refine or when active
            // filters produced no matches. When the browse screen is in error, loading, or empty,
            // drawing the header would obscure the central error and retry message.
            // S2473: and only while the list is standing still. The state gate above answers
            // "is there anything to refine"; this answers "is the wearer reading or scrolling",
            // which is a different question and must not be folded into the same condition.
            if (uiState.hasRefinableContent() && overlayVisible) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(wearScreenInsets()),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    WearRefineControlHeader(
                        state = WearRefineHeaderState(
                            searchActive = refine.state.searchQuery.isNotBlank(),
                            // One button, so one active state: either narrowing counts.
                            refineActive = refine.state.contentTypes.isNotEmpty() ||
                                refine.state.sortOrder != BrowseSortOrder.DEFAULT
                        ),
                        labels = WearRefineHeaderLabels(
                            search = stringResource(R.string.wear_browse_search),
                            refine = stringResource(R.string.wear_refine_menu_title)
                        ),
                        actions = WearRefineHeaderActions(
                            onSearchClick = refine.onSearchClick,
                            onRefineClick = refine.onRefineClick
                        )
                    )

                    // The watch refused to offer any input path. Said here rather than in the dialog
                    // because the dialog has already closed by the time the refusal comes back, and an
                    // unsaid refusal reads as a search that matched everything (S1946).
                    if (refine.state.searchInputUnavailable) {
                        Text(
                            text = stringResource(R.string.wear_browse_search_unavailable),
                            style = MaterialTheme.typography.caption2,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

/**
 * S2471: whether this state has anything the refine header could act on.
 *
 * `NoMatches` counts: the query that emptied the list is cleared from that header and nowhere else.
 * Loading, empty and error states do not, because the header would sit over the message they exist
 * to show.
 */
private fun BrowseUiState.hasRefinableContent(): Boolean =
    this is BrowseUiState.Success || this is BrowseUiState.NoMatches

/** Picks the branch for the current state. The header above it is composed in every branch. */
@Composable
private fun BrowseStateBranch(
    uiState: BrowseUiState,
    scrolls: WearScreenScrolls,
    presentation: BrowseListPresentation,
    selection: MediaSelectionState,
    actions: MediaFileActions,
    stateActions: BrowseStateActions
) {
    when (val state = uiState) {
        is BrowseUiState.Loading -> {
            LoadingContent()
        }
        is BrowseUiState.Success -> {
            MediaListContent(
                title = presentation.title,
                data = MediaListData(
                    files = state.files,
                    thumbnails = presentation.thumbnails,
                    mediaType = presentation.mediaType
                ),
                listState = scrolls.list,
                viewMode = presentation.viewMode,
                selection = selection,
                actions = actions,
                volume = presentation.volume
            )
        }
        is BrowseUiState.Empty -> {
            // No retry: the load that produced this emptiness already succeeded.
            WearStateBlock(
                kind = WearStateKind.EMPTY,
                message = state.message.resolveText(),
                onBack = stateActions.onBack,
                scrollState = scrolls.stateBlock
            )
        }
        is BrowseUiState.NoMatches -> {
            // S2471: the refine header sits above the block in NoMatches state, so add top padding
            // so the message is centered below the buttons without collision.
            WearStateBlock(
                modifier = Modifier.padding(top = WearRefineHeaderHeight),
                kind = WearStateKind.EMPTY,
                message = stringResource(R.string.wear_browse_no_matches),
                onBack = stateActions.onBack,
                scrollState = scrolls.stateBlock
            )
        }
        is BrowseUiState.Error -> {
            WearStateBlock(
                kind = WearStateKind.ERROR,
                message = state.message.resolveText(),
                onRetry = stateActions.onRetry,
                onBack = stateActions.onBack,
                scrollState = scrolls.stateBlock
            )
        }
    }
}
