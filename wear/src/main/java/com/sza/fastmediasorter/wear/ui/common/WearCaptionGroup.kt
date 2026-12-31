package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.runtime.Composable
import com.sza.ui.wear.rememberWearCaptionGroup as kitRememberWearCaptionGroup
import com.sza.ui.wear.rememberWidestCaptionWordDp as kitRememberWidestCaptionWordDp

/** Thin alias so host and `com.sza.ui:wear-kit-core` share one caption group type and CompositionLocal. */
typealias WearCaptionGroup = com.sza.ui.wear.WearCaptionGroup

val LocalWearCaptionGroup = com.sza.ui.wear.LocalWearCaptionGroup

@Composable
fun rememberWearCaptionGroup(labels: List<String>): WearCaptionGroup =
    kitRememberWearCaptionGroup(labels = labels)

@Composable
fun rememberWidestCaptionWordDp(labels: List<String>): Int =
    kitRememberWidestCaptionWordDp(labels = labels)
