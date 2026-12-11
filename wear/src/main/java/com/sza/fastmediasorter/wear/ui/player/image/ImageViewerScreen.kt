package com.sza.fastmediasorter.wear.ui.player.image

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.CropFree
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.decode.ImageDecoderDecoder
import coil.request.ImageRequest
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.model.VideoScaleMode
import com.sza.fastmediasorter.wear.domain.model.WearContentType
import com.sza.fastmediasorter.wear.domain.model.WearPlaybackMode
import com.sza.fastmediasorter.wear.domain.model.displayName
import com.sza.fastmediasorter.wear.ui.common.ContentTypeCatalog
import com.sza.fastmediasorter.wear.ui.common.KeepScreenOnEffect
import com.sza.fastmediasorter.wear.ui.common.WearAction
import com.sza.fastmediasorter.wear.ui.common.WearScreenScaffold
import com.sza.fastmediasorter.wear.ui.common.wearIsCompactScreen
import com.sza.fastmediasorter.wear.ui.common.wearScreenInsets
import com.sza.fastmediasorter.wear.ui.player.common.PRIMARY_ROW_COLUMNS
import com.sza.fastmediasorter.wear.ui.player.common.PlayerCastMessage
import com.sza.fastmediasorter.wear.ui.player.common.PlayerCommandButton
import com.sza.fastmediasorter.wear.ui.player.common.PlayerCommandGrid
import com.sza.fastmediasorter.wear.ui.player.common.PlayerDialogVisibilities
import com.sza.fastmediasorter.wear.ui.player.common.PlayerDialogsHost
import com.sza.fastmediasorter.wear.ui.player.common.PlayerOverflowMenu
import com.sza.fastmediasorter.wear.ui.player.common.closingWith
import com.sza.fastmediasorter.wear.ui.player.common.playerMenuAction
import com.sza.fastmediasorter.wear.ui.player.common.playerPrimaryRowColumns
import com.sza.fastmediasorter.wear.ui.player.common.rememberPlayerFileActionEntries
import com.sza.fastmediasorter.wear.ui.player.common.rotaryActionSteps
import com.sza.fastmediasorter.wear.ui.player.common.secondaryRowColumns
import timber.log.Timber
import java.util.Locale
import kotlin.math.pow

/** The scrim behind the panel, dark enough to read white text over any picture. */
private const val OVERLAY_SCRIM_ALPHA = 0.6f

private val ERROR_GLYPH_SIZE = 48.dp
private val FALLBACK_NOTICE_TOP_PADDING = 8.dp
private val UNSUPPORTED_OR_OPTIONAL_IMAGE_EXTENSIONS = setOf("heic", "heif", "avif", "jxl", "svg")

private const val SWIPE_THRESHOLD = 100f

// Measured on the owner's Galaxy Watch 7, 480 px wide (S1683 research 02): the platform
// swipe-to-dismiss needs about 305 px of rightward travel, so only a drag starting left of this
// fraction of the width can ever reach it. Leaving that band's rightward drags unconsumed is what
// gives this screen back an exit gesture; forward paging never competes, since dismiss ignores
// leftward travel entirely.
private const val DISMISS_BAND_FRACTION = 0.36f

// S2480, the owner's zones: a tap in the outer thirds pages, a tap in the middle band shows or
// hides the panel. Paging by tap is what makes the swipe optional - on a 480 px round screen the
// swipe competes with the platform dismiss gesture, so it cannot be the only way to page.
private const val TAP_ZONE_PREVIOUS_END_FRACTION = 0.3f
private const val TAP_ZONE_NEXT_START_FRACTION = 0.7f

/** Neutral zoom, and also the floor: a cropped picture never shrinks inside its frame. */
private const val IMAGE_ZOOM_MIN = 1f
private const val IMAGE_ZOOM_MAX = 4f

// One crown detent multiplies the zoom rather than adding to it, so the picture grows by the same
// proportion at every magnification - an additive step feels coarse at 1x and imperceptible at 4x. 1.25 is
// the step MEDIA-VIEWER rule 3 fixes for every viewer.
private const val IMAGE_ZOOM_STEP_FACTOR = 1.25f

