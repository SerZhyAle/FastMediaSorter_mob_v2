package com.sza.fastmediasorter.ui.launcher

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.debug.StrictModeHelper
import com.sza.fastmediasorter.core.launcher.LauncherRoleManager
import com.sza.fastmediasorter.core.panel.LauncherActionCatalog
import com.sza.fastmediasorter.core.screencapture.MenuScreenshotLauncher
import com.sza.fastmediasorter.core.screencapture.ScreenshotGestureActionDispatcher
import com.sza.fastmediasorter.core.screencapture.gesture.GestureAccessibilityActions
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityLauncherHomeBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.LauncherDesktopSwipeAction
import com.sza.fastmediasorter.domain.model.ScreenshotGestureAction
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellUi
import com.sza.fastmediasorter.domain.model.launcher.LauncherWallpaper
import com.sza.fastmediasorter.domain.network.HotspotStateSource
import com.sza.fastmediasorter.ui.launcher.gadget.LauncherGadgetHost
import com.sza.fastmediasorter.ui.launcher.gadget.LauncherGadgetRegistry
import com.sza.fastmediasorter.ui.launcher.grid.LauncherCellViewBinder
import com.sza.fastmediasorter.ui.launcher.grid.LauncherGridGeometry
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherAddFlowHostActions
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherAddFlowManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherAllAppsGestureManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherAppActionMenuManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherCellActionMenuManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherCellScreenMenuManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherChargingHoldPolicy
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherContactPickManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherContactStepState
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherDesktopActions
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherDesktopGeometryManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherDesktopSwipeActionHandler
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherEditModeManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherFeatureActionManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherGadgetRenderManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherIdleScreenOffManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherInstantPhotoCaptureManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherModalSurfaceManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherOpenAllAppsRequest
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherResizeManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherResourceActionManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherResourceCreateManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherResourceOperations
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherScreenLockManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherScreenPagingManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherScreenTransitionManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherScrollThumbManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherSectionActionsManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherSensorPermissionManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherStatusStripManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherStreamActionManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherTaskbarCallbacks
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherTaskbarChromePx
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherTaskbarManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherTaskbarPlacementManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherTrayManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherTrayPermissionManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherWallpaperManager
import com.sza.fastmediasorter.ui.launcher.helpers.hasHorizontalDesktopSwipeAction
import com.sza.fastmediasorter.ui.launcher.helpers.resolveDesktopSwipeAction
import com.sza.fastmediasorter.ui.launcher.tray.LauncherTrayCallbacks
import com.sza.fastmediasorter.ui.main.helpers.ResourceVrCinemaLaunchManager
import com.sza.fastmediasorter.ui.main.helpers.StartupNoticeManager
import com.sza.fastmediasorter.ui.player.helpers.BlackScreenOverlayManager
import com.sza.fastmediasorter.ui.player.helpers.SystemBarsManager
import com.sza.fastmediasorter.ui.settings.LauncherSettingsDialogFragment
import com.sza.fastmediasorter.ui.settings.LauncherWallpaperSettingsDialogFragment
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.widget.ResourceShortcutPinManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import javax.inject.Inject

/**
 * S0404: the device home surface. Declared with a HOME intent-filter but shipped disabled - the
 * component is enabled only when the user turns launcher mode on (strategic ADR-2), so builds
 * without the mode behave exactly as before.
 *
 * Home is pressed constantly, so this screen stays cheap: it renders from a Room-backed Flow and
 * plain drawables, holds no player or image-loading target, and survives rotation by recomputing
 * the grid in place instead of being recreated.
 */
@Suppress("LargeClass")
@AndroidEntryPoint
open class LauncherHomeActivity : BaseActivity<ActivityLauncherHomeBinding>() {

    // Public so the Start menu can tell the in-app desktop from the device home screen (S5319).
    open val isHomeSurface: Boolean get() = true

    private val viewModel: LauncherHomeViewModel by viewModels()

    // S5000: the explicit charging hold is added to the global answer rather than replacing it, so a user
    // whose prevent-sleep is on keeps today's behaviour. It wins over the power-saving level on purpose:
    // the switch is a launcher-scoped choice and a connected charger removes the battery argument for
    // standing the hold down. The charger is not a settings emission, so the charging collector in
    // observeData re-applies this on a plug event.
    override fun keepScreenAwakeFor(settings: AppSettings): Boolean =
        super.keepScreenAwakeFor(settings) ||
            LauncherChargingHoldPolicy.holdsScreen(
                settings.launcherKeepScreenOnWhileCharging,
                viewModel.chargingConnected.value,
            )

    private val modalSurfaces by lazy { LauncherModalSurfaceManager(supportFragmentManager) }

    private var desktopGestureManager: LauncherAllAppsGestureManager? = null

    /** S2384: set by the double tap while its ACTION_DOWN is still being dispatched. */
    private var screenOffTakenByDoubleTap = false

    private var desktopGestureCancelledChildren = false

    // S2737: null until the policy has been applied once, which is also the point the binding is safe to
    // touch - the re-assert on focus return reads it and must not run before that first pass.
    private var statusBarHiddenByPolicy: Boolean? = null

    @Inject
    lateinit var gadgetRegistry: LauncherGadgetRegistry

    @Inject
    lateinit var screenshotGestureActionDispatcher: ScreenshotGestureActionDispatcher

    /** S2268: empty on every flavor but noLegal - the double-tap lock falls back to the black screen. */
    @Inject
    lateinit var gestureAccessibilityActions: Set<@JvmSuppressWildcards GestureAccessibilityActions>

    @Inject
    lateinit var menuScreenshotLaunchers: Set<@JvmSuppressWildcards MenuScreenshotLauncher>

    // S1421: the one node that owns the freed status band (ADR-2). Injected rather than built here because
    // it needs the singleton signal registry; the activity only hands it the view and the lifecycle.
    @Inject
    lateinit var statusStripManager: LauncherStatusStripManager

    @Inject
    lateinit var hotspotStateSource: HotspotStateSource

    // S1402: the desktop can now carry the "leave launcher mode" action, and handing the home role back
    // is this manager's job - the same one the Start menu row uses.
    @Inject
    lateinit var roleManager: LauncherRoleManager

    // S1423: the one shared launch every home-screen entry point uses; this host never builds the
    // Add Resource intent itself.
    @Inject
    lateinit var resourceCreateManager: LauncherResourceCreateManager

    // S1424: the same pin request the main window's "Add to home screen" makes, so the desktop's copy
    // of that row produces an identical shortcut rather than a lookalike.
    @Inject
    lateinit var resourceShortcutPinManager: ResourceShortcutPinManager

    // S1424: activity-scoped, and it watches XR availability from its own init block - so it must be
    // injected rather than built, or the desktop would read a state nobody is collecting.
    @Inject
    lateinit var resourceVrCinema: ResourceVrCinemaLaunchManager

