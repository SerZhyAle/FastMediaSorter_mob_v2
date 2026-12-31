package com.sza.fastmediasorter.wear.ui.streams

import androidx.lifecycle.ViewModel
import com.sza.fastmediasorter.wear.service.helpers.WearStreamMarksSyncCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** Tells the marks sync that the stream list was opened, once per visit of the screen. */
@HiltViewModel
class StreamMarksListViewModel @Inject constructor(
    coordinator: WearStreamMarksSyncCoordinator,
) : ViewModel() {

    init {
        coordinator.request()
    }
}
