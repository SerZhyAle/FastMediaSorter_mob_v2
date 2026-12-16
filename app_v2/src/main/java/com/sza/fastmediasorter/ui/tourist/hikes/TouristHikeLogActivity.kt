package com.sza.fastmediasorter.ui.tourist.hikes

import android.content.Context
import android.content.Intent
import android.view.View
import androidx.activity.viewModels
import androidx.recyclerview.widget.LinearLayoutManager
import com.sza.fastmediasorter.core.format.QuantityFormatter
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityTouristHikeLogBinding
import com.sza.fastmediasorter.domain.unit.UnitSystemProvider
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter
import com.sza.fastmediasorter.ui.tourist.hikes.helpers.TouristHikeDialogsManager
import com.sza.fastmediasorter.ui.tourist.hikes.helpers.TouristHikeLogAdapter
import com.sza.fastmediasorter.ui.tourist.hikes.helpers.TouristHikeTextRenderer
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** FMSAND-5666: the Hike Log, opened from the Tourist dashboard. */
@AndroidEntryPoint
class TouristHikeLogActivity : BaseActivity<ActivityTouristHikeLogBinding>() {

    private val viewModel: TouristHikeLogViewModel by viewModels()

    @Inject
    lateinit var quantityFormatter: QuantityFormatter

    @Inject
    lateinit var unitSystemProvider: UnitSystemProvider

    private lateinit var adapter: TouristHikeLogAdapter
    private lateinit var dialogs: TouristHikeDialogsManager

    override fun getViewBinding(): ActivityTouristHikeLogBinding =
        ActivityTouristHikeLogBinding.inflate(layoutInflater)

    override fun setupViews() {
        binding.hikeLogRoot.applySystemBarInsetPadding()
        binding.toolbar.setUpNavigation(this)
        HelpToolbarEntryManager.install(binding.toolbar, this, getHelpSurfaceId(), null)
        val valueFormatter = TouristTileValueFormatter(this, quantityFormatter) { unitSystemProvider.value }
        val renderer = TouristHikeTextRenderer(this, valueFormatter, quantityFormatter)
        adapter = TouristHikeLogAdapter(renderer, valueFormatter) { hike ->
            startActivity(TouristHikeSummaryActivity.createIntent(this, hike.id))
        }
        dialogs = TouristHikeDialogsManager(this)
        binding.rvHikes.layoutManager = LinearLayoutManager(this)
        binding.rvHikes.adapter = adapter
        binding.btnClearLog.setOnClickListener { dialogs.confirmClear { viewModel.clear() } }
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.hikes) { render() }
        collectOnLifecycle(viewModel.loaded) { render() }
        // Old hikes are stored in SI units, so a unit-system flip re-renders every row.
        collectOnLifecycle(unitSystemProvider.current) {
            adapter.notifyItemRangeChanged(0, adapter.itemCount)
        }
    }

    private fun render() {
        val hikes = viewModel.hikes.value
        val loaded = viewModel.loaded.value
        adapter.submitList(hikes)
        binding.tvHikeLogEmpty.visibility = if (loaded && hikes.isEmpty()) View.VISIBLE else View.GONE
        binding.btnClearLog.isEnabled = hikes.isNotEmpty()
    }

    override fun onDestroy() {
        if (::dialogs.isInitialized) dialogs.dismiss()
        super.onDestroy()
    }

    companion object {
        fun createIntent(context: Context): Intent = Intent(context, TouristHikeLogActivity::class.java)
    }
}
