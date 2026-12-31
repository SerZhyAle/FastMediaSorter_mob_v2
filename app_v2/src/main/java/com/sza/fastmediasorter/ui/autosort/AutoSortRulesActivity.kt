package com.sza.fastmediasorter.ui.autosort

import android.content.Context
import android.content.Intent
import android.view.Menu
import android.view.MenuItem
import androidx.activity.viewModels
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.security.SourcePinProofs
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityAutoSortRulesBinding
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.ui.common.registerConsentGate
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint

/** Thin host for folder auto-sorting rules; all UI logic lives in [AutoSortRulesScreenManager]. */
@AndroidEntryPoint
class AutoSortRulesActivity : BaseActivity<ActivityAutoSortRulesBinding>() {

    companion object {
        const val EXTRA_SOURCE_RESOURCE_ID = "extra_source_resource_id"

        fun createIntent(
            context: Context,
            sourceResourceId: Long? = null,
            pinProof: String? = null,
        ): Intent = Intent(context, AutoSortRulesActivity::class.java).apply {
            sourceResourceId?.let { putExtra(EXTRA_SOURCE_RESOURCE_ID, it) }
            pinProof?.let { putExtra(SourcePinProofs.EXTRA_PROOF, it) }
        }
    }

    private val viewModel: AutoSortRulesViewModel by viewModels()
    private lateinit var screenManager: AutoSortRulesScreenManager
    private val openConsent = registerConsentGate { viewModel.consentGate }

    override fun getViewBinding(): ActivityAutoSortRulesBinding =
        ActivityAutoSortRulesBinding.inflate(layoutInflater)

    override fun getInputHelpSurface(): UiSurface = UiSurface.SCHEDULED_OPS

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_auto_sort_rules, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_help -> {
                HelpOpenManager.open(this, AutoSortRulesActivity::class.java.simpleName, UiSurface.SCHEDULED_OPS)
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun setupViews() {
        val rawSourceId = intent.getLongExtra(EXTRA_SOURCE_RESOURCE_ID, -1L).takeIf { it > 0L }
        val proof = intent.getStringExtra(SourcePinProofs.EXTRA_PROOF)
        val pinUnlocked = rawSourceId != null && SourcePinProofs.redeem(proof, rawSourceId)
        viewModel.setInitialSource(rawSourceId, pinUnlocked)

        screenManager = AutoSortRulesScreenManager(
            activity = this,
            binding = binding,
            viewModel = viewModel,
        )
        screenManager.setupViews()
    }

    override fun observeData() {
        screenManager.observeData()
        collectOnLifecycle(viewModel.consentGate.requests) { openConsent(it) }
    }
}
