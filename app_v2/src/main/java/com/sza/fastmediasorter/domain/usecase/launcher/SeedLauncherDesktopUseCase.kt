package com.sza.fastmediasorter.domain.usecase.launcher

import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.launcher.LauncherMeasuredGrid
import com.sza.fastmediasorter.core.launcher.LauncherScreenClass
import com.sza.fastmediasorter.core.launcher.LauncherScreenClassifier
import com.sza.fastmediasorter.core.launcher.LauncherStarterLayoutRules
import com.sza.fastmediasorter.core.launcher.LauncherStarterSets
import com.sza.fastmediasorter.core.launcher.composeForGrid
import com.sza.fastmediasorter.core.panel.LauncherActionCatalog
import com.sza.fastmediasorter.core.panel.OsShortcutCatalog
import com.sza.fastmediasorter.core.util.GmsAvailabilityChecker
import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.data.launcher.AppShortcutDataSource
import com.sza.fastmediasorter.data.local.LocalMediaScanner
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.launcher.LauncherDesktopStores
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.isAllFilesPredefined
import com.sza.fastmediasorter.domain.model.launcher.LauncherCell
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import com.sza.fastmediasorter.domain.model.launcher.LauncherSectionMembership
import com.sza.fastmediasorter.domain.repository.DeviceProfileRepository
import com.sza.fastmediasorter.domain.repository.LauncherDesktopRepository
import com.sza.fastmediasorter.domain.repository.LauncherDesktopState
import com.sza.fastmediasorter.domain.repository.LauncherSectionVisibilityRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.ProvisionDefaultResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.apps.QueryThirdPartyAppsUseCase
import com.sza.fastmediasorter.domain.usecase.apps.ResolveInstalledPackagesUseCase
import com.sza.fastmediasorter.domain.usecase.panel.ResolvePanelRouteAvailabilityUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * S0404: on first entry, fill an empty launcher desktop with a profile-appropriate starter set (ADR-4 -
 * the profile seeds the layout once, then the user owns it). Portrait and landscape are laid out
 * independently for their own column count. [LauncherDesktopRepository.seedIfEmpty] makes this a no-op
 * once a desktop exists, so a later profile change never overwrites the user's arrangement.
 *
 * S1644: the launcher reset needs no code of its own to rebuild the conditional Google section.
 * [ResetLauncherToDefaultsUseCase] calls `clearAll`, which deletes the desktop state row, and
 * `state()` then answers from defaults with both seeded flags false - so the next draw re-enters this
 * seed and re-resolves the services verdict and the installed set against the device as it is now,
 * rather than replaying whatever was true at first install (verified 2026-08-16).
 *
 * This is a HOME-activity first-run path, so the whole body is wrapped in `runCatching`: a failed
 * dependency read (e.g. a Room exception) degrades to an empty desktop the user can fill, never a crash
 * loop on the device's own home surface (audit 2026-07-17, P1).
 */
