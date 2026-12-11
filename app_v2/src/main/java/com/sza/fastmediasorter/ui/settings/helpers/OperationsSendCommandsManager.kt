package com.sza.fastmediasorter.ui.settings.helpers

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.share.ShareTarget
import com.sza.fastmediasorter.core.share.ShareTargetAvailabilityResolver
import com.sza.fastmediasorter.core.share.ShareTargetIconResolver
import com.sza.fastmediasorter.core.share.ShareTargetRegistry
import com.sza.fastmediasorter.databinding.FragmentSettingsDestinationsBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.usecase.IsShareTargetEnabledUseCase
import com.sza.fastmediasorter.ui.common.widget.SettingsToggleRow
import com.sza.fastmediasorter.ui.settings.SettingsViewModel
import com.sza.fastmediasorter.util.getApplicationInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * S0452/S0463/S0999/S2390: Manages the «Send file to..» (Отправить в) group in the Operations tab.
 *
 * Constructs 2-column balanced toggle rows for each registered [ShareTarget], resolves availability, real
 * installed-app labels and un-tinted full-color launcher icons off the main thread, and updates enabled/disabled
 * state into [AppSettings.enabledShareTargets] and [AppSettings.disabledShareTargets].
 */
class OperationsSendCommandsManager(
    private val fragment: Fragment,
    private val binding: FragmentSettingsDestinationsBinding,
    private val viewModel: SettingsViewModel,
    private val shareTargetRegistry: ShareTargetRegistry,
    private val shareTargetAvailabilityResolver: ShareTargetAvailabilityResolver,
    private val shareTargetIconResolver: ShareTargetIconResolver,
    private val isShareTargetEnabledUseCase: IsShareTargetEnabledUseCase,
) {
    private val context: Context get() = fragment.requireContext()
    private val sendCommandRows = mutableMapOf<String, SettingsToggleRow>()
    private var isUpdatingFromSettings = false
    private var buildJob: Job? = null
    private var availabilityJob: Job? = null

    fun setup() {
        val settings = viewModel.settings.value
        buildJob?.cancel()
        buildJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val targets = shareTargetRegistry.all()
            val states = resolveStates(targets, settings)
            val shown = targets.filterNot { isNamelessAndUnavailable(it, states.getValue(it.id).first) }
            renderRows(shown, states)
            // An emission that arrived during the lookup found no new rows to update.
            val latest = viewModel.settings.value
            if (latest != settings) updateAvailability(latest)
        }
    }

    fun onConfigurationChanged(
        @Suppress("UnusedParameter") newConfig: Configuration,
    ) {
        setup()
    }

    fun updateAvailability(settings: AppSettings) {
        val targets = sendCommandRows.keys.mapNotNull { shareTargetRegistry.byId(it) }
        if (targets.isEmpty()) return
        availabilityJob?.cancel()
        availabilityJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val states = resolveStates(targets, settings)
            targets.forEach { target ->
                sendCommandRows[target.id]?.let { applyState(it, target, states.getValue(target.id)) }
            }
        }
    }

    /**
     * Returns (available, checked) per target id. Off the main thread because every package-backed
     * target costs PackageManager binder calls, and the whole registry on Main ends in an ANR on a
     * loaded device.
     */
    private suspend fun resolveStates(
        targets: List<ShareTarget>,
        settings: AppSettings,
    ): Map<String, Pair<Boolean, Boolean>> = withContext(Dispatchers.IO) {
        targets.associate { target ->
            val available = shareTargetAvailabilityResolver.isAvailable(target, settings)
            target.id to (available to isShareTargetEnabledUseCase(target.id, settings))
        }
    }

    /** Old rows stay until their replacements are ready, so a rotation does not collapse the card. */
    private fun renderRows(targets: List<ShareTarget>, states: Map<String, Pair<Boolean, Boolean>>) {
        availabilityJob?.cancel()
        val container = binding.containerSendCommands
        container.removeAllViews()
        sendCommandRows.clear()
        binding.cardSendCommands.isVisible = targets.isNotEmpty()
        if (targets.isEmpty()) return

        val columns = fragment.resources.getInteger(R.integer.settings_send_commands_columns)
        val rows = targets.map { target ->
            buildSendCommandRow(target).also {
                applyState(it, target, states.getValue(target.id))
                sendCommandRows[target.id] = it
            }
        }

        val effectiveColumns = minOf(columns, targets.size)
        if (effectiveColumns <= 1) {
            container.orientation = LinearLayout.VERTICAL
            rows.forEach(container::addView)
        } else {
            container.orientation = LinearLayout.HORIZONTAL
            distributeColumnMajor(container, rows, effectiveColumns)
        }
        upgradeSendCommandLabelsAndIcons(targets)
    }

    private fun applyState(row: SettingsToggleRow, target: ShareTarget, state: Pair<Boolean, Boolean>) {
        val (available, checked) = state
        row.isEnabled = available
        val subtitleText: CharSequence? = if (available) {
            target.subtitleRes?.let { fragment.getString(it) }
        } else {
            fragment.getString(R.string.settings_send_command_unavailable)
        }
        row.setSubtitle(subtitleText)
        isUpdatingFromSettings = true
        row.setCheckedSilently(checked)
        isUpdatingFromSettings = false
    }

    /**
     * A package receiver takes its name from the installed app, so without one the row reads only
     * "Send to app": it cannot be switched on and does not say which app it means (S5359).
     */
    private fun isNamelessAndUnavailable(target: ShareTarget, available: Boolean): Boolean =
        target.titleRes == R.string.share_target_title_app && !available

    private fun buildSendCommandRow(target: ShareTarget): SettingsToggleRow {
        return SettingsToggleRow(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setTitle(fragment.getString(target.titleRes))
            target.iconRes?.let { setIcon(it) }
            val hm = target.helpMessageRes
            if (hm != null) setHelp(target.titleRes, hm)
            setOnCheckedChangeListener { isChecked ->
                if (isUpdatingFromSettings) return@setOnCheckedChangeListener
                // Both sets come from the serialized update's own value: a snapshot read here would let a
                // quick toggle on another row overwrite this one.
                viewModel.updateSettings { s ->
                    val enabled = s.enabledShareTargets.toMutableSet()
                    val disabled = s.disabledShareTargets.toMutableSet()
                    if (isChecked) {
                        enabled.add(target.id)
                        disabled.remove(target.id)
                    } else {
                        disabled.add(target.id)
                        enabled.remove(target.id)
                    }
                    s.copy(enabledShareTargets = enabled, disabledShareTargets = disabled)
                }
            }
        }
    }

    private fun distributeColumnMajor(
        container: LinearLayout,
        rows: List<SettingsToggleRow>,
        columns: Int,
    ) {
        val gap = fragment.resources.getDimensionPixelSize(R.dimen.dialog_field_spacing)
        val base = rows.size / columns
        val remainder = rows.size % columns
        var index = 0
        for (col in 0 until columns) {
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    SEND_COMMANDS_COLUMN_WEIGHT,
                ).apply { if (col > 0) marginStart = gap }
            }
            val count = base + if (col < remainder) 1 else 0
            repeat(count) {
                column.addView(rows[index])
                index++
            }
            container.addView(column)
        }
    }

    private fun upgradeSendCommandLabelsAndIcons(targets: List<ShareTarget>) {
        // The fragment is read here on Main only: a detach during the IO lookup would make requireContext
        // throw a non-cancellation exception out of the IO block.
        val pm = context.applicationContext.packageManager
        val fallbackTitles = targets.associate { it.id to fragment.getString(it.titleRes) }
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                targets.associate { t ->
                    val label = resolveShareTargetLabel(pm, t) ?: fallbackTitles.getValue(t.id)
                    t.id to (label to shareTargetIconResolver.resolveIcon(t))
                }
            }
            resolved.forEach { (id, pair) ->
                sendCommandRows[id]?.let { row ->
                    row.setTitle(pair.first)
                    pair.second?.let { icon -> row.setIcon(icon) }
                }
            }
        }
    }

    /** The installed app's own label, or null when the target names no package or none is installed. */
    private fun resolveShareTargetLabel(pm: PackageManager, target: ShareTarget): CharSequence? =
        target.packages.firstNotNullOfOrNull { pkg ->
            try {
                pm.getApplicationLabel(pm.getApplicationInfoCompat(pkg))
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
        }

    companion object {
        private const val SEND_COMMANDS_COLUMN_WEIGHT = 1f
    }
}
