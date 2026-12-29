package com.sza.fastmediasorter.ui.settings.helpers

import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.FragmentSettingsGeneralBinding
import com.sza.fastmediasorter.ui.exchange.AccessModeElementIds
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setContractElementId
import com.sza.fastmediasorter.ui.settings.RemoteControlSettingsResult
import com.sza.fastmediasorter.ui.settings.RemoteControlSettingsViewModel
import com.sza.fastmediasorter.utils.collectOnLifecycle

class RemoteControlSettingsPanelManager(
    private val fragment: Fragment,
    private val binding: FragmentSettingsGeneralBinding,
    private val viewModel: RemoteControlSettingsViewModel,
) {
    private var listening = false
    private var currentAccessMode = CircleMode.STRICT

    fun bind() {
        val row = binding.rowRemoteControlEnabled
        row.isEnabled = false
        row.setOnCheckedChangeListener { on ->
            row.setCheckedSilently(listening)
            viewModel.setListening(on)
        }
        binding.btnOpenExternalControl.setOnClickListener { open() }
        bindAccessModeRow()
        fragment.collectOnLifecycle(viewModel.listening) {
            listening = it
            row.setCheckedSilently(it)
            row.isEnabled = true
        }
        fragment.collectOnLifecycle(viewModel.results) { result ->
            when (result) {
                RemoteControlSettingsResult.OpenControllers -> open(openControllers = true)
                RemoteControlSettingsResult.SaveFailed ->
                    Toast.makeText(fragment.requireContext(), R.string.external_control_save_failed, Toast.LENGTH_SHORT)
                        .show()
            }
        }
    }

    private fun bindAccessModeRow() {
        val context = fragment.requireContext()
        val accessRow = binding.rowAccessMode
        accessRow.setContractElementId(AccessModeElementIds.ACCESS_MODE)
        accessRow.setEntries(
            listOf(
                context.getString(R.string.access_mode_personal),
                context.getString(R.string.access_mode_strict),
            ),
        )
        accessRow.setSelection(modeToIndex(currentAccessMode))
        accessRow.setOnItemSelectedListener { index ->
            val chosen = indexToMode(index)
            if (chosen != currentAccessMode) {
                accessRow.setSelection(modeToIndex(currentAccessMode))
                viewModel.setAccessMode(chosen)
            }
        }
        fragment.collectOnLifecycle(viewModel.canSwitchAccessMode) { visible ->
            accessRow.isVisible = visible
        }
        fragment.collectOnLifecycle(viewModel.accessMode) { mode ->
            currentAccessMode = mode
            accessRow.setSelection(modeToIndex(mode))
            accessRow.contentDescription = when (mode) {
                CircleMode.PERSONAL -> "${context.getString(R.string.access_mode)}: ${
                    context.getString(R.string.access_mode_personal)
                }"
                CircleMode.STRICT -> "${context.getString(R.string.access_mode)}: ${
                    context.getString(R.string.access_mode_strict)
                }"
            }
        }
    }

    private fun open(openControllers: Boolean = false) {
        fragment.startActivity(ExternalControlActivity.intent(fragment.requireContext(), openControllers))
    }

    private companion object {
        const val INDEX_PERSONAL = 0
        const val INDEX_STRICT = 1

        fun modeToIndex(mode: CircleMode): Int = when (mode) {
            CircleMode.PERSONAL -> INDEX_PERSONAL
            CircleMode.STRICT -> INDEX_STRICT
        }

        fun indexToMode(index: Int): CircleMode = when (index) {
            INDEX_PERSONAL -> CircleMode.PERSONAL
            else -> CircleMode.STRICT
        }
    }
}