@Suppress("LongParameterList")
class SeedLauncherDesktopUseCase @Inject constructor(
    private val desktopStores: LauncherDesktopStores,
    private val profiles: DeviceProfileRepository,
    private val resources: ResourceRepository,
    private val settings: SettingsRepository,
    private val routeAvailability: ResolvePanelRouteAvailabilityUseCase,
    private val provisionDefaultResources: ProvisionDefaultResourcesUseCase,
    private val resolveInstalledPackages: ResolveInstalledPackagesUseCase,
    private val queryThirdPartyApps: QueryThirdPartyAppsUseCase,
    private val appShortcuts: AppShortcutDataSource,
    private val seedStarterTaskbarPins: SeedStarterTaskbarPinsUseCase,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    private val desktop: LauncherDesktopRepository get() = desktopStores.desktop
    private val sectionVisibility: LauncherSectionVisibilityRepository get() = desktopStores.sectionVisibility

    /** Result of a single-orientation measured seed attempt. */
    enum class SeedOutcome {
        ALREADY_SEEDED,
        SEEDED_ORIENTATION,
        SEEDED_FROM_EMPTY,
    }

    /** Device facts and installed targets needed to compose or preview a starter desktop. */
    data class StarterSeedInputs(
        val starterResources: LauncherStarterSets.StarterResources,
        val routeLaunchable: Map<String, Boolean>,
        val installedPackages: Set<String>,
        val googleServicesAvailable: Boolean,
        val importedShortcuts: List<LauncherStarterSets.StarterItem>,
        val thirdPartyApps: List<String>,
        val resolvableOsShortcuts: Set<String>,
        val taskbarPinnedPackages: Set<String> = emptySet(),
    )

    private data class SeedInputs(
        val profile: DeviceProfileType,
        val base: StarterSeedInputs,
    )

    /**
     * FMSAND-5682: seeds a single [orientation] using its real measured [grid], persisting initial
     * Screen-0 drawer fold states before inserting cells so the first draw shows no flash.
     */
    suspend fun seedOrientation(
        orientation: LauncherOrientation,
        grid: LauncherMeasuredGrid,
    ): SeedOutcome = withContext(ioDispatcher) {
        runCatching {
            desktop.normalizeSectionSpans()
            val state = desktop.state()
            if (isOrientationSeeded(state, orientation)) {
                SeedOutcome.ALREADY_SEEDED
            } else {
                val wasCompletelyEmpty = !state.seededPortrait && !state.seededLandscape
                // FMSAND-6144: seed starter taskbar pins ahead of loading desktop inputs so the
                // deduplication filter sees the real pinned set before placing cells.
                if (wasCompletelyEmpty) {
                    seedStarterTaskbarPins.seedIfEmpty()
                }
                val inputs = loadSeedInputs()
                // FMSAND-6142: re-read stored columns after slow input loading so a width persisted
                // concurrently by persistColumns governs composition and never gets overwritten.
                val latestColumns = columnsFor(desktop.state(), orientation)
                val effectiveGrid = if (latestColumns > 0 && latestColumns != grid.safeColumns) {
                    grid.copy(columns = latestColumns)
                } else {
                    grid
                }
                val plan = LauncherStarterSets.composeForGrid(
                    profile = inputs.profile,
                    resources = inputs.base.starterResources,
                    routeLaunchable = inputs.base.routeLaunchable,
                    installedPackages = inputs.base.installedPackages,
                    googleServicesAvailable = inputs.base.googleServicesAvailable,
                    importedShortcuts = inputs.base.importedShortcuts,
                    thirdPartyApps = inputs.base.thirdPartyApps,
                    resolvableOsShortcuts = inputs.base.resolvableOsShortcuts,
                    grid = effectiveGrid,
                    taskbarPinnedPackages = inputs.base.taskbarPinnedPackages,
                )
                if (wasCompletelyEmpty) {
                    persistScreenCount(plan.screenCount)
                }
                val ownPackage = context.packageName
                val now = System.currentTimeMillis()
                val inserted = seedSingleOrientation(
                    orientation = orientation,
                    columns = effectiveGrid.safeColumns,
                    items = plan.items,
                    foldedTargetsScreen0 = plan.foldedSectionTargetsScreen0,
                    ownPackage = ownPackage,
                    now = now,
                    backfillAddResourceTile = !wasCompletelyEmpty,
                )
                when {
                    !inserted -> SeedOutcome.ALREADY_SEEDED
                    wasCompletelyEmpty -> SeedOutcome.SEEDED_FROM_EMPTY
                    else -> SeedOutcome.SEEDED_ORIENTATION
                }
            }
        }.onFailure { it.warnUnlessCancellation("Launcher orientation seed failed; leaving desktop empty") }
            .getOrDefault(SeedOutcome.ALREADY_SEEDED)
    }

    /**
     * S5010: true only when the whole starter desktop was laid out from empty - both seeded flags were
     * down, which is a fresh install or a launcher reset. The caller uses that to return to the first
     * screen; the first rotation seeds just the other orientation, so it answers false and must not
     * move the user off the screen he is on. False also for the already-seeded exit and a failed seed.
     */
    suspend operator fun invoke(portraitColumns: Int, landscapeColumns: Int): Boolean = withContext(ioDispatcher) {
        runCatching {
            // S1642: ahead of the already-seeded exit on purpose - a desktop seeded by an earlier build is
            // exactly the one carrying full-row headers, and it is the one this would otherwise skip.
            desktop.normalizeSectionSpans()

            val state = desktop.state()
            if (state.seededPortrait && state.seededLandscape) return@runCatching false

            val wasCompletelyEmpty = !state.seededPortrait && !state.seededLandscape
            if (wasCompletelyEmpty) {
                seedStarterTaskbarPins.seedIfEmpty()
            }
            val inputs = loadSeedInputs()

            // S2309: read behind the same already-seeded early exit as every other probe above, so a
            // desktop that will not be seeded never pays for it (strategic §3.2).
            val screenClass = deviceScreenClass()

            val items = LauncherStarterSets.itemsFor(
                inputs.profile,
                inputs.base.starterResources,
                inputs.base.routeLaunchable,
                inputs.base.installedPackages,
                googleServicesAvailable = inputs.base.googleServicesAvailable,
                importedShortcuts = inputs.base.importedShortcuts,
                thirdPartyApps = inputs.base.thirdPartyApps,
                resolvableOsShortcuts = inputs.base.resolvableOsShortcuts,
                screenClass = screenClass,
                taskbarPinnedPackages = inputs.base.taskbarPinnedPackages,
            )
            if (wasCompletelyEmpty) {
                persistScreenCount(LauncherStarterLayoutRules.ruleFor(screenClass).screenCount)
            }

            val ownPackage = context.packageName
            val now = System.currentTimeMillis()

            if (!state.seededPortrait) {
                seedOrientation(LauncherOrientation.PORTRAIT, portraitColumns, items, ownPackage, now)
            }
            if (!state.seededLandscape) {
                seedOrientation(LauncherOrientation.LANDSCAPE, landscapeColumns, items, ownPackage, now)
            }
            wasCompletelyEmpty
        }.onFailure { it.warnUnlessCancellation("Launcher desktop seed failed; leaving desktop empty") }
            .getOrDefault(false)
    }

    private suspend fun loadSeedInputs(): SeedInputs {
        // A device that becomes Home without ever opening MainActivity has not provisioned its
        // virtual resources yet; do it here (idempotent per slot) so the seed can include them.
        provisionDefaultResources()
        val profile = profiles.getCurrentProfile().first().type
        return SeedInputs(
            profile = profile,
            base = loadReadOnlyInputs(),
        )
    }

    /** Reads starter inputs without mutating resources or desktop state, safe for live previews. */
    suspend fun loadReadOnlyInputs(): StarterSeedInputs = withContext(ioDispatcher) {
        val allResources = resources.getAllResourcesSync()
        val resourceIds = allResources.mapTo(mutableSetOf()) { it.id }
        // Only seed resource-backed cells for ids that still exist, so a stale last-used id (its
        // resource since deleted) never becomes a permanently-dead tile.
        val lastResourceId = settings.getLastUsedResourceId().takeIf { it > 0L && it in resourceIds }
        val starterResources = starterResourcesFrom(allResources, lastResourceId)
        // S2382: launchability, not build presence. The resolver answers both halves and this call
        // used to discard the runtime one, so a first desktop filled with cells for features the user
        // had never switched on. Behind the already-seeded early exit above, so no existing desktop is
        // recomposed by the change (strategic ADR-2).
        val routeLaunchable = routeAvailability.all()
            .mapValues { (_, availability) -> availability.isLaunchable }
        // Behind the already-seeded early-exit above, so a desktop that will not be seeded never pays
        // for the package-manager probe (strategic §3.2).
        val installedPackages = resolveInstalledPackages(LauncherStarterSets.candidatePackages)
        // S1644: one live probe per seed, behind the same early exit as the package snapshot, so a
        // desktop that will not be seeded never pays for it. Outdated services still launch the
        // installed Google apps, so UPDATE_REQUIRED counts as present - only a device that has no
        // Play Services at all goes without the section (strategic §6.2).
        val googleServicesAvailable = when (GmsAvailabilityChecker.evaluateLive(context)) {
            GmsAvailabilityChecker.Status.OK,
            GmsAvailabilityChecker.Status.UPDATE_REQUIRED -> true
            GmsAvailabilityChecker.Status.UNAVAILABLE -> false
        }
        // S1613: behind the same early exit, so a desktop that will not be seeded never pays for it.
        val importedShortcuts = appShortcuts.allPinned().map { shortcut ->
            LauncherStarterSets.StarterItem(
                kind = LauncherCellKind.SHORTCUT,
                target = LauncherCellCommand.PinnedShortcut(
                    packageName = shortcut.packageName,
                    shortcutId = shortcut.id,
                    label = shortcut.label,
                ).encode(),
            )
        }
        // S2015: the user's own applications for the Apps section, behind the same early exit as
        // every other probe above. The exclusion set is the whole starter table's candidate list,
        // which already contains GOOGLE_APP_PACKAGES - so whatever the Google section takes, and
        // whatever the table can place by name, cannot come back a second time through this list.
        val thirdPartyApps = queryThirdPartyApps(LauncherStarterSets.candidatePackages)
        // S2735: which system settings entries actually resolve on this device, behind the same
        // already-seeded early exit as every probe above, so a desktop that will not be seeded never
        // pays for it. A target that does not resolve is a cell that leads nowhere (strategic §3.2).
        val resolvableOsShortcuts =
            OsShortcutCatalog.available(context).mapTo(mutableSetOf()) { it.key }
        val taskbarPinnedPackages = seedStarterTaskbarPins.pinnedAppPackages()
        StarterSeedInputs(
            starterResources = starterResources,
            routeLaunchable = routeLaunchable,
            installedPackages = installedPackages,
            googleServicesAvailable = googleServicesAvailable,
            importedShortcuts = importedShortcuts,
            thirdPartyApps = thirdPartyApps,
            resolvableOsShortcuts = resolvableOsShortcuts,
            taskbarPinnedPackages = taskbarPinnedPackages,
        )
    }

    private fun isOrientationSeeded(state: LauncherDesktopState, orientation: LauncherOrientation): Boolean =
        when (orientation) {
            LauncherOrientation.PORTRAIT -> state.seededPortrait
            LauncherOrientation.LANDSCAPE -> state.seededLandscape
        }

    private fun columnsFor(state: LauncherDesktopState, orientation: LauncherOrientation): Int =
        when (orientation) {
            LauncherOrientation.PORTRAIT -> state.columnsPortrait
            LauncherOrientation.LANDSCAPE -> state.columnsLandscape
        }

    /**
     * The resolved ids the starter table seeds from, split into the closed core set and the open tail.
     *
     * S2321: that division is a rule of its own, not a step of the seed - the six virtual aggregates and
     * the predefined "All files" resource are the entry points the desktop offers to whole content types,
     * and everything else is the user tail the layout budget may legitimately shorten.
     */
    private fun starterResourcesFrom(
        allResources: List<MediaResource>,
        lastResourceId: Long?,
    ): LauncherStarterSets.StarterResources {
        fun idOf(path: String): Long? = allResources.firstOrNull { it.path == path }?.id

        val virtualPaths = setOf(
            LocalMediaScanner.VIRTUAL_PATH_RECENT,
            LocalMediaScanner.VIRTUAL_PATH_ALL_AUDIO,
            LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES,
            LocalMediaScanner.VIRTUAL_PATH_ALL_VIDEO,
            LocalMediaScanner.VIRTUAL_PATH_ALL_DOCS,
            LocalMediaScanner.VIRTUAL_PATH_CAMERA_PHOTOS,
        )
        // S2321: "All files" lives at a real storage path, so the virtual-path filter below cannot see
        // it and it used to reach the desktop only through the budgeted user tail - where a compact
        // screen always cut it. Named here and excluded there, so the core group seeds it exactly once.
        val allFilesId = allResources.firstOrNull { it.isAllFilesPredefined }?.id
        val userResourceIds = allResources
            .filterNot { it.path in virtualPaths || it.id == allFilesId }
            .map { it.id }

        return LauncherStarterSets.StarterResources(
            recentId = idOf(LocalMediaScanner.VIRTUAL_PATH_RECENT),
            allAudioId = idOf(LocalMediaScanner.VIRTUAL_PATH_ALL_AUDIO),
            allImagesId = idOf(LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES),
            allVideoId = idOf(LocalMediaScanner.VIRTUAL_PATH_ALL_VIDEO),
            allDocsId = idOf(LocalMediaScanner.VIRTUAL_PATH_ALL_DOCS),
            cameraId = idOf(LocalMediaScanner.VIRTUAL_PATH_CAMERA_PHOTOS),
            allFilesId = allFilesId,
            lastResourceId = lastResourceId,
            userResourceIds = userResourceIds,
        )
    }

    /**
     * The screen class this device seeds for.
     *
     * Reads the configuration rather than taking it as an argument: the seed already holds the
     * application context, so threading a second argument through the launcher surface would add a
     * parameter to every caller for a value only this function uses (strategic §3.3).
     */
    private fun deviceScreenClass(): LauncherScreenClass {
        val configuration = context.resources.configuration
        return LauncherScreenClassifier.classify(
            smallestWidthDp = configuration.smallestScreenWidthDp,
            screenWidthDp = configuration.screenWidthDp,
            screenHeightDp = configuration.screenHeightDp,
        )
    }

    /**
     * Writes the composed screen count, and only on a full seed.
     *
     * A partial re-seed touches one orientation of a desktop the user has already had in their hands,
     * so overwriting the setting there would discard a number they may have chosen themselves. The
     * rule's count is clamped to the same 1..5 the settings store clamps to on read, so this cannot
     * persist a value the setting would silently change back.
     */
    private suspend fun persistScreenCount(screenCount: Int) {
        val clamped = screenCount.coerceIn(
            LauncherStarterLayoutRules.MIN_SCREEN_COUNT,
            LauncherStarterLayoutRules.MAX_SCREEN_COUNT,
        )
        settings.updateSettings { it.withLauncher { copy(screenCount = clamped) } }
    }

    @Suppress("LongParameterList") // internal single-orientation persistence helper
    private suspend fun seedSingleOrientation(
        orientation: LauncherOrientation,
        columns: Int,
        items: List<LauncherStarterSets.StarterItem>,
        foldedTargetsScreen0: Set<String>,
        ownPackage: String,
        now: Long,
        backfillAddResourceTile: Boolean,
    ): Boolean {
        val cells = buildPlacedCells(orientation, columns, items, ownPackage, now)
        if (desktop.observeCells(orientation).first().isEmpty()) {
            foldedTargetsScreen0.forEach { target ->
                sectionVisibility.setExpanded(orientation, FIRST_SCREEN, target, false)
            }
        }
        val inserted = desktop.seedIfEmpty(orientation, cells)
        if (inserted) {
            val persistedColumns = desktop.updateColumnsIfUnset(orientation, columns)
            resortAllSections(orientation, persistedColumns)
            if (backfillAddResourceTile) {
                backfillAddResourceInOrientation(orientation, persistedColumns, now)
            }
        }
        return inserted
    }

    private suspend fun backfillAddResourceInOrientation(
        orientation: LauncherOrientation,
        columns: Int,
        now: Long,
    ) {
        val target = LauncherCellCommand.LauncherAction(LauncherActionCatalog.KEY_CREATE_RESOURCE).encode()
        val existing = desktop.observeCells(orientation).first()
        if (existing.any { it.target == target }) return
        val cell = LauncherCell(
            id = 0,
            orientation = orientation,
            rowIndex = 0,
            colIndex = 0,
            spanW = 1,
            spanH = 1,
            kind = LauncherCellKind.SHORTCUT,
            target = target,
            labelOverride = null,
            addedAt = now,
            screenIndex = FIRST_SCREEN,
        )
        desktop.addCellInSection(cell, columns, LauncherCellCommand.SECTION_RESOURCES)
    }

    private fun buildPlacedCells(
        orientation: LauncherOrientation,
        columns: Int,
        items: List<LauncherStarterSets.StarterItem>,
        ownPackage: String,
        now: Long,
    ): List<LauncherCell> = LauncherStarterSets.place(items, columns).map { placed ->
        LauncherCell(
            id = 0,
            orientation = orientation,
            rowIndex = placed.rowIndex,
            colIndex = placed.colIndex,
            spanW = placed.spanW,
            spanH = placed.spanH,
            kind = placed.item.kind,
            target = placed.item.target.replace(LauncherStarterSets.OWN_APP_TOKEN, ownPackage),
            labelOverride = null,
            addedAt = now,
            screenIndex = placed.screenIndex,
        )
    }

    private suspend fun seedOrientation(
        orientation: LauncherOrientation,
        columns: Int,
        items: List<LauncherStarterSets.StarterItem>,
        ownPackage: String,
        now: Long,
    ) {
        val latestColumns = columnsFor(desktop.state(), orientation)
        val effectiveColumns = if (latestColumns > 0) latestColumns else columns
        val cells = buildPlacedCells(orientation, effectiveColumns, items, ownPackage, now)
        // S2679: the width this seed laid the cells out at is recorded only when the seed actually
        // placed them. A `false` means this orientation already carries a desktop, whose width belongs
        // to the surface that rendered it. Without this the landscape width stayed 0 until the user
        // rotated the launcher once, and every placement made in between fell back to a constant far
        // narrower than the desktop the seed had just built.
        if (desktop.seedIfEmpty(orientation, cells)) {
            val persistedColumns = desktop.updateColumnsIfUnset(orientation, effectiveColumns)
            resortAllSections(orientation, persistedColumns)
        }
    }

    /**
     * S3031: repacks every section the seed just placed, so a reset that changed the density leaves no
     * loosely packed sections. The starter-set placement is a first pass; this is the dense repack that
     * closes the gaps the first pass may leave on a grid whose width differs from the previous one.
     */
    private suspend fun resortAllSections(orientation: LauncherOrientation, columns: Int) {
        val seededCells = desktop.observeCells(orientation).first()
        val sections = LauncherSectionMembership.sectionsInOrder(seededCells)
        if (sections.isEmpty()) return
        sections.forEach { header ->
            desktop.resortSection(orientation, header.id, columns)
        }
    }

    private companion object {
        const val FIRST_SCREEN = 0
    }
}
