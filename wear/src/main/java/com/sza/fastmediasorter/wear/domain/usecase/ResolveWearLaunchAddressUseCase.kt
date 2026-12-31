package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.capability.WearDebugToolsGate
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.capability.offersTouristProgram
import com.sza.fastmediasorter.wear.domain.model.MediaType
import com.sza.fastmediasorter.wear.domain.model.WearDestinationId
import com.sza.fastmediasorter.wear.domain.model.WearFileOpenRequest
import com.sza.fastmediasorter.wear.domain.model.WearLaunchAddress
import com.sza.fastmediasorter.wear.domain.model.WearLaunchTarget
import com.sza.fastmediasorter.wear.domain.model.WearTileTargetRef
import com.sza.fastmediasorter.wear.domain.model.findByTargetRef
import com.sza.fastmediasorter.wear.domain.model.foldWearStreamIdentity
import com.sza.fastmediasorter.wear.domain.model.normalizeWearStreamUrl
import com.sza.fastmediasorter.wear.domain.repository.NetworkSourceRepository
import com.sza.fastmediasorter.wear.domain.repository.SelectedMediaManager
import com.sza.fastmediasorter.wear.domain.repository.WearMediaRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristFocusRequests
import dagger.Lazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.net.URISyntaxException
import javax.inject.Inject

/**
 * S1955: turns what an outside caller asked for into the address that opens it.
 *
 * A tile is tapped when the app may never have run, so resolution has to read the stores rather than the
 * app's live state. Only the stream target needs the player's numeric route, and that number is handed out
 * by an in-memory singleton which is empty on a fresh process - hence [PrepareWearStreamPlaybackUseCase] is
 * called here to fill it before an address is returned (strategic §6.8).
 *
 * A target that no longer resolves returns null rather than a fallback, because "the thing you pinned is
 * gone" and "here is the home screen" are different answers and the caller has to be able to tell them
 * apart (strategic §5.2).
 *
 * S2751: the answer is a [WearLaunchAddress] rather than a navigation route. The route table and the
 * player picker are presentation, and reaching for them from here was the inverted dependency this ticket
 * removed; the navigation branch maps the address it gets back.
 */
