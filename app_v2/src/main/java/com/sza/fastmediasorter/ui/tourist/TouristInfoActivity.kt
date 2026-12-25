package com.sza.fastmediasorter.ui.tourist

import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.MenuItemCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.format.QuantityFormatter
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityTouristInfoBinding
import com.sza.fastmediasorter.domain.model.UnitSystem
import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType
import com.sza.fastmediasorter.domain.unit.UnitSystemProvider
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristActionsManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristHeroTileManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristPermissionManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristSavedSpotsSheetManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristSecondaryTilesAdapter
import com.sza.fastmediasorter.ui.tourist.helpers.TouristSpotDialogsManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristSpotFeedbackManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileContentManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTripResetDialogManager
import com.sza.fastmediasorter.ui.tourist.helpers.locationStatusRes
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * S2922: Tourist dashboard subprogram displaying live telemetry and navigational tiles.
 */
@AndroidEntryPoint
class TouristInfoActivity : BaseActivity<ActivityTouristInfoBinding>() {

    private val viewModel: TouristInfoViewModel by viewModels()

    @Inject
    lateinit var quantityFormatter: QuantityFormatter

    @Inject
    lateinit var unitSystemProvider: UnitSystemProvider

    private lateinit var heroTileManager: TouristHeroTileManager
    private lateinit var secondaryTilesAdapter: TouristSecondaryTilesAdapter
    private lateinit var actionsManager: TouristActionsManager
    private lateinit var permissionManager: TouristPermissionManager
    private lateinit var savedSpotsSheetManager: TouristSavedSpotsSheetManager
    private lateinit var spotDialogsManager: TouristSpotDialogsManager
    private lateinit var spotFeedbackManager: TouristSpotFeedbackManager
    private lateinit var tripResetDialogManager: TouristTripResetDialogManager

    private val tripResetCallbacks = object : TouristTripResetDialogManager.Callbacks {
        override fun onSaveAndReset(title: String) = viewModel.saveAndResetTrip(title)
        override fun onResetWithoutSaving() = viewModel.resetTripWithoutSaving()
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            runWhenViewsReady { onResumeWithViews() }
        }

    override fun getViewBinding(): ActivityTouristInfoBinding =
        ActivityTouristInfoBinding.inflate(layoutInflater)

