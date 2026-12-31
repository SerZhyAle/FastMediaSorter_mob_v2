package com.sza.fastmediasorter.core.xr

import com.sza.fastmediasorter.domain.model.FileFilter
import java.io.Serializable

/**
 * Shared transport and caller-side models for immersive XR launch flows.
 * The contract lives in src/main so both VR and phone flavors compile against the same types.
 */
enum class VrLaunchMode : Serializable {
    DIAGNOSTIC_PLAYLIST,
    FILE_URI,
    RESOURCE_BROWSE,
}

/**
 * How the immersive host gives the viewer back.
 *
 * [ACTIVITY_RESULT] answers a caller that is still there and waits for a result.
 * [LEGACY_PANEL_RETURN] opens the [VrPanelReturnTarget] again. A launch from the flat player needs it:
 * the player removes its own task on entry, so there is nobody left to receive a result.
 */
enum class VrLaunchDeliveryMode : Serializable {
    ACTIVITY_RESULT,
    LEGACY_PANEL_RETURN,
}

enum class VrMediaType : Serializable {
    IMAGE,
    VIDEO,
    GIF,
}

/**
 * S1218 (ADR-1): where the launched media comes from, stated by the caller instead of guessed from
 * the address inside the validator - which is the one place a live channel used to be rejected.
 *
 * [LOCAL_FILE] is a filesystem path or a `file://` / `content://` URI the immersive host resolves to
 * a [java.io.File]. [NETWORK_STREAM] is an address ExoPlayer opens over the network; nothing is
 * materialised to disk, so the host's file resolvers are skipped for it entirely.
 */
enum class VrLaunchSourceKind : Serializable {
    LOCAL_FILE,
    NETWORK_STREAM,
    ;

    companion object {
        private const val serialVersionUID: Long = 1L
    }
}

/**
 * S1233: one navigable item of the ordered list handed to the immersive host.
 *
 * The type travels with the entry instead of being sniffed from the extension, because the caller
 * reads it off the domain model and the host would otherwise have to guess - its current guess
 * (`extension in {jpg,jpeg,png}`, everything else to ExoPlayer) is wrong for webp/heic.
 *
 * @property sourcePath the path the flat player lists the file under. It is not always the launch
 * address, and the return has to name the file the flat way.
 */
data class VrPlaylistEntry(
    val fileUriString: String,
    val mediaType: VrMediaType,
    val displayTitle: String? = null,
    val sourcePath: String? = null,
) : Serializable {
    companion object {
        private const val serialVersionUID: Long = 1L
    }
}

enum class VrLaunchPoint : Serializable {
    PLAYER_BADGE,
    OVERFLOW_MENU,
    SETTINGS_TEST,
    BROWSE_TILE,

    // S1114: VR entry from the video transport controls row (reachable in fullscreen), both hosts.
    CONTROLS_ROW,
}

/**
 * Caller-owned playback state reserved for the flat-player round-trip.
 * S0295 defines the shared shape; concrete player restoration lands in S0292.
 */
data class PlayerStateSnapshot(
    val fileUriString: String? = null,
    val playlistIndex: Int = -1,
    val videoPositionMs: Long = 0L,
    val videoPlaybackSpeed: Float = 1.0f,
    val photoZoom: Float = 1.0f,
    val photoPanX: Float = 0.0f,
    val photoPanY: Float = 0.0f,
    val commandPanelVisible: Boolean = true,
    val fullscreen: Boolean = false,
    val slideshowState: String? = null,
    val videoIsPlaying: Boolean = false,
    val videoVolume: Float = 1.0f,
) : Serializable {

    /**
     * The snapshot is the state of one file, so a neighbour reached by NEXT/PREV must not inherit its
     * position. The scheme is stripped on both sides: a flat-player snapshot may carry `file:///...`
     * while a launch path is a bare path for the same file.
     */
    fun describesSource(sourceUri: String): Boolean {
        val mine = fileUriString ?: return false
        return mine.removePrefix("file://") == sourceUri.removePrefix("file://")
    }

    companion object {
        val EMPTY = PlayerStateSnapshot()
    }
}

sealed class VrPanelReturnTarget : Serializable {
    /**
     * @property sourcePinProof lets the returning player into a PIN-protected source once; without it
     * the viewer would be asked for a code already entered in this session.
     * @property fileFilter the Browse filter the player was opened under, so PREV/NEXT keep their order.
     */
    data class Player(
        val resourceId: Long,
        val windowId: String,
        val sourceFilePath: String,
        val playlistIndex: Int,
        val resumeIsPlaying: Boolean,
        val resumeSlideshowEnabled: Boolean,
        val detectedStereoModeName: String? = null,
        val snapshot: PlayerStateSnapshot = PlayerStateSnapshot.EMPTY,
        val sourcePinProof: String? = null,
        val fileFilter: FileFilter? = null,
    ) : VrPanelReturnTarget()

    data class Settings(
        val initialTab: Int,
    ) : VrPanelReturnTarget()
}

