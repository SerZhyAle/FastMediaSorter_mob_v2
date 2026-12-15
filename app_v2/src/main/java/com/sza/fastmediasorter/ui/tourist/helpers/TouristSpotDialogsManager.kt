package com.sza.fastmediasorter.ui.tourist.helpers

import android.app.Activity
import android.text.format.DateFormat
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogTouristSpotLabelBinding
import java.util.Date

/**
 * FMSAND-5665: the spot-name dialog and the delete confirmation. Both only collect the user's answer;
 * what a rename or a deletion does is the ViewModel's.
 */
class TouristSpotDialogsManager(private val activity: Activity) {

    private var openDialog: AlertDialog? = null

    /** The presets are Car, Camp, Trailhead and the current time - a name that needs no typing. */
    fun showLabel(currentLabel: String, onConfirm: (String) -> Unit) {
        val binding = DialogTouristSpotLabelBinding.inflate(LayoutInflater.from(activity))
        binding.etSpotLabel.setText(currentLabel)
        binding.etSpotLabel.setSelection(binding.etSpotLabel.text?.length ?: 0)
        presets().forEach { preset ->
            val chip = Chip(activity).apply {
                text = preset
                isFocusable = true
                setOnClickListener {
                    binding.etSpotLabel.setText(preset)
                    binding.etSpotLabel.setSelection(preset.length)
                }
            }
            binding.chipsSpotPresets.addView(chip)
        }
        val dialog = MaterialAlertDialogBuilder(activity).setView(binding.root).create()
        binding.btnSpotLabelCancel.setOnClickListener { dialog.dismiss() }
        binding.btnSpotLabelConfirm.setOnClickListener {
            val label = binding.etSpotLabel.text?.toString()?.trim().orEmpty()
            if (label.isNotEmpty()) {
                onConfirm(label)
                dialog.dismiss()
            }
        }
        show(dialog)
    }

    fun confirmDelete(label: String, onConfirm: () -> Unit) {
        // The destructive overlay gives the positive button the DialogDestructive role (S0538 builder seam).
        val dialog = MaterialAlertDialogBuilder(activity, DESTRUCTIVE_OVERLAY)
            .setTitle(R.string.tourist_spot_delete_title)
            .setMessage(label)
            .setNegativeButton(R.string.tourist_spot_cancel, null)
            .setPositiveButton(R.string.tourist_spot_delete_confirm) { _, _ -> onConfirm() }
            .create()
        show(dialog)
    }

    /** A time label in the user's own clock format, e.g. "14:05" or "2:05 PM". */
    fun timeLabel(): String = DateFormat.getTimeFormat(activity).format(Date())

    fun dismiss() {
        openDialog?.dismiss()
        openDialog = null
    }

    private fun presets(): List<String> = listOf(
        activity.getString(R.string.tourist_spot_preset_car),
        activity.getString(R.string.tourist_spot_preset_camp),
        activity.getString(R.string.tourist_spot_preset_trailhead),
        timeLabel(),
    )

    private fun show(dialog: AlertDialog) {
        openDialog?.dismiss()
        openDialog = dialog
        dialog.show()
    }

    private companion object {
        val DESTRUCTIVE_OVERLAY = R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive
    }
}