// Each collaborator serves one target kind of the sealed WearLaunchTarget; grouping them would name a
// service the watch does not have, and every target kind added since S1955 has brought its own reader.
@Suppress("LongParameterList")
class ResolveWearLaunchAddressUseCase @Inject constructor(
    // S3368: Lazy, so the network-source repository (the SMB/FTP/SFTP stacks and the encrypted-prefs
    // store behind it) is not constructed during this use case's own construction - which happens on
    // every cold start, since MainActivity injects this field. Only a tile that names a resource
    // reaches [resolveResource], the one reader.
    private val networkSourceRepository: Lazy<NetworkSourceRepository>,
    private val streamChannelRepository: WearStreamChannelRepository,
    private val prepareWearStreamPlayback: PrepareWearStreamPlaybackUseCase,
    private val prepareWearFilePlayback: PrepareWearFilePlaybackUseCase,
    private val capabilities: WearRestrictedCapabilities,
    private val debugToolsGate: WearDebugToolsGate = WearDebugToolsGate.Disabled,
    private val prepareWearNetworkFilePlayback: PrepareWearNetworkFilePlaybackUseCase,
    private val wearMediaRepository: Lazy<WearMediaRepository>,
    private val selectedMediaManager: SelectedMediaManager,
    private val focusRequests: WearTouristFocusRequests,
) {

    suspend operator fun invoke(target: WearLaunchTarget): WearLaunchAddress? {
        return addressFor(target)
    }

    private suspend fun addressFor(target: WearLaunchTarget): WearLaunchAddress? = when (target) {
        // S3178: the picker assigns a tile to a resource or a channel, both of which are remote
        // sources; the File target is content arriving from outside this watch.
        is WearLaunchTarget.Pick ->
            if (capabilities.offersRemoteSources) WearLaunchAddress.TileTargetPicker(target.kind) else null

        is WearLaunchTarget.Open -> resolveOpen(target.ref)
        is WearLaunchTarget.File -> if (capabilities.offersContentTransfer) resolveFile(target) else null
        is WearLaunchTarget.NetworkFile ->
            if (capabilities.offersRemoteSources) resolveNetworkFile(target) else null
        is WearLaunchTarget.LocalFile ->
            if (capabilities.offersMediaAccess) resolveLocalFile(target) else null
        is WearLaunchTarget.Destination -> screenFor(target.id)

        // FMSAND-5669: a refused Tourist records no focus, so a later open of Tourist is not steered by it.
        is WearLaunchTarget.TouristFocus ->
            screenFor(WearDestinationId.TOURIST)?.also { focusRequests.request(target.metric) }
    }

    /**
     * S2511 / S2995: resolves static destination addresses. A restricted capability returns null in
     * the builds where it is disabled.
     *
     * S3178: this is the narrowest place the whole store boundary can be enforced for an OUTSIDE caller.
     * A tile, a complication, a launch intent from the paired phone and another application's shortcut
     * all arrive here carrying a destination name, none of them having passed through a screen this
     * build drew - so a destination filtered out of the home or Apps catalog is still nameable unless
     * it is refused here too. Null is the existing "the thing you pinned is gone" answer and is the
     * right one: the caller is told the address did not resolve rather than being sent somewhere else.
     */
    private fun screenFor(id: WearDestinationId): WearLaunchAddress.Screen? =
        if (offers(id)) WearLaunchAddress.Screen(id) else null

    /**
     * S3178: whether this build offers the destination, by the same categories as
     * `wear/config/store-boundary-policy.json`. Exhaustive rather than `else -> true`: a destination
     * added later must be classified deliberately, and an unclassified one reaching the store artifact
     * is exactly the silent widening the policy exists to prevent.
     */
    private fun offers(id: WearDestinationId): Boolean = when (id) {
        WearDestinationId.RESOURCES,
        WearDestinationId.STREAMS -> capabilities.offersRemoteSources

        WearDestinationId.PHONE,
        WearDestinationId.PHONE_CAMERA -> capabilities.offersContentTransfer

        WearDestinationId.LOCAL,
        WearDestinationId.FAVOURITES -> capabilities.offersMediaAccess

        WearDestinationId.NETWORK_MONITOR ->
            capabilities.offersDeviceDiagnostics && capabilities.offersNearbyDeviceState

        WearDestinationId.SYSTEM_INFO -> capabilities.offersDeviceDiagnostics

        // S4147: the same pair the Apps catalog asks for - the dashboard reports activity as well as
        // the device, and the store policy files its route under health.
        WearDestinationId.TOURIST -> capabilities.offersTouristProgram()

        WearDestinationId.VOICE_RECORDER,
        WearDestinationId.BROADCAST -> capabilities.offersVoiceRecording

        WearDestinationId.BLOOD_PRESSURE,
        WearDestinationId.MOTION_MONITOR -> capabilities.offersHealthFeatures

        WearDestinationId.BODY_SENSOR -> capabilities.offersBodySensorDiagnostics

        // S3362: the two screens a swipe cannot leave. Declaring no permission is what kept them in
        // the store-safe group below; WO-V3 is about the gesture, not about the manifest.
        WearDestinationId.WATER_FLASHLIGHT,
        WearDestinationId.SOS -> capabilities.offersScreenTakeoverPrograms

        // S3362: the clipboard's one action is a Data Layer round trip to the paired phone.
        WearDestinationId.CLIPBOARD -> capabilities.offersContentTransfer

        // FMSAND-5642: debug-only ticket composer; gated on build type, voice recording, and transfer.
        WearDestinationId.TICKET_COMPOSER ->
            debugToolsGate.offersTicketComposer &&
                capabilities.offersVoiceRecording &&
                capabilities.offersContentTransfer

        // The store-safe surface: no permission, no user content, no device data.
        WearDestinationId.APPS,
        WearDestinationId.CALCULATOR,
        WearDestinationId.GAME,
        WearDestinationId.STOPWATCH,
        WearDestinationId.BATTERY_STATUS,
        WearDestinationId.HOME -> true
    }

    private suspend fun resolveOpen(ref: WearTileTargetRef): WearLaunchAddress? = when (ref) {
        WearTileTargetRef.Favourites -> screenFor(WearDestinationId.FAVOURITES)
        is WearTileTargetRef.Resource -> if (capabilities.offersRemoteSources) resolveResource(ref) else null
        is WearTileTargetRef.Stream -> if (capabilities.offersRemoteSources) resolveStream(ref) else null
    }

    /** The overview screen re-reads the store from its id, so the address survives a cold start as is. */
    private suspend fun resolveResource(ref: WearTileTargetRef.Resource): WearLaunchAddress? =
        networkSourceRepository.get()
            .getAllSources()
            .findByTargetRef(ref)
            ?.let { WearLaunchAddress.SourceOverview(it.id, it.name) }

    private suspend fun resolveStream(ref: WearTileTargetRef.Stream): WearLaunchAddress? {
        val channels = streamChannelRepository.getAllChannels()
        val targetNormalized = normalizeWearStreamUrl(ref.normalizedUrl)
        val targetFolded = foldWearStreamIdentity(targetNormalized)
        val channel = channels.firstOrNull { normalizeWearStreamUrl(it.url) == targetNormalized }
            ?: channels.firstOrNull { foldWearStreamIdentity(it.url) == targetFolded }
            ?: return null
        val playback = prepareWearStreamPlayback(channel)
        // S4261: a handed-off broadcast that plays from nowhere here has no player to open; the launch lands
        // where an unknown target does instead of on a player with nothing selected.
        return WearLaunchAddress.StreamPlayback(playback.fileId, playback.isVideo).takeUnless { playback.unplayable }
    }

    private suspend fun resolveFile(target: WearLaunchTarget.File): WearLaunchAddress {
        val playback = prepareWearFilePlayback(WearFileOpenRequest(target.path, target.mimeType))
        return WearLaunchAddress.MediaFile(playback.fileId, playback.mimeType, fileName = target.path)
    }

    private suspend fun resolveNetworkFile(target: WearLaunchTarget.NetworkFile): WearLaunchAddress? {
        networkSourceRepository.get().getSourceById(target.sourceId) ?: return null
        val playback = prepareWearNetworkFilePlayback.prepareByUri(
            sourceId = target.sourceId,
            uri = target.uri,
            name = target.name,
            mimeType = target.mimeType
        )
        return WearLaunchAddress.MediaFile(
            fileId = playback.fileId,
            mimeType = playback.mimeType.ifBlank { target.mimeType },
            fileName = target.name
        )
    }

    private suspend fun resolveLocalFile(target: WearLaunchTarget.LocalFile): WearLaunchAddress? = when {
        target.uri.startsWith(CONTENT_URI_PREFIX, ignoreCase = true) -> resolveContentUriFile(target)
        target.uri.startsWith(FILE_URI_PREFIX, ignoreCase = true) || target.uri.startsWith("/") ->
            resolveDirectLocalFile(target)
        else -> null
    }

    private suspend fun resolveContentUriFile(target: WearLaunchTarget.LocalFile): WearLaunchAddress? {
        val mediaId = target.uri.substringAfterLast('/').toLongOrNull()
        val mediaType = if (target.mimeType.startsWith("video/", ignoreCase = true)) {
            MediaType.VIDEO
        } else {
            MediaType.MUSIC
        }
        val mediaFile = mediaId?.let { wearMediaRepository.get().getMediaFileById(it, mediaType) }
        return mediaFile?.let { file ->
            selectedMediaManager.selectFile(file = file, isNetworkSource = false)
            WearLaunchAddress.MediaFile(
                fileId = file.id,
                mimeType = file.mimeType ?: target.mimeType,
                fileName = file.name
            )
        }
    }

    private suspend fun resolveDirectLocalFile(target: WearLaunchTarget.LocalFile): WearLaunchAddress? {
        val file = localFileFor(target.uri)?.takeIf { candidate ->
            withContext(Dispatchers.IO) { candidate.exists() && candidate.isFile }
        }
        return file?.let { existing ->
            val request = WearFileOpenRequest(path = existing.path, mimeType = target.mimeType)
            val playback = prepareWearFilePlayback(request)
            WearLaunchAddress.MediaFile(playback.fileId, playback.mimeType, fileName = target.name)
        }
    }

    private fun localFileFor(uri: String): File? = if (uri.startsWith("/")) {
        File(uri)
    } else {
        try {
            File(URI(uri))
        } catch (_: URISyntaxException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val CONTENT_URI_PREFIX = "content://"
        const val FILE_URI_PREFIX = "file:"
    }
}
