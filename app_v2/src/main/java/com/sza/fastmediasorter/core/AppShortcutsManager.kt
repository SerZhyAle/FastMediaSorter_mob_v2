package com.sza.fastmediasorter.core

import android.content.Context
import android.content.Intent
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.icon.DecoratedShortcutIcons
import com.sza.fastmediasorter.core.panel.IconHueCatalog
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.core.panel.ResourceTypeIconMap
import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.data.local.db.ResourceEntity
import com.sza.fastmediasorter.data.local.db.StreamSourceDao
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.domain.launcher.LauncherModeContract
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.repository.ProgramLaunchHistoryRepository
import com.sza.fastmediasorter.domain.usecase.launcher.QueryRecentLauncherCommandsUseCase
import com.sza.fastmediasorter.domain.usecase.panel.ResolvePanelRouteAvailabilityUseCase
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.widget.StreamPlayLaunchActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S1925: the only writer of the dynamic half of the app-icon long-press menu. Resources and sub-programs
 * share one budget, so they are published together in one ranked call - two writers would each erase the
 * other's half (strategic ADR-3).
 */
@Singleton
class AppShortcutsManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val resourceDao: ResourceDao,
    private val queryRecentCommands: QueryRecentLauncherCommandsUseCase,
    private val launcherModeContract: LauncherModeContract,
    private val programHistory: ProgramLaunchHistoryRepository,
    private val streamSourceDao: StreamSourceDao,
    private val resolveRouteAvailability: ResolvePanelRouteAvailabilityUseCase,
    @param:ApplicationScope private val appScope: CoroutineScope,
) {
    private val publishMutex = Mutex()

    private val lastRefreshedStream = AtomicReference<String?>(null)

    private val refreshFailureHandler = CoroutineExceptionHandler { _, error ->
        Timber.e(error, "App shortcuts: refresh could not read its sources")
    }

    /** Fire-and-forget: callers are launch and list-loading paths that must not wait on shortcut IPC. */
    fun requestRefresh() {
        appScope.launch(refreshFailureHandler) { publishMutex.withLock { publish() } }
    }

    /**
     * S5143: the playback service rewrites the played stamp on every re-buffer, so only a different stream than
     * the one that last triggered a refresh asks for a new publication.
     */
    fun requestRefreshAfterStreamPlay(streamId: String) {
        if (lastRefreshedStream.getAndSet(streamId) != streamId) requestRefresh()
    }

    private suspend fun publish() {
        val platformMax = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
        val staticIds = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_MANIFEST)
            .mapTo(mutableSetOf()) { it.id }
        val staticCount = staticIds.size
        val slots = DynamicShortcutBudget.dynamicSlots(platformMax, staticCount)
        // S5143 (ADR-5): every source competes on time of use alone, so a user who never enters launcher mode
        // still sees the programs and streams they opened, and no kind of recent holds a reserved quota.
        val recents = (
            journalCandidates(slots) + programCandidates(slots) + resourceCandidates(slots) +
                streamCandidates(slots)
            )
            .filterNot { (candidate, _) -> STATIC_TWIN_OF_ROUTE[candidate.id] in staticIds }
        val allApps = if (launcherModeContract.isAvailableInBuild) {
            listOfNotNull(featureCandidate(InternalRouteCatalog.KEY_ALL_APPS))
        } else {
            emptyList()
        }
        val ranked = DynamicShortcutBudget.rankByRecency(allApps, recents, slots) { it.id }
        val shortcuts = ranked.mapIndexed { rank, candidate -> candidate.toShortcut(rank) }
        try {
            ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
        } catch (e: IllegalArgumentException) {
            Timber.w(
                e,
                "App shortcuts: platform refused %d dynamic shortcuts (max=%d, static=%d); previous set kept",
                shortcuts.size,
                platformMax,
                staticCount,
            )
        } catch (e: IllegalStateException) {
            Timber.w(e, "App shortcuts: publication rejected while the user is locked or rate-limited")
        }
    }

    private suspend fun journalCandidates(limit: Int): List<Pair<ShortcutCandidate, Long>> =
        queryRecentCommands.osAppShortcuts(limit).first()
            .mapNotNull { (recent, launchedAt) -> candidateFor(recent.command)?.let { it to launchedAt } }

    private suspend fun programCandidates(limit: Int): List<Pair<ShortcutCandidate, Long>> =
        programHistory.recent(limit).mapNotNull { launch ->
            queryRecentCommands.shortcutPublicationFor(launch.routeKey)
                ?.let { featureCandidate(launch.routeKey) }
                ?.let { it to launch.lastLaunchedAt }
        }

    private suspend fun resourceCandidates(limit: Int): List<Pair<ShortcutCandidate, Long>> =
        resourceDao.getRecentResourcesSync(limit).map { resourceCandidate(it) to (it.lastBrowseDate ?: 0L) }

    // A switched-off Streams program, or a build without it, publishes no channel.
    private suspend fun streamCandidates(limit: Int): List<Pair<ShortcutCandidate, Long>> =
        if (resolveRouteAvailability(InternalRouteCatalog.KEY_STREAMS).isLaunchable) {
            streamSourceDao.recentlyPlayed(limit).map { streamCandidate(it) to (it.lastPlayedAt ?: 0L) }
        } else {
            emptyList()
        }

    private suspend fun candidateFor(command: LauncherCellCommand): ShortcutCandidate? = when (command) {
        is LauncherCellCommand.Resource -> resourceDao.getResourceByIdSync(command.resourceId)?.let {
            resourceCandidate(it)
        }
        is LauncherCellCommand.Feature -> featureCandidate(command.routeKey)
        else -> null
    }

    private fun featureCandidate(routeKey: String): ShortcutCandidate? {
        val route = InternalRouteCatalog.byKey(routeKey) ?: return null
        val intent = route.intent(context).apply {
            // A shortcut intent without an action is rejected by ShortcutInfo.Builder.
            if (action == null) action = Intent.ACTION_VIEW
        }
        return ShortcutCandidate(
            id = FEATURE_ID_PREFIX + routeKey,
            label = context.getString(route.labelRes),
            iconRes = route.iconRes,
            hueRes = IconHueCatalog.forRoute(routeKey),
            intent = intent,
        )
    }

    private fun resourceCandidate(entity: ResourceEntity) = ShortcutCandidate(
        // The id is read back by shortcuts users pinned before S1925, so its form must not change.
        id = RESOURCE_ID_PREFIX + entity.id,
        label = entity.name,
        iconRes = ResourceTypeIconMap.iconFor(entity.type),
        hueRes = IconHueCatalog.forResourceType(entity.type),
        intent = Intent(context, MainActivity::class.java).apply {
            action = MainActivity.ACTION_BROWSE_RESOURCE
            putExtra(MainActivity.EXTRA_SHORTCUT_RESOURCE_ID, entity.id)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
    )

    /**
     * Its own id prefix: the platform shares one record between a pinned and a dynamic shortcut of the same id, so
     * reusing the pinned `stream_` id would overwrite the channel picture and label the user pinned.
     * The tap goes through the safe trampoline, which plays only a channel still in the saved list.
     */
    private fun streamCandidate(source: StreamSourceEntity) = ShortcutCandidate(
        id = RECENT_STREAM_ID_PREFIX + source.id,
        label = source.title,
        iconRes = if (source.mediaKind == MEDIA_KIND_AUDIO) R.drawable.ic_audio else R.drawable.ic_video,
        hueRes = IconHueCatalog.forRoute(InternalRouteCatalog.KEY_STREAMS),
        intent = StreamPlayLaunchActivity.createIntent(context, source.url),
    )

    private fun ShortcutCandidate.toShortcut(rank: Int): ShortcutInfoCompat =
        ShortcutInfoCompat.Builder(context, id)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(DecoratedShortcutIcons.forGlyph(context, iconRes, hueRes))
            .setIntent(intent)
            .setRank(rank)
            .build()

    private class ShortcutCandidate(
        val id: String,
        val label: String,
        @param:DrawableRes val iconRes: Int,
        @param:ColorRes val hueRes: Int,
        val intent: Intent,
    )

    private companion object {
        const val RESOURCE_ID_PREFIX = "resource_"
        const val FEATURE_ID_PREFIX = "route_"
        const val RECENT_STREAM_ID_PREFIX = "recent_stream_"
        const val MEDIA_KIND_AUDIO = "AUDIO"

        // S5143: a program the manifest already declares statically must not spend a second, dynamic place.
        val STATIC_TWIN_OF_ROUTE: Map<String, String> = mapOf(
            FEATURE_ID_PREFIX + InternalRouteCatalog.KEY_CLIPBOARD_SEND to "clipboard_send",
            FEATURE_ID_PREFIX + InternalRouteCatalog.KEY_CLIPBOARD_GET to "clipboard_get",
        )
    }
}

/** S1925: the pure half of publication - how many places exist and who gets them. */
internal object DynamicShortcutBudget {

    /** The platform counts manifest shortcuts against the same per-activity limit and refuses the whole call. */
    fun dynamicSlots(platformMax: Int, staticCount: Int): Int = (platformMax - staticCount).coerceAtLeast(0)

    /**
     * S5143 (ADR-5): [leading] keeps its order and its places; the rest are ordered by time of use, newest first,
     * and an object two sources both offer keeps only its latest entry.
     */
    fun <T> rankByRecency(leading: List<T>, recents: List<Pair<T, Long>>, slots: Int, idOf: (T) -> String): List<T> {
        val leadingIds = leading.mapTo(mutableSetOf(), idOf)
        val newestFirst = recents
            .sortedByDescending { it.second }
            .map { it.first }
            .filterNot { idOf(it) in leadingIds }
            .distinctBy(idOf)
        return (leading + newestFirst).take(slots)
    }
}
