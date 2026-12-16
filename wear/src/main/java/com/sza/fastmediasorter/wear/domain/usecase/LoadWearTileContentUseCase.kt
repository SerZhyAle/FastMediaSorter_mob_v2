package com.sza.fastmediasorter.wear.domain.usecase

import android.content.Context
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.capability.WearDebugToolsGate
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.catalog.HomeSectionCatalog
import com.sza.fastmediasorter.wear.domain.catalog.WearAppCatalog
import com.sza.fastmediasorter.wear.domain.model.HomeSectionVisibility
import com.sza.fastmediasorter.wear.domain.model.WearDestinationId
import com.sza.fastmediasorter.wear.domain.model.WearLaunchTarget
import com.sza.fastmediasorter.wear.domain.model.WearTileContent
import com.sza.fastmediasorter.wear.domain.model.WearTileKind
import com.sza.fastmediasorter.wear.domain.model.WearTileRunningProgram
import com.sza.fastmediasorter.wear.domain.model.WearTileShortcut
import com.sza.fastmediasorter.wear.domain.model.WearTileTargetRef
import com.sza.fastmediasorter.wear.domain.model.destinationFor
import com.sza.fastmediasorter.wear.domain.model.findByTargetRef
import com.sza.fastmediasorter.wear.domain.model.normalizeWearStreamUrl
import com.sza.fastmediasorter.wear.domain.repository.NetworkSourceRepository
import com.sza.fastmediasorter.wear.domain.repository.WearFavoritesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStopwatchSessionRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import com.sza.fastmediasorter.wear.domain.repository.WearTileAssignmentRepository
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * S1955: reads the content for a Wear OS tile from local repositories only.
 *
 * ADR-2: no network call, no Data Layer call to phone, no Wearable clients.
 */
class LoadWearTileContentUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val tileAssignmentRepository: WearTileAssignmentRepository,
    // S3368: Lazy - a tile service start must not construct the network-source repository's protocol
    // stacks; only the RESOURCE tile kind reads the sources, and only when that tile is on the face.
    private val networkSourceRepository: Lazy<NetworkSourceRepository>,
    private val wearStreamChannelRepository: WearStreamChannelRepository,
    private val wearFavoritesRepository: WearFavoritesRepository,
    private val preferencesRepository: WearPreferencesRepository,
    private val capabilities: WearRestrictedCapabilities,
    private val stopwatchSession: WearStopwatchSessionRepository,
    private val debugToolsGate: WearDebugToolsGate = WearDebugToolsGate.Disabled,
) {
    suspend operator fun invoke(kind: WearTileKind): WearTileContent {
        return contentFor(kind)
    }

    private suspend fun contentFor(kind: WearTileKind): WearTileContent = when (kind) {
        WearTileKind.RESOURCE -> loadResourceContent()
        WearTileKind.STREAM -> loadStreamContent()
        WearTileKind.FAVOURITES -> loadFavouritesContent()
        WearTileKind.PROGRAMS -> loadProgramsContent()
        WearTileKind.SECTIONS -> loadSectionsContent()
    }

    /**
     * S2511: the mini-programs, composed from the catalog the Apps screen itself draws.
     *
     * Reading that catalog rather than listing the programs again is what keeps the tile from carrying a
     * second, divergent answer to "which programs exist and in what order".
     *
     * S3555: the stopwatch is the one program that keeps running after its screen is left, and while it
     * does the tile has to say so and lead back to it. The session is read at every draw; the tile is asked
     * to redraw when running starts or stops, so there is nothing to keep in step between those moments.
     */
    private suspend fun loadProgramsContent(): WearTileContent {
        val apps = WearAppCatalog.apps(capabilities, debugToolsGate.offersTicketComposer)
        val stopwatchRunning = stopwatchSession.current().anyRunning
        return WearTileContent.Shortcuts(
            entries = apps.map { app ->
                WearTileShortcut(
                    destinationId = destinationFor(app.id),
                    contentDescription = context.getString(app.labelRes),
                    launchTarget = WearLaunchTarget.Destination(destinationFor(app.id))
                )
            },
            running = if (stopwatchRunning) runningStopwatch() else null
        )
    }

    private fun runningStopwatch(): WearTileRunningProgram = WearTileRunningProgram(
        destinationId = WearDestinationId.STOPWATCH,
        label = context.getString(R.string.wear_tile_programs_stopwatch_running),
        contentDescription = context.getString(R.string.wear_tile_programs_stopwatch_running_desc)
    )

    /**
     * S2511: the home sections, composed from the catalog the home screen itself draws.
     *
     * The Streams row is a runtime user preference rather than a build flag, so the real visibility is read
     * here: a tile built from a hardcoded `true` would offer a section the owner switched off. Reading it is
     * only half the answer - the tile is drawn once and kept, so [SetStreamsSectionEnabledUseCase] is what
     * makes the system come back and ask again after the switch moves.
     *
     * The tile order, not the screen order: the grid is shorter than the catalog, and which sections it can
     * afford to lose is a decision the catalog states rather than one the clamp takes by accident.
     */
    private suspend fun loadSectionsContent(): WearTileContent {
        val streamsEnabled = preferencesRepository.streamsSectionEnabled.first()
        // S3116: null on purpose - the tile is drawn once and kept, so a row that follows what was
        // opened last would go stale between redraws; this grid keeps the broadcast entrance it had.
        // S3178: the same distribution answers the home screen filters by, so the tile and the screen
        // stay one decision in every edition (S4029 declared the sections tile in both again).
        val visibility = HomeSectionVisibility(
            streamsEnabled = streamsEnabled,
            lastUsedApp = null,
            offersMediaAccess = capabilities.offersMediaAccess,
            offersRemoteSources = capabilities.offersRemoteSources,
            offersContentTransfer = capabilities.offersContentTransfer,
            offersVoiceRecording = capabilities.offersVoiceRecording
        )
        return WearTileContent.Shortcuts(
            HomeSectionCatalog.tileSectionsFor(visibility).mapNotNull { section ->
                destinationFor(section.id)?.let { destination ->
                    WearTileShortcut(
                        destinationId = destination,
                        contentDescription = context.getString(section.labelRes),
                        launchTarget = WearLaunchTarget.Destination(destination)
                    )
                }
            }
        )
    }

    private suspend fun loadResourceContent(): WearTileContent {
        val assignment = tileAssignmentRepository.assignmentFor(WearTileKind.RESOURCE)
            as? WearTileTargetRef.Resource

        return when {
            assignment == null -> WearTileContent.Unassigned(WearTileKind.RESOURCE)
            else -> {
                val sources = networkSourceRepository.get().getAllSources()
                val source = sources.findByTargetRef(assignment)
                if (source == null) {
                    WearTileContent.TargetMissing(WearTileKind.RESOURCE)
                } else {
                    WearTileContent.Assigned(
                        title = source.name,
                        subtitle = source.server,
                        launchTarget = WearLaunchTarget.Open(assignment)
                    )
                }
            }
        }
    }

    private suspend fun loadStreamContent(): WearTileContent {
        val assignment = tileAssignmentRepository.assignmentFor(WearTileKind.STREAM)
            as? WearTileTargetRef.Stream

        return when {
            assignment == null -> WearTileContent.Unassigned(WearTileKind.STREAM)
            else -> {
                val channels = wearStreamChannelRepository.getAllChannels()
                val channel = channels.firstOrNull { channel ->
                    normalizeWearStreamUrl(channel.url) == assignment.normalizedUrl
                }
                if (channel == null) {
                    WearTileContent.TargetMissing(WearTileKind.STREAM)
                } else {
                    WearTileContent.Assigned(
                        title = channel.name,
                        subtitle = channel.url,
                        launchTarget = WearLaunchTarget.Open(assignment)
                    )
                }
            }
        }
    }

    private suspend fun loadFavouritesContent(): WearTileContent {
        val favorites = wearFavoritesRepository.getFavorites()
        return if (favorites.isEmpty()) {
            WearTileContent.FavouritesEmpty
        } else {
            val entries = favorites.map { record ->
                record.displayName
            }
            WearTileContent.Assigned(
                // S2511: was an English literal, so the tile read the same on every locale.
                title = context.getString(R.string.wear_tile_favourites_label),
                subtitle = null,
                launchTarget = WearLaunchTarget.Open(WearTileTargetRef.Favourites),
                entries = entries
            )
        }
    }
}
