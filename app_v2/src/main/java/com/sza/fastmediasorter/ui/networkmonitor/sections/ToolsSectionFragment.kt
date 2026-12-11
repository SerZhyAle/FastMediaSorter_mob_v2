package com.sza.fastmediasorter.ui.networkmonitor.sections

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.clipboard.copyTextToClipboard
import com.sza.fastmediasorter.databinding.FragmentNetworkMonitorToolsBinding
import com.sza.fastmediasorter.ui.networkmonitor.helpers.renderToolsConsole
import com.sza.fastmediasorter.ui.networkmonitor.helpers.renderToolsProgressLabel
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class ToolsSectionFragment : Fragment() {

    private var _binding: FragmentNetworkMonitorToolsBinding? = null
    private val binding
        get() = requireNotNull(_binding) { "Binding is valid only between onCreateView and onDestroyView" }

    private val viewModel: ToolsSectionViewModel by viewModels()

    private var renderedTargets: List<String>? = null

    private var probeWarningDialog: AlertDialog? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentNetworkMonitorToolsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bindActions()
        collectOnLifecycle(viewModel.uiState) { render(it) }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        renderedTargets = null
        probeWarningDialog = null
        _binding = null
    }

    private fun bindActions() {
        binding.btnToolsPing.setOnClickListener {
            val host = binding.toolsHostInput.text?.toString().orEmpty()
            hideKeyboard()
            viewModel.startPing(host)
        }

        binding.btnToolsTraceroute.setOnClickListener {
            val host = binding.toolsHostInput.text?.toString().orEmpty()
            hideKeyboard()
            viewModel.startTraceRoute(host)
        }

        binding.btnToolsScanSubnet.setOnClickListener {
            val first = binding.toolsRangeFirst.text?.toString().orEmpty()
            val last = binding.toolsRangeLast.text?.toString().orEmpty()
            hideKeyboard()
            viewModel.requestSubnetScan(first, last)
        }

        binding.btnToolsCancel.setOnClickListener {
            viewModel.cancelActiveOperation()
        }

        binding.btnToolsClearConsole.setOnClickListener {
            viewModel.clearConsole()
        }

        binding.btnToolsCopyConsole.setOnClickListener {
            copyConsoleToClipboard()
        }
    }

    /** The keyboard covers the blocks below the fields, including the console the user is waiting for. */
    private fun hideKeyboard() {
        WindowCompat.getInsetsController(requireActivity().window, binding.root)
            .hide(WindowInsetsCompat.Type.ime())
    }

    private fun render(state: ToolsSectionUiState) {
        if (binding.toolsRangeFirst.text.isNullOrBlank() && state.rangeFirst.isNotEmpty()) {
            binding.toolsRangeFirst.setText(state.rangeFirst)
        }
        if (binding.toolsRangeLast.text.isNullOrBlank() && state.rangeLast.isNotEmpty()) {
            binding.toolsRangeLast.setText(state.rangeLast)
        }

        binding.toolsProgressGroup.isVisible = state.isRunning
        val runningOperation = state.runningOperation
        if (state.isRunning && runningOperation != null) {
            binding.toolsProgressLabel.text = requireContext().renderToolsProgressLabel(runningOperation)
        }

        binding.toolsConsoleOutput.text = if (state.consoleLines.isEmpty()) {
            getString(R.string.network_monitor_console_empty)
        } else {
            requireContext().renderToolsConsole(state.consoleLines)
        }

        renderTargetChips(state.targets)
        renderProbeWarning(state.isProbeWarning)
    }

    /**
     * S5470: the question before the first subnet scan of a screen. A builder dialog, as in the Resource Speed
     * section, so it inherits the named confirm and cancel styles from the theme.
     */
    private fun renderProbeWarning(isWarning: Boolean) {
        if (!isWarning) {
            probeWarningDialog?.dismiss()
            probeWarningDialog = null
            return
        }
        // Rebuilding on every emission would tear the open dialog down mid-answer, so an existing one stands.
        if (probeWarningDialog != null) return

        probeWarningDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.network_monitor_warn_subnet_title)
            .setMessage(R.string.network_monitor_warn_subnet_message)
            .setPositiveButton(R.string.network_monitor_action_continue) { _, _ ->
                viewModel.onProbeWarningAccepted()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> viewModel.onProbeWarningDismissed() }
            .setOnCancelListener { viewModel.onProbeWarningDismissed() }
            .showBoundTo(this)
    }

    private fun renderTargetChips(targets: List<String>) {
        // The state emits once per console line; rebuilding the chips each time would tear a pressed chip
        // down under the finger.
        if (targets == renderedTargets) return
        renderedTargets = targets
        binding.toolsTargetChipGroup.removeAllViews()
        for (target in targets) {
            val chip = Chip(requireContext()).apply {
                text = target
                isCloseIconVisible = true
                setOnClickListener {
                    binding.toolsHostInput.setText(target)
                }
                setOnCloseIconClickListener {
                    viewModel.removeTarget(target)
                }
            }
            binding.toolsTargetChipGroup.addView(chip)
        }
    }

    private fun copyConsoleToClipboard() {
        val text = binding.toolsConsoleOutput.text.toString()
        if (text.isNotBlank()) {
            // Android 13+ shows this label in the system copy preview, so it is user-visible text.
            requireContext().copyTextToClipboard(getString(R.string.network_monitor_console_heading), text)
        }
    }
}
