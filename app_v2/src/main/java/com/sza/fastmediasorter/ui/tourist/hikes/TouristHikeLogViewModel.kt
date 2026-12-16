package com.sza.fastmediasorter.ui.tourist.hikes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.domain.tourist.WatchHikeInbox
import com.sza.fastmediasorter.domain.usecase.tourist.EditTouristHikesUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** FMSAND-5666: the Hike Log list, newest first, and clearing it. */
@HiltViewModel
class TouristHikeLogViewModel @Inject constructor(
    private val editTouristHikesUseCase: EditTouristHikesUseCase,
    private val watchHikeInbox: WatchHikeInbox,
) : ViewModel() {

    val hikes: StateFlow<List<TouristHike>> = editTouristHikesUseCase.hikes

    private val loadedState = MutableStateFlow(false)

    /** False until the log was read once, so an unread log is not shown as an empty one. */
    val loaded: StateFlow<Boolean> = loadedState.asStateFlow()

    init {
        viewModelScope.launch {
            runCatching { editTouristHikesUseCase.load() }
                .onFailure { it.errorUnlessCancellation("TouristHikeLogViewModel: hike log load failed") }
            loadedState.value = true
            // A hike the watch saved while the listener was not woken still waits as a Data Item.
            runCatching { watchHikeInbox.pull() }
                .onFailure { it.errorUnlessCancellation("TouristHikeLogViewModel: watch hike pull failed") }
        }
    }

    fun clear() {
        viewModelScope.launch {
            runCatching { editTouristHikesUseCase.clear() }
                .onFailure { it.errorUnlessCancellation("TouristHikeLogViewModel: hike log clear failed") }
        }
    }
}
