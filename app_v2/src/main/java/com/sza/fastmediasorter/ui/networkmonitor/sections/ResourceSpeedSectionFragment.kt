package com.sza.fastmediasorter.ui.networkmonitor.sections

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.FragmentNetworkMonitorResourceSpeedBinding
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.ui.main.helpers.ResourcePasswordManager
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale

@AndroidEntryPoint
class ResourceSpeedSectionFragment : Fragment() {

    private var _binding: FragmentNetworkMonitorResourceSpeedBinding? = null
    private val binding
        get() = requireNotNull(_binding) { "Binding is valid only between onCreateView and onDestroyView" }

    private val viewModel: ResourceSpeedSectionViewModel by viewModels()

    private var meteredDialog: AlertDialog? = null

    private var trafficDialog: AlertDialog? = null

    private var promptingPinResourceId: Long? = null

    private var pickerResources: List<MediaResource> = emptyList()
    private var pickerLabels: List<String>? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentNetworkMonitorResourceSpeedBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bindActions()
        collectOnLifecycle(viewModel.uiState) { render(it) }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // showBoundTo already dismisses the dialog with the view lifecycle, but the reference lives on the
        // fragment, which outlives the view: a recreated view would see a stale non-null dialog and never
        // rebuild one while the question is still open.
        meteredDialog = null
        trafficDialog = null
        promptingPinResourceId = null
        pickerResources = emptyList()
        pickerLabels = null
        _binding = null
    }

    private fun bindActions() {
        binding.btnSpeedStartTest.setOnClickListener {
            viewModel.startSpeedTest()
        }

        binding.btnSpeedCancel.setOnClickListener {
            viewModel.cancelTest()
        }
    }

    private fun render(state: ResourceSpeedUiState) {
        setupTargetPicker(state)

        binding.speedProgressGroup.isVisible = state.isRunning
        val status = state.status
        if (state.isRunning && status != null) {
            binding.speedProgressLabel.text = getString(status.toLabelRes())
            val percent = (state.progressFraction * PERCENT_SCALE).toInt()
            binding.speedProgress.progress = percent
        }

        binding.speedDownValue.text = state.downMbps?.let { formatMbps(it) } ?: VALUE_ABSENT

        binding.speedUpValue.text = when {
            state.upMbps != null -> formatMbps(state.upMbps)
            !state.isWritable && state.selectedResourceId != null ->
                getString(R.string.network_monitor_read_only_resource)
            else -> VALUE_ABSENT
        }

        val resultRes = state.error?.toMessageRes() ?: status?.toLabelRes()
        binding.speedResultStatus.text = resultRes?.let { getString(it) }.orEmpty()
        binding.speedResultStatus.isVisible = resultRes != null

        renderMeteredWarning(state.isMeteredWarning)
        renderTrafficWarning(state.isTrafficWarning)
        renderPinPrompt(state.pinPromptResource)
    }

    private fun renderPinPrompt(resource: MediaResource?) {
        if (resource == null) {
            promptingPinResourceId = null
        } else if (promptingPinResourceId != resource.id) {
            promptingPinResourceId = resource.id
            ResourcePasswordManager(requireContext(), layoutInflater).checkResourcePin(
                resource = resource,
                onDismissedWithoutPin = {
                    promptingPinResourceId = null
                    viewModel.onPinDismissed()
                },
                onPasswordValidated = {
                    promptingPinResourceId = null
                    viewModel.onPinValidated(resource.id)
                },
            )
        }
    }

    /**
     * S5470: the first-time question before an Internet-mode test, which sends about 20 MB through the operator.
     * Held in its own field so an open metered question is not torn down by this one, and the other way round.
     */
    private fun renderTrafficWarning(isWarning: Boolean) {
        if (!isWarning) {
            trafficDialog?.dismiss()
            trafficDialog = null
            return
        }
        if (trafficDialog != null) return

        trafficDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.network_monitor_warn_speed_test_title)
            .setMessage(R.string.network_monitor_warn_speed_test_message)
            .setPositiveButton(R.string.network_monitor_action_continue) { _, _ ->
                viewModel.confirmTrafficWarning()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> viewModel.dismissTrafficWarning() }
            .setOnCancelListener { viewModel.dismissTrafficWarning() }
            .showBoundTo(this)
    }

    /**
     * A builder dialog rather than an inflated layout, as in the neighbouring Internet section: it inherits
     * the named confirm and cancel button styles from `materialAlertDialogTheme`, which is what keeps this
     * pair from drifting into a one-off.
     */
    private fun renderMeteredWarning(isWarning: Boolean) {
        if (!isWarning) {
            meteredDialog?.dismiss()
            meteredDialog = null
            return
        }
        // Rebuilding on every emission would tear the open dialog down mid-answer, so an existing one stands.
        if (meteredDialog != null) return

        meteredDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.network_monitor_warn_metered_title)
            .setMessage(R.string.network_monitor_warn_metered_message)
            .setPositiveButton(R.string.network_monitor_action_continue) { _, _ ->
                viewModel.startSpeedTest(allowMetered = true)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> viewModel.dismissMeteredWarning() }
            .setOnCancelListener { viewModel.dismissMeteredWarning() }
            .showBoundTo(this)
    }

    private fun formatMbps(value: Double): String = getString(
        R.string.network_monitor_value_mbps_decimal,
        String.format(Locale.getDefault(), "%.2f", value)
    )

    private fun setupTargetPicker(state: ResourceSpeedUiState) {
        pickerResources = state.resources
        val lockedSuffix = getString(R.string.cd_resource_pin_protected)
        val options = buildList {
            add(getString(R.string.network_monitor_target_internet))
            addAll(state.resources.map { if (it.isPinProtected) "${it.name} ($lockedSuffix)" else it.name })
        }
        // A running test emits progress many times a second; a new adapter each time would close the open
        // dropdown under the finger.
        if (options == pickerLabels) return
        pickerLabels = options

        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_dropdown_item_1line, options)
        binding.speedTargetPicker.setAdapter(adapter)
        // 0 is the internet itself; a saved resource that was deleted falls back to it. The non-filtering
        // overload keeps every option in the list the next time the dropdown opens.
        val selectedIndex = state.resources.indexOfFirst { it.id == state.selectedResourceId } + 1
        binding.speedTargetPicker.setText(options[selectedIndex], false)

        binding.speedTargetPicker.setOnItemClickListener { _, _, position, _ ->
            if (position == 0) {
                viewModel.selectResource(null)
            } else {
                val res = pickerResources.getOrNull(position - 1)
                viewModel.selectResource(res?.id)
            }
        }
    }

    private companion object {
        // A typographic placeholder, not a phrase - it reads the same in every locale.
        const val VALUE_ABSENT = "-"

        // The bar counts to 100; the state carries the same progress as a 0..1 fraction.
        const val PERCENT_SCALE = 100
    }
}

private fun ResourceSpeedStatus.toLabelRes(): Int = when (this) {
    ResourceSpeedStatus.CHECKING -> R.string.network_monitor_speed_status_checking
    ResourceSpeedStatus.MEASURING -> R.string.network_monitor_running_speed_test
    ResourceSpeedStatus.COMPLETE -> R.string.network_monitor_speed_status_complete
    ResourceSpeedStatus.STOPPED -> R.string.network_monitor_stopped
}

private fun ResourceSpeedError.toMessageRes(): Int = when (this) {
    ResourceSpeedError.UNREACHABLE -> R.string.network_monitor_speed_unreachable
    ResourceSpeedError.RESOURCE_MISSING -> R.string.network_monitor_result_resource_missing
    ResourceSpeedError.MEASUREMENT_FAILED -> R.string.network_monitor_result_speed_test_failed
    ResourceSpeedError.METERED_NETWORK -> R.string.network_monitor_result_speed_test_metered
}