/**
 * Image viewer screen for Wear OS.
 * Displays images with swipe navigation between photos.
 */
@Composable
fun ImageViewerScreen(
    viewModel: ImageViewerViewModel = hiltViewModel(),
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val isFavorite by viewModel.isFavorite.collectAsState()
    val castState by viewModel.castManager.castState.collectAsStateWithLifecycle()
    val isCasting = castState.isCasting

    // S3121: this screen draws the file operations as entries of its own menu, so the file-action
    // dialog never opens here and the flag only ever reads false. It is still passed to the shared
    // host, which owns the rename, delete and receiver dialogs the entries do open.
    var showActions by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showReceivers by remember { mutableStateOf(false) }

    val dialogVisibilities = PlayerDialogVisibilities(
        showActions = showActions,
        showDeleteConfirm = showDeleteConfirm,
        showReceivers = showReceivers,
        onActionsVisibilityChange = { showActions = it },
        onDeleteVisibilityChange = { showDeleteConfirm = it },
        onReceiversVisibilityChange = { showReceivers = it }
    )
    val fileActions = rememberPlayerFileActionEntries(
        operations = viewModel.fileOperations,
        visibilities = dialogVisibilities,
        currentFileName = uiState.mediaFile?.name
    )

    LaunchedEffect(uiState.closeScreen) {
        if (uiState.closeScreen) {
            onBack()
        }
    }

    // S2850: a running slideshow is the only thing this screen does by itself, so it is the only
    // thing that earns the display. A picture the wearer stopped on is left to the watch's own
    // display timeout, like every other still screen - holding it for an open file meant an arm
    // dropped over an open photo lit the watch until the battery went.
    KeepScreenOnEffect(enabled = uiState.isSlideshowActive)

    WearScreenScaffold(
        showTimeText = uiState.showControls,
        contentPadding = PaddingValues(0.dp)
    ) {
        when {
            uiState.error != null -> {
                ErrorContent(message = uiState.error!!)
            }
            uiState.isLoading -> {
                CircularProgressIndicator(modifier = Modifier.size(48.dp))
            }
            uiState.mediaFile != null -> {
                ImageViewerContent(
                    uiState = uiState,
                    isFavorite = isFavorite,
                    actions = ImageViewerActions(
                        onBack = onBack,
                        onSwipeLeft = viewModel::navigateToNext,
                        onSwipeRight = viewModel::navigateToPrevious,
                        onToggleSlideshow = viewModel::toggleSlideshow,
                        onToggleFavorite = viewModel::toggleFavorite,
                        onTogglePlaybackMode = viewModel::togglePlaybackMode,
                        onToggleScaleMode = viewModel::toggleScaleMode,
                        onScreenTap = viewModel::onScreenTap,
                        fileActions = fileActions,
                        onToggleCast = viewModel::toggleCast,
                        isCasting = isCasting
                    )
                )
            }
        }
    }

    PlayerDialogsHost(
        operations = viewModel.fileOperations,
        visibilities = dialogVisibilities,
        currentFileName = uiState.mediaFile?.name
    )

    PlayerCastMessage(viewModel.castManager)
}

/** The image viewer's callbacks, bundled the way the audio and video players already bundle theirs. */
private data class ImageViewerActions(
    val onBack: () -> Unit,
    val onSwipeLeft: () -> Unit,
    val onSwipeRight: () -> Unit,
    val onToggleSlideshow: () -> Unit,
    val onToggleFavorite: () -> Unit,
    val onTogglePlaybackMode: () -> Unit,
    val onToggleScaleMode: () -> Unit,
    val onScreenTap: () -> Unit,
    /**
     * S3121: the file operations as menu entries, the capability policy's own answer read through
     * `rememberPlayerFileActionEntries` - never a list this screen composed.
     */
    val fileActions: List<WearAction>,
    val onToggleCast: () -> Unit,
    /** The phone's reported session, which decides only the wording of the one cast entry (S2531). */
    val isCasting: Boolean
)

