package com.sza.fastmediasorter.domain.usecase.launcher

import android.content.Context
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.data.local.db.LauncherLaunchStatsDao
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.repository.LauncherJournalRepository
import com.sza.fastmediasorter.domain.repository.LauncherPinsRepository
import com.sza.fastmediasorter.domain.usecase.panel.ResolvePanelRouteAvailabilityUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** A recent launcher launch, paired with the visual the taskbar draws for it. */
data class RecentLauncherCommand(
    val command: LauncherCellCommand,
    val visual: LauncherCommandVisual,
)

/**
 * S0404/S1097/S2242/S3412: the taskbar's "recent" strip. Built from the app's own journal (ADR-7) and
 * sorted by launch frequency (S3412) with recency tie-break. Spans every command kind the user launched.
 *
 * S2242: deduplicates commands already pinned to the taskbar via [LauncherPinsRepository] so a pinned
 * shortcut does not appear twice in the recent strip / Start panel.
 *
 * A program command whose route is switched off or absent from the build is dropped from the strip,
 * the same as in [osAppShortcuts].
 */
class QueryRecentLauncherCommandsUseCase @Inject constructor(
    private val journal: LauncherJournalRepository,
    private val pins: LauncherPinsRepository,
    private val statsDao: LauncherLaunchStatsDao,
    private val resolveVisual: ResolveLauncherCommandLabelUseCase,
    private val resolveRouteAvailability: ResolvePanelRouteAvailabilityUseCase,
    @ApplicationContext private val context: Context,
) {

    operator fun invoke(limit: Int): Flow<List<RecentLauncherCommand>> =
        combine(
            journal.recentCommands(LauncherJournalRepository.MAX_RECENT_PROGRAMS),
            statsDao.observeAll(),
            pins.observePins(),
        ) { recentCommands, statsList, pinnedList ->
            val pinnedCommands = pinnedList.map { it.second }.toSet()
            val statsMap = statsList.associateBy { it.target }
            val ranked = recentCommands
                .filter { command -> command !in pinnedCommands }
                .sortedWith(
                    compareByDescending<LauncherCellCommand> { statsMap[it.encode()]?.launchCount ?: 0 }
                        .thenByDescending { statsMap[it.encode()]?.lastLaunchedAt ?: 0L }
                )
            stabilizeClipboardPair(ranked)
                .mapNotNull { resolve(it) }
                .take(limit)
        }.flowOn(Dispatchers.IO)

    /**
     * The system-menu surface has no independent resource/program quotas: journal recency decides
     * every available place, and commands that cannot become an Android shortcut drop before ranks do.
     */
    fun osAppShortcuts(limit: Int): Flow<List<Pair<RecentLauncherCommand, Long>>> =
        journal.recentCommands(limit * 2)
            .map { recentCommands ->
                // S5143: the publisher ranks every source by time of use, so each entry carries its launch time.
                val launchedAt = statsDao.getAllSync().associate { it.target to it.lastLaunchedAt }
                recentCommands
                    .filter { isOpenableFromShortcut(it) }
                    .mapNotNull { resolveVisual.shortcutPublication(it) }
                    .take(limit)
                    .map { it to (launchedAt[it.command.encode()] ?: 0L) }
            }
            .flowOn(Dispatchers.IO)

    /** S5143: a program launched outside the launcher, held to the same publication rules as a journal entry. */
    suspend fun shortcutPublicationFor(routeKey: String): RecentLauncherCommand? {
        val command = LauncherCellCommand.Feature(routeKey)
        return if (isOpenableFromShortcut(command)) resolveVisual.shortcutPublication(command) else null
    }

    // A switched-off sub-program would open its settings instead of itself, which is not what its caption promises.
    private suspend fun isOpenableFromShortcut(command: LauncherCellCommand): Boolean =
        command !is LauncherCellCommand.Feature || resolveRouteAvailability(command.routeKey).isLaunchable

    private suspend fun resolve(command: LauncherCellCommand): RecentLauncherCommand? {
        // An app must still be launchable to earn a recents slot. ResolveLauncherCommandLabelUseCase
        // keeps an uninstalled package as a named placeholder (right for a desktop cell the user
        // removes by hand), but a recents entry that cannot open is noise, so drop it here.
        if (command is LauncherCellCommand.App) {
            if (command.packageName == context.packageName) return null
            if (context.packageManager.getLaunchIntentForPackage(command.packageName) == null) return null
        }
        if (!isRouteLaunchable(command)) return null
        val visual = resolveVisual(command) ?: return null
        return RecentLauncherCommand(command, visual)
    }

    // Same reason as [isOpenableFromShortcut], plus the section variant: a switched-off program's recents
    // icon would open its settings, so it earns no slot until the user turns the program back on.
    private suspend fun isRouteLaunchable(command: LauncherCellCommand): Boolean = when (command) {
        is LauncherCellCommand.Feature -> resolveRouteAvailability(command.routeKey).isLaunchable
        is LauncherCellCommand.FeatureSection -> resolveRouteAvailability(command.routeKey).isLaunchable
        else -> true
    }

    // Keeps "Send" before "Get" as one adjacent pair whenever both appear in recents, so two similar
    // clipboard icons never swap spots after a press and trick the user into overwriting their clipboard.
    private fun stabilizeClipboardPair(commands: List<LauncherCellCommand>): List<LauncherCellCommand> {
        val sendIndex = commands.indexOf(CLIPBOARD_SEND)
        val getIndex = commands.indexOf(CLIPBOARD_GET)
        if (sendIndex < 0 || getIndex < 0) return commands
        val remaining = commands.filterTo(ArrayList(commands.size)) {
            it != CLIPBOARD_SEND && it != CLIPBOARD_GET
        }
        val insertAt = minOf(minOf(sendIndex, getIndex), remaining.size)
        remaining.add(insertAt, CLIPBOARD_GET)
        remaining.add(insertAt, CLIPBOARD_SEND)
        return remaining
    }

    private companion object {
        val CLIPBOARD_SEND = LauncherCellCommand.Feature(InternalRouteCatalog.KEY_CLIPBOARD_SEND)
        val CLIPBOARD_GET = LauncherCellCommand.Feature(InternalRouteCatalog.KEY_CLIPBOARD_GET)
    }
}