    override fun setupViews() {
        binding.touristRoot.applySystemBarInsetPadding()
        binding.toolbar.setUpNavigation(this)
        setupToolbarMenu()

        val valueFormatter = TouristTileValueFormatter(this, quantityFormatter) {
            unitSystemProvider.value
        }

        val contentManager = TouristTileContentManager(this, valueFormatter)

        heroTileManager = TouristHeroTileManager(
            binding = binding,
            contentManager = contentManager,
            callbacks = TouristHeroTileManager.Callbacks(
                onStepsResetClicked = { viewModel.resetSteps() },
                // S4202: the STOPWATCH tile runs inline; the row's three buttons are its whole control surface.
                onStopwatchToggleClicked = { viewModel.toggleStopwatch() },
                onStopwatchResetClicked = { viewModel.resetStopwatch() },
                onStopwatchOpenClicked = { actionsManager.launchStopwatch() },
                onWaypointListClicked = { showSavedSpots() },
                onSunLightsClicked = { actionsManager.launchLights() },
                onCopyClicked = { copyTile(viewModel.state.value.focusedTile, contentManager) },
            ),
        )
        actionsManager = TouristActionsManager(this)
        permissionManager = TouristPermissionManager(this, binding) { permissionLauncher.launch(it) }
        setupSavedSpots(valueFormatter)

        secondaryTilesAdapter = TouristSecondaryTilesAdapter(
            contentManager = contentManager,
            onTileClicked = { tileType ->
                viewModel.selectTile(tileType)
                // FMSAND-5775: bring the promoted Hero card back into view when tapping a lower tile.
                binding.scrollTouristPage.smoothScrollTo(0, 0)
            },
            onTileLongClicked = { tileType -> copyTile(tileType, contentManager) },
        )

        binding.rvSecondaryTiles.layoutManager = GridLayoutManager(this, SECONDARY_TILE_SPAN_COUNT)
        binding.rvSecondaryTiles.adapter = secondaryTilesAdapter
        // Tiles are re-bound on every telemetry emission; the default change animation cross-fades each
        // one and reads as a once-per-second blink that also keeps the GPU busy.
        (binding.rvSecondaryTiles.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        binding.btnOpenMap.setOnClickListener {
            val state = viewModel.state.value
            actionsManager.openMap(state.latitude, state.longitude, locationStatusRes(state))
        }

        binding.btnShareLocation.setOnClickListener {
            val state = viewModel.state.value
            actionsManager.shareLocation(state.latitude, state.longitude, locationStatusRes(state))
        }

        tripResetDialogManager = TouristTripResetDialogManager(this, valueFormatter)
        binding.btnResetTrip.setOnClickListener { viewModel.requestTripReset() }
        binding.btnHikeLog.setOnClickListener { actionsManager.launchHikeLog() }
        binding.btnHiddenTilesFooter.setOnClickListener { actionsManager.launchTileCustomization() }

        binding.btnSaveSpot.setOnClickListener { saveSpot() }

        // S3216: the dashboard is where the owner already is when something goes wrong outdoors, so
        // the distress signal is one tap from it rather than back through the programs menu.
        binding.btnSos.setOnClickListener { actionsManager.launchSos() }

        binding.cardHeroTile.setOnClickListener {
            val state = viewModel.state.value
            when (state.focusedTile) {
                TouristTileType.COORDINATES -> actionsManager.copyCoordinates(state.latitude, state.longitude)
                // S4202: STOPWATCH dropped from here - the tile is a stopwatch itself, and launching the
                // full program moved to the row's dedicated button.
                TouristTileType.COUNTER -> actionsManager.launchCounter()
                TouristTileType.TRIP_DISTANCE -> actionsManager.launchHikeLog()
                else -> Unit
            }
        }
        binding.cardHeroTile.setOnLongClickListener {
            copyTile(viewModel.state.value.focusedTile, contentManager)
            true
        }
    }

    private fun copyTile(tile: TouristTileType, contentManager: TouristTileContentManager) {
        val state = viewModel.state.value
        actionsManager.copyTileValue(tile, contentManager.content(tile, state), state)
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.state) {
            renderDashboard()
        }
        // The measurement system can flip while this screen is open, and every tile's unit depends on
        // it, so the same state is re-bound rather than waiting for the next telemetry emission.
        collectOnLifecycle(unitSystemProvider.current) { unitSystem ->
            updateUnitToggleMenuItem(unitSystem)
            renderDashboard()
        }
        collectOnLifecycle(viewModel.spotEvents) { result ->
            spotFeedbackManager.render(result, binding.root)
        }
        collectOnLifecycle(viewModel.tripResetEvents) { event ->
            tripResetDialogManager.render(event, binding.root, tripResetCallbacks)
        }
        collectOnLifecycle(viewModel.savedSpots) { snapshot ->
            savedSpotsSheetManager.update(snapshot, viewModel.state.value)
        }
    }

