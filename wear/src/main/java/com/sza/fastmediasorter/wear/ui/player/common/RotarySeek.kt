package com.sza.fastmediasorter.wear.ui.player.common

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import com.sza.ui.wear.rememberRotaryFocus as kitRememberRotaryFocus
import com.sza.ui.wear.rotaryAction as kitRotaryAction
import com.sza.ui.wear.rotaryActionScroll as kitRotaryActionScroll
import com.sza.ui.wear.rotaryActionSteps as kitRotaryActionSteps
import com.sza.ui.wear.rotaryActionSwallow as kitRotaryActionSwallow

fun Modifier.rotaryAction(
    focusRequester: FocusRequester,
    onScroll: (Float) -> Unit
): Modifier = kitRotaryAction(focusRequester = focusRequester, onScroll = onScroll)

@Composable
fun rememberRotaryFocus(): FocusRequester = kitRememberRotaryFocus()

@Composable
fun Modifier.rotaryActionSteps(
    hapticFeedbackEnabled: Boolean = true,
    onStep: (Int) -> Unit
): Modifier = kitRotaryActionSteps(
    hapticFeedbackEnabled = hapticFeedbackEnabled,
    onStep = onStep
)

@Composable
fun Modifier.rotaryActionSwallow(focusRequester: FocusRequester = rememberRotaryFocus()): Modifier =
    kitRotaryActionSwallow(focusRequester = focusRequester)

@Composable
fun Modifier.rotaryActionScroll(listState: ScalingLazyListState): Modifier =
    kitRotaryActionScroll(listState = listState)

@Composable
fun Modifier.rotaryActionScroll(scrollState: ScrollState): Modifier =
    kitRotaryActionScroll(scrollState = scrollState)

/** Thin alias delegating step accumulation to `com.sza.ui:wear-kit-core`. */
typealias RotaryStepAccumulator = com.sza.ui.wear.RotaryStepAccumulator
