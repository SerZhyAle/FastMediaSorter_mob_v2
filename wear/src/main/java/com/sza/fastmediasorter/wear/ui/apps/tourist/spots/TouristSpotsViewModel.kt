package com.sza.fastmediasorter.wear.ui.apps.tourist.spots

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotsSnapshot
import com.sza.fastmediasorter.wear.domain.usecase.EditWearTouristSpotsUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ObserveWearTouristSpotsUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val SUBSCRIPTION_TIMEOUT_MS = 5_000L

/** FMSAND-5665: the watch spot list - switch the arrow's target or delete a spot; renaming is the phone's. */
@HiltViewModel
class TouristSpotsViewModel @Inject constructor(
    observeSpots: ObserveWearTouristSpotsUseCase,
    private val editSpots: EditWearTouristSpotsUseCase,
) : ViewModel() {

    val spots: StateFlow<WearSavedSpotsSnapshot> = observeSpots().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
        initialValue = WearSavedSpotsSnapshot(),
    )

    fun select(id: String) {
        viewModelScope.launch { editSpots.select(id) }
    }

    fun delete(id: String) {
        viewModelScope.launch { editSpots.delete(id, System.currentTimeMillis()) }
    }
}
