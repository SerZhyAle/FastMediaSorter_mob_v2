package com.sza.fastmediasorter.ui.tourist.hikes

import android.content.Context
import android.content.Intent
import androidx.activity.viewModels
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.format.QuantityFormatter
import com.sza.fastmediasorter.core.share.SharePayload
import com.sza.fastmediasorter.core.share.SystemShareInvoker
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityTouristHikeSummaryBinding
import com.sza.fastmediasorter.databinding.ItemTouristHikeMetricBinding
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.domain.unit.UnitSystemProvider
import com.sza.fastmediasorter.ui.common.export.ToolTextExportManager
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter
import com.sza.fastmediasorter.ui.tourist.hikes.helpers.TouristHikeDialogsManager
import com.sza.fastmediasorter.ui.tourist.hikes.helpers.TouristHikeTextRenderer
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

/**
 * FMSAND-5666: one saved walk. Sharing and the saved file carry the same text the renderer builds, so
 * both read alike (strategic criterion 6).
 */
@AndroidEntryPoint
class TouristHikeSummaryActivity : BaseActivity<ActivityTouristHikeSummaryBinding>() {

    private val viewModel: TouristHikeSummaryViewModel by viewModels()

    @Inject
    lateinit var quantityFormatter: QuantityFormatter

    @Inject
    lateinit var unitSystemProvider: UnitSystemProvider

    @Inject
    lateinit var textExportManager: ToolTextExportManager

    private lateinit var renderer: TouristHikeTextRenderer
    private lateinit var dialogs: TouristHikeDialogsManager

    override fun getViewBinding(): ActivityTouristHikeSummaryBinding =
        ActivityTouristHikeSummaryBinding.inflate(layoutInflater)

    override fun setupViews() {
        binding.hikeSummaryRoot.applySystemBarInsetPadding()
        binding.toolbar.setUpNavigation(this)
        HelpToolbarEntryManager.install(binding.toolbar, this, getHelpSurfaceId(), null)
        val valueFormatter = TouristTileValueFormatter(this, quantityFormatter) { unitSystemProvider.value }
        renderer = TouristHikeTextRenderer(this, valueFormatter)
        dialogs = TouristHikeDialogsManager(this)
        binding.btnShareHike.setOnClickListener { currentHike()?.let(::share) }
        binding.btnSaveHikeFile.setOnClickListener { currentHike()?.let(::saveToFile) }
        binding.btnRenameHike.setOnClickListener {
            currentHike()?.let { hike -> dialogs.askTitle(hike.title) { viewModel.rename(it) } }
        }
        binding.btnDeleteHike.setOnClickListener {
            currentHike()?.let { hike -> dialogs.confirmDelete(hike.title) { viewModel.delete() } }
        }
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.state) { render() }
        // Old hikes are stored in SI units, so a unit-system flip re-renders the rows.
        collectOnLifecycle(unitSystemProvider.current) { render() }
    }

    private fun render() {
        val state = viewModel.state.value
        val hike = state.hike
        if (hike == null) {
            if (state.loaded) finish()
            return
        }
        binding.tvSummaryTitle.text = hike.title
        binding.tvSummaryDate.text = renderer.moment(hike.endedAtMillis)
        binding.summaryRows.removeAllViews()
        renderer.rows(hike).forEach { row ->
            val item = ItemTouristHikeMetricBinding.inflate(layoutInflater, binding.summaryRows, true)
            item.tvMetricLabel.text = row.label
            item.tvMetricValue.text = row.value
            item.root.contentDescription = "${row.label}: ${row.value}"
        }
    }

    private fun currentHike(): TouristHike? = viewModel.state.value.hike

    private fun share(hike: TouristHike) {
        val shared = SystemShareInvoker.invoke(
            this,
            SharePayload.Text(content = renderer.toText(hike), subject = hike.title),
            chooserTitle = getString(R.string.tourist_hike_share_chooser),
        )
        if (!shared) Timber.w("TouristHikeSummaryActivity: no app accepts a shared text")
    }

    private fun saveToFile(hike: TouristHike) {
        // The namer does not clean path characters, so the title is reduced to a safe label here.
        val label = hike.title.replace(UNSAFE_LABEL_CHARS, "").trim().replace(' ', '-').take(LABEL_MAX_LENGTH)
        textExportManager.export(
            renderer.toText(hike),
            label.ifEmpty { EXPORT_LABEL_FALLBACK },
            R.string.tourist_hike_export_failed,
        )
    }

    override fun onDestroy() {
        if (::dialogs.isInitialized) dialogs.dismiss()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_HIKE_ID = "com.sza.fastmediasorter.extra.TOURIST_HIKE_ID"
        private const val EXPORT_LABEL_FALLBACK = "hike"
        private const val LABEL_MAX_LENGTH = 40
        private val UNSAFE_LABEL_CHARS = Regex("[^\\p{L}\\p{N} -]")

        fun createIntent(context: Context, hikeId: String): Intent =
            Intent(context, TouristHikeSummaryActivity::class.java).putExtra(EXTRA_HIKE_ID, hikeId)
    }
}
