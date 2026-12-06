package com.sza.fastmediasorter.wear.ui.battery

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.model.PhoneBatteryReport
import com.sza.fastmediasorter.wear.domain.usecase.WatchBatteryRuntimeSnapshot
import com.sza.fastmediasorter.wear.ui.common.WearActionButton
import com.sza.fastmediasorter.wear.ui.common.WearCellShape
import com.sza.fastmediasorter.wear.ui.common.WearListColumn
import com.sza.fastmediasorter.wear.ui.common.WearScreenScaffold
import com.sza.fastmediasorter.wear.ui.common.rememberWearListState
import java.util.concurrent.TimeUnit

private const val BATTERY_SCREEN_KEY = "battery_status"
private const val FULL_PERCENT = 100
private const val LOW_PERCENT_THRESHOLD = 10
private const val MID_PERCENT_THRESHOLD = 25
private const val MIN_FILL_FRACTION = 0.02f
private const val COLOR_CHARGING_HEX = 0xFF4CAF50L
private const val COLOR_MID_HEX = 0xFFFFC107L
private const val COLOR_LOW_HEX = 0xFFF44336L
private const val COLOR_TRACK_HEX = 0x33FFFFFFL

private val CARD_PADDING_HORIZONTAL = 12.dp
private val CARD_PADDING_VERTICAL = 10.dp
private val CARD_ROW_GAP = 4.dp
private val BAR_HEIGHT = 4.dp
private val BAR_CORNER = 2.dp
private val TITLE_HORIZONTAL_INSET = 12.dp
private val TITLE_BOTTOM_PADDING = 4.dp

/**
 * S5265: displays watch and paired phone battery percentages, charging state, drain rate, and
 * remaining time estimate. Opened from the watch-face Battery slot or System Info.
 */
@Composable
fun WearBatteryStatusScreen(
    viewModel: WearBatteryStatusViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberWearListState(positionKey = BATTERY_SCREEN_KEY)

    WearScreenScaffold(
        contentPadding = PaddingValues(0.dp),
        scrollState = listState,
        positionIndicator = { PositionIndicator(listState) }
    ) {
        WearListColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("wearBatteryStatusList"),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item {
                Text(
                    text = stringResource(R.string.wear_battery_status_title),
                    style = MaterialTheme.typography.title2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TITLE_HORIZONTAL_INSET)
                        .padding(bottom = TITLE_BOTTOM_PADDING),
                    textAlign = TextAlign.Center
                )
            }
            item {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    WearActionButton(
                        label = stringResource(R.string.wear_battery_refresh),
                        icon = Icons.Default.Refresh,
                        enabled = !uiState.refreshing,
                        onClick = viewModel::refresh,
                        modifier = Modifier.testTag("wearBatteryRefresh")
                    )
                }
            }
            item {
                WatchBatteryCard(snapshot = uiState.watch)
            }
            item {
                PhoneBatteryCard(report = uiState.phone)
            }
        }
    }
}

@Composable
private fun WatchBatteryCard(snapshot: WatchBatteryRuntimeSnapshot?) {
    val percent = snapshot?.percent
    val isCharging = snapshot?.isCharging == true
    val stateLabel = batteryStateLabel(percent, isCharging)
    val durationLine = resolveDurationLine(
        isCharging = isCharging,
        remainingMillis = snapshot?.remainingMillis,
        chargeTimeMillis = snapshot?.chargeTimeMillis
    )
    val drainLine = WearBatteryStatusFormatter.formatDrainPercentPerHour(snapshot?.drainPercentPerHour)?.let {
        stringResource(R.string.wear_battery_rate_fmt, it)
    }
    val currentLine = WearBatteryStatusFormatter.currentMilliamps(snapshot?.currentMicroamps)?.let {
        stringResource(R.string.wear_battery_current_fmt, it)
    }

    DeviceBatteryCard(
        title = stringResource(R.string.wear_battery_device_watch),
        percent = percent,
        isCharging = isCharging,
        stateLabel = stateLabel,
        lines = listOfNotNull(durationLine, drainLine, currentLine)
            .ifEmpty { listOf(stringResource(R.string.wear_battery_unavailable)) },
        tag = "wearBatteryWatchCard"
    )
}

