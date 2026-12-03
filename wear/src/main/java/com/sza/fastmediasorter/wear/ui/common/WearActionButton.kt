package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text

private val ACTION_MIN_TARGET = 48.dp
private val ACTION_HORIZONTAL_PADDING = 8.dp
private val ACTION_VERTICAL_PADDING = 6.dp
private val ACTION_ICON_SIZE = 16.dp
private val ACTION_ICON_GAP = 6.dp
private const val DISABLED_ALPHA = 0.38f

/**
 * A command on a watch report: as wide as its content, at least 48 dp on both axes, with a caption that wraps
 * instead of being clipped, so a long translation or enlarged text grows the button rather than cutting its name.
 *
 * It replaces `CompactChip`, which fixes its height for one line of text and was stretched to the full width.
 * The colours are the surface and on-surface roles the secondary chip used, so the screen keeps one palette.
 */
@Composable
fun WearActionButton(
    label: String,
    icon: ImageVector?,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clip(WearCellShape)
            .background(MaterialTheme.colors.surface)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .sizeIn(minWidth = ACTION_MIN_TARGET, minHeight = ACTION_MIN_TARGET)
            .padding(horizontal = ACTION_HORIZONTAL_PADDING, vertical = ACTION_VERTICAL_PADDING),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(ACTION_ICON_SIZE),
                tint = MaterialTheme.colors.onSurface
            )
            Spacer(Modifier.width(ACTION_ICON_GAP))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.button,
            color = MaterialTheme.colors.onSurface,
            textAlign = TextAlign.Start,
            modifier = Modifier.weight(1f, fill = false)
        )
    }
}
