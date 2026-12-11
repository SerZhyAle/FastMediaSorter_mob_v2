package com.sza.fastmediasorter.ui.tourist.counter.helpers

import android.content.Context
import android.content.DialogInterface
import android.view.LayoutInflater
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogTouristCounterStartBinding
import com.sza.fastmediasorter.domain.model.tourist.TouristCounterState
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.common.showSoftInputImplicitly
import com.sza.fastmediasorter.util.showBoundToHost

/** S4184/S5346: the three confirmations of the counter screen - starting number, reset and clearing history. */
class TouristCounterDialogsManager(
    private val context: Context,
) {

    fun confirmReset(startValue: Long, onConfirm: () -> Unit) {
        MaterialAlertDialogBuilder(context, R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive)
            .setTitle(R.string.tourist_counter_reset_title)
            .setMessage(context.getString(R.string.tourist_counter_reset_message, startValue.toString()))
            .setPositiveButton(R.string.tourist_counter_reset) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(context)
    }

    fun confirmClearHistory(onConfirm: () -> Unit) {
        MaterialAlertDialogBuilder(context, R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive)
            .setTitle(R.string.tourist_counter_clear_history_title)
            .setMessage(R.string.tourist_counter_clear_history_message)
            .setPositiveButton(R.string.tourist_counter_clear_history) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(context)
    }

    /**
     * S5346: explains what happens to any count in progress, focuses the number field with its value selected,
     * and opens the soft keyboard implicitly. A blank or out-of-range entry keeps the dialog open with an error.
     */
    fun askStartValue(state: TouristCounterState, onEntered: (Long) -> Unit) {
        val binding = DialogTouristCounterStartBinding.inflate(LayoutInflater.from(context))
        binding.tvStartValueMessage.text = if (state.sessionStartedAtMillis != null) {
            context.getString(R.string.tourist_counter_start_message_active, state.value.toString())
        } else {
            context.getString(R.string.tourist_counter_start_message_idle)
        }
        binding.editStartValue.setText(state.startValue.toString())
        binding.editStartValue.doAfterTextChanged { binding.layoutStartValue.error = null }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.tourist_counter_set_start)
            .setView(binding.root)
            .setPositiveButton(R.string.ok, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        val submit = {
            val entered = binding.editStartValue.text?.toString()?.trim()?.toLongOrNull()
            if (entered == null || entered !in 0L..TouristCounterState.MAX_VALUE) {
                binding.layoutStartValue.error = context.getString(R.string.tourist_counter_start_invalid)
            } else {
                dialog.dismiss()
                onEntered(entered)
            }
        }
        binding.editStartValue.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) submit()
            actionId == EditorInfo.IME_ACTION_DONE
        }
        val shown = dialog.showBoundToHost(context) ?: return
        DialogHelpEntryManager.attach(shown, "dialog_tourist_counter_start")
        shown.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { submit() }
        shown.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        binding.editStartValue.requestFocus()
        binding.editStartValue.selectAll()
        binding.editStartValue.post {
            if (!binding.editStartValue.isAttachedToWindow) return@post
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInputImplicitly(binding.editStartValue)
        }
    }
}
