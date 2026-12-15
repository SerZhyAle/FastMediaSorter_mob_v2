package com.sza.fastmediasorter.ui.tourist.helpers

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogTouristTripResetBinding
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.ui.tourist.TouristInfoViewModel.TripResetEvent
import java.text.DateFormat
import java.util.Date

/**
 * FMSAND-5666: the confirmation before a non-empty trip is reset. It only collects the answer; saving
 * and resetting are the ViewModel's.
 */
class TouristTripResetDialogManager(
    private val activity: Activity,
    private val valueFormatter: TouristTileValueFormatter,
) {

    interface Callbacks {
        fun onSaveAndReset(title: String)
        fun onResetWithoutSaving()
    }

    private var openDialog: AlertDialog? = null

    /** Shows what a reset tap or its outcome needs: the notice, the confirmation or the result message. */
    fun render(event: TripResetEvent, anchor: View, callbacks: Callbacks) {
        when (event) {
            TripResetEvent.TripEmpty -> notify(anchor, R.string.tourist_hike_trip_empty)
            is TripResetEvent.Confirm -> show(event.preview, callbacks)
            TripResetEvent.Saved -> notify(anchor, R.string.tourist_hike_saved)
            TripResetEvent.SaveFailed -> notify(anchor, R.string.tourist_hike_save_failed)
        }
    }

    private fun notify(anchor: View, @StringRes message: Int) {
        Snackbar.make(anchor, message, Snackbar.LENGTH_LONG).show()
    }

    fun show(preview: TouristHike, callbacks: Callbacks) {
        val binding = DialogTouristTripResetBinding.inflate(LayoutInflater.from(activity))
        binding.tvTripResetSummary.text = summary(preview)
        val defaultTitle = defaultTitle(preview.endedAtMillis)
        binding.etTripResetTitle.setText(defaultTitle)
        binding.etTripResetTitle.setSelection(defaultTitle.length)
        val dialog = MaterialAlertDialogBuilder(activity).setView(binding.root).create()
        binding.btnTripResetSave.setOnClickListener {
            val typed = binding.etTripResetTitle.text?.toString()?.trim().orEmpty()
            callbacks.onSaveAndReset(typed.ifEmpty { defaultTitle })
            dialog.dismiss()
        }
        binding.btnTripResetDiscard.setOnClickListener {
            callbacks.onResetWithoutSaving()
            dialog.dismiss()
        }
        binding.btnTripResetCancel.setOnClickListener { dialog.dismiss() }
        dialog.setOnShowListener { binding.btnTripResetSave.requestFocus() }
        openDialog?.dismiss()
        openDialog = dialog
        dialog.show()
    }

    fun dismiss() {
        openDialog?.dismiss()
        openDialog = null
    }

    private fun summary(hike: TouristHike): String = activity.getString(
        R.string.tourist_hike_reset_summary,
        valueFormatter.tripDistance(hike.distanceMeters).joined(),
        valueFormatter.elevation(hike.gainMeters).joined(),
        valueFormatter.elevation(hike.lossMeters).joined(),
        valueFormatter.duration(hike.elapsedMillis),
    )

    private fun defaultTitle(atMillis: Long): String {
        val date = DateFormat.getDateInstance(DateFormat.SHORT).format(Date(atMillis))
        return activity.getString(R.string.tourist_hike_default_title, date)
    }
}
