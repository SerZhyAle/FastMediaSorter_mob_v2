package com.sza.fastmediasorter.ui.settings.helpers

import android.app.Dialog
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.viewModels
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.util.AnimationIntent
import com.sza.fastmediasorter.ui.common.compose.FastMediaSorterComposeTheme
import com.sza.fastmediasorter.ui.common.compose.rememberAnimationAllowed
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.settings.WearSyncUiState
import com.sza.fastmediasorter.ui.settings.WearSyncViewModel
import com.sza.fastmediasorter.ui.wearresources.WearResourceSelectionActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import javax.inject.Inject

@AndroidEntryPoint
class BeamAnimationDialog : DialogFragment() {

    @Inject
    lateinit var mediaCapabilities: MediaCapabilities

    private val viewModel: WearSyncViewModel by viewModels(
        { requireParentFragment() },
        factoryProducer = { defaultViewModelProviderFactory }
    )

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val beamDialog = Dialog(requireContext())
        // A Compose card has no XML slot for the help button, so the card draws it and takes this opener.
        val openHelp = DialogHelpEntryManager.debouncedOpener(beamDialog, HELP_SURFACE_ID)
            .takeIf { HelpOpenManager.hasHelp(requireContext(), HELP_SURFACE_ID) }
        val composeView = ComposeView(requireContext()).apply {
            setContent {
                FastMediaSorterComposeTheme {
                    BeamDialogContent(
                        viewModel = viewModel,
                        onHelp = openHelp,
                        onDismiss = { dismissAllowingStateLoss() },
                        onSelectResources = resourceSelectionOpener()
                    )
                }
            }
        }
        return beamDialog.apply {
            setContentView(composeView)
            window?.setBackgroundDrawableResource(android.R.color.transparent)
            setCanceledOnTouchOutside(false)
        }
    }

    /** Null where the build withholds resource selection, so the dialog never offers a dead button. */
    private fun resourceSelectionOpener(): (() -> Unit)? {
        if (!mediaCapabilities.supportsWearCompanion) return null
        return { WearResourceSelectionActivity.start(requireContext()) }
    }

    // The plain Dialog has no keyboard delegate; attach wires F1 here and finds no XML slot for a button.
    override fun onStart() {
        super.onStart()
        dialog?.let { DialogHelpEntryManager.attach(it, HELP_SURFACE_ID) }
    }

    override fun onResume() {
        super.onResume()
        dialog?.window?.setLayout(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }
}

private val DIALOG_WINDOW_MARGIN = 24.dp
private val DIALOG_CORNER_RADIUS = 24.dp
private val DIALOG_CONTENT_PADDING = 24.dp
private val DIALOG_SHADOW_ELEVATION = 6.dp
private const val HELP_SURFACE_ID = "BeamAnimationDialog"

@Composable
private fun BeamDialogContent(
    viewModel: WearSyncViewModel,
    onHelp: (() -> Unit)?,
    onDismiss: () -> Unit,
    onSelectResources: (() -> Unit)?
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(state) {
        if (state is WearSyncUiState.Success) {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                context.getSystemService<VibratorManager>()?.defaultVibrator
            } else {
                context.getSystemService<Vibrator>()
            }
            // VibrationEffect.createOneShot is API 26+; fall back to deprecated overload on older devices (legacy@23).
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(120L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(120L)
            }
            delay(2000)
            onDismiss()
        }
    }

    // The dialog window is transparent so this card can round its own corners, which leaves the
    // content responsible for painting the card. Without a Surface the text drew straight onto the
    // settings screen behind it and kept the default content colour, unreadable in dark mode.
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = DIALOG_WINDOW_MARGIN),
        shape = RoundedCornerShape(DIALOG_CORNER_RADIUS),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = DIALOG_SHADOW_ELEVATION
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(DIALOG_CONTENT_PADDING),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (onHelp != null) BeamHelpRow(onHelp)
            BeamDialogBody(
                state = state,
                viewModel = viewModel,
                onDismiss = onDismiss,
                onSelectResources = onSelectResources
            )
        }
    }
}

