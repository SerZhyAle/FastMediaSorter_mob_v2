package com.sza.fastmediasorter.ui.battery

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.viewModels
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogBatteryRuntimeBinding
import com.sza.fastmediasorter.domain.model.WatchBatteryReport
import com.sza.fastmediasorter.domain.model.devicestatus.BatteryRuntimeSnapshot
import com.sza.fastmediasorter.ui.common.dialog.DialogWindowSizer
import com.sza.fastmediasorter.ui.common.dialog.applyDialogInsets
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint

/**
 * S5265: modal ViewBinding dialog displaying battery drain, rate, health, and remaining/charge
 * time for this phone (all flavors) and the paired Wear OS watch (Wear-capable flavors).
 */
@AndroidEntryPoint
class BatteryRuntimeDialogFragment : DialogFragment() {

    private val viewModel: BatteryRuntimeViewModel by viewModels()

    private var _binding: DialogBatteryRuntimeBinding? = null
    private val binding: DialogBatteryRuntimeBinding
        get() = requireNotNull(_binding) { "binding read outside dialog view lifetime" }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = DialogBatteryRuntimeBinding.inflate(inflater, container, false)
        .also { _binding = it }
        .root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.btnClose.setOnClickListener { dismissAllowingStateLoss() }
        binding.btnRefresh.setOnClickListener { viewModel.refresh() }
        collectOnLifecycle(viewModel.uiState, block = ::render)
    }

    override fun onStart() {
        super.onStart()
        dialog?.let { shown ->
            // Full width only while the window is narrow; on a tablet two short cards would float in empty space.
            DialogWindowSizer.applyTo(shown, wide = true)
            // The platform dialog window is square; the cards and buttons inside are rounded.
            shown.window?.setBackgroundDrawableResource(R.drawable.bg_rename_dialog)
            shown.applyDialogInsets()
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun render(state: BatteryRuntimeUiState) {
        binding.btnRefresh.isEnabled = !state.isRefreshing
        renderPhone(state.phone)
        binding.cardWatch.isVisible = state.showWatchSection
        if (state.showWatchSection) {
            renderWatch(state.watch, state.nowMs)
        }
    }

    private fun renderPhone(snapshot: BatteryRuntimeSnapshot?) {
        if (snapshot == null) {
            binding.tvPhoneLevel.setText(R.string.battery_runtime_estimating)
            binding.progressPhone.progress = 0
            return
        }
        val level = snapshot.percent
        binding.tvPhoneLevel.text = if (level != null) {
            getString(R.string.battery_runtime_level_value, level)
        } else {
            getString(R.string.battery_runtime_level_unknown)
        }
        binding.progressPhone.progress = (level ?: 0).coerceIn(0, MAX_PERCENT)
        binding.tvPhoneStatus.text = phoneStatusLabel(snapshot)
        binding.tvPhoneEstimate.text = renderEstimate(
            isCharging = snapshot.isCharging,
            percent = level,
            remainingMillis = snapshot.remainingMillis,
            chargeTimeMillis = snapshot.chargeTimeMillis
        )
        renderPhoneMetrics(snapshot)
    }

    private fun phoneStatusLabel(snapshot: BatteryRuntimeSnapshot): String = when {
        snapshot.isCharging && snapshot.percent == MAX_PERCENT ->
            getString(R.string.battery_runtime_status_full)
        snapshot.isCharging && snapshot.isOnExternalPower ->
            getString(R.string.battery_runtime_status_charging)
        snapshot.isCharging -> getString(R.string.battery_runtime_status_charging_usb)
        else -> getString(R.string.battery_runtime_status_discharging)
    }

    private fun renderPhoneMetrics(snapshot: BatteryRuntimeSnapshot) {
        val drainText = buildDrainLine(snapshot.drainPercentPerHour, snapshot.currentMicroamps, snapshot.powerWatts)
        binding.tvPhoneDrain.isVisible = drainText != null
        binding.tvPhoneDrain.text = drainText.orEmpty()

        val capacityText = buildCapacityLine(snapshot.chargeCounterMah, snapshot.estimatedCapacityMah)
        binding.tvPhoneCapacity.isVisible = capacityText != null
        binding.tvPhoneCapacity.text = capacityText.orEmpty()

        val health = BatteryRuntimeFormatter.formatHealth(snapshot.temperatureDeciC, snapshot.voltageMv)
        binding.tvPhoneHealth.isVisible = health != null
        binding.tvPhoneHealth.text = if (health != null) {
            "${getString(R.string.battery_runtime_health_label)}: " +
                getString(R.string.battery_runtime_health_value, health.celsiusText, health.voltsText)
        } else {
            ""
        }
    }

    private fun renderWatch(report: WatchBatteryReport?, nowMs: Long) {
        val freshness = BatteryRuntimeFormatter.classifyWatchFreshness(report?.timestampMs, nowMs)
        if (report == null) {
            binding.tvWatchLevel.setText(R.string.battery_runtime_value_unavailable)
            binding.progressWatch.progress = 0
            binding.tvWatchStatus.setText(R.string.battery_runtime_level_unknown)
            binding.tvWatchEstimate.isVisible = false
            binding.tvWatchDrain.isVisible = false
            binding.tvWatchUpdated.isVisible = false
            binding.tvWatchHint.isVisible = true
            binding.tvWatchHint.setText(R.string.battery_runtime_watch_unavailable_hint)
            return
        }
        binding.tvWatchLevel.text = getString(R.string.battery_runtime_level_value, report.percent)
        binding.progressWatch.progress = report.percent.coerceIn(0, MAX_PERCENT)
        binding.tvWatchStatus.text = if (report.isCharging) {
            if (report.percent == MAX_PERCENT) {
                getString(R.string.battery_runtime_status_full)
            } else {
                getString(R.string.battery_runtime_status_charging)
            }
        } else {
            getString(R.string.battery_runtime_status_discharging)
        }
        binding.tvWatchEstimate.isVisible = true
        binding.tvWatchEstimate.text = renderEstimate(
            isCharging = report.isCharging,
            percent = report.percent,
            remainingMillis = report.remainingMillis,
            chargeTimeMillis = report.chargeTimeMillis
        )
        val drainText = buildDrainLine(report.drainPercentPerHour, report.currentMicroamps, powerWatts = null)
        binding.tvWatchDrain.isVisible = drainText != null
        binding.tvWatchDrain.text = drainText.orEmpty()

        binding.tvWatchUpdated.isVisible = true
        binding.tvWatchUpdated.text = "${getString(R.string.battery_runtime_updated_label)}: " +
            when (freshness) {
                WatchReportFreshness.JUST_NOW -> getString(R.string.battery_runtime_updated_just_now)
                WatchReportFreshness.RECENT_MINUTES, WatchReportFreshness.STALE ->
                    renderAge(BatteryRuntimeFormatter.ageMinutes(report.timestampMs, nowMs).toInt())
                WatchReportFreshness.MISSING -> getString(R.string.battery_runtime_value_unavailable)
            }
        binding.tvWatchHint.isVisible = freshness == WatchReportFreshness.STALE
        if (freshness == WatchReportFreshness.STALE) {
            binding.tvWatchHint.setText(R.string.battery_runtime_watch_stale_hint)
        }
    }

    private fun renderAge(minutes: Int): String = when {
        minutes < MINUTES_PER_HOUR -> getString(R.string.battery_runtime_updated_minutes_ago, minutes)
        minutes < MINUTES_PER_DAY ->
            getString(R.string.battery_runtime_updated_hours_ago, minutes / MINUTES_PER_HOUR)
        else -> getString(R.string.battery_runtime_updated_days_ago, minutes / MINUTES_PER_DAY)
    }

    private fun renderEstimate(
        isCharging: Boolean,
        percent: Int?,
        remainingMillis: Long?,
        chargeTimeMillis: Long?
    ): String {
        val label = if (isCharging) {
            getString(R.string.battery_runtime_time_to_full_label)
        } else {
            getString(R.string.battery_runtime_remaining_label)
        }
        val duration = BatteryRuntimeFormatter.formatDuration(
            if (isCharging) chargeTimeMillis else remainingMillis
        )
        val value = when (duration) {
            is FormattedDuration.HoursMinutes -> estimatedDuration(duration.hours, duration.minutes)
            is FormattedDuration.Minutes -> estimatedDuration(hours = 0L, minutes = duration.minutes)
            FormattedDuration.UnderOneMinute -> getString(R.string.battery_runtime_duration_lt_min)
            FormattedDuration.Unavailable -> if (isCharging && percent == MAX_PERCENT) {
                getString(R.string.battery_runtime_status_full)
            } else {
                getString(R.string.battery_runtime_estimating)
            }
        }
        return "$label: $value"
    }

    /** Same shape as the System information battery rows, which open this dialog. */
    private fun estimatedDuration(hours: Long, minutes: Long): String =
        "~${getString(R.string.sysinfo_battery_duration, hours, minutes)}"

    private fun buildDrainLine(
        percentPerHour: Double?,
        currentMicroamps: Int?,
        powerWatts: Double?
    ): String? {
        val parts = buildList {
            BatteryRuntimeFormatter.formatPercentPerHour(percentPerHour)?.let { rate ->
                add(getString(R.string.battery_runtime_drain_percent_per_hour, rate))
            }
            BatteryRuntimeFormatter.formatCurrentMa(currentMicroamps)?.let { ma ->
                add(getString(R.string.battery_runtime_current_ma, ma))
            }
            BatteryRuntimeFormatter.formatPowerWatts(powerWatts)?.let { watts ->
                add(getString(R.string.battery_runtime_power_watts, watts))
            }
        }
        return if (parts.isEmpty()) {
            null
        } else {
            "${getString(R.string.battery_runtime_drain_rate_label)}: ${parts.joinToString(METRIC_SEPARATOR)}"
        }
    }

    private fun buildCapacityLine(chargeCounterMah: Int?, estimatedCapacityMah: Int?): String? {
        val capText = when {
            chargeCounterMah != null && estimatedCapacityMah != null ->
                getString(R.string.battery_runtime_capacity_mah, chargeCounterMah, estimatedCapacityMah)
            estimatedCapacityMah != null ->
                getString(R.string.battery_runtime_capacity_est_mah, estimatedCapacityMah)
            else -> return null
        }
        return "${getString(R.string.battery_runtime_capacity_label)}: $capText"
    }

    companion object {
        private const val MAX_PERCENT = 100
        private const val MINUTES_PER_HOUR = 60
        private const val MINUTES_PER_DAY = 1440
        private const val METRIC_SEPARATOR = " | "
        private const val TAG = "BatteryRuntimeDialog"

        /** Shows the battery runtime dialog unless an instance with [TAG] is already visible. */
        fun show(fragmentManager: FragmentManager) {
            if (fragmentManager.isStateSaved || fragmentManager.findFragmentByTag(TAG) != null) {
                return
            }
            BatteryRuntimeDialogFragment().show(fragmentManager, TAG)
        }
    }
}
