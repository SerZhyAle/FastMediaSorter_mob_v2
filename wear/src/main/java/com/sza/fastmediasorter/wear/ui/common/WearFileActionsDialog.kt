package com.sza.fastmediasorter.wear.ui.common

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.dialog.Dialog
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.model.WearFileOperationKind
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.displayName

/**
 * The one long-press menu every file surface opens.
 *
 * It renders the set it is handed and asks nothing itself, so the capability policy stays the single
 * answer to "what may this file be asked to do" - a menu that offers an operation the source will
 * refuse is the trust failure that policy exists to prevent (strategic ADR-4).
 */
@Composable
fun WearFileActionsDialog(
    file: WearMediaFile,
    allowed: Set<WearFileOperationKind>,
    onPick: (WearFileOperationKind) -> Unit,
    onDismiss: () -> Unit,
    onUnmark: (() -> Unit)? = null
) {
    if (allowed.isEmpty() && onUnmark == null) {
        // Reporting the dismissal rather than opening an empty dialog lets the caller, which already
        // holds the same set, put a message where the menu would have been.
        LaunchedEffect(file.id) { onDismiss() }
        return
    }

    Dialog(
        showDialog = true,
        onDismissRequest = onDismiss
    ) {
        val menuScrollState = rememberScrollState()
        val actions = buildList {
            ACTION_ORDER.filter { it in allowed }.forEach { kind ->
                val label = stringResource(labelOf(kind))
                val iconRes = iconOf(kind)
                add(
                    WearAction(
                        label = label,
                        icon = {
                            Icon(
                                painter = painterResource(iconRes),
                                contentDescription = null
                            )
                        },
                        destructive = kind == WearFileOperationKind.DELETE,
                        onClick = { onPick(kind) }
                    )
                )
            }
            if (onUnmark != null) {
                val label = stringResource(R.string.wear_favourites_unmark)
                add(
                    WearAction(
                        label = label,
                        onClick = onUnmark
                    )
                )
            }
        }

        // S2754: a dialog has no Scaffold to hand the indicator to, so it draws its own over the menu.
        Box(modifier = Modifier.fillMaxSize()) {
            WearActionColumn(
                actions = actions,
                scrollState = menuScrollState,
                header = {
                    val title = stringResource(R.string.wear_file_actions_for, file.displayName)
                    Text(
                        text = file.displayName,
                        style = MaterialTheme.typography.title3,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { contentDescription = title }
                    )
                }
            )
            PositionIndicator(menuScrollState)
        }
    }
}

@StringRes
private fun labelOf(kind: WearFileOperationKind): Int = when (kind) {
    WearFileOperationKind.SEND_TO_PHONE -> R.string.wear_file_op_send_to_phone
    WearFileOperationKind.MOVE_TO_PHONE -> R.string.wear_file_op_move_to_phone
    WearFileOperationKind.COPY_TO_WATCH -> R.string.wear_file_op_copy_to_watch
    WearFileOperationKind.MOVE_TO_WATCH -> R.string.wear_file_op_move_to_watch
    WearFileOperationKind.DELETE -> R.string.delete
    WearFileOperationKind.RENAME -> R.string.wear_file_op_rename
    WearFileOperationKind.OPEN_ON_PHONE -> R.string.wear_file_op_open_on_phone
    WearFileOperationKind.SEND_TO_RECEIVER -> R.string.wear_file_op_send_to
    // S3383: named here so the map stays total over the kinds. No caller of this dialog offers
    // either one - both need the browse graph's credential screen - so these labels are what a
    // future surface would inherit rather than invent.
    WearFileOperationKind.ENCRYPT_FILEDO -> R.string.wear_filedo_op_encrypt
    WearFileOperationKind.DECRYPT_FILEDO -> R.string.wear_filedo_op_decrypt
}

@DrawableRes
private fun iconOf(kind: WearFileOperationKind): Int = when (kind) {
    WearFileOperationKind.SEND_TO_PHONE -> R.drawable.ic_copy
    WearFileOperationKind.MOVE_TO_PHONE -> R.drawable.ic_move
    // The same two icons in the other direction: the verb is what differs, not the kind of errand.
    WearFileOperationKind.COPY_TO_WATCH -> R.drawable.ic_copy
    WearFileOperationKind.MOVE_TO_WATCH -> R.drawable.ic_move
    WearFileOperationKind.DELETE -> R.drawable.ic_delete
    WearFileOperationKind.RENAME -> R.drawable.ic_rename
    WearFileOperationKind.OPEN_ON_PHONE -> R.drawable.ic_open_in_new
    WearFileOperationKind.SEND_TO_RECEIVER -> R.drawable.ic_share
    WearFileOperationKind.ENCRYPT_FILEDO -> R.drawable.ic_lock
    WearFileOperationKind.DECRYPT_FILEDO -> R.drawable.ic_lock_open
}

/**
 * Destructive last, the order and the reason `ui/browse/FileActionsDialog.kt` already recorded: on a
 * round screen the outer rows are the easiest to hit by accident, so the one answer that cannot be
 * taken back sits furthest from a mis-tap.
 *
 * Opening on the phone sits with the two actions above it because it leaves the watch as they do, and
 * ahead of renaming because renaming keeps the user here (strategic 3.4 item 8).
 */
private val ACTION_ORDER = listOf(
    // First, by the owner's ruling in strategic 3.4: «Send to..» leads, deletion still trails.
    WearFileOperationKind.SEND_TO_RECEIVER,
    WearFileOperationKind.SEND_TO_PHONE,
    WearFileOperationKind.MOVE_TO_PHONE,
    // S3359: the same place for the opposite direction - a file is offered one direction or the
    // other, never both, so the two pairs share one position in the menu (strategic 3.3).
    WearFileOperationKind.COPY_TO_WATCH,
    WearFileOperationKind.MOVE_TO_WATCH,
    WearFileOperationKind.OPEN_ON_PHONE,
    WearFileOperationKind.RENAME,
    WearFileOperationKind.DELETE
)
