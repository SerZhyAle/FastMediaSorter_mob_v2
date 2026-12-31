package com.sza.fastmediasorter.ui.networkmonitor.sections

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.FragmentNetworkMonitorInternetBinding
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.usecase.networkmonitor.CgnatVerdict
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintIds
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintManager
import com.sza.fastmediasorter.ui.main.helpers.ResourcePasswordManager
import com.sza.fastmediasorter.ui.networkmonitor.NetworkMonitorSection
import com.sza.fastmediasorter.ui.networkmonitor.helpers.ChartValueUnit
import com.sza.fastmediasorter.ui.networkmonitor.helpers.NetworkMonitorSectionHost
import com.sza.fastmediasorter.ui.networkmonitor.helpers.NetworkPathNode
import com.sza.fastmediasorter.ui.networkmonitor.helpers.SignalChartBinder
import com.sza.fastmediasorter.ui.networkmonitor.helpers.formatChartValue
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint

/**
 * S1433: the Internet and resources subscreen - the path diagram, the traffic chart, two manual checks and
 * the shortcuts to the subnet scan (Tools) and the speed test (Resource Speed).
 *
 * Revealing the external address asks first and every check can be stopped while it runs; both are the
 * ViewModel's doing, and this class only renders the question and the stop button. The diagram carries its
 * text equivalent in `contentDescription`, because a canvas offers a screen reader nothing to walk.
 */
@AndroidEntryPoint
class InternetSectionFragment : Fragment() {

    private var _binding: FragmentNetworkMonitorInternetBinding? = null
    private val binding
        get() = requireNotNull(_binding) { "Binding is valid only between onCreateView and onDestroyView" }

    private val viewModel: InternetSectionViewModel by viewModels()

    private var chartBinder: SignalChartBinder? = null

    private var hintManager: OneTimeHintManager? = null

    private var confirmationDialog: AlertDialog? = null

    private var promptingPinResourceId: Long? = null

    /** The saved resources the picker last offered, so a tap resolves to an id rather than to a name. */
    private var pickerResources: List<InternetResource> = emptyList()