/**
 * Sends a tap to one of three outcomes by where it landed across the width.
 *
 * `onSwipeRight` is this screen's name for "previous" and `onSwipeLeft` for "next", kept from when
 * the swipe was the only way to page. A zone tap deliberately never reveals the panel: the user who
 * taps the edge asked for the next picture, not for a row of buttons over it.
 */
private fun dispatchZoneTap(xFraction: Float, actions: ImageViewerActions) {
    when {
        xFraction <= TAP_ZONE_PREVIOUS_END_FRACTION -> actions.onSwipeRight()
        xFraction >= TAP_ZONE_NEXT_START_FRACTION -> actions.onSwipeLeft()
        else -> actions.onScreenTap()
    }
}

@Composable
private fun ImageViewerContent(
    uiState: ImageViewerUiState,
    isFavorite: Boolean,
    actions: ImageViewerActions
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                val dismissBandPx = size.width * DISMISS_BAND_FRACTION
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startedInDismissBand = down.position.x <= dismissBandPx
                    var dragOffset = 0f
                    var leaveToPlatform = false
                    val slop = awaitHorizontalTouchSlopOrCancellation(down.id) { change, overSlop ->
                        if (startedInDismissBand && overSlop > 0f) {
                            leaveToPlatform = true
                        } else {
                            change.consume()
                            dragOffset += overSlop
                        }
                    }
                    // A lift that never crossed the horizontal slop is a tap, not a page turn - but
                    // only when no panel button took it first. S2480, measured on the watch: the
                    // Play button sits in the middle band, so its press reached this node as well
                    // and turned the panel straight back on, undoing the hide the command had just
                    // performed. A button consumes the down in the main pass, which travels child
                    // to parent, so the consumption is already visible here.
                    if (slop == null && !leaveToPlatform && !down.isConsumed) {
                        dispatchZoneTap(down.position.x / size.width.toFloat(), actions)
                    }
                    if (slop != null && !leaveToPlatform) {
                        horizontalDrag(slop.id) { change ->
                            dragOffset += change.positionChange().x
                            change.consume()
                        }
                        when {
                            dragOffset < -SWIPE_THRESHOLD -> actions.onSwipeLeft()
                            dragOffset > SWIPE_THRESHOLD -> actions.onSwipeRight()
                        }
                    }
                }
            }
    ) {
        var isImageLoading by remember { mutableStateOf(true) }
        var isImageError by remember(uiState.mediaFile?.uri) { mutableStateOf(false) }
        // Held outside the panel: the panel is dismissed by a tap on the picture, and a menu hosted
        // inside it would take the wearer's half-made choice with it.
        var showMenu by rememberSaveable { mutableStateOf(false) }

        if (isImageError) {
            ImageFallback(uiState.mediaFile?.name, Modifier.align(Alignment.Center))
        } else {
            ZoomableImage(
                uiState = uiState,
                onLoadingChange = { isImageLoading = it },
                onError = { isImageError = true }
            )
        }

        // Loading indicator while image loads
        if (isImageLoading && !isImageError) {
            CircularProgressIndicator(
                modifier = Modifier
                    .size(32.dp)
                    .align(Alignment.Center)
            )
        }

        if (uiState.showControls) {
            ImageBottomPanel(
                uiState = uiState,
                isFavorite = isFavorite,
                actions = actions,
                onOpenMenu = {
                    showMenu = true
                },
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        if (showMenu) {
            PlayerOverflowMenu(
                actions = imageMenuActions(
                    uiState = uiState,
                    isFavorite = isFavorite,
                    actions = actions,
                    onDismiss = { showMenu = false }
                ),
                onDismiss = { showMenu = false }
            )
        }
    }
}

/**
 * The picture itself, pinchable and pannable while it is cropped.
 *
 * S2480: zoom and offset are remembered against the file and the mode, so both reset when either
 * changes - an enlargement is a look at the current frame, never a viewing mode the next picture
 * inherits.
 */
@Composable
private fun ZoomableImage(
    uiState: ImageViewerUiState,
    onLoadingChange: (Boolean) -> Unit,
    onError: () -> Unit
) {
    val cropMode = uiState.scaleMode == VideoScaleMode.CROP_PAN
    val fileId = uiState.mediaFile?.id
    var zoom by remember { mutableFloatStateOf(IMAGE_ZOOM_MIN) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    // The reset is an effect rather than a key on the remembers above: the gesture node below is
    // created once and captures these state objects once, so a keyed remember would hand it a dead
    // object after the first page turn and zoom would stop responding from the second picture on.
    LaunchedEffect(fileId, cropMode) {
        zoom = IMAGE_ZOOM_MIN
        offset = Offset.Zero
    }

    // S4227: the platform decoder animates a GIF or a WebP here only; thumbnails keep their first frame.
    val context = LocalContext.current
    val uri = uiState.mediaFile?.uri
    val request = remember(uri) {
        ImageRequest.Builder(context).data(uri).decoderFactory(ImageDecoderDecoder.Factory()).build()
    }
    AsyncImage(
        model = request,
        contentDescription = uiState.mediaFile?.name,
        modifier = Modifier
            .fillMaxSize()
            .rotaryActionSteps { step ->
                val next = (zoom * IMAGE_ZOOM_STEP_FACTOR.pow(step)).coerceIn(IMAGE_ZOOM_MIN, IMAGE_ZOOM_MAX)
                zoom = next
                if (next <= IMAGE_ZOOM_MIN) offset = Offset.Zero
            }
            .cropTransformGestures(enabled = cropMode, currentZoom = { zoom }) { zoomChange, pan ->
                val next = (zoom * zoomChange).coerceIn(IMAGE_ZOOM_MIN, IMAGE_ZOOM_MAX)
                zoom = next
                offset = if (next <= IMAGE_ZOOM_MIN) Offset.Zero else offset + pan
            }
            .graphicsLayer {
                scaleX = zoom
                scaleY = zoom
                translationX = offset.x
                translationY = offset.y
            },
        contentScale = if (cropMode) ContentScale.Crop else ContentScale.Fit,
        onState = { state ->
            onLoadingChange(state is AsyncImagePainter.State.Loading)
            if (state is AsyncImagePainter.State.Error) {
                Timber.w(state.result.throwable, "AsyncImage failed to load image: %s", uiState.mediaFile?.uri)
                onError()
            }
        }
    )
}

/**
 * Pinch to zoom and drag to pan, alive only while the picture is cropped.
 *
 * Written out rather than delegated to `detectTransformGestures`, which consumes a one-finger drag
 * the moment it passes slop and would take the page-turn swipe with it. Here a single pointer is
 * consumed only once the picture is actually enlarged; at neutral zoom nothing is consumed, so the
 * screen's own tap and swipe node keeps paging exactly as it does in fit mode. A press that never
 * moves is never consumed either, which leaves the tap zones working over a zoomed picture.
 */
private fun Modifier.cropTransformGestures(
    enabled: Boolean,
    currentZoom: () -> Float,
    onTransform: (zoomChange: Float, pan: Offset) -> Unit
): Modifier = if (!enabled) {
    this
} else {
    pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            do {
                val event = awaitPointerEvent()
                val multiTouch = event.changes.size > 1
                if (multiTouch || currentZoom() > IMAGE_ZOOM_MIN) {
                    onTransform(event.calculateZoom(), event.calculatePan())
                    event.changes.forEach { change ->
                        if (change.positionChanged()) {
                            change.consume()
                        }
                    }
                }
            } while (event.changes.any { it.pressed })
        }
    }
}

