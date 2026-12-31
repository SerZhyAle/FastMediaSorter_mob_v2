package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.sza.fastmediasorter.wear.R
import com.sza.ui.wear.StandardWearAlertDialog as KitStandardWearAlertDialog

/** Thin host adapter supplying localized OK/Cancel labels to `com.sza.ui:wear-kit-core`. */
@Suppress("LongParameterList")
@Composable
fun StandardWearAlertDialog(
    show: Boolean,
    title: String,
    onConfirm: () -> Unit,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    message: String? = null,
    confirmLabel: String = stringResource(R.string.ok),
    cancelLabel: String? = stringResource(R.string.cancel),
    isDestructive: Boolean = false,
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    KitStandardWearAlertDialog(
        show = show,
        title = title,
        confirmLabel = confirmLabel,
        onConfirm = onConfirm,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        message = message,
        cancelLabel = cancelLabel,
        isDestructive = isDestructive,
        content = content
    )
}