@Composable
private fun PhoneBatteryCard(report: PhoneBatteryReport?) {
    if (report == null) {
        DeviceBatteryCard(
            title = stringResource(R.string.wear_battery_device_phone),
            percent = null,
            isCharging = false,
            stateLabel = null,
            lines = listOf(stringResource(R.string.wear_battery_phone_missing)),
            tag = "wearBatteryPhoneCard"
        )
        return
    }
    val nowMs = System.currentTimeMillis()
    val stale = WearBatteryStatusFormatter.isPhoneStale(report, nowMs)
    val stateLabel = batteryStateLabel(report.percent, report.isCharging)
    val durationLine = resolveDurationLine(
        isCharging = report.isCharging,
        remainingMillis = report.remainingMillis,
        chargeTimeMillis = report.chargeTimeMillis
    )
    val drainLine = WearBatteryStatusFormatter.formatDrainPercentPerHour(report.drainPercentPerHour)?.let {
        stringResource(R.string.wear_battery_rate_fmt, it)
    }
    val currentLine = WearBatteryStatusFormatter.currentMilliamps(report.currentMicroamps)?.let {
        stringResource(R.string.wear_battery_current_fmt, it)
    }
    val updatedLine = formatUpdatedLine(report.timestampMs, nowMs)
    val warningLine = if (stale) stringResource(R.string.wear_battery_phone_stale) else null
    val infoLines = listOfNotNull(warningLine, durationLine, drainLine, currentLine, updatedLine)

    DeviceBatteryCard(
        title = stringResource(R.string.wear_battery_device_phone),
        percent = report.percent,
        isCharging = report.isCharging,
        stateLabel = stateLabel,
        lines = infoLines,
        tag = "wearBatteryPhoneCard"
    )
}

@Composable
private fun DeviceBatteryCard(
    title: String,
    percent: Int?,
    isCharging: Boolean,
    stateLabel: String?,
    lines: List<String>,
    tag: String
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(WearCellShape)
            .background(MaterialTheme.colors.surface)
            .padding(horizontal = CARD_PADDING_HORIZONTAL, vertical = CARD_PADDING_VERTICAL)
            .testTag(tag),
        verticalArrangement = Arrangement.spacedBy(CARD_ROW_GAP)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.title3,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colors.onSurface
            )
            Text(
                text = percent?.let { "$it%" } ?: stringResource(R.string.wear_battery_slot_phone_unknown),
                style = MaterialTheme.typography.title3,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colors.onSurface
            )
        }
        if (percent != null) {
            BatteryFillBar(percent = percent, isCharging = isCharging)
        }
        if (stateLabel != null) {
            Text(
                text = stateLabel,
                style = MaterialTheme.typography.caption2,
                color = MaterialTheme.colors.primary
            )
        }
        for (line in lines) {
            Text(
                text = line,
                style = MaterialTheme.typography.caption2,
                color = MaterialTheme.colors.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun BatteryFillBar(percent: Int, isCharging: Boolean) {
    val fillFraction = (percent.coerceIn(0, FULL_PERCENT) / FULL_PERCENT.toFloat())
        .coerceAtLeast(MIN_FILL_FRACTION)
    val fillColor = when {
        isCharging -> Color(COLOR_CHARGING_HEX)
        percent <= LOW_PERCENT_THRESHOLD -> Color(COLOR_LOW_HEX)
        percent <= MID_PERCENT_THRESHOLD -> Color(COLOR_MID_HEX)
        else -> MaterialTheme.colors.primary
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(BAR_HEIGHT)
            .clip(RoundedCornerShape(BAR_CORNER))
            .background(Color(COLOR_TRACK_HEX))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fillFraction)
                .fillMaxHeight()
                .background(fillColor)
        )
    }
}

@Composable
private fun batteryStateLabel(percent: Int?, isCharging: Boolean): String? = when {
    percent == null -> null
    isCharging && percent >= FULL_PERCENT -> stringResource(R.string.wear_battery_state_full)
    isCharging -> stringResource(R.string.wear_battery_state_charging)
    else -> stringResource(R.string.wear_battery_state_discharging)
}

@Composable
private fun resolveDurationLine(
    isCharging: Boolean,
    remainingMillis: Long?,
    chargeTimeMillis: Long?
): String? {
    val resources = LocalContext.current.resources
    val hm: (Long, Long) -> String = { h, m -> resources.getString(R.string.wear_battery_duration_hm, h, m) }
    val minOnly: (Long) -> String = { m -> resources.getString(R.string.wear_battery_duration_m, m) }
    val lt1m = resources.getString(R.string.wear_battery_duration_lt1m)
    return if (isCharging) {
        WearBatteryStatusFormatter.formatDuration(chargeTimeMillis, hm, minOnly, lt1m)?.let {
            stringResource(R.string.wear_battery_charge_time_fmt, it)
        }
    } else {
        WearBatteryStatusFormatter.formatDuration(remainingMillis, hm, minOnly, lt1m)?.let {
            stringResource(R.string.wear_battery_remaining_fmt, it)
        }
    }
}

@Composable
private fun formatUpdatedLine(timestampMs: Long, nowMs: Long): String {
    val resources = LocalContext.current.resources
    val ageMinutes = TimeUnit.MILLISECONDS.toMinutes((nowMs - timestampMs).coerceAtLeast(0L))
    val ageText = if (ageMinutes < 1L) {
        resources.getString(R.string.wear_battery_just_now)
    } else {
        val hours = TimeUnit.MINUTES.toHours(ageMinutes)
        val mins = ageMinutes - TimeUnit.HOURS.toMinutes(hours)
        if (hours > 0L) {
            resources.getString(R.string.wear_battery_duration_hm, hours, mins)
        } else {
            resources.getString(R.string.wear_battery_duration_m, ageMinutes)
        }
    }
    return stringResource(R.string.wear_battery_updated_fmt, ageText)
}
