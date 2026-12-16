package com.sza.fastmediasorter.ui.tourist.helpers

import android.app.Activity
import android.view.LayoutInflater
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.sza.fastmediasorter.databinding.BottomSheetTouristSavedSpotsBinding
import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.tourist.BacktrackCalculator
import java.util.Locale

/**
 * FMSAND-5665: the "My spots" sheet. It renders the list and forwards every action; selecting, renaming
 * and deleting are decided by the ViewModel, map and share reuse the dashboard's own intents.
 */
class TouristSavedSpotsSheetManager(
    private val activity: Activity,
    private val formatter: TouristTileValueFormatter,
    private val actions: TouristActionsManager,
    private val callbacks: Callbacks,
) {

    interface Callbacks {
        fun onSelect(id: String)
        fun onRename(spot: SavedSpot)
        fun onDelete(spot: SavedSpot)
    }

    private var dialog: BottomSheetDialog? = null
    private var binding: BottomSheetTouristSavedSpotsBinding? = null

    private val adapter = TouristSavedSpotsAdapter(
        object : SavedSpotRowActions {
            override fun onSelect(spot: SavedSpot) = callbacks.onSelect(spot.id)
            override fun onOpenMap(spot: SavedSpot) = actions.openMap(spot.latitude, spot.longitude)
            override fun onShare(spot: SavedSpot) = actions.shareLocation(spot.latitude, spot.longitude)
            override fun onRename(spot: SavedSpot) = callbacks.onRename(spot)
            override fun onDelete(spot: SavedSpot) = callbacks.onDelete(spot)
        },
    )

    fun show(snapshot: SavedSpotsSnapshot, state: TouristDashboardState) {
        if (dialog?.isShowing == true) {
            update(snapshot, state)
            return
        }
        val sheetBinding = BottomSheetTouristSavedSpotsBinding.inflate(LayoutInflater.from(activity))
        sheetBinding.rvSavedSpots.layoutManager = LinearLayoutManager(activity)
        sheetBinding.rvSavedSpots.adapter = adapter
        binding = sheetBinding
        dialog = BottomSheetDialog(activity).apply {
            setContentView(sheetBinding.root)
            setOnDismissListener {
                dialog = null
                binding = null
            }
            show()
        }
        update(snapshot, state)
    }

    /** Re-renders the open sheet; a no-op while it is closed. */
    fun update(snapshot: SavedSpotsSnapshot, state: TouristDashboardState) {
        val sheetBinding = binding ?: return
        val rows = snapshot.live.map { spot ->
            SavedSpotRow(spot, detail(spot, state), spot.id == snapshot.activeId)
        }
        sheetBinding.tvSavedSpotsEmpty.isVisible = rows.isEmpty()
        sheetBinding.rvSavedSpots.isVisible = rows.isNotEmpty()
        adapter.submitList(rows)
    }

    fun dismiss() {
        dialog?.dismiss()
    }

    /** Distance from here when a position is known, the coordinates otherwise. */
    private fun detail(spot: SavedSpot, state: TouristDashboardState): String {
        val lat = state.latitude
        val lon = state.longitude
        return if (lat != null && lon != null) {
            val reading = formatter.tripDistance(
                BacktrackCalculator.haversineMeters(lat, lon, spot.latitude, spot.longitude),
            )
            "${reading.value} ${reading.unit}"
        } else {
            String.format(Locale.US, COORDINATES_PATTERN, spot.latitude, spot.longitude)
        }
    }

    private companion object {
        const val COORDINATES_PATTERN = "%.5f, %.5f"
    }
}