    private fun setupToolbarMenu() {
        val helpSurfaceId = getHelpSurfaceId()
        binding.toolbar.inflateMenu(R.menu.menu_tourist_info)
        updateUnitToggleMenuItem(unitSystemProvider.value)
        if (helpSurfaceId != null) {
            binding.toolbar.inflateMenu(R.menu.menu_help_action)
            HelpToolbarEntryManager.tintHelpAction(binding.toolbar, binding.toolbar.menu)
        }
        binding.toolbar.barIconTint?.let { tint ->
            listOf(R.id.action_toggle_unit_system, R.id.action_customize_tiles).forEach { id ->
                binding.toolbar.menu.findItem(id)?.let { item ->
                    MenuItemCompat.setIconTintList(item, tint)
                }
            }
        }
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_toggle_unit_system -> {
                    viewModel.toggleUnitSystem()
                    true
                }
                R.id.action_customize_tiles -> {
                    actionsManager.launchTileCustomization()
                    true
                }
                R.id.action_help -> {
                    helpSurfaceId?.let { HelpOpenManager.open(this, it, null) }
                    helpSurfaceId != null
                }
                else -> false
            }
        }
    }

    private fun updateUnitToggleMenuItem(unitSystem: UnitSystem) {
        val item = binding.toolbar.menu.findItem(R.id.action_toggle_unit_system) ?: return
        val isMetric = unitSystem == UnitSystem.METRIC
        val label = getString(
            if (isMetric) R.string.tourist_unit_toggle_celsius else R.string.tourist_unit_toggle_fahrenheit,
        )
        val cd = getString(
            if (isMetric) R.string.tourist_unit_toggle_cd_celsius else R.string.tourist_unit_toggle_cd_fahrenheit,
        )
        item.title = label
        MenuItemCompat.setContentDescription(item, cd)
        MenuItemCompat.setTooltipText(item, cd)
    }

    private fun renderDashboard() {
        val state = viewModel.state.value
        heroTileManager.bind(state, this)
        secondaryTilesAdapter.updateState(state)
        permissionManager.bind(state)
        binding.btnHiddenTilesFooter.isVisible = state.hiddenTilesCount > 0
        if (state.hiddenTilesCount > 0) {
            binding.btnHiddenTilesFooter.text = resources.getQuantityString(
                R.plurals.tourist_hidden_tiles_footer,
                state.hiddenTilesCount,
                state.hiddenTilesCount,
            )
        }
    }

    /** FMSAND-5665: the save, list, rename and delete wiring; every decision is the ViewModel's. */
    private fun setupSavedSpots(valueFormatter: TouristTileValueFormatter) {
        spotDialogsManager = TouristSpotDialogsManager(this)
        savedSpotsSheetManager = TouristSavedSpotsSheetManager(
            this,
            valueFormatter,
            actionsManager,
            object : TouristSavedSpotsSheetManager.Callbacks {
                override fun onSelect(id: String) = viewModel.selectSpot(id)
                override fun onRename(spot: SavedSpot) = renameSpot(spot)
                override fun onDelete(spot: SavedSpot) =
                    spotDialogsManager.confirmDelete(spot.label) { viewModel.deleteSpot(spot.id) }
            },
        )
        spotFeedbackManager = TouristSpotFeedbackManager(
            permissionManager,
            onRename = { renameSpot(it) },
            onManage = { showSavedSpots() },
        )
    }

    private fun saveSpot() {
        viewModel.saveSpot(spotDialogsManager.timeLabel())
    }

    private fun renameSpot(spot: SavedSpot) {
        spotDialogsManager.showLabel(spot.label) { viewModel.renameSpot(spot.id, it) }
    }

    private fun showSavedSpots() {
        savedSpotsSheetManager.show(viewModel.savedSpots.value, viewModel.state.value)
    }

    override fun onStart() {
        super.onStart()
        viewModel.onScreenShown()
    }

    override fun onStop() {
        if (!isChangingConfigurations) viewModel.onScreenHidden()
        super.onStop()
    }

    override fun onDestroy() {
        if (::savedSpotsSheetManager.isInitialized) savedSpotsSheetManager.dismiss()
        if (::spotDialogsManager.isInitialized) spotDialogsManager.dismiss()
        if (::tripResetDialogManager.isInitialized) tripResetDialogManager.dismiss()
        super.onDestroy()
    }

    // A grant changed in system settings, or a dialog that can no longer be shown, returns through here.
    override fun onResumeWithViews() {
        permissionManager.invalidate()
        viewModel.refreshPermissions()
        renderDashboard()
    }

    companion object {
        private const val SECONDARY_TILE_SPAN_COUNT = 2

        fun createIntent(context: Context): Intent = Intent(context, TouristInfoActivity::class.java)
    }
}