/**
 * The bottom panel of the image viewer: name, position, slideshow state and the commands.
 *
 * Extracted from the content composable in S2006 - once the panel became conditional the caller
 * crossed detekt's LongMethod ceiling, and a panel that can be hidden is its own thing anyway.
 * Takes the actions bundle rather than one callback per command, which S2472's back command pushed
 * past detekt's parameter ceiling - the bundle is the reason the bundle exists.
 */
@Composable
private fun ImageBottomPanel(
    uiState: ImageViewerUiState,
    isFavorite: Boolean,
    actions: ImageViewerActions,
    onOpenMenu: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = OVERLAY_SCRIM_ALPHA))
            // The scrim stays full-bleed; only its content is inset, so the labels at the ends
            // of the row keep clear of the curve at the bottom of a round screen.
            .padding(wearScreenInsets()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // File name
        Text(
            text = uiState.mediaFile?.displayName ?: "",
            style = MaterialTheme.typography.caption2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = Color.White
        )

        // Slideshow indicator
        if (uiState.isSlideshowActive) {
            Text(
                text = "▶ " + stringResource(R.string.slideshow_active),
                style = MaterialTheme.typography.caption3,
                color = Color.Green,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        ImageCommandRow(
            uiState = uiState,
            onPrevious = actions.onSwipeRight,
            onNext = actions.onSwipeLeft,
            onToggleSlideshow = actions.onToggleSlideshow,
            onTogglePlaybackMode = actions.onTogglePlaybackMode
        )

        ImageSecondaryRow(
            uiState = uiState,
            isFavorite = isFavorite,
            actions = actions,
            onOpenMenu = onOpenMenu
        )

        // S2476: Position counter rendered on its own line under control buttons, matching audio player
        if (uiState.positionText.isNotEmpty()) {
            Text(
                text = uiState.positionText,
                style = MaterialTheme.typography.caption3,
                color = Color.Gray,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp)
            )
        }
    }
}

