package com.sza.fastmediasorter.ui.game.helpers

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.game.GameMode
import com.sza.fastmediasorter.ui.common.dialog.DialogWindowSizer
import com.sza.fastmediasorter.ui.dialog.ListSelectionAdapter
import com.sza.fastmediasorter.ui.dialog.ListSelectionConfig
import com.sza.fastmediasorter.ui.dialog.ListSelectionDialog

/**
 * S0804: builds and shows the game-mode picker on the canonical [ListSelectionDialog] (ADR-3),
 * keeping [com.sza.fastmediasorter.ui.game.GameActivity] free of dialog-construction logic.
 */
class GameModeMenuManager(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner
) {
    fun show(current: GameMode, onSelected: (GameMode) -> Unit) {
        val config = ListSelectionConfig(
            title = context.getString(R.string.game_mode_picker_title),
            lifecycleOwner = lifecycleOwner,
            loader = { GameMode.entries.toList() },
            formatter = object : ListSelectionAdapter.ItemFormatter<GameMode> {
                override fun getDisplayName(item: GameMode): String = describe(context, item)
            },
            hasSelection = true,
            isSelected = { it == current },
            allowClear = false,
            emptyMessageRes = R.string.game_mode_picker_unavailable,
            errorMessageRes = R.string.game_mode_picker_unavailable,
            onSelected = { selected -> selected?.let(onSelected) }
        )
        val dialog = ListSelectionDialog(context, config)
        dialog.show()
        // The shared list dialog takes a fraction of the screen, which stretches three short rows across a tablet.
        val resources = context.resources
        if (resources.displayMetrics.widthPixels > DialogWindowSizer.resolveWidthPx(resources, wide = true)) {
            DialogWindowSizer.applyTo(dialog, wide = true)
        }
    }

    companion object {
        fun labelRes(mode: GameMode): Int = when (mode) {
            GameMode.CLASSIC -> R.string.game_mode_classic
            GameMode.KRYVAVITSA -> R.string.game_mode_kryvavitsa
            GameMode.CONTRAST -> R.string.game_mode_contrast
        }

        /** "Name - what it changes", shared by the picker rows and the How to play screen. */
        fun describe(context: Context, mode: GameMode): String =
            "${context.getString(labelRes(mode))} - ${context.getString(hintRes(mode))}"

        private fun hintRes(mode: GameMode): Int = when (mode) {
            GameMode.CLASSIC -> R.string.game_mode_classic_hint
            GameMode.KRYVAVITSA -> R.string.game_mode_kryvavitsa_hint
            GameMode.CONTRAST -> R.string.game_mode_contrast_hint
        }
    }
}
