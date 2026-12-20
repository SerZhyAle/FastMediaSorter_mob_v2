package com.sza.fastmediasorter.wear.ui.apps.tourist

import android.Manifest
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.MultiplePermissionsState
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.tourist.TouristMetricType
import com.sza.fastmediasorter.wear.domain.tourist.WearSaveSpotResult
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristState
import com.sza.fastmediasorter.wear.domain.tourist.isOffered
import com.sza.fastmediasorter.wear.ui.common.LocalWearDateTimeFormatter
import com.sza.fastmediasorter.wear.ui.common.LocalWearUnitSystem
import com.sza.fastmediasorter.wear.ui.common.WearListColumn
import com.sza.fastmediasorter.wear.ui.common.WearScreenScaffold
import com.sza.fastmediasorter.wear.ui.common.rememberWearListState
import com.sza.fastmediasorter.wear.ui.navigation.WearRoutes
import kotlinx.coroutines.launch

private val TILE_SPACING = 4.dp

/**
 * S3007 / S3015: Tourist telemetry and athlete navigation dashboard for Wear OS.
 */
@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun TouristScreen(
    onLaunchSos: () -> Unit,
    onLaunchStopwatch: () -> Unit,
    onLaunchCounter: () -> Unit,
    onOpenSpots: () -> Unit,
    viewModel: TouristViewModel = hiltViewModel(),
    listState: ScalingLazyListState = rememberWearListState(positionKey = WearRoutes.TOURIST),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val telemetry = state.telemetry
    val saveSpot = rememberSaveSpotAction(viewModel)
    var showResetDialog by remember { mutableStateOf(false) }
    var showRecentHikesDialog by remember { mutableStateOf(false) }

    TouristResetEventEffects(
        viewModel = viewModel,
        onShowResetConfirm = { showResetDialog = true },
    )

    val permissionsState = rememberTouristLocationPermissions(viewModel)

    // A watch without the sensor drops the metric entirely rather than showing a dash or a zero.
    val secondaryMetrics = remember(
        state.visibleMetrics,
        telemetry.focusedMetric,
        telemetry.hasBodyTemperatureSensor,
        telemetry.hasPressureSensor,
        telemetry.hasStepSensor,
        telemetry.hasLevelSensor,
        telemetry.hasLightSensor,
        telemetry.hasMagneticSensor,
        telemetry.weather,
    ) {
        state.visibleMetrics.filter { it != telemetry.focusedMetric && it.isOffered(telemetry) }
    }

    val promoteMetric = rememberPromoteMetricAction(viewModel = viewModel, listState = listState)

    Box(modifier = Modifier.fillMaxSize()) {
        if (state.isAthleteMode) {
            TouristAthleteCard(
                state = telemetry,
                isMetric = state.isMetricSystem,
                isScreenLocked = state.isScreenLocked,
                onSelectMetric = { viewModel.selectMetric(it) },
                onLockScreen = { viewModel.setScreenLocked(true) },
            )
        } else {
            TouristDashboardContent(
                telemetry = telemetry,
                isMetricSystem = state.isMetricSystem,
                isScreenLocked = state.isScreenLocked,
                secondaryMetrics = secondaryMetrics,
                listState = listState,
                onRequestLocationPermission = { permissionsState.launchMultiplePermissionRequest() },
                onSelectMetric = promoteMetric,
                onResetTrip = { viewModel.requestResetTrip() },
                onResetSteps = { viewModel.resetSteps() },
                onOpenRecentHikes = { showRecentHikesDialog = true },
                onToggleAthleteMode = { viewModel.toggleAthleteMode() },
                onLockScreen = { viewModel.setScreenLocked(true) },
                onLaunchSos = onLaunchSos,
                onLaunchStopwatch = onLaunchStopwatch,
                onLaunchCounter = onLaunchCounter,
                onSaveSpot = saveSpot,
                onOpenSpots = onOpenSpots,
                counterValue = state.counterValue,
            )
        }

        if (state.isScreenLocked) {
            TouristLockOverlay(
                onUnlock = { viewModel.setScreenLocked(false) },
            )
        }
        TouristHikeDialogs(
            state = state,
            showResetDialog = showResetDialog,
            showRecentHikesDialog = showRecentHikesDialog,
            onDismissReset = { showResetDialog = false },
            onDismissRecent = { showRecentHikesDialog = false },
            onSaveAndReset = { title -> viewModel.saveAndResetTrip(title) },
            onResetWithoutSaving = { viewModel.resetTrip() },
        )
    }
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
private fun rememberTouristLocationPermissions(viewModel: TouristViewModel): MultiplePermissionsState {
    val permissionsState = rememberMultiplePermissionsState(
        permissions = listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ),
        onPermissionsResult = {
            viewModel.refreshPermissionState()
        },
    )
    val hasAnyLocationGrant = permissionsState.revokedPermissions.size < permissionsState.permissions.size
    LaunchedEffect(Unit) {
        if (!hasAnyLocationGrant) {
            permissionsState.launchMultiplePermissionRequest()
        }
    }
    LaunchedEffect(permissionsState.permissions.map { it.status }) {
        viewModel.refreshPermissionState()
    }
    return permissionsState
}