/**
 * Row 1: previous, the slideshow toggle, next.
 *
 * S2766: three commands, matching the other two players - the slideshow toggle is this screen's
 * play/pause, and the traversal mode is not a primary command, so it moved to the player menu.
 *
 * S2803: the ORIGINAL view restores the row of four the pre-S2766 tree drew - previous, slideshow,
 * traversal mode, next. STORE keeps the three.
 */
@Composable
private fun ImageCommandRow(
    uiState: ImageViewerUiState,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToggleSlideshow: () -> Unit,
    onTogglePlaybackMode: () -> Unit
) {
    val slideshowDesc = stringResource(
        if (uiState.isSlideshowActive) R.string.wear_slideshow_stop else R.string.wear_slideshow_start
    )
    val restored = playerPrimaryRowColumns() != PRIMARY_ROW_COLUMNS
    val playbackModeIcon = when (uiState.playbackMode) {
        WearPlaybackMode.SEQUENTIAL -> Icons.AutoMirrored.Filled.Sort
        WearPlaybackMode.SHUFFLE -> Icons.Filled.Shuffle
        WearPlaybackMode.LOOP -> Icons.Filled.Repeat
    }
    val playbackModeDesc = stringResource(
        when (uiState.playbackMode) {
            WearPlaybackMode.SEQUENTIAL -> R.string.wear_playback_mode_sequential
            WearPlaybackMode.SHUFFLE -> R.string.wear_playback_mode_shuffle
            WearPlaybackMode.LOOP -> R.string.wear_playback_mode_loop
        }
    )

    PlayerCommandGrid(columns = playerPrimaryRowColumns()) { targetSize ->
        PlayerCommandButton(
            onClick = onPrevious,
            icon = Icons.Filled.SkipPrevious,
            contentDescription = stringResource(R.string.previous),
            size = targetSize
        )

        PlayerCommandButton(
            onClick = onToggleSlideshow,
            icon = if (uiState.isSlideshowActive) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            contentDescription = slideshowDesc,
            size = targetSize,
            checked = true,
            iconTint = colorResource(ContentTypeCatalog.tintFor(WearContentType.IMAGE))
        )

        if (restored) {
            PlayerCommandButton(
                onClick = onTogglePlaybackMode,
                icon = playbackModeIcon,
                contentDescription = playbackModeDesc,
                size = targetSize,
                checked = uiState.playbackMode != WearPlaybackMode.SEQUENTIAL
            )
        }

        PlayerCommandButton(
            onClick = onNext,
            icon = Icons.Filled.SkipNext,
            contentDescription = stringResource(R.string.next),
            size = targetSize
        )
    }
}