// The card has no title, so its first line holds only the help "?" at the end (CONTEXT-HELP 0.2 item E).
@Composable
private fun BeamHelpRow(onHelp: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        IconButton(onClick = onHelp, modifier = Modifier.testTag("beam_help_button")) {
            Icon(
                painter = painterResource(R.drawable.ic_help_outline),
                contentDescription = stringResource(R.string.help_with_key)
            )
        }
    }
}

@Composable
private fun BeamDialogBody(
    state: WearSyncUiState,
    viewModel: WearSyncViewModel,
    onDismiss: () -> Unit,
    onSelectResources: (() -> Unit)?
) {
    when (state) {
        WearSyncUiState.Idle -> {
            Text(stringResource(R.string.wear_sync_ready), style = MaterialTheme.typography.titleMedium)
        }
        WearSyncUiState.Sending -> {
            PulsingBeamAnimation()
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.wear_sync_sending), style = MaterialTheme.typography.bodyMedium)
        }
        is WearSyncUiState.Success -> {
            Text("✓", style = MaterialTheme.typography.displayMedium, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
            // S2882: a batch that only removed sources is not "Sent N" - it is reported in its own words.
            // When both halves moved, both lines show, so the user sees the full exchange.
            if (state.sent > 0) {
                Text(
                    stringResource(R.string.wear_sync_success, state.sent),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
            }
            if (state.removed > 0) {
                if (state.sent > 0) Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.wear_sync_removed, state.removed),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
            }
        }
        is WearSyncUiState.Error -> {
            Text("✗", style = MaterialTheme.typography.displayMedium, color = MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(8.dp))
            Text(state.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { viewModel.startPush() },
                modifier = Modifier.testTag("beam_retry_button")
            ) {
                Text(stringResource(R.string.retry))
            }
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = {
                    viewModel.reset()
                    onDismiss()
                },
                modifier = Modifier.testTag("beam_cancel_button")
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
        WearSyncUiState.NothingSelected -> NothingSelectedBody(viewModel, onDismiss, onSelectResources)
        WearSyncUiState.SettingsPushed -> {
            // Settings push completed - dialog auto-dismisses via LaunchedEffect above
            Text("✓", style = MaterialTheme.typography.displayMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun NothingSelectedBody(
    viewModel: WearSyncViewModel,
    onDismiss: () -> Unit,
    onSelectResources: (() -> Unit)?
) {
    val close = {
        viewModel.reset()
        onDismiss()
    }
    Text(
        stringResource(R.string.wear_sync_nothing_selected),
        style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center
    )
    Spacer(Modifier.height(12.dp))
    if (onSelectResources != null) {
        Button(
            onClick = {
                onSelectResources()
                close()
            },
            modifier = Modifier.testTag("beam_select_resources_button")
        ) {
            Text(stringResource(R.string.wear_resource_selection_title))
        }
        Spacer(Modifier.height(8.dp))
    }
    TextButton(onClick = close, modifier = Modifier.testTag("beam_close_button")) {
        Text(stringResource(R.string.close))
    }
}

@Composable
private fun PulsingBeamAnimation() {
    // The rings are ornament: the progress spinner drawn over them already says "still sending", so
    // stopping them tells the user nothing false. Held at phase zero the same three rings read as an
    // intentional static graphic rather than as a dialog that died.
    val mayPulse = rememberAnimationAllowed(AnimationIntent.DECORATIVE)
    val pulse = if (mayPulse) beamPulsePhase() else 0f
    val color = MaterialTheme.colorScheme.primary
    Box(modifier = Modifier.height(120.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width / 2
            val cy = size.height / 2
            for (i in 0..2) {
                val phase = (pulse + i / 3f) % 1f
                drawCircle(
                    color = color.copy(alpha = (1f - phase) * 0.5f),
                    radius = 20.dp.toPx() + phase * 50.dp.toPx(),
                    center = androidx.compose.ui.geometry.Offset(cx, cy),
                    style = Stroke(width = 2.dp.toPx())
                )
            }
        }
        CircularProgressIndicator(modifier = Modifier.padding(8.dp))
    }
}

/**
 * Split out so the animator itself leaves composition when the policy stops it. Reading the phase and
 * discarding it would keep the infinite transition running and burn the frames the policy exists to
 * save.
 */
@Composable
private fun beamPulsePhase(): Float {
    val infiniteTransition = rememberInfiniteTransition(label = "beam")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Restart),
        label = "pulse"
    )
    return pulse
}