data class StartVrPlaybackRequest(
    val launchMode: VrLaunchMode,
    val fileUriString: String? = null,
    val mediaType: VrMediaType,
    val source: VrLaunchPoint,
    val snapshot: PlayerStateSnapshot? = null,
    val deliveryMode: VrLaunchDeliveryMode = VrLaunchDeliveryMode.ACTIVITY_RESULT,
    val resourceId: Long? = null,
    // S1233: the surrounding ordered list, so the HUD's PREV/NEXT have somewhere to go. Empty means
    // "navigate nothing" and the host falls back to the single fileUriString.
    val playlist: List<VrPlaylistEntry> = emptyList(),
    val playlistIndex: Int = -1,
    // S1218: defaulted so every pre-existing caller keeps its meaning without naming the kind.
    val sourceKind: VrLaunchSourceKind = VrLaunchSourceKind.LOCAL_FILE,
    // S1218: a live channel has a name but no filename, and the name is known only here at launch.
    val displayTitle: String? = null,
    // Null when no live player hands it over; the host then reads what is stored for the resource.
    val continuation: VrContinuation? = null,
) : Serializable {

    companion object {
        fun diagnosticPlaylist(
            source: VrLaunchPoint,
            snapshot: PlayerStateSnapshot? = null,
            deliveryMode: VrLaunchDeliveryMode = VrLaunchDeliveryMode.ACTIVITY_RESULT,
        ): StartVrPlaybackRequest = StartVrPlaybackRequest(
            launchMode = VrLaunchMode.DIAGNOSTIC_PLAYLIST,
            mediaType = VrMediaType.IMAGE,
            source = source,
            snapshot = snapshot,
            deliveryMode = deliveryMode,
        )

        fun resourceBrowse(
            resourceId: Long,
            source: VrLaunchPoint,
            deliveryMode: VrLaunchDeliveryMode = VrLaunchDeliveryMode.ACTIVITY_RESULT,
        ): StartVrPlaybackRequest = StartVrPlaybackRequest(
            launchMode = VrLaunchMode.RESOURCE_BROWSE,
            mediaType = VrMediaType.VIDEO,
            source = source,
            deliveryMode = deliveryMode,
            resourceId = resourceId,
        )
    }
}

data class VrLaunchInput(
    val launchMode: VrLaunchMode,
    val fileUriString: String? = null,
    val mediaType: VrMediaType,
    val deliveryMode: VrLaunchDeliveryMode = VrLaunchDeliveryMode.ACTIVITY_RESULT,
    val snapshot: PlayerStateSnapshot? = null,
    val resourceId: Long? = null,
    // S1233: see StartVrPlaybackRequest.playlist - carried through unchanged.
    val playlist: List<VrPlaylistEntry> = emptyList(),
    val playlistIndex: Int = -1,
    // S1218: carried through from the request unchanged - see StartVrPlaybackRequest.
    val sourceKind: VrLaunchSourceKind = VrLaunchSourceKind.LOCAL_FILE,
    val displayTitle: String? = null,
    val continuation: VrContinuation? = null,
) : Serializable {

    fun requireFileUriString(): String = requireNotNull(fileUriString) {
        "VrLaunchInput requires a fileUriString when launchMode=FILE_URI"
    }

    fun requireResourceId(): Long = requireNotNull(resourceId) {
        "VrLaunchInput requires a resourceId when launchMode=RESOURCE_BROWSE"
    }

    companion object {
        const val EXTRA_LAUNCH_INPUT = "extra_vr_launch_input"
        const val EXTRA_LAUNCH_RESULT = "extra_vr_launch_result"
        const val EXTRA_RETURN_TARGET = "extra_vr_return_target"

        // Token keys carry only a primitive string resolved via VrLaunchPayloadHolder, so system_server
        // never unmarshals an application type out of a task's base Intent (S0382, ADR-2).
        const val EXTRA_LAUNCH_INPUT_TOKEN = "extra_vr_launch_input_token"
        const val EXTRA_LAUNCH_RESULT_TOKEN = "extra_vr_launch_result_token"
        const val EXTRA_RETURN_TARGET_TOKEN = "extra_vr_return_target_token"

        fun fromRequest(request: StartVrPlaybackRequest): VrLaunchInput = VrLaunchInput(
            launchMode = request.launchMode,
            fileUriString = request.fileUriString,
            mediaType = request.mediaType,
            deliveryMode = request.deliveryMode,
            snapshot = request.snapshot,
            resourceId = request.resourceId,
            playlist = request.playlist,
            playlistIndex = request.playlistIndex,
            sourceKind = request.sourceKind,
            displayTitle = request.displayTitle,
            continuation = request.continuation,
        )
    }
}

enum class VrLaunchUnavailableReason : Serializable {
    NoRuntime,
    RuntimeDied,
    NotYetSupported,
    InvalidUri,
    DecoderFailed,
    DisabledByUser,
}

sealed class VrLaunchResult : Serializable {
    data object CompletedNormally : VrLaunchResult()
    data object CancelledByUser : VrLaunchResult()
    data class Crashed(val reason: String) : VrLaunchResult()
    data class Unavailable(val reason: VrLaunchUnavailableReason) : VrLaunchResult()
}
