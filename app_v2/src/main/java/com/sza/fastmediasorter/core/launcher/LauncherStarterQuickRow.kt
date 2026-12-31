package com.sza.fastmediasorter.core.launcher

import com.sza.fastmediasorter.core.launcher.LauncherStarterSets.StarterItem
import com.sza.fastmediasorter.core.launcher.LauncherStarterSets.StarterResources
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherResourceMode

/**
 * FMSAND-6144: profile-specific quick-access row seated immediately under the single-row top bar
 * on TV and car screens so media playback, music, streams, phone and navigation appear above the fold.
 */
internal object LauncherStarterQuickRow {

    private const val NOW_PLAYING_SPAN_W = 2
    private const val NOW_PLAYING_SPAN_H = 1
    private const val TV_NOW_PLAYING_MIN_COLS = 6
    private const val FIRST_SCREEN = 0

    fun itemsFor(
        profile: DeviceProfileType,
        resources: StarterResources,
        routeLaunchable: Map<String, Boolean>,
        installedPackages: Set<String>,
        taskbarPinnedPackages: Set<String>,
        columns: Int,
    ): List<StarterItem> = when (profile) {
        DeviceProfileType.TV_MEDIA_BOX -> tvRow(resources, routeLaunchable, columns)
        DeviceProfileType.CAR_HEAD_UNIT -> carRow(resources, routeLaunchable, installedPackages, taskbarPinnedPackages)
        else -> emptyList()
    }

    private fun tvRow(
        resources: StarterResources,
        routeLaunchable: Map<String, Boolean>,
        columns: Int,
    ): List<StarterItem> = buildList {
        resources.recentId?.let { add(resourceShortcut(it)) }
        resources.allAudioId?.let { add(resourceShortcut(it)) }
        resources.allVideoId?.let { add(resourceShortcut(it)) }
        if (routeLaunchable[InternalRouteCatalog.KEY_STREAMS] == true) {
            add(featureShortcut(InternalRouteCatalog.KEY_STREAMS))
        }
        if (columns >= TV_NOW_PLAYING_MIN_COLS) {
            add(nowPlayingGadget())
        }
    }

    private fun carRow(
        resources: StarterResources,
        routeLaunchable: Map<String, Boolean>,
        installedPackages: Set<String>,
        taskbarPinnedPackages: Set<String>,
    ): List<StarterItem> = buildList {
        add(nowPlayingGadget())
        resources.allAudioId?.let { add(resourceShortcut(it)) }
        if (routeLaunchable[InternalRouteCatalog.KEY_STREAMS] == true) {
            add(featureShortcut(InternalRouteCatalog.KEY_STREAMS))
        }
        LauncherStarterSets.DIALER_CANDIDATES
            .firstOrNull { it in installedPackages && it !in taskbarPinnedPackages }
            ?.let { add(appShortcut(it)) }
        if (LauncherStarterSets.PACKAGE_MAPS in installedPackages &&
            LauncherStarterSets.PACKAGE_MAPS !in taskbarPinnedPackages
        ) {
            add(appShortcut(LauncherStarterSets.PACKAGE_MAPS))
        }
    }

    private fun nowPlayingGadget(): StarterItem = StarterItem(
        kind = LauncherCellKind.GADGET,
        target = LauncherGadgetSeedPolicy.KEY_AUDIO_NOW_PLAYING,
        spanW = NOW_PLAYING_SPAN_W,
        spanH = NOW_PLAYING_SPAN_H,
        screenIndex = FIRST_SCREEN,
    )

    private fun resourceShortcut(resourceId: Long): StarterItem = StarterItem(
        kind = LauncherCellKind.SHORTCUT,
        target = LauncherCellCommand.Resource(resourceId, LauncherResourceMode.BROWSE).encode(),
        screenIndex = FIRST_SCREEN,
    )

    private fun featureShortcut(routeKey: String): StarterItem = StarterItem(
        kind = LauncherCellKind.SHORTCUT,
        target = LauncherCellCommand.Feature(routeKey).encode(),
        screenIndex = FIRST_SCREEN,
    )

    private fun appShortcut(packageName: String): StarterItem = StarterItem(
        kind = LauncherCellKind.SHORTCUT,
        target = LauncherCellCommand.App(packageName).encode(),
        screenIndex = FIRST_SCREEN,
    )
}
