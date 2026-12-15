package com.sza.fastmediasorter.wear.ui.apps.ticket

import android.Manifest
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.LocalContentColor
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.ui.common.KeepScreenOnEffect
import com.sza.fastmediasorter.wear.ui.common.StandardWearChip
import com.sza.fastmediasorter.wear.ui.common.WEAR_LIST_NO_ANCHOR
import com.sza.fastmediasorter.wear.ui.common.WearListColumn
import com.sza.fastmediasorter.wear.ui.common.WearScreenScaffold
import com.sza.fastmediasorter.wear.ui.common.rememberWearListState
import com.sza.fastmediasorter.wear.ui.theme.WearAppTheme
import com.sza.fastmediasorter.wear.ui.voicenote.formatVoiceNoteDuration

private val SECTION_GAP = 6.dp
private val STATUS_ICON_SIZE = 28.dp
private val ACTION_ICON_SIZE = 24.dp
private val LABEL_TOP_PADDING = 4.dp
private val TEXT_HORIZONTAL_PADDING = 8.dp

/**
 * FMSAND-5642: debug-only watch ticket composer. Records a voice note, attaches the watch log
 * snapshot automatically, and sends the bundle to the paired phone with no project picker.
 */
@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun WearTicketScreen(
    viewModel: WearTicketViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberWearListState(initialCenterItemIndex = WEAR_LIST_NO_ANCHOR)
    val micPermission = rememberPermissionState(Manifest.permission.RECORD_AUDIO)
    val microphoneGranted = micPermission.status.isGranted

    KeepScreenOnEffect(enabled = uiState.recording)

    WearScreenScaffold(
        contentPadding = PaddingValues(0.dp),
        scrollState = listState,
        positionIndicator = { PositionIndicator(listState) }
    ) {
        val message = feedbackMessage(uiState)
        WearListColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(SECTION_GAP),
            centered = true
        ) {
            item {
                Text(
                    text = stringResource(R.string.wear_ticket_title),
                    style = MaterialTheme.typography.title2,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item { TicketStatusBlock(uiState = uiState) }
            if (!microphoneGranted) {
                item { HintText(text = stringResource(R.string.wear_voice_note_permission_required)) }
            } else if (!uiState.recording && !uiState.sending) {
                item {
                    val hint = if (uiState.hasRecording) {
                        stringResource(R.string.wear_ticket_log_attached)
                    } else {
                        stringResource(R.string.wear_ticket_idle_hint)
                    }
                    HintText(text = hint)
                }
            }
            if (message != null) {
                item { HintText(text = message) }
            }
            item {
                TicketActions(
                    uiState = uiState,
                    microphoneGranted = microphoneGranted,
                    onGrant = micPermission::launchPermissionRequest,
                    onStart = viewModel::startRecording,
                    onStop = viewModel::stopRecording,
                    onSend = viewModel::sendTicket
                )
            }
        }
    }
}

@Composable
private fun TicketStatusBlock(uiState: WearTicketUiState) {
    val icon = when {
        uiState.sending -> Icons.Default.HourglassEmpty
        uiState.recording -> Icons.Default.FiberManualRecord
        uiState.hasRecording -> Icons.Default.CheckCircleOutline
        else -> Icons.Default.Mic
    }
    val tint = if (uiState.recording) WearAppTheme.colors.recording else LocalContentColor.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(STATUS_ICON_SIZE)
        )
        val statusText = when {
            uiState.sending -> stringResource(R.string.wear_ticket_sending)
            uiState.recording -> stringResource(R.string.wear_ticket_recording)
            uiState.hasRecording -> stringResource(
                R.string.wear_ticket_ready,
                formatVoiceNoteDuration(uiState.recordedDurationMillis ?: 0L)
            )
            else -> null
        }
        if (statusText != null) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.title3,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = LABEL_TOP_PADDING)
            )
        }
        if (uiState.recording) {
            Text(
                text = formatVoiceNoteDuration(uiState.elapsedMillis),
                style = MaterialTheme.typography.title2,
                color = WearAppTheme.colors.recording,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun TicketActions(
    uiState: WearTicketUiState,
    microphoneGranted: Boolean,
    onGrant: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSend: () -> Unit
) {
    Column(
        modifier = Modifier.width(IntrinsicSize.Min),
        verticalArrangement = Arrangement.spacedBy(SECTION_GAP),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        when {
            !microphoneGranted -> {
                StandardWearChip(
                    label = stringResource(R.string.wear_voice_note_permission_grant),
                    onClick = onGrant,
                    icon = { ActionIcon(Icons.Default.Mic) }
                )
            }
            uiState.recording -> {
                StandardWearChip(
                    label = stringResource(R.string.wear_ticket_action_stop),
                    onClick = onStop,
                    icon = { ActionIcon(Icons.Default.Stop) }
                )
            }
            uiState.hasRecording -> {
                StandardWearChip(
                    label = stringResource(R.string.wear_ticket_action_send),
                    onClick = onSend,
                    enabled = !uiState.sending,
                    icon = { ActionIcon(Icons.AutoMirrored.Filled.Send) }
                )
                StandardWearChip(
                    label = stringResource(R.string.wear_ticket_action_rerecord),
                    onClick = onStart,
                    enabled = !uiState.sending,
                    primary = false,
                    icon = { ActionIcon(Icons.Default.Refresh) }
                )
            }
            else -> {
                StandardWearChip(
                    label = stringResource(R.string.wear_ticket_action_record),
                    onClick = onStart,
                    enabled = !uiState.sending,
                    icon = { ActionIcon(Icons.Default.Mic) }
                )
            }
        }
    }
}

@Composable
private fun feedbackMessage(uiState: WearTicketUiState): String? {
    val errorRes = uiState.errorRes
    val outcomeRes = uiState.outcomeRes
    val arg = uiState.outcomeArg
    return when {
        errorRes != null -> stringResource(errorRes)
        outcomeRes == null -> null
        arg == null -> stringResource(outcomeRes)
        else -> stringResource(outcomeRes, arg)
    }
}

@Composable
private fun HintText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.caption2,
        color = MaterialTheme.colors.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TEXT_HORIZONTAL_PADDING)
    )
}

@Composable
private fun ActionIcon(imageVector: ImageVector) {
    Icon(
        imageVector = imageVector,
        contentDescription = null,
        modifier = Modifier.size(ACTION_ICON_SIZE)
    )
}
