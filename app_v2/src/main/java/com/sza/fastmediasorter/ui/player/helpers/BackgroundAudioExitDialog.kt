package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogBackgroundAudioExitBinding
import com.sza.fastmediasorter.util.showBoundToHost

/**
 * The 4-item background-audio exit dialog (Stop / Keep Playing / Always Stop / Always Continue),
 * shared by the player and the streams screen (S0577). The caller supplies the behavior via the
 * lambdas; this object neither persists the choice nor touches any player.
 */
object BackgroundAudioExitDialog {

    fun show(
        context: Context,
        onStopThisTime: () -> Unit,
        onContinueThisTime: () -> Unit,
        onAlwaysStop: () -> Unit,
        onAlwaysContinue: () -> Unit,
    ) {
        val content = DialogBackgroundAudioExitBinding.inflate(LayoutInflater.from(context))
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.background_audio_exit_message)
            .setView(content.root)
            .showBoundToHost(context)
        fun bind(button: View, action: () -> Unit) {
            button.setOnClickListener {
                dialog?.dismiss()
                action()
            }
        }
        bind(content.btnExitStop, onStopThisTime)
        bind(content.btnExitContinue, onContinueThisTime)
        bind(content.btnExitAlwaysStop, onAlwaysStop)
        bind(content.btnExitAlwaysContinue, onAlwaysContinue)
    }
}