/**
 * The restored (ORIGINAL) geometry, which is the only view whose rows have a slot to spare.
 *
 * S2803 named it by the primary row's column count; S3121 reads it from one place, because the row
 * and the menu now have to agree on it command by command - a slot the row draws is a menu entry the
 * menu must not.
 */
@Composable
private fun imageRestoredView(): Boolean = playerPrimaryRowColumns() != PRIMARY_ROW_COLUMNS

/** The secondary row draws the favourite above the compact breakpoint, and in the restored view. */
@Composable
private fun imageFavoriteOnPanel(): Boolean = imageRestoredView() || !wearIsCompactScreen()

/** The glyph carries the mode the command will leave, matching the video player's scale button. */
private fun imageScaleIcon(scaleMode: VideoScaleMode) = if (scaleMode == VideoScaleMode.CROP_PAN) {
    Icons.Filled.AspectRatio
} else {
    Icons.Filled.CropFree
}

/**
 * Row 2: back, the favourite where a slot exists, the scale mode where one is spare, and the menu.
 *
 * S2766: the same two-or-three composition the other players draw. This screen shows no playing
 * position, so it takes no progress ring.
 *
 * S3121: the second three-dot button is gone - the file operations end the menu instead (ADR-3), and
 * the slot it freed in the restored view goes to the scale mode the owner asked for (ADR-1).
 */
@Composable
private fun ImageSecondaryRow(
    uiState: ImageViewerUiState,
    isFavorite: Boolean,
    actions: ImageViewerActions,
    onOpenMenu: () -> Unit
) {
    val favoriteDesc = stringResource(R.string.wear_toggle_favorite)
    val menuDesc = stringResource(R.string.wear_file_op_actions)
    val scaleDesc = stringResource(R.string.wear_scale_mode)

    PlayerCommandGrid(columns = secondaryRowColumns()) { targetSize ->
        PlayerCommandButton(
            onClick = actions.onBack,
            icon = Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = stringResource(R.string.wear_navigate_back),
            size = targetSize
        )

        if (imageFavoriteOnPanel()) {
            PlayerCommandButton(
                onClick = actions.onToggleFavorite,
                icon = if (isFavorite) Icons.Filled.Star else Icons.Filled.StarBorder,
                contentDescription = favoriteDesc,
                size = targetSize,
                checked = isFavorite
            )
        }

        if (imageRestoredView()) {
            PlayerCommandButton(
                onClick = actions.onToggleScaleMode,
                icon = imageScaleIcon(uiState.scaleMode),
                contentDescription = scaleDesc,
                size = targetSize,
                checked = uiState.scaleMode == VideoScaleMode.CROP_PAN
            )
        }

        PlayerCommandButton(
            onClick = onOpenMenu,
            icon = Icons.Default.MoreVert,
            contentDescription = menuDesc,
            size = targetSize
        )
    }
}

/**
 * Everything the image viewer's rows shed, in one list.
 *
 * S2766: the traversal mode and the scale mode, plus the favourite below the breakpoint where the
 * row has no slot for it.
 *
 * S3121 (ADR-2, ADR-3): a command drawn on the panel is not repeated here - a command reachable
 * twice is the extra menu trip this ticket removes - and the file operations end the list as entries
 * rather than opening a second dialog behind one. The set is still the capability policy's answer,
 * read through `rememberPlayerFileActionEntries`, never a list this screen composed.
 */