@Composable
private fun rememberPromoteMetricAction(
    viewModel: TouristViewModel,
    listState: ScalingLazyListState,
): (TouristMetricType) -> Unit {
    val coroutineScope = rememberCoroutineScope()
    return { metricType ->
        viewModel.selectMetric(metricType)
        // Without the jump the list stays where it was and nothing shows that the main panel changed.
        // The snap after the animation is not a duplicate: promoting a metric moves a tile out of the
        // wrapping cloud and re-measures every row under it, so the animation that started against the
        // old layout ends short of the title (measured on Galaxy Watch 7, 2026-09-17 - the title and the
        // permission button stayed above the viewport). The snap re-reads the settled layout.
        coroutineScope.launch {
            listState.animateScrollToItem(0)
            listState.scrollToItem(0)
        }
    }
}

@Composable
private fun TouristResetEventEffects(
    viewModel: TouristViewModel,
    onShowResetConfirm: () -> Unit,
) {
    val context = LocalContext.current
    LaunchedEffect(viewModel) {
        viewModel.tripResetEvents.collect { event ->
            when (event) {
                WearTripResetEvent.Empty -> Toast.makeText(
                    context,
                    R.string.wear_tourist_hike_trip_empty,
                    Toast.LENGTH_SHORT,
                ).show()
                WearTripResetEvent.ConfirmReset -> onShowResetConfirm()
                WearTripResetEvent.Saved -> Toast.makeText(
                    context,
                    R.string.wear_tourist_hike_saved,
                    Toast.LENGTH_SHORT,
                ).show()
                WearTripResetEvent.SaveFailed -> Toast.makeText(
                    context,
                    R.string.wear_tourist_hike_save_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun TouristHikeDialogs(
    state: TouristUiState,
    showResetDialog: Boolean,
    showRecentHikesDialog: Boolean,
    onDismissReset: () -> Unit,
    onDismissRecent: () -> Unit,
    onSaveAndReset: (String) -> Unit,
    onResetWithoutSaving: () -> Unit,
) {
    if (state.isScreenLocked) return
    val resources = LocalResources.current
    val dateFormatter = LocalWearDateTimeFormatter.current
    val unitSystem = LocalWearUnitSystem.current
    if (showResetDialog) {
        TouristTripResetDialog(
            onSaveAndReset = {
                onDismissReset()
                val date = dateFormatter.formatDate(System.currentTimeMillis(), unitSystem)
                onSaveAndReset(resources.getString(R.string.wear_tourist_hike_default_title, date))
            },
            onResetWithoutSaving = {
                onDismissReset()
                onResetWithoutSaving()
            },
            onDismiss = onDismissReset,
        )
    }
    if (showRecentHikesDialog) {
        TouristRecentHikesDialog(
            hikes = state.recentHikes,
            isMetric = state.isMetricSystem,
            onDismiss = onDismissRecent,
        )
    }
}

@Suppress("LongParameterList")
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TouristDashboardContent(
    telemetry: WearTouristState,
    isMetricSystem: Boolean,
    isScreenLocked: Boolean,
    secondaryMetrics: List<TouristMetricType>,
    listState: ScalingLazyListState,
    onRequestLocationPermission: () -> Unit,
    onSelectMetric: (TouristMetricType) -> Unit,
    onResetTrip: () -> Unit,
    onResetSteps: () -> Unit,
    onOpenRecentHikes: () -> Unit,
    onToggleAthleteMode: () -> Unit,
    onLockScreen: () -> Unit,
    onLaunchSos: () -> Unit,
    onLaunchStopwatch: () -> Unit,
    onLaunchCounter: () -> Unit,
    onSaveSpot: () -> Unit,
    onOpenSpots: () -> Unit,
    counterValue: Long,
) {
    WearScreenScaffold(
        contentPadding = PaddingValues(0.dp),
        scrollState = listState,
        positionIndicator = { PositionIndicator(listState) },
    ) {
        WearListColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(TILE_SPACING),
        ) {
            item {
                Text(
                    text = stringResource(R.string.wear_tourist_app),
                    style = MaterialTheme.typography.title2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    textAlign = TextAlign.Center,
                )
            }

            if (!telemetry.hasLocationPermission) {
                item {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CompactChip(
                            onClick = onRequestLocationPermission,
                            label = { Text(stringResource(R.string.wear_tourist_permission_grant)) },
                            colors = ChipDefaults.primaryChipColors(),
                        )
                    }
                }
            }

            item {
                TouristHeroCard(
                    state = telemetry,
                    isMetric = isMetricSystem,
                    isScreenLocked = isScreenLocked,
                    onLockScreen = onLockScreen,
                    onOpenSpots = onOpenSpots,
                    modifier = Modifier.padding(horizontal = TILE_SPACING),
                )
            }

            item {
                if (isScreenLocked) {
                    TouristUnlockHint(modifier = Modifier.padding(vertical = TILE_SPACING))
                } else {
                    TouristActionsRow(
                        onResetTrip = onResetTrip,
                        onResetSteps = onResetSteps,
                        onOpenRecentHikes = onOpenRecentHikes,
                        onToggleAthleteMode = onToggleAthleteMode,
                        onLaunchSos = {
                            onLaunchSos()
                        },
                        onSaveSpot = onSaveSpot,
                        modifier = Modifier.padding(vertical = TILE_SPACING),
                    )
                }
            }

            item {
                TouristTileCloud(
                    telemetry = telemetry,
                    isMetricSystem = isMetricSystem,
                    secondaryMetrics = secondaryMetrics,
                    onSelectMetric = onSelectMetric,
                    onLaunchStopwatch = onLaunchStopwatch,
                    onLaunchCounter = onLaunchCounter,
                    counterValue = counterValue,
                )
            }
        }
    }
}

/**
 * FMSAND-5665: shows each save outcome as a short toast and returns the Save spot action. The watch asks
 * for no typing, so a spot is named after the time it was saved.
 */
@Composable
private fun rememberSaveSpotAction(viewModel: TouristViewModel): () -> Unit {
    val context = LocalContext.current
    val resources = LocalResources.current
    val timeFormatter = LocalWearDateTimeFormatter.current
    val unitSystem = LocalWearUnitSystem.current
    LaunchedEffect(viewModel) {
        viewModel.spotEvents.collect { result ->
            Toast.makeText(context, spotResultTextRes(result), Toast.LENGTH_SHORT).show()
        }
    }
    return {
        val time = timeFormatter.formatTime(System.currentTimeMillis(), unitSystem)
        viewModel.saveSpot(resources.getString(R.string.wear_tourist_spot_label_time, time))
    }
}

private fun spotResultTextRes(result: WearSaveSpotResult): Int = when (result) {
    is WearSaveSpotResult.Saved -> R.string.wear_tourist_spot_saved
    WearSaveSpotResult.NoFix -> R.string.wear_tourist_spot_no_fix
    WearSaveSpotResult.ApproximateOnly -> R.string.wear_tourist_spot_approximate
    WearSaveSpotResult.Full -> R.string.wear_tourist_spot_full
}

/** S4186: the wrapping cloud of secondary metric tiles, closed by the program-launch tiles. */
@Suppress("LongParameterList")
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TouristTileCloud(
    telemetry: WearTouristState,
    isMetricSystem: Boolean,
    secondaryMetrics: List<TouristMetricType>,
    onSelectMetric: (TouristMetricType) -> Unit,
    onLaunchStopwatch: () -> Unit,
    onLaunchCounter: () -> Unit,
    counterValue: Long,
) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TILE_SPACING),
        horizontalArrangement = Arrangement.spacedBy(TILE_SPACING, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(TILE_SPACING),
    ) {
        secondaryMetrics.forEach { metricType ->
            TouristSecondaryCard(
                metricType = metricType,
                state = telemetry,
                isMetric = isMetricSystem,
                onClick = { onSelectMetric(metricType) },
            )
        }
        TouristLaunchCard(
            label = stringResource(R.string.wear_app_stopwatch),
            iconRes = R.drawable.ic_stopwatch,
            onClick = onLaunchStopwatch,
        )
        TouristLaunchCard(
            label = stringResource(R.string.wear_tourist_counter),
            iconRes = R.drawable.ic_tourist_counter,
            onClick = onLaunchCounter,
            value = counterValue.toString(),
        )
    }
}
