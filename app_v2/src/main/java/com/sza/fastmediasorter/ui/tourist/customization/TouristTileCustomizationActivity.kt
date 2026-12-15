package com.sza.fastmediasorter.ui.tourist.customization

import android.content.Context
import android.content.Intent
import androidx.activity.viewModels
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.format.QuantityFormatter
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityTouristTileCustomizationBinding
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.tourist.TouristTilePreset
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType
import com.sza.fastmediasorter.domain.unit.UnitSystemProvider
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileContentManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * FMSAND-5668: editor screen for customizing Tourist dashboard tile visibility, order, presets,
 * and optional watch sync.
 */
@AndroidEntryPoint
class TouristTileCustomizationActivity : BaseActivity<ActivityTouristTileCustomizationBinding>() {

    private val viewModel: TouristTileCustomizationViewModel by viewModels()

    @Inject
    lateinit var quantityFormatter: QuantityFormatter

    @Inject
    lateinit var unitSystemProvider: UnitSystemProvider

    private lateinit var adapter: TouristTileConfigAdapter
    private lateinit var touchHelper: ItemTouchHelper
    private lateinit var tileMetadata: Map<TouristTileType, TileMeta>

    override fun getViewBinding(): ActivityTouristTileCustomizationBinding =
        ActivityTouristTileCustomizationBinding.inflate(layoutInflater)

    override fun setupViews() {
        binding.tileCustomizeRoot.applySystemBarInsetPadding()
        binding.toolbar.setUpNavigation(this)
        HelpToolbarEntryManager.install(binding.toolbar, this, getHelpSurfaceId(), null)

        val formatter = TouristTileValueFormatter(this, quantityFormatter) { unitSystemProvider.value }
        val contentManager = TouristTileContentManager(this, formatter)
        val previewState = TouristDashboardState()
        tileMetadata = TouristTileType.entries.associateWith { tile ->
            val content = contentManager.content(tile, previewState)
            TileMeta(iconRes = content.iconRes, labelRes = content.labelRes)
        }

        adapter = TouristTileConfigAdapter(
            tileMetaProvider = { tile ->
                tileMetadata[tile] ?: TileMeta(R.drawable.ic_tourist, R.string.tourist_info_title)
            },
            onToggleVisible = viewModel::toggleVisibility,
            onMoveTile = viewModel::moveTile,
            onStartDrag = { holder -> touchHelper.startDrag(holder) },
            onOrderCommitted = viewModel::commitOrder,
        )
        touchHelper = ItemTouchHelper(adapter.createTouchHelperCallback())
        binding.rvTileConfig.layoutManager = LinearLayoutManager(this)
        binding.rvTileConfig.adapter = adapter
        touchHelper.attachToRecyclerView(binding.rvTileConfig)

        binding.btnPresetDayHike.setOnClickListener { viewModel.applyPreset(TouristTilePreset.DAY_HIKE) }
        binding.btnPresetNavigation.setOnClickListener { viewModel.applyPreset(TouristTilePreset.NAVIGATION_SENSORS) }
        binding.btnPresetAll.setOnClickListener { viewModel.applyPreset(TouristTilePreset.ALL_SENSORS) }
        binding.btnResetDefault.setOnClickListener { viewModel.resetToDefault() }
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.uiState) { state ->
            renderState(state)
        }
        collectOnLifecycle(viewModel.events) { event ->
            when (event) {
                TileCustomizationEvent.MinOneTileMessage ->
                    Snackbar.make(binding.root, R.string.tourist_customize_min_one_tile, Snackbar.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderState(state: TouristTileCustomizationUiState) {
        adapter.submitRows(state.rows)
        updatePresetHighlight(binding.btnPresetDayHike, state.activePreset == TouristTilePreset.DAY_HIKE)
        updatePresetHighlight(binding.btnPresetNavigation, state.activePreset == TouristTilePreset.NAVIGATION_SENSORS)
        updatePresetHighlight(binding.btnPresetAll, state.activePreset == TouristTilePreset.ALL_SENSORS)
        binding.btnResetDefault.isEnabled = !state.isDefault

        binding.layoutWatchSync.isVisible = state.showWatchSync
        binding.switchSyncToWatch.setOnCheckedChangeListener(null)
        binding.switchSyncToWatch.isChecked = state.syncToWatch
        binding.switchSyncToWatch.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked != state.syncToWatch) {
                viewModel.setSyncToWatch(isChecked)
            }
        }
    }

    private fun updatePresetHighlight(button: MaterialButton, selected: Boolean) {
        button.isSelected = selected
        button.alpha = if (selected) ALPHA_SELECTED else ALPHA_UNSELECTED
    }

    companion object {
        private const val ALPHA_SELECTED = 1.0f
        private const val ALPHA_UNSELECTED = 0.78f

        fun createIntent(context: Context): Intent =
            Intent(context, TouristTileCustomizationActivity::class.java)
    }
}