@Composable
private fun imageMenuActions(
    uiState: ImageViewerUiState,
    isFavorite: Boolean,
    actions: ImageViewerActions,
    onDismiss: () -> Unit
): List<WearAction> {
    val playbackModeIcon = when (uiState.playbackMode) {
        WearPlaybackMode.SEQUENTIAL -> Icons.AutoMirrored.Filled.Sort
        WearPlaybackMode.SHUFFLE -> Icons.Filled.Shuffle
        WearPlaybackMode.LOOP -> Icons.Filled.Repeat
    }
    val playbackModeLabel = stringResource(
        when (uiState.playbackMode) {
            WearPlaybackMode.SEQUENTIAL -> R.string.wear_playback_mode_sequential
            WearPlaybackMode.SHUFFLE -> R.string.wear_playback_mode_shuffle
            WearPlaybackMode.LOOP -> R.string.wear_playback_mode_loop
        }
    )
    val favoriteLabel = stringResource(R.string.wear_toggle_favorite)
    val scaleLabel = stringResource(R.string.wear_scale_mode)
    // S2531: the wording carries the state, not a colour - strategic §3.2 accessibility.
    val castLabel = stringResource(
        if (actions.isCasting) R.string.wear_cast_stop else R.string.wear_cast_send
    )
    val castIcon = if (actions.isCasting) Icons.Filled.CastConnected else Icons.Filled.Cast
    // S3121: the primary row draws the traversal mode and the secondary row the scale mode in the
    // restored view only, and that is exactly where these entries would be the second way in.
    val panelDrawsRestoredCommands = imageRestoredView()

    return buildList {
        if (!panelDrawsRestoredCommands) {
            add(
                playerMenuAction(
                    playbackModeLabel,
                    playbackModeIcon,
                    onDismiss,
                    actions.onTogglePlaybackMode
                )
            )
        }
        if (!imageFavoriteOnPanel()) {
            val icon = if (isFavorite) Icons.Filled.Star else Icons.Filled.StarBorder
            add(playerMenuAction(favoriteLabel, icon, onDismiss, actions.onToggleFavorite))
        }
        if (!panelDrawsRestoredCommands) {
            val scaleIcon = imageScaleIcon(uiState.scaleMode)
            add(playerMenuAction(scaleLabel, scaleIcon, onDismiss, actions.onToggleScaleMode))
        }
        add(playerMenuAction(castLabel, castIcon, onDismiss, actions.onToggleCast))
        // S3121: last, and last for the same reason the file-action dialog puts them last - delete
        // closes the list, and the outer rows of a round screen are the easiest to reach by accident.
        addAll(actions.fileActions.map { entry -> entry.closingWith(onDismiss) })
    }
}

/**
 * Returns an uppercase format label when [fileName] carries an image extension whose watch
 * decoder is platform-dependent or absent (MEDIA-VIEWER rules 6, 8.1, 8.2), or null for ordinary
 * formats so the fallback uses generic decode-failure wording.
 */
internal fun imageDecodeFailureFormat(fileName: String?): String? {
    val rawName = fileName?.trim().orEmpty()
    val dotIndex = rawName.lastIndexOf('.')
    if (dotIndex < 0 || dotIndex == rawName.lastIndex) return null
    val extension = rawName.substring(dotIndex + 1).lowercase(Locale.ROOT)
    return if (extension in UNSUPPORTED_OR_OPTIONAL_IMAGE_EXTENSIONS) {
        extension.uppercase(Locale.ROOT)
    } else {
        null
    }
}

/**
 * A photo that cannot be decoded keeps the image glyph rather than a warning icon (ICON-EXTERNAL
 * rule 4) and its file name as the glyph's description, paired with a readable failure notice so
 * unavailable codecs and corrupt files are never hidden silently (MEDIA-VIEWER rule 6).
 */
@Composable
private fun ImageFallback(description: String?, modifier: Modifier = Modifier) {
    val failedFormat = imageDecodeFailureFormat(description)
    val notice = if (failedFormat != null) {
        stringResource(R.string.wear_image_decode_format_failed, failedFormat)
    } else {
        stringResource(R.string.wear_image_decode_failed)
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(wearScreenInsets()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_image),
            contentDescription = description,
            tint = MaterialTheme.colors.onSurfaceVariant,
            modifier = Modifier.size(ERROR_GLYPH_SIZE)
        )
        Text(
            text = notice,
            style = MaterialTheme.typography.caption1,
            color = MaterialTheme.colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = FALLBACK_NOTICE_TOP_PADDING)
        )
    }
}

@Composable
private fun ErrorContent(message: String) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Filled.Warning,
            contentDescription = message,
            tint = MaterialTheme.colors.error,
            modifier = Modifier.size(ERROR_GLYPH_SIZE)
        )
        Text(
            text = message,
            style = MaterialTheme.typography.body1,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(16.dp)
        )
    }
}
