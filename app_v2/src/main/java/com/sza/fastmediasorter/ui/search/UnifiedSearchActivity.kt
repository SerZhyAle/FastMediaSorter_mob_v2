package com.sza.fastmediasorter.ui.search

import android.content.Context
import android.content.Intent
import androidx.activity.viewModels
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityUnifiedSearchBinding
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.ui.common.registerConsentGate
import com.sza.fastmediasorter.ui.search.helpers.UnifiedSearchFileActionsManager
import com.sza.fastmediasorter.ui.search.helpers.UnifiedSearchScreenManager
import com.sza.fastmediasorter.ui.share.SendToMenuManager
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** Thin host for cross-source unified search; all UI logic lives in [UnifiedSearchScreenManager]. */
@AndroidEntryPoint
class UnifiedSearchActivity : BaseActivity<ActivityUnifiedSearchBinding>() {

    @Inject
    lateinit var sendToMenuManager: SendToMenuManager

    private val viewModel: UnifiedSearchViewModel by viewModels()
    private lateinit var screenManager: UnifiedSearchScreenManager
    private val openConsent = registerConsentGate { viewModel.consentGate }

    override fun getViewBinding(): ActivityUnifiedSearchBinding =
        ActivityUnifiedSearchBinding.inflate(layoutInflater)

    override fun getInputHelpSurface(): UiSurface = UiSurface.BROWSE

    override fun setupViews() {
        val actionsManager = UnifiedSearchFileActionsManager(
            activity = this,
            viewModel = viewModel,
            fileOperationUseCase = viewModel.fileOperationUseCase,
            getDestinationsUseCase = viewModel.getDestinationsUseCase,
            sendToMenuManager = sendToMenuManager,
        )
        screenManager = UnifiedSearchScreenManager(
            activity = this,
            binding = binding,
            viewModel = viewModel,
            actionsManager = actionsManager,
        )
        screenManager.setupViews()
    }

    override fun observeData() {
        screenManager.observeData()
        collectOnLifecycle(viewModel.consentGate.requests) { openConsent(it) }
    }

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, UnifiedSearchActivity::class.java)

        /** Intent carrying launcher/panel flags for optional home-screen and quick-launch shortcuts. */
        fun createShortcutIntent(context: Context): Intent =
            createIntent(context).apply {
                action = Intent.ACTION_VIEW
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
    }
}