    private var pickerLabels: List<String> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentNetworkMonitorInternetBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        hintManager = OneTimeHintManager(requireContext())
        chartBinder = SignalChartBinder(
            chart = binding.internetChart.chartSeries,
            summaryView = binding.internetChart.chartSummary,
            emptyView = binding.internetChart.chartEmpty,
            unit = ChartValueUnit.BYTES_PER_SECOND,
            resetTarget = binding.internetChart.root,
            onResetRequested = viewModel::onChartResetRequested,
        )
        binding.internetChart.chartHeading.setText(R.string.network_monitor_traffic_heading)
        bindActions()
        collectOnLifecycle(viewModel.uiState) { render(it) }
        collectOnLifecycle(viewModel.resources) { renderResources(it) }
        collectOnLifecycle(viewModel.actionState) { renderAction(it) }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        confirmationDialog?.dismiss()
        confirmationDialog = null
        promptingPinResourceId = null
        chartBinder = null
        hintManager?.clear()
        hintManager = null
        pickerResources = emptyList()
        pickerLabels = emptyList()
        _binding = null
    }

    private fun bindActions() {
        binding.internetTargetPicker.setOnItemClickListener { _, _, position, _ -> onTargetPicked(position) }
        binding.btnInternetCheckResource.setOnClickListener {
            viewModel.onActionRequested(InternetAction.RESOURCE_CHECK)
        }
        binding.btnInternetScanSubnet.setOnClickListener { openSection(NetworkMonitorSection.Tools) }
        binding.btnInternetExternalIp.setOnClickListener {
            viewModel.onActionRequested(InternetAction.EXTERNAL_IP)
        }
        binding.btnInternetSpeedTest.setOnClickListener { openSection(NetworkMonitorSection.Speed) }
        binding.btnInternetCancel.setOnClickListener { viewModel.onCancelRequested() }
    }

    private fun openSection(section: NetworkMonitorSection) {
        (activity as? NetworkMonitorSectionHost)?.openSection(section)
    }

    private fun render(state: InternetSectionUiState) {
        renderPath(state)
        renderRates(state)
        chartBinder?.render(state.traffic)
    }

    /**
     * The diagram states what the platform reports and nothing beyond it: research artifact 01 records that
     * Android exposes no topology past the default route, so a hop with no answer is drawn as unknown rather
     * than assumed present.
     */
    private fun renderPath(state: InternetSectionUiState) {
        val nodes = pathNodes(state)
        binding.internetPathDiagram.setNodes(nodes)
        binding.internetPathDiagram.contentDescription = nodes.joinToString(separator = ", ") { node ->
            getString(R.string.network_monitor_path_node_description, node.label, node.value ?: unknown())
        }
    }

    private fun pathNodes(state: InternetSectionUiState): List<NetworkPathNode> {
        val link = state.link
        return listOf(
            NetworkPathNode(
                label = getString(R.string.network_monitor_path_device),
                value = link?.ipv4Addresses?.firstOrNull() ?: link?.interfaceName,
                reachable = link != null,
            ),
            NetworkPathNode(
                label = getString(R.string.network_monitor_path_gateway),
                value = link?.gateway,
                reachable = link?.gateway != null,
            ),
            NetworkPathNode(
                label = getString(R.string.network_monitor_path_dns),
                value = link?.dnsServers?.firstOrNull(),
                reachable = link?.dnsServers?.isNotEmpty() == true,
            ),
            NetworkPathNode(
                label = getString(R.string.network_monitor_path_internet),
                value = getString(
                    if (state.hasInternet) {
                        R.string.network_monitor_path_internet_ok
                    } else {
                        R.string.network_monitor_path_internet_none
                    }
                ),
                reachable = state.hasInternet,
            ),
        )
    }

    private fun renderRates(state: InternetSectionUiState) {
        val rate = state.currentRate
        binding.internetTrafficDownValue.text = rate?.let { perSecond(it.receivedBytesPerSecond) } ?: unknown()
        binding.internetTrafficUpValue.text =
            rate?.let { perSecond(it.transmittedBytesPerSecond) } ?: unknown()
    }

    /**
     * The adapter is rebuilt only when the offered set actually changes, for the reason the Bluetooth picker
     * records: swapping an `ArrayAdapter` under an open dropdown makes the list impossible to tap.
     */
    private fun renderResources(resources: List<InternetResource>) {
        pickerResources = resources
        val lockedSuffix = getString(R.string.cd_resource_pin_protected)
        val labels = buildList {
            add(getString(R.string.network_monitor_target_internet))
            addAll(resources.map { if (it.isPinProtected) "${it.name} ($lockedSuffix)" else it.name })
        }
        if (labels == pickerLabels) {
            return
        }
        pickerLabels = labels
        // 0 is the internet itself; a saved resource that was deleted falls back to it.
        val selectedIndex = resources.indexOfFirst { it.id == viewModel.selectedResourceId } + 1
        binding.internetTargetPicker.setAdapter(
            ArrayAdapter(requireContext(), android.R.layout.simple_dropdown_item_1line, labels)
        )
        binding.internetTargetPicker.setText(labels[selectedIndex], false)
        applyTarget(selectedIndex)
    }

    private fun onTargetPicked(position: Int) {
        applyTarget(position)
    }

    private fun applyTarget(index: Int) {
        val resource = pickerResources.getOrNull(index - 1)
        viewModel.onResourceSelected(resource?.id)
        binding.btnInternetCheckResource.isEnabled = resource != null
        // For the internet itself the check has nothing to do; "Measure the speed" below is the action.
        binding.btnInternetCheckResource.isVisible = resource != null
        binding.internetTargetPicker.nextFocusDownId =
            if (resource != null) R.id.btnInternetCheckResource else R.id.btnInternetScanSubnet
        hintManager?.bind(
            hintId = OneTimeHintIds.NETWORK_MONITOR_CHECK_RESOURCE,
            container = binding.layoutInternetCheckResourceHint,
            closeButton = binding.btnDismissInternetCheckResourceHint,
            eligible = resource == null,
            focusFallback = { binding.btnInternetScanSubnet },
        )
    }

    private fun renderAction(state: InternetActionState) {
        val running = state.running
        binding.internetProgressGroup.isVisible = running != null
        if (running != null) {
            binding.internetProgressLabel.setText(running.toRunningRes())
        }
        binding.internetResult.isVisible = state.result != null
        state.result?.let { binding.internetResult.text = resultText(it) }
        setActionsEnabled(running == null)
        renderConfirmation(state.confirmation)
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

    /** The two shortcuts stay enabled: opening another section does not compete with a running check. */
    private fun setActionsEnabled(enabled: Boolean) {
        binding.btnInternetExternalIp.isEnabled = enabled
        binding.btnInternetCheckResource.isEnabled = enabled && viewModel.selectedResourceId != null
    }

    /**
     * A builder dialog rather than an inflated layout: it inherits the named confirm and cancel button
     * styles from `materialAlertDialogTheme`, which is what keeps this pair from drifting into a one-off.
     */
    private fun renderConfirmation(confirmation: InternetConfirmation?) {
        confirmationDialog?.dismiss()
        confirmationDialog = null
        if (confirmation == null) {
            return
        }
        confirmationDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(confirmation.toTitleRes())
            .setMessage(confirmation.toMessageRes())
            .setPositiveButton(R.string.network_monitor_action_continue) { _, _ ->
                viewModel.onConfirmationAccepted()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> viewModel.onConfirmationDismissed() }
            .setOnCancelListener { viewModel.onConfirmationDismissed() }
            .showBoundTo(this)
    }

    private fun resultText(result: InternetActionResult): String = when (result) {
        is InternetActionResult.ExternalIp -> getString(
            R.string.network_monitor_result_external_ip,
            result.address,
            getString(result.verdict.toLabelRes()),
        )
        InternetActionResult.ExternalIpUnavailable ->
            getString(R.string.network_monitor_result_external_ip_unavailable)
        is InternetActionResult.ResourceReachable ->
            getString(R.string.network_monitor_result_resource_ok, result.detail)
        InternetActionResult.ResourceUnreachable ->
            getString(R.string.network_monitor_result_resource_failed)
        InternetActionResult.ResourceMissing -> getString(R.string.network_monitor_result_resource_missing)
    }

    private fun perSecond(bytesPerSecond: Double): String =
        requireContext().formatChartValue(bytesPerSecond, ChartValueUnit.BYTES_PER_SECOND)

    private fun unknown(): String = getString(R.string.network_monitor_value_unknown)
}

@StringRes
private fun InternetAction.toRunningRes(): Int = when (this) {
    InternetAction.RESOURCE_CHECK -> R.string.network_monitor_running_check_resource
    InternetAction.EXTERNAL_IP -> R.string.network_monitor_running_external_ip
}

@StringRes
private fun InternetConfirmation.toTitleRes(): Int = when (this) {
    InternetConfirmation.EXTERNAL_IP_DISCLOSURE -> R.string.network_monitor_warn_external_ip_title
}

@StringRes
private fun InternetConfirmation.toMessageRes(): Int = when (this) {
    InternetConfirmation.EXTERNAL_IP_DISCLOSURE -> R.string.network_monitor_warn_external_ip_message
}

@StringRes
private fun CgnatVerdict.toLabelRes(): Int = when (this) {
    CgnatVerdict.Direct -> R.string.network_monitor_cgnat_direct
    CgnatVerdict.LikelyCgnat -> R.string.network_monitor_cgnat_likely
    CgnatVerdict.Unknown -> R.string.network_monitor_cgnat_unknown
}
