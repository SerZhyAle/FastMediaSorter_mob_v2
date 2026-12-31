package com.sza.fastmediasorter.domain.usecase.launcher

import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.launcher.LauncherMeasuredGrid
import com.sza.fastmediasorter.core.launcher.LauncherSectionCatalog
import com.sza.fastmediasorter.core.launcher.LauncherStarterPreviewProjector
import com.sza.fastmediasorter.core.launcher.LauncherStarterSets
import com.sza.fastmediasorter.core.launcher.composeForGrid
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.launcher.LauncherGadgetVisualProvider
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherStarterPreview
import com.sza.fastmediasorter.domain.model.launcher.LauncherStarterPreviewTile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * Builds a non-mutating preview of the first desktop screen for a target [DeviceProfileType] and
 * [LauncherMeasuredGrid], returning `null` if preview composition fails so callers can fall back.
 */
class BuildLauncherStarterPreviewUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val seedLauncherDesktop: SeedLauncherDesktopUseCase,
    private val gadgetVisualProvider: LauncherGadgetVisualProvider,
    private val resolveCommandLabel: ResolveLauncherCommandLabelUseCase,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    /** Captures read-only device inputs once so switching type/density redraws without re-probing. */
    suspend fun captureInputs(): SeedLauncherDesktopUseCase.StarterSeedInputs =
        withContext(ioDispatcher) { seedLauncherDesktop.loadReadOnlyInputs() }

    /**
     * Builds the Screen-0 preview for [profile] on [grid] using optional pre-captured [inputs].
     * Returns `null` if anything fails so the reset or rebuild dialog works without the picture.
     */
    suspend fun build(
        profile: DeviceProfileType,
        grid: LauncherMeasuredGrid,
        inputs: SeedLauncherDesktopUseCase.StarterSeedInputs? = null,
        taskbarRows: Int = LauncherStarterPreview.DEFAULT_TASKBAR_ROWS,
        taskbarPlacement: String = AppSettings.LAUNCHER_TASKBAR_PLACEMENT_BOTTOM,
    ): LauncherStarterPreview? = withContext(ioDispatcher) {
        runCatching {
            val resolvedInputs = inputs ?: seedLauncherDesktop.loadReadOnlyInputs()
            val plan = LauncherStarterSets.composeForGrid(
                profile = profile,
                resources = resolvedInputs.starterResources,
                routeLaunchable = resolvedInputs.routeLaunchable,
                installedPackages = resolvedInputs.installedPackages,
                googleServicesAvailable = resolvedInputs.googleServicesAvailable,
                importedShortcuts = resolvedInputs.importedShortcuts,
                thirdPartyApps = resolvedInputs.thirdPartyApps,
                resolvableOsShortcuts = resolvedInputs.resolvableOsShortcuts,
                grid = grid,
                taskbarPinnedPackages = resolvedInputs.taskbarPinnedPackages,
            )
            val projected = LauncherStarterPreviewProjector.projectScreen0(
                plan = plan,
                grid = grid,
                ownPackage = context.packageName,
            )
            val rowLimit = grid.safeVisibleRows + EXTRA_SCROLL_HINT_ROW
            val tiles = projected.slots
                .filter { it.renderRow < rowLimit }
                .map { slot -> resolveTile(slot) }
            LauncherStarterPreview(
                columns = projected.columns,
                visibleRows = projected.visibleRows,
                tiles = tiles,
                taskbarRows = taskbarRows,
                taskbarPlacement = taskbarPlacement,
            )
        }.onFailure { error ->
            error.rethrowIfCancellation()
            Timber.w(error, "Failed to build starter preview for $profile")
        }.getOrNull()
    }

    private suspend fun resolveTile(
        slot: LauncherStarterPreviewProjector.PreviewCellSlot,
    ): LauncherStarterPreviewTile = when (slot.item.kind) {
        LauncherCellKind.GADGET -> {
            val gadgetKey = slot.target.substringBefore(GADGET_PARAM_SEPARATOR)
            val visual = gadgetVisualProvider.visualFor(gadgetKey)
            LauncherStarterPreviewTile(
                kind = slot.item.kind,
                renderRow = slot.renderRow,
                renderCol = slot.renderCol,
                spanW = slot.spanW,
                spanH = slot.spanH,
                isFoldedSection = false,
                label = visual?.let { context.getString(it.labelRes) } ?: gadgetKey,
                iconRes = visual?.iconRes,
                iconTintable = visual?.iconTintable == true,
            )
        }

        LauncherCellKind.SECTION -> {
            val command = LauncherCellCommand.decode(slot.target) as? LauncherCellCommand.Section
            val section = command?.let { LauncherSectionCatalog.byKey(it.sectionKey) }
            val label = section?.let { context.getString(it.labelRes) }
                ?: command?.sectionKey
                ?: slot.target
            LauncherStarterPreviewTile(
                kind = slot.item.kind,
                renderRow = slot.renderRow,
                renderCol = slot.renderCol,
                spanW = slot.spanW,
                spanH = slot.spanH,
                isFoldedSection = slot.isFoldedSection,
                label = label,
                packedSlotIndex = slot.packedSlotIndex,
                packedSlotCount = slot.packedSlotCount,
            )
        }

        LauncherCellKind.SHORTCUT -> {
            val command = LauncherCellCommand.decode(slot.target)
            val visual = command?.let { resolveCommandLabel(it) }
            LauncherStarterPreviewTile(
                kind = slot.item.kind,
                renderRow = slot.renderRow,
                renderCol = slot.renderCol,
                spanW = slot.spanW,
                spanH = slot.spanH,
                isFoldedSection = false,
                label = visual?.label ?: slot.target,
                iconRes = visual?.iconRes,
                iconDrawable = visual?.iconDrawable,
                accentRes = visual?.accentRes,
            )
        }
    }

    private companion object {
        const val EXTRA_SCROLL_HINT_ROW = 1
        const val GADGET_PARAM_SEPARATOR = ':'
    }
}