    // S1415: registered here for the same reason as contactPickManager below - a contract registered after
    // the Activity is STARTED throws. The activity only owns the launcher; whether and when to ask is the
    // tray manager's decision (Rule 3). S5040, S5067: how the question is put - explanation first, one
    // permission at a time - is this manager's, for the SIM and the Bluetooth ask alike.
    private val trayPermissionManager = LauncherTrayPermissionManager(this) { isHomeSurface }

    // S1179: a field initialiser for the same reason as the two above - it registers a permission
    // contract. Which gadget needs which permission, and whether to ask at all, is the manager's
    // decision (Rule 3); the activity only owns where the cell goes.
    private val sensorPermissionManager = LauncherSensorPermissionManager(this)

    // S1930: a field initialiser for the same reason again - a widget's configuration screen is an
    // Activity, and its contract must be registered before this one is STARTED. What the answer means,
    // and whether a cell is placed because of it, is the add flow's decision (Rule 3). addFlowManager
    // is lazy and is only dereferenced when a result actually arrives, long after it exists.
    private val widgetConfiguration = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result -> addFlowManager.onWidgetConfigured(result.resultCode == RESULT_OK) }

    // A field initialiser, not setupViews(): BaseActivity posts that call, so it runs after the Activity
    // is STARTED and an activity-result contract registered there would throw. The operations are passed
    // as functions so nothing is dereferenced at this point in construction.
    private val contactPickManager = LauncherContactPickManager(
        activity = this,
        pickIntent = { action -> viewModel.contactPickIntent(action) },
        resolvePick = { action, picked, messenger ->
            viewModel.resolveContactPick(action, picked, messenger)
        },
        onTargetPicked = { target -> addFlowManager.addShortcut(LauncherCellCommand.Contact(target)) },
        // S2099: the in-flight action lives in saved state next to the target square, so both halves of
        // an unfinished add survive a process kill together. Lambdas for the same reason as the four
        // above - viewModel must not be touched while this initialiser runs.
        readPendingAction = { viewModel.pendingContactAction },
        writePendingAction = { action -> viewModel.pendingContactAction = action },
        // S2102: the same arrangement for the step that runs before the system picker, plus the channel
        // list the messenger choice needs. Bundled rather than four more parameters, which would put
        // this constructor at detekt's LongParameterList ceiling.
        stepState = LauncherContactStepState(
            readStep = { viewModel.pendingContactStep },
            writeStep = { action -> viewModel.pendingContactStep = action },
            readChannels = { viewModel.pendingContactChannels },
            writeChannels = { channels -> viewModel.pendingContactChannels = channels },
            // S2240: the messenger chosen before the contact, stored beside the other two legs so the
            // whole MESSAGE flow survives a kill behind the system picker as one piece.
            readMessenger = { viewModel.pendingContactMessenger },
            writeMessenger = { packageName -> viewModel.pendingContactMessenger = packageName },
        ),
        // Wrapped in a lambda rather than handed over directly: reading the property would dereference
        // viewModel here, which this initialiser must not do.
        listMessengers = { viewModel.listInstalledMessengers() },
    )

    private val cellBinder = LauncherCellViewBinder(
        onCellClick = { viewModel.onCellTapped(it) },
        onEmptySlotClick = { row, col -> addFlowManager.openContentPicker(row, col) },
        onRemoveClick = { viewModel.removeCell(it.cell.id) },
        // editModeManager is lateinit, but this lambda only fires on a long-press in edit mode - long
        // after setupViews() has created it.
        onCellDragStart = { view, cellUi -> editModeManager.startCellDrag(view, cellUi) },
        onCellEditTap = { view, cellUi -> cellScreenMenuManager.show(view, cellUi) },
        // resizeManager is lateinit for the same reason: a resize handle only exists on a gadget cell in
        // edit mode, rendered after setupViews() has built the manager.
        onAttachResizeHandle = { handle, cellUi -> resizeManager.attachHandle(handle, cellUi) },
        onCellLongPress = { view, cellUi -> showCellActions(view, cellUi) },
        onSectionClick = { cellUi -> viewModel.sections.toggle(cellUi.cell) },
        onSectionLongClick = { _, cellUi -> sectionActionsManager.show(cellUi) },
    )

    private lateinit var taskbarManager: LauncherTaskbarManager

    private lateinit var placementManager: LauncherTaskbarPlacementManager

    private lateinit var editModeManager: LauncherEditModeManager

    // S1101: created in setupViews() like the other managers; onStart/onStop forward the foreground edges.
    private lateinit var wallpaperManager: LauncherWallpaperManager

    // S2210: one-shot photo capture manager for instant photo wallpaper mode. Built lazily - only the
    // instant-photo wallpaper mode ever reaches it, and most launcher sessions run another backdrop.
    private val instantPhotoCaptureManager by lazy { LauncherInstantPhotoCaptureManager(this) }

    private var instantPhotoCaptureJob: Job? = null

    private lateinit var resizeManager: LauncherResizeManager

    // S1741 / S2384: owns the inactivity countdown; its outcome is the shared screen-off decision point.
    private lateinit var idleScreenOffManager: LauncherIdleScreenOffManager

    /** S2268: the section long-press menu and its dialogs, lifted out of this class unchanged. */
    private val sectionActionsManager by lazy {
        LauncherSectionActionsManager(this, viewModel) { geometryManager.currentColumns() }
    }

    /**
     * S2301: the edit-mode menu of a single cell, built on the first tap while editing - a Home visit
     * that never enters edit mode builds none of it.
     */
    private val cellScreenMenuManager by lazy {
        LauncherCellScreenMenuManager(
            screenCount = { viewModel.launcherDesktopSettings.value.launcherScreenCount },
            // The column count belongs to the screen drawing the desktop, so it is read at the moment of
            // the tap rather than captured when the menu was built.
            onMoveToScreen = { cellId, screenIndex ->
                viewModel.moveCellToScreen(cellId, screenIndex, geometryManager.currentColumns())
            },
        )
    }

    /** S2268 / S2384: the one screen-off decision point, with the desktop's black screen as its fallback. */
    private val screenLockManager by lazy {
        LauncherScreenLockManager(gestureAccessibilityActions, ::showBlackScreen)
    }

    internal fun lockScreen(): Boolean = screenLockManager.turnScreenOff()

    // S1560: one overlay per Activity, built on the first black-screen tap - a fresh manager per tap
    // would leak the previous overlay view on the decor view instead of reusing its hide path.
    private val blackScreenOverlayManager by lazy {
        BlackScreenOverlayManager(
            WeakReference(this),
            SystemBarsManager(this),
            onVisibilityChanged = { isVisible ->
                if (::wallpaperManager.isInitialized) {
                    if (isVisible) {
                        // S3335: the overlay raises and drops without an activity edge of its own, so the
                        // freeze flag is driven from here or it would stand for the rest of the session.
                        wallpaperManager.onPause()
                        wallpaperManager.onStop()
                    } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        wallpaperManager.onStart()
                        wallpaperManager.onResume()
                    }
                }
                // The overlay's SystemBarsManager never saw the bar this activity hid itself, so its
                // hide() restores the bar and the swipe behavior. Skipped below STARTED: onStop has
                // already given the bar back and it must stay shown for whatever opens next.
                if (!isVisible && statusBarHiddenByPolicy == true &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                ) {
                    statusBarController.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    statusBarController.hide(WindowInsetsCompat.Type.statusBars())
                }
            },
        )
    }

    // S2667: one layout pass over this desktop was measured at 1.53 s, so re-padding it when the black
    // screen hides the bars - and again when it hands them back - froze the launcher for over a second
    // on every idle screen-off. The overlay restores the insets it took, so skipping the recompute for
    // the length of that episode leaves the padding it already had, which is the same one.
    private val insetPaddingSuspendedByBlackScreen: () -> Boolean =
        { blackScreenOverlayManager.isChangingSystemBars }

    // Built lazily on the first long press: most Home visits never open the popup at all.
    private val shortcutMenuManager by lazy {
        LauncherAppActionMenuManager(
            scope = lifecycleScope,
            queryAppShortcuts = { packageName -> viewModel.appShortcutsOf(packageName) },
            startAppShortcut = { shortcut, bounds -> viewModel.launchAppShortcut(shortcut, bounds) },
            launchApp = { packageName -> viewModel.run(LauncherCellCommand.App(packageName)) },
            // The column count belongs to the screen drawing the desktop, not to the stored desktop,
            // so it is read at the moment of the tap rather than captured when the menu was built.
            placeOnDesktop = { packageName ->
                viewModel.placeAppOnDesktop(packageName, geometryManager.currentColumns())
            },
            pinToTaskbar = { packageName -> viewModel.pinAppToTaskbar(packageName) },
            appInfoIntent = { packageName -> viewModel.appInfoIntent(packageName) },
            uninstallIntent = { packageName -> viewModel.uninstallIntent(packageName) },
            removeDesktopCell = { cellId -> viewModel.removeCell(cellId) },
        )
    }

    // S1424: lazy for the same reason as shortcutMenuManager above - a Home visit that never long
    // presses a resource cell builds neither of these.
    private val resourceActionManager by lazy {
        LauncherResourceActionManager(
            activity = this,
            scope = lifecycleScope,
            loadResource = { resourceId -> viewModel.cellMenu.resourceById(resourceId) },
            runCommand = { command -> viewModel.run(command) },
            deleteResource = { resourceId -> viewModel.cellMenu.deleteResource(resourceId) },
            shortcutPinManager = resourceShortcutPinManager,
            vrCinema = resourceVrCinema,
            operations = LauncherResourceOperations(
                scan = { resource -> viewModel.cellMenu.scanResource(resource) },
                export = { resourceId, target -> viewModel.cellMenu.exportResource(resourceId, target) },
                exportCompanionConfig = { resource, includePassword ->
                    viewModel.cellMenu.exportCompanionConfig(resource, includePassword)
                },
                companionQrPayload = { resource, includePassword ->
                    viewModel.cellMenu.companionQrPayload(resource, includePassword)
                },
            ),
        )
    }

    private val streamActionManager by lazy {
        LauncherStreamActionManager(
            activity = this,
            loadStream = { streamId -> viewModel.cellMenu.streamById(streamId) },
            loadPinnedStreams = { viewModel.cellMenu.pinnedStreams() },
            togglePin = { source -> viewModel.cellMenu.toggleStreamPin(source) },
            removeStream = { source -> viewModel.cellMenu.removeStream(source) },
            streamEdit = viewModel.cellMenu.streamEditDependencies,
            // S2247: the menu's "add window to desktop" row lands in the add flow, which owns the
            // placement write for every gadget.
            placeDesktopWindow = { identityKey, mediaKind, onResult ->
                addFlowManager.placeStreamWindowFromMenu(identityKey, mediaKind, onResult)
            },
        )
    }

    private val cellActionMenuManager by lazy {
        LauncherCellActionMenuManager(
            scope = lifecycleScope,
            resourceRows = { resourceId -> resourceActionManager.rowsFor(resourceId) },
            streamRows = { streamId -> streamActionManager.rowsFor(streamId) },
            featureRows = { command, cellId -> featureActionManager.rowsFor(command, cellId) },
        )
    }

    // S2392: lazy for the same reason as the managers around it - a Home visit that never long presses
    // an App Functions cell builds none of them.
    private val featureActionManager by lazy {
        LauncherFeatureActionManager(
            activity = this,
            runCommand = { command -> viewModel.run(command) },
            settingsIntentOf = { routeKey -> viewModel.featureSettingsIntent(routeKey) },
            pinToTaskbar = { command -> viewModel.pinFeatureToTaskbar(command) },
            removeDesktopCell = { cellId -> viewModel.removeCell(cellId) },
        )
    }

    // Lazy, like the managers below it: the contact manager's result callback points back at this one,
    // so neither can be built in a field initialiser without the other existing first.
    private val addFlowManager: LauncherAddFlowManager by lazy {
        LauncherAddFlowManager(
            context = this,
            fragmentManager = supportFragmentManager,
            lifecycleOwner = this,
            viewModel = viewModel,
            gadgetRegistry = gadgetRegistry,
            contactPickManager = contactPickManager,
            sensorPermissionManager = sensorPermissionManager,
            currentColumns = { geometryManager.currentColumns() },
            currentScreenIndex = { pagingManager.activeScreenIndex },
            hostActions = LauncherAddFlowHostActions(
                createResource = { resourceCreateManager.startCreateResource(this) },
                startWidgetConfiguration = { intent -> widgetConfiguration.launch(intent) },
            ),
        )
    }

    private val gadgetRenderManager: LauncherGadgetRenderManager by lazy {
        LauncherGadgetRenderManager(
            gadgetRegistry = gadgetRegistry,
            gadgetHost = gadgetHost,
            onWeatherReconfigure = { cellId -> addFlowManager.openWeatherLocationPicker(cellId) },
            onWorldClockReconfigure = { cellId -> addFlowManager.openWorldClockZonePicker(cellId) },
            onSunDewpointReconfigure = { cellId -> addFlowManager.openSunDewpointLocationPicker(cellId) },
            savedWeatherLocation = { viewModel.weatherLastLocation.value.takeIf { it.isNotEmpty() } },
            cellConfigLocation = { cellId ->
                viewModel.cellConfigs.value[cellId]?.get(LauncherHomeViewModel.KEY_WEATHER_LOCATION)
            },
        )
    }

    // Lazy for the same reason the overlay managers below are: it needs the inflated binding, and its
    // first read happens inside setupViews(), after BaseActivity has inflated it.
    // S4492: held apart so onDestroy can release the manager's viewport listener without creating it.
    // Declared before the property it backs: a delegate is read when that property is initialised.
    private val geometryManagerDelegate: Lazy<LauncherDesktopGeometryManager> = lazy {
        LauncherDesktopGeometryManager(
            resources = resources,
            desktop = binding.launcherDesktop,
            viewport = binding.launcherGridScroll,
            cellBinder = cellBinder,
            viewModel = viewModel,
        )
    }
    private val geometryManager: LauncherDesktopGeometryManager by geometryManagerDelegate

    /** Gadgets reach the desktop only through the one launch guard every other surface shares. */
    private val gadgetHost = object : LauncherGadgetHost {
        override fun run(command: LauncherCellCommand) = viewModel.run(command)

        override fun requestSensorPermission(gadgetKey: String, onResult: () -> Unit) {
            sensorPermissionManager.requestPermission(gadgetKey, onResult)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // S1153 / S4965: plain cold launches with desktop as primary window redirect before
        // MainActivity schedules startup notices, and HOME launches enter this activity directly.
        StartupNoticeManager(this).presentDeferredNotices(showCrashPrompt = savedInstanceState == null)
    }

    override fun getViewBinding(): ActivityLauncherHomeBinding =
        ActivityLauncherHomeBinding.inflate(layoutInflater)

    override fun setupViews() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // BaseActivity posts setupViews(), so the window's first insets dispatch has already
        // happened - applySystemBarInsetPadding registers the listener AND applies the current
        // insets immediately, which a bare listener would miss (Rule 17).
        // S1087: this surface hides the status bar on request, so the resource-height fallback must not
        // reserve a band for a bar that is gone - the removal would look like nothing happened.
        binding.launcherRoot.applySystemBarInsetPadding(
            useStatusBarHeightFallback = false,
            suspendWhile = insetPaddingSuspendedByBlackScreen,
        )
        onBackPressedDispatcher.addCallback(this) { handleBackPressed() }
        cellBinder.gadgetBinder = gadgetRenderManager::bindGadget
        cellBinder.gadgetRebinder = gadgetRenderManager::rebindGadget
        // A restored edit mode binds gadget resize handles during this first render.
        resizeManager = LauncherResizeManager(
            container = binding.launcherDesktop,
            viewport = binding.launcherGridScroll,
            gadgetRegistry = gadgetRegistry,
            viewModel = viewModel,
        )
        geometryManager.applyGridGeometry()
        geometryManager.seedDesktopIfNeeded()

        LauncherTrayManager(
            lifecycleOwner = this,
            clock = binding.launcherTaskbar.trayClock,
            indicators = binding.launcherTaskbar.trayIndicators,
            hotspotStateSource = hotspotStateSource,
            callbacks = trayCallbacks(),
            // S1431: gated on the taskbar being the placement in use, not merely on the launcher owning the
            // status area - otherwise this renderer and the strip's would subscribe to the same sources at
            // once while the mode is on.
        ).bind(viewModel.taskbarTrayContentVisible, viewModel.trayComposition)
        statusStripManager.bind(
            binding = binding.launcherStatusStrip,
            lifecycleOwner = this,
            fragmentManager = supportFragmentManager,
            replaceSystemStatusArea = viewModel.replaceSystemStatusArea,
            topStatusStripMode = viewModel.topStatusStripMode,
            trayComposition = viewModel.trayComposition,
            callbacks = trayCallbacks(),
        )
        collectOnLifecycle(viewModel.replaceSystemStatusArea) { applyStatusBarPolicy(it) }
        taskbarManager = LauncherTaskbarManager(
            lifecycleOwner = this,
            binding = binding.launcherTaskbar,
            callbacks = LauncherTaskbarCallbacks(
                onCommand = { viewModel.run(it) },
                onStartClick = { modalSurfaces.showStartMenu() },
                onAllAppsClick = { modalSurfaces.showAllApps() },
                onPinRecent = { viewModel.pinRecentToTaskbar(it) },
                onRemoveRecent = { viewModel.removeRecentCommand(it) },
                onAddPin = { addFlowManager.openPinAppPicker() },
                onRemovePin = { viewModel.removePin(it) },
                onRecentsCapacity = { viewModel.recentsCapacity = it },
                onRowsRendered = { geometryManager.onTaskbarRowsRendered(it) },
            ),
        )
        placementManager = LauncherTaskbarPlacementManager(
            lifecycleOwner = this,
            root = binding.launcherRoot,
            onEdge = taskbarManager::setEdge,
            onEdgeApplied = geometryManager::onTaskbarEdgeApplied,
        )
        attachScrollThumb()
        attachEditMode()
        wallpaperManager = LauncherWallpaperManager(
            lifecycleOwner = this,
            imageLayer = binding.launcherWallpaperImage,
            wavesLayer = binding.launcherWallpaperWaves,
            cameraLayer = binding.launcherWallpaperCamera,
            cameraScrim = binding.launcherWallpaperCameraScrim,
            viewModel = viewModel,
        )
        wallpaperManager.attach()
        // setupViews() is posted by BaseActivity, so onStart() has already run for this instance and the
        // manager would otherwise sit paused until the next foreground edge.
        wallpaperManager.onStart()
        attachInstantPhotoCapture()
        attachDesktopSwipeActions()
        geometryManager.syncOrientation()
        addFlowManager.registerAddFlowListeners()
        // S2102: the contact branch's three keys, claimed for the Activity's lifetime rather than at the
        // moment each dialog opens - a restored dialog re-runs no such method.
        contactPickManager.registerContactPickListeners()
        // Order matters: the re-opened picker delivers to the listener registered on the line above, so
        // registering second would drop the very pick this call exists to enable.
        contactPickManager.restorePendingPicker()
        // S3285: while the global prevent-sleep hold stands, an idle desktop goes dark by the app's own
        // overlay and never by the system lock - the lock is the system sleep that setting forbids. The
        // hold is re-read at each timeout, so dropping it (power saving, or the user turning it off)
        // hands the idle path back to the real lock without restarting the launcher.
        idleScreenOffManager = LauncherIdleScreenOffManager {
            screenLockManager.turnScreenOff(allowSystemLock = !isKeepingScreenAwake)
        }
        idleScreenOffManager.onStart()
    }

    /** S2301: the active launcher screen and its page dots, one owner for all four callers. */
    // The type is spelled out because the render callback reads the property being declared.
    private val pagingManager: LauncherScreenPagingManager by lazy {
        LauncherScreenPagingManager(
            indicatorContainer = binding.launcherPageIndicator,
            screenCount = { viewModel.launcherDesktopSettings.value.launcherScreenCount },
            // S2323: the only render call that changes which screen is drawn, so the only one that shows
            // a transition. The five others below rebind the screen already showing.
            onScreenChanged = { direction ->
                viewModel.setActiveScreenIndex(pagingManager.activeScreenIndex)
                screenTransitionManager.transition(direction) {
                    geometryManager.renderDesktop(pagingManager.activeScreenIndex)
                }
            },
        )
    }

    /** S2323: the directional slide. S2730: the screen number, on its own switch and not on the policy. */
    private val screenTransitionManager: LauncherScreenTransitionManager by lazy {
        LauncherScreenTransitionManager(
            lifecycleOwner = this,
            content = binding.launcherGridScroll,
            badge = binding.launcherScreenNumberBadge,
            screenIndex = { pagingManager.activeScreenIndex },
            showScreenNumber = { viewModel.launcherDesktopSettings.value.launcherShowScreenNumber },
        ).apply { attach() }
    }

    private fun attachDesktopSwipeActions() {
        val swipeActionHandler = LauncherDesktopSwipeActionHandler(
            activity = this,
            actionDispatcher = screenshotGestureActionDispatcher,
            screenshotLaunchers = menuScreenshotLaunchers,
            onOpenAllApps = modalSurfaces::showAllApps,
            onNextScreen = { pagingManager.next() },
            onPreviousScreen = { pagingManager.previous() },
            onBlackScreen = ::showBlackScreen,
            onLockScreen = { screenLockManager.turnScreenOff() },
        )
        val desktopBounds = android.graphics.Rect()
        desktopGestureManager = LauncherAllAppsGestureManager(
            container = binding.launcherDesktop,
            viewport = binding.launcherGridScroll,
            // Edit mode is for arranging the desktop; a swipe there belongs to the drag, not to us.
            isEnabled = { !viewModel.editMode.value },
            isTouchOnInteractiveCell = { event ->
                binding.launcherDesktop.hasChildAtScreenPosition(event.rawX, event.rawY)
            },
            gestureArea = binding.launcherRoot,
            isGestureStartAllowed = { event ->
                binding.launcherGridScroll.getGlobalVisibleRect(desktopBounds) &&
                    desktopBounds.contains(event.rawX.toInt(), event.rawY.toInt()) &&
                    !binding.launcherDesktop.hasGadgetAtScreenPosition(event.rawX, event.rawY)
            },
            isHorizontalSwipeAllowedAtStart = { event ->
                binding.launcherDesktop.allowsHorizontalSwipeAtScreenPosition(
                    binding.launcherGridScroll, binding.launcherPageIndicator, event.rawX, event.rawY,
                )
            },
            onSwipe = { direction, startedOnRightHalf ->
                val settings = viewModel.launcherDesktopSettings.value
                lifecycleScope.launch {
                    val (action, payload) = when (direction) {
                        LauncherAllAppsGestureManager.DesktopSwipeDirection.UP ->
                            settings.launcherDesktopSwipeUpAction to settings.launcherDesktopSwipeUpPayload
                        LauncherAllAppsGestureManager.DesktopSwipeDirection.DOWN ->
                            settings.launcherDesktopSwipeDownAction to settings.launcherDesktopSwipeDownPayload
                        LauncherAllAppsGestureManager.DesktopSwipeDirection.LEFT ->
                            settings.launcherDesktopSwipeLeftAction to settings.launcherDesktopSwipeLeftPayload
                        LauncherAllAppsGestureManager.DesktopSwipeDirection.RIGHT ->
                            settings.launcherDesktopSwipeRightAction to settings.launcherDesktopSwipeRightPayload
                    }
                    val routed = if (startedOnRightHalf && isNotificationShadeDownSwipe(direction, action)) {
                        LauncherDesktopSwipeAction.EdgeGestureAction(ScreenshotGestureAction.OPEN_QUICK_SETTINGS)
                    } else {
                        action
                    }
                    val resolved = resolveDesktopSwipeAction(
                        direction, pagingManager.activeScreenIndex, settings.launcherScreenCount, routed,
                    )
                    swipeActionHandler.handle(resolved, payload)
                }
            },
            onDoubleTap = {
                if (viewModel.launcherDesktopSettings.value.launcherDesktopDoubleTapLockEnabled) {
                    screenLockManager.turnScreenOff()
                    // S2384: the gesture must end here for the hierarchy - see endGestureForChildren.
                    screenOffTakenByDoubleTap = true
                }
            },
        ).apply {
            isHorizontalDirectionAvailable = { direction ->
                val s = viewModel.launcherDesktopSettings.value
                hasHorizontalDesktopSwipeAction(
                    direction, pagingManager.activeScreenIndex, s.launcherScreenCount,
                    s.launcherDesktopSwipeLeftAction, s.launcherDesktopSwipeRightAction,
                )
            }
        }
    }

    private fun isNotificationShadeDownSwipe(
        direction: LauncherAllAppsGestureManager.DesktopSwipeDirection,
        action: LauncherDesktopSwipeAction,
    ): Boolean = direction == LauncherAllAppsGestureManager.DesktopSwipeDirection.DOWN &&
        action is LauncherDesktopSwipeAction.EdgeGestureAction &&
        action.action == ScreenshotGestureAction.OPEN_NOTIFICATION_SHADE

    /**
     * The desktop's gestures and the four entry points they can reach. Kept out of `setupViews` for the
     * same reason [attachScrollThumb] is - the actions bundle is where this screen says which surface each
     * quick-menu item opens, and it reads better as one block than as a tail of that function.
     */
    private fun attachEditMode() {
        editModeManager = LauncherEditModeManager(
            lifecycleOwner = this,
            desktop = binding.launcherDesktop,
            // S1412: the button moved onto the taskbar, so it is reached through the included layout.
            doneButton = binding.launcherTaskbar.launcherEditDone,
            addCellButton = binding.launcherTaskbar.launcherAddCell,
            snackbarAnchor = binding.launcherRoot,
            viewModel = viewModel,
            activeScreenIndex = { pagingManager.activeScreenIndex },
            snackbarAnchorView = binding.launcherTaskbar.root,
            actions = LauncherDesktopActions(
                addItem = {
                    addFlowManager.openContentPicker(
                        LauncherAddFlowManager.NO_SLOT,
                        LauncherAddFlowManager.NO_SLOT,
                    )
                },
                // S1466: the same picker, told which square the user pointed at (owner's ruling 2026-08-17).
                addItemAtSlot = { row, col -> addFlowManager.openContentPicker(row, col) },
                wallpaper = { showWallpaperSettings() },
                launcherSettings = { showLauncherSettings() },
                pagePrevious = { pagingManager.previous() },
                pageNext = { pagingManager.next() },
                screenCount = { viewModel.launcherDesktopSettings.value.launcherScreenCount },
            ),
        )
        editModeManager.attach()
        // S2256: setupViews is BaseActivity's post-inflate hook, so the fragment manager is ready here.
        if (LauncherOpenAllAppsRequest.consume(intent)) modalSurfaces.showAllApps()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // S2388: Home button/gesture dismisses the active black screen overlay.
        if (blackScreenOverlayManager.isVisible) {
            blackScreenOverlayManager.hide()
            // S2384: the overlay is gone by a route that never reaches dispatchKeyEvent, so the
            // countdown has to be restarted here or the desktop goes dark again without an idle period.
            if (::idleScreenOffManager.isInitialized) idleScreenOffManager.onUserInput()
        }
        if (LauncherOpenAllAppsRequest.consume(intent)) modalSurfaces.showAllApps()
    }

    /** S1430: the desktop's own scroll thumb - the system bar it replaces could not be dragged. */
    private fun attachScrollThumb() {
        LauncherScrollThumbManager(
            lifecycleOwner = this,
            scrollView = binding.launcherGridScroll,
            thumb = binding.launcherScrollThumb,
            cellSizePx = { binding.launcherDesktop.currentCellSize() },
            isSnapEnabled = { !viewModel.editMode.value },
        ).attach()
    }

    override fun observeData() {
        taskbarManager.bind(
            recents = viewModel.recentIcons,
            pinned = viewModel.pinnedIcons,
            composition = viewModel.taskbarComposition,
        )
        placementManager.bind(viewModel.taskbarEdge)
        collectOnLifecycle(viewModel.launcherDesktopSettings) {
            pagingManager.refresh()
            geometryManager.renderDesktop(pagingManager.activeScreenIndex)
        }
        collectOnLifecycle(viewModel.cells) { cells ->
            geometryManager.renderDesktop(pagingManager.activeScreenIndex)
            if (cells.isEmpty()) geometryManager.seedDesktopIfNeeded()
        }
        collectOnLifecycle(viewModel.editMode) { editMode ->
            geometryManager.applyViewportBottomPadding(editMode)
            geometryManager.renderDesktop(pagingManager.activeScreenIndex)
            taskbarManager.setEditMode(editMode)
        }
        collectOnLifecycle(
            viewModel.screenBlackoutTimeoutSeconds
                .combine(viewModel.screenBlackoutTimeoutOnChargeSeconds) { onBat, onChg -> onBat to onChg },
        ) { (onBattery, onCharge) -> idleScreenOffManager.updateTimeouts(onBattery, onCharge) }
        collectOnLifecycle(viewModel.chargingConnected) { charging ->
            idleScreenOffManager.onChargingChanged(charging)
            refreshKeepScreenAwake()
        }
        collectOnLifecycle(viewModel.widgetBackdropAlpha) { alpha ->
            geometryManager.renderDesktop(pagingManager.activeScreenIndex)
            taskbarManager.applyBackdropAlpha(alpha)
        }
        collectOnLifecycle(viewModel.cellLook) { look ->
            geometryManager.renderDesktop(pagingManager.activeScreenIndex)
            taskbarManager.setStrongFocusFrame(look.strongFocusFrame)
            applyLauncherChromeSizing()
        }
        collectOnLifecycle(viewModel.densityFactor) {
            geometryManager.applyGridGeometry()
            applyLauncherChromeSizing()
        }
        collectOnLifecycle(viewModel.settingsLoaded) { loaded ->
            if (loaded) geometryManager.onSettingsLoaded()
        }
        collectOnLifecycle(viewModel.sections.collapsed) {
            geometryManager.renderDesktop(pagingManager.activeScreenIndex)
        }
        collectOnLifecycle(viewModel.events) { event ->
            when (event) {
                is LauncherHomeEvent.Message -> showToast(event.messageResId)
                LauncherHomeEvent.OpenStreamPicker -> addFlowManager.openStreamPicker()
                LauncherHomeEvent.OpenStreamsSettings -> {
                    startActivity(inOwnTask(SettingsActivity.openStreamsSectionIntent(this)))
                    showToast(R.string.launcher_edit_streams_enable_first, Toast.LENGTH_LONG)
                }
                is LauncherHomeEvent.PerformLauncherAction -> performLauncherAction(event.actionKey)
                LauncherHomeEvent.DesktopReseeded -> pagingManager.show(0)
                is LauncherHomeEvent.CellRemoved ->
                    editModeManager.showCellRemovedUndo(event.label) { geometryManager.currentColumns() }
                is LauncherHomeEvent.ConfirmScheduledOp -> {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.launcher_scheduled_op_confirm_title)
                        .setMessage(R.string.launcher_scheduled_op_confirm_message)
                        .setPositiveButton(R.string.ok) { _, _ ->
                            viewModel.executeScheduledOp(event.operationId)
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .showBoundToHost(this@LauncherHomeActivity)
                }
            }
        }
    }

    override fun onResumeWithViews() {
        viewModel.onHomeResumed()
        captureInstantPhotoFrame(viewModel.wallpaper.value)
        // S3335: the camera backdrop comes back one edge later than the rest of the wallpaper - only once
        // the desktop is the surface the user is on, so the screen being left keeps the lens it holds.
        if (::wallpaperManager.isInitialized && !blackScreenOverlayManager.isVisible) {
            wallpaperManager.onResume()
        }
    }

    /**
     * S3335: the launcher's own onStop runs after the opened screen's onResume, so the camera backdrop
     * is released here instead - the capture screen, the mirror and the torch all ask for the lens in
     * that window.
     */
    override fun onPause() {
        super.onPause()
        if (::wallpaperManager.isInitialized) wallpaperManager.onPause()
    }

    /**
     * S2668: `Toast.show()` itself - not this call site - does a handful of small synchronous disk
     * reads on this Samsung/Knox build (a `PackageManager` feature-flag check, then a Binder round
     * trip into `KnoxCustomManagerService.getToastEnabledState()` backed by a SQLite policy read).
     * That is expected OEM overhead outside this app's control, not a bug here - `allowDiskIO`
     * records that instead of leaving it as StrictMode noise on every toast this screen shows.
     */
    private fun showToast(messageResId: Int, duration: Int = Toast.LENGTH_SHORT) {
        StrictModeHelper.allowDiskIO {
            Toast.makeText(this, messageResId, duration).show()
        }
    }

    /**
     * The mode is chosen in a dialog hosted by this very activity, so applying it crosses no foreground
     * edge and [onResumeWithViews] never runs again - without this collector the first frame would only
     * arrive after the user left the desktop and came back, and until then the backdrop degraded to the
     * branded animation, reading as if the choice had been ignored.
     *
     * Only a frameless state captures here: once the frame lands the flow re-emits carrying its path, and
     * re-capturing on that emission would loop. A capture that fails leaves the path null and does not
     * re-emit, so the retry waits for the next foreground edge rather than spinning the camera.
     */
    private fun attachInstantPhotoCapture() {
        collectOnLifecycle(viewModel.wallpaper) { wallpaper ->
            if (wallpaper is LauncherWallpaper.InstantPhoto && wallpaper.imagePath == null) {
                captureInstantPhotoFrame(wallpaper)
            }
        }
    }

    private fun captureInstantPhotoFrame(wallpaper: LauncherWallpaper) {
        // A capture still in flight owns the camera and the single output file; a second one would unbind
        // it mid-write and both would fail, so a fast resume-pause-resume waits for the frame it started.
        if (wallpaper !is LauncherWallpaper.InstantPhoto || instantPhotoCaptureJob?.isActive == true) return
        instantPhotoCaptureJob = lifecycleScope.launch {
            val capturedPath = instantPhotoCaptureManager.captureSingleFrame(
                cameraId = wallpaper.cameraId,
                lifecycleOwner = this@LauncherHomeActivity,
            )
            if (capturedPath != null) {
                viewModel.onInstantPhotoCaptured(capturedPath)
            }
        }
    }

    /**
     * S2026: this activity is the root of the device's home task, and Android refuses
     * Picture-in-Picture to anything running in a home-type task. Every app screen opened from here
     * therefore starts its own task, so a player reached further down that stack can still enter PiP.
     * The flag needs LauncherHomeActivity's separate taskAffinity to have any effect - while both share
     * the app's default affinity, NEW_TASK matches the home task and changes nothing.
     */
    private fun inOwnTask(intent: Intent): Intent = intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private val applyLauncherChromeSizing: () -> Unit = {
        val density = resources.displayMetrics.density
        if (density > 0f) {
            val strongFocus = viewModel.cellLook.value.strongFocusFrame
            val metrics = LauncherGridGeometry.chromeMetricsDp(
                windowWidthDp = resources.configuration.screenWidthDp.toFloat(),
                densityFactor = viewModel.densityFactor.value,
                strongFocusFrame = strongFocus,
            )
            taskbarManager.applyChromeMetrics(
                LauncherTaskbarChromePx(
                    iconSizePx = (metrics.iconSizeDp * density).toInt(),
                    actionIconSizePx = (metrics.actionIconSizeDp * density).toInt(),
                    itemSpacingPx = (metrics.itemSpacingDp * density).toInt(),
                    rowHeightPx = (metrics.rowHeightDp * density).toInt(),
                    allAppsWidthPx = (metrics.allAppsWidthDp * density).toInt(),
                ),
            )
            pagingManager.setDotMetrics(
                dotSizePx = (metrics.pageDotSizeDp * density).toInt(),
                dotMarginPx = (metrics.pageDotMarginDp * density).toInt(),
            )
        }
    }

    /**
     * S1402: a launcher-action cell does exactly what its namesake row in the Start menu does - same
     * screen, same dialog, same confirmation before the device stops using us as its home screen.
     */
    private fun performLauncherAction(actionKey: String) {
        when (actionKey) {
            LauncherActionCatalog.KEY_APP_SETTINGS ->
                startActivity(inOwnTask(Intent(this, SettingsActivity::class.java)))

            LauncherActionCatalog.KEY_LAUNCHER_SETTINGS -> showLauncherSettings()

            LauncherActionCatalog.KEY_ALL_APPS -> modalSurfaces.showAllApps()

            // S2859: the Resources section's Add-resource tile - the same launch path the Start
            // menu row and the content picker use, so every entry point stays one call deep.
            LauncherActionCatalog.KEY_CREATE_RESOURCE -> resourceCreateManager.startCreateResource(this)

            LauncherActionCatalog.KEY_BLACK_SCREEN -> showBlackScreen()

            LauncherActionCatalog.KEY_EXIT_LAUNCHER_MODE -> confirmExitLauncherMode()
        }
    }

    /**
     * The one place this screen opens the launcher settings dialog - the Start-menu row, the desktop cell
     * and the quick menu all come through here, so the three cannot drift into three different dialogs.
     */
    private fun showLauncherSettings() {
        LauncherSettingsDialogFragment.newInstance()
            .show(supportFragmentManager, LauncherSettingsDialogFragment.TAG)
    }

    /**
     * S2730: the desktop's wallpaper action opens the wallpaper screen itself.
     *
     * It used to jump into the Appearance section of the launcher settings dialog, which was where the
     * single wallpaper row lived; that row now only opens this screen, so going through the dialog would
     * cost the user one extra step to reach the same place.
     */
    private fun showWallpaperSettings() {
        LauncherWallpaperSettingsDialogFragment.newInstance()
            .show(supportFragmentManager, LauncherWallpaperSettingsDialogFragment.TAG)
    }

    /** The overlay dismisses itself on touch, so the cell only ever has to raise it. */
    private fun showBlackScreen() {
        blackScreenOverlayManager.show()
    }

    /**
     * S2388: Back dismisses the active black screen overlay rather than no-oping. Otherwise it stays put:
     * a home screen has nowhere to go back to, so it must not finish and expose whatever sits behind it.
     */
    private fun handleBackPressed() {
        if (blackScreenOverlayManager.isVisible) {
            blackScreenOverlayManager.hide()
        } else if (!isHomeSurface) {
            leaveDesktop()
        }
    }

    protected open fun leaveDesktop() {
        finish()
    }

    private fun confirmExitLauncherMode() {
        if (!isHomeSurface) {
            leaveDesktop()
            return
        }
        // Buttons are theme-styled (S0538 confirm/cancel pair via materialAlertDialogTheme), matching
        // the Start menu's own exit dialog rather than restyling per call.
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.launcher_menu_exit_confirm_title)
            .setMessage(R.string.launcher_menu_exit_confirm_message)
            .setPositiveButton(R.string.launcher_menu_exit_confirm_action) { _, _ ->
                roleManager.disableMode()
                roleManager.openHomeChooser(this)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(this@LauncherHomeActivity)
    }

    /**
     * S1424: one long-press handler that picks the action provider by command kind (strategic 5.1.1).
     *
     * Everything it does not name returns false, which leaves that cell behaving exactly as it does
     * today - including the pinned third-party shortcut, whose resource id survives only inside a
     * string convention and is deliberately out of scope (strategic 2, Non-goals).
     */
    private fun showCellActions(view: View, cellUi: LauncherCellUi): Boolean {
        if (viewModel.editMode.value) return false
        return when (val command = LauncherCellCommand.decode(cellUi.cell.target)) {
            is LauncherCellCommand.App -> {
                shortcutMenuManager.show(view, command.packageName, cellUi.cell.id)
                true
            }

            is LauncherCellCommand.Resource -> {
                cellActionMenuManager.showForResource(view, command.resourceId)
                true
            }

            is LauncherCellCommand.Stream -> {
                cellActionMenuManager.showForStream(view, command.identityKey)
                true
            }

            // S2392: the App Functions cell. It passes its own id as well as the command, because its
            // last row removes the cell rather than acting on the feature behind it.
            is LauncherCellCommand.Feature -> {
                cellActionMenuManager.showForFeature(view, command, cellUi.cell.id)
                true
            }

            else -> false
        }
    }

    override fun onStart() {
        super.onStart()
        // Guarded: onStart fires before BaseActivity's posted setupViews() on the very first pass, which
        // is where the manager is created - that pass starts it itself.
        if (::wallpaperManager.isInitialized && !blackScreenOverlayManager.isVisible) wallpaperManager.onStart()
        if (::idleScreenOffManager.isInitialized) idleScreenOffManager.onStart()
    }

    override fun onStop() {
        super.onStop()
        // S1087: symmetric with the policy applied while started - the status bar is hidden only for as
        // long as the launcher is the surface on screen, never for whatever the user opens next.
        statusBarController.show(WindowInsetsCompat.Type.statusBars())
        // Symmetric with the long press that opened it: a popup must not survive the surface leaving
        // the foreground, or it reappears over whatever the user opened next.
        shortcutMenuManager.dismiss()
        // S1424: same edge, same reason - the resource menu is anchored to a cell of this surface.
        cellActionMenuManager.dismiss()
        // S2301: and so is the edit-mode menu.
        cellScreenMenuManager.dismiss()
        // S1101: symmetric with onStart - an animated wallpaper must not keep drawing off-screen.
        if (::wallpaperManager.isInitialized) wallpaperManager.onStop()
        if (::idleScreenOffManager.isInitialized) idleScreenOffManager.onStop()
        if (blackScreenOverlayManager.isVisible) blackScreenOverlayManager.hide()
    }

    /**
     * S1741: a dialog, a popup or the shade lives in its own window, and its input never reaches the
     * dispatch* overrides below - so the idle countdown has to pause on focus loss, or it turns the
     * screen off behind that window while the user is reading it.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::idleScreenOffManager.isInitialized) idleScreenOffManager.onWindowFocusChanged(hasFocus)
        // S2737: the shade, the lock screen and any foreign window take focus without stopping this
        // activity, and each leaves the system status bar on screen. No onStart follows them, so the
        // hide has to be re-issued here or the bar stays until the launcher is stopped outright. A
        // transient reveal by swipe keeps focus, so the shade gesture is untouched by this.
        if (hasFocus && statusBarHiddenByPolicy == true) {
            statusBarController.hide(WindowInsetsCompat.Type.statusBars())
        }
    }

    /**
     * S1767: both tray placements ask the host for the same two things, so they are built in one place -
     * a callback wired for one placement and forgotten for the other is the bug this shape prevents.
     */
    private fun trayCallbacks(): LauncherTrayCallbacks = LauncherTrayCallbacks(
        onRequestPhoneStatePermission = {
            trayPermissionManager.explainThenAsk(Manifest.permission.READ_PHONE_STATE)
        },
        onRequestBluetoothPermission = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                trayPermissionManager.explainThenAsk(Manifest.permission.BLUETOOTH_CONNECT)
            }
        },
        // Screen-only: an indicator reports on a section and opens it, never toggling the radio the
        // shared OsShortcut path would try first (ticket ADR-1).
        onOpenSystemScreen = { key ->
            viewModel.run(LauncherCellCommand.OsShortcut(key), screenOnly = true)
        },
        onOpenNetworkSurface = { sectionKey, osShortcutKey ->
            viewModel.openNetworkSurface(sectionKey, osShortcutKey)
        },
    )

    override fun onDestroy() {
        // S1421: the manager holds the strip's binding, so it drops it here rather than leaving a destroyed
        // hierarchy reachable for as long as anything still references the manager.
        statusStripManager.unbind()
        if (::idleScreenOffManager.isInitialized) idleScreenOffManager.onDestroy()
        if (geometryManagerDelegate.isInitialized()) geometryManager.release()
        super.onDestroy()
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
        if (ev != null && ::idleScreenOffManager.isInitialized) {
            idleScreenOffManager.onUserInput()
        }
        return when {
            ev != null && consumeTouchForBlackScreen(ev) -> true
            ev == null -> super.dispatchTouchEvent(null)
            else -> {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    desktopGestureCancelledChildren = false
                }
                val consumedByDesktop = desktopGestureManager?.onTouchEvent(ev) == true
                val ended = ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL
                when {
                    screenOffTakenByDoubleTap -> {
                        screenOffTakenByDoubleTap = false
                        desktopGestureCancelledChildren = true
                        endGestureForChildren(ev)
                    }
                    consumedByDesktop -> {
                        val wasCancelled = desktopGestureCancelledChildren
                        desktopGestureCancelledChildren = !ended
                        if (!wasCancelled) endGestureForChildren(ev) else true
                    }
                    desktopGestureCancelledChildren -> {
                        if (ended) desktopGestureCancelledChildren = false
                        true
                    }
                    else -> super.dispatchTouchEvent(ev)
                }
            }
        }
    }

    /**
     * S2384: the double tap turns the screen off from inside the touch stream, and the rest of that
     * stream never reaches the hierarchy afterwards - the black-screen branch swallows every later event
     * in [consumeTouchForBlackScreen], and the system-lock branch takes the window away. A child handed
     * the second tap's ACTION_DOWN therefore keeps the long-press the framework posted with it, and that
     * long-press fires half a second later on the desktop, opening the quick menu over the dark screen.
     * That is the "edit menu instead of a lock" the owner reported. Ending the gesture with a cancel
     * leaves no child holding a half-delivered press.
     */
    private fun endGestureForChildren(ev: MotionEvent): Boolean {
        val cancel = MotionEvent.obtain(ev)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
        return true
    }

    private fun consumeTouchForBlackScreen(ev: MotionEvent): Boolean {
        if (!blackScreenOverlayManager.isVisible) return false
        return blackScreenOverlayManager.onTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        if (::idleScreenOffManager.isInitialized) {
            idleScreenOffManager.onUserInput()
        }
        if (consumeGenericMotionForBlackScreen()) {
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun consumeGenericMotionForBlackScreen(): Boolean {
        if (!blackScreenOverlayManager.isVisible) return false
        blackScreenOverlayManager.hide()
        return true
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (::idleScreenOffManager.isInitialized) {
            idleScreenOffManager.onUserInput()
        }
        if (consumeKeyForBlackScreen(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun consumeKeyForBlackScreen(event: KeyEvent): Boolean {
        if (!blackScreenOverlayManager.isVisible) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            blackScreenOverlayManager.hide()
        }
        return true
    }

    /**
     * S1087 / S1766: hand the status area to the launcher, or give it back. Only `statusBars()` is touched - the
     * navigation bar is the way out of a Home surface and stays whatever the setting says. The safe-area
     * padding is re-applied on every change because the inset the desktop must respect moves with the
     * bar, and a stale one leaves either a gap or content under the cutout (Rule 17).
     */
    private fun applyStatusBarPolicy(replaceSystemStatusArea: Boolean) {
        statusBarHiddenByPolicy = replaceSystemStatusArea
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = statusBarController
        if (replaceSystemStatusArea) {
            // S1409 / S1766: transient bars by swipe preserve top notification shade gesture. When replacing
            // the system status area, top inset padding on launcherRoot is disabled (applyTop = false) so the
            // custom launcher status strip occupies y = 0 without top gap, while cutout bounds handle signal alignment.
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.statusBars())
            binding.launcherRoot.applySystemBarInsetPadding(
                applyTop = false,
                useStatusBarHeightFallback = false,
                suspendWhile = insetPaddingSuspendedByBlackScreen,
            )
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
            binding.launcherRoot.applySystemBarInsetPadding(
                applyTop = true,
                useStatusBarHeightFallback = false,
                suspendWhile = insetPaddingSuspendedByBlackScreen,
            )
        }
        ViewCompat.requestApplyInsets(binding.launcherRoot)
    }

    // A computed property rather than a function: the class sits at detekt's TooManyFunctions ceiling.
    private val statusBarController get() = WindowCompat.getInsetsController(window, binding.launcherRoot)

    override fun onLayoutConfigurationChanged(newConfig: Configuration) {
        // S1549: this screen absorbs the configuration change to keep an unfinished widget placement, so the
        // grid padding has to be re-read by hand - resources already resolve to the new orientation here.
        val gridPadding = resources.getDimensionPixelSize(R.dimen.launcher_grid_side_padding)
        binding.launcherGridScroll.setPaddingRelative(
            gridPadding,
            binding.launcherGridScroll.paddingTop,
            gridPadding,
            binding.launcherGridScroll.paddingBottom,
        )
        taskbarManager.onHostConfigurationChanged()
        geometryManager.applyGridGeometry()
        if (geometryManager.consumeOrientationChange()) {
            editModeManager.onOrientationChanged()
        }
        // S3369: the absorbed change never re-inflates the dim screen's clock panel on its own.
        blackScreenOverlayManager.onHostConfigurationChanged()
    }

    companion object {
        // S2301: a desktop of one screen has nothing to page to.
    }
}
