package com.sza.fastmediasorter.ui.calculator

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.Menu
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityCalculatorBinding
import com.sza.fastmediasorter.ui.calculator.helpers.CalculatorHistoryScaleManager
import com.sza.fastmediasorter.ui.calculator.helpers.CalculatorInputManager
import com.sza.fastmediasorter.ui.calculator.helpers.CalculatorSettings
import com.sza.fastmediasorter.ui.common.export.ToolTextExportManager
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class CalculatorActivity :
    BaseActivity<ActivityCalculatorBinding>(),
    CalculatorSettingsDialogFragment.Callbacks {

    @Inject
    lateinit var toolTextExport: ToolTextExportManager

    private lateinit var inputManager: CalculatorInputManager

    // S1719: the pinch that scales the history, and the size it remembers. A manager rather than code
    // here - the activity holds no scaling arithmetic of its own (CLAUDE.md Rule 3).
    private lateinit var historyScaleManager: CalculatorHistoryScaleManager

    // S1549: setupViews runs from a post inside BaseActivity.onCreate and takes no arguments, so the state
    // the recreate handed back has to be held here until it runs.
    private var pendingRestoreState: Bundle? = null

    override fun getViewBinding(): ActivityCalculatorBinding =
        ActivityCalculatorBinding.inflate(layoutInflater)

    override fun onCreate(savedInstanceState: Bundle?) {
        pendingRestoreState = savedInstanceState
        super.onCreate(savedInstanceState)
    }

    override fun onDestroy() {
        if (::inputManager.isInitialized) inputManager.release()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::inputManager.isInitialized) inputManager.saveTo(outState)
    }

    // S4328: the "?" help action rides the support action bar; BaseActivity routes its click.
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_help_action, menu)
        HelpToolbarEntryManager.tintHelpAction(binding.toolbar, menu)
        return true
    }

    override fun setupViews() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setUpNavigation(this)
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finishWithResult()
                }
            },
        )
        historyScaleManager = CalculatorHistoryScaleManager(this, binding.calculatorHistory)
        historyScaleManager.attachTo(binding.calculatorHistoryScroll)
        // S1719: holding the menu key leaves the calculator. The short press still opens the menu,
        // which is the only way to the rows strategic 5.5 deliberately left menu-only.
        binding.btnCalculatorMenu.setOnLongClickListener {
            finishWithResult()
            true
        }
        inputManager = CalculatorInputManager(binding, this, ::showCalculatorSettings, ::exportHistory).also {
            it.bind()
            // A restored calculation outranks the intent's initial input: the intent is re-delivered on every
            // recreate, so applying it again would wipe what the user was in the middle of typing.
            val restored = it.restoreFrom(pendingRestoreState)
            pendingRestoreState = null
            if (!restored) it.applyInitialInput(intent.getStringExtra(EXTRA_INITIAL_INPUT))
        }
        binding.btnCalculatorOpenSettings.setOnClickListener { openSettings() }
    }

    override fun observeData() {
        collectOnLifecycle(appSettings) { settings ->
            renderAvailability(settings.enableCalculator)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::inputManager.isInitialized && inputManager.handleKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun getInitialFocusView(): View? =
        if (binding.calculatorContentGroup.isVisible) {
            binding.btnCalculatorSeven
        } else {
            binding.btnCalculatorOpenSettings
        }

    private fun renderAvailability(enabled: Boolean) {
        binding.calculatorContentGroup.isVisible = enabled
        binding.calculatorFallbackGroup.isVisible = !enabled
        if (enabled && ::inputManager.isInitialized) {
            inputManager.render()
        }
    }

    private fun exportHistory(history: String) {
        toolTextExport.export(history, EXPORT_LABEL, R.string.calculator_history_save_failed)
    }

    private fun showCalculatorSettings() {
        CalculatorSettingsDialogFragment.newInstance()
            .show(supportFragmentManager, CalculatorSettingsDialogFragment.TAG)
    }

    override fun onCalculatorSettingsChanged(settings: CalculatorSettings) {
        if (::inputManager.isInitialized) inputManager.reloadSettings()
    }

    /**
     * S2613: the Operations tab, not Playback. `rowEnableCalculator` is registered under
     * `destination: OPERATIONS`, so the tab this used to open is one the switch has never been on -
     * the button that exists to fix the disabled state could not reach the control that fixes it.
     * `AppLaunchPanelRouteIntents.calculatorSettings` already pointed at Operations.
     */
    private fun openSettings() {
        startActivity(
            Intent(this, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_INITIAL_TAB, SettingsActivity.TAB_OPERATIONS)
        )
    }

    private fun finishWithResult() {
        if (intent.getBooleanExtra(EXTRA_RETURN_RESULT, false)) {
            val result = if (binding.calculatorContentGroup.isVisible && ::inputManager.isInitialized) {
                inputManager.currentResultOrNull()
            } else {
                null
            }
            if (result.isNullOrBlank()) {
                setResult(Activity.RESULT_CANCELED)
            } else {
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_RESULT, result))
            }
        }
        if (isTaskRoot) {
            startActivity(
                Intent(this, com.sza.fastmediasorter.ui.main.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
        finish()
    }

    companion object {
        private const val EXPORT_LABEL = "calculator"
        private const val EXTRA_FROM_WIDGET = "extra_from_widget"
        private const val EXTRA_INITIAL_INPUT = "extra_initial_input"
        private const val EXTRA_RETURN_RESULT = "extra_return_result"
        private const val EXTRA_RESULT = "extra_result"

        fun createIntent(
            context: Context,
            fromWidget: Boolean = false,
            initialInput: String? = null,
            returnResult: Boolean = false,
        ): Intent =
            Intent(context, CalculatorActivity::class.java)
                .putExtra(EXTRA_FROM_WIDGET, fromWidget)
                .putExtra(EXTRA_RETURN_RESULT, returnResult)
                .apply {
                    if (!initialInput.isNullOrBlank()) {
                        putExtra(EXTRA_INITIAL_INPUT, initialInput)
                    }
                }

        fun readResult(data: Intent?): String? = data?.getStringExtra(EXTRA_RESULT)
    }
}
