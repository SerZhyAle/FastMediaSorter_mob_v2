package com.sza.fastmediasorter.ui.tourist.hikes

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.domain.usecase.tourist.EditTouristHikesUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * FMSAND-5666: one hike of the log, found by the id its intent carries. Once the log is loaded, a null
 * hike means it was deleted or the log cleared, and the screen closes on that; before the load a null
 * is only a log not read yet, as after process death.
 */
@HiltViewModel
class TouristHikeSummaryViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val editTouristHikesUseCase: EditTouristHikesUseCase,
) : ViewModel() {

    data class SummaryState(val loaded: Boolean, val hike: TouristHike?)

    private val hikeId: String = savedStateHandle.get<String>(TouristHikeSummaryActivity.EXTRA_HIKE_ID).orEmpty()

    private val loaded = MutableStateFlow(false)

    val state: StateFlow<SummaryState> = combine(editTouristHikesUseCase.hikes, loaded) { hikes, done ->
        SummaryState(done, hikes.firstOrNull { it.id == hikeId })
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SummaryState(false, currentHike()))

    init {
        viewModelScope.launch {
            runCatching { editTouristHikesUseCase.load() }
                .onFailure { it.errorUnlessCancellation("TouristHikeSummaryViewModel: hike log load failed") }
            loaded.value = true
        }
    }

    fun rename(title: String) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            runCatching { editTouristHikesUseCase.rename(hikeId, trimmed) }
                .onFailure { it.errorUnlessCancellation("TouristHikeSummaryViewModel: rename failed") }
        }
    }

    fun delete() {
        viewModelScope.launch {
            runCatching { editTouristHikesUseCase.delete(hikeId) }
                .onFailure { it.errorUnlessCancellation("TouristHikeSummaryViewModel: delete failed") }
        }
    }

    private fun currentHike(): TouristHike? = editTouristHikesUseCase.hikes.value.firstOrNull { it.id == hikeId }
}
