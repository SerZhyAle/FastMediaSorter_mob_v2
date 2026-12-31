package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import com.sza.ui.wear.WearCaptionText as KitWearCaptionText

/** Thin alias delegating caption sizing rules to `com.sza.ui:wear-kit-core`. */
typealias WearCaptionScale = com.sza.ui.wear.WearCaptionScale

@Composable
fun WearCaptionText(
    text: String,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    textAlign: TextAlign? = null,
    color: Color = Color.Unspecified,
    outlineColor: Color = Color.Unspecified,
    keepTornLines: Boolean = false
) {
    KitWearCaptionText(
        text = text,
        modifier = modifier,
        maxLines = maxLines,
        textAlign = textAlign,
        color = color,
        outlineColor = outlineColor,
        keepTornLines = keepTornLines
    )
}
