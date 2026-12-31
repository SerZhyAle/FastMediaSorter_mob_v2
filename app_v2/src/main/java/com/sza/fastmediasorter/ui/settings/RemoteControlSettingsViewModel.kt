package com.sza.fastmediasorter.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.domain.remotecontrol.ManageRemoteControlUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ManageAccessModeUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

@HiltViewModel
class RemoteControlSettingsViewModel @Inject constructor(
    private val manage: ManageRemoteControlUseCase,
    private val accessModeUseCase: ManageAccessModeUseCase,
) : ViewModel() {
    val listening = manage.listening
    val accessMode: Flow<CircleMode> = accessModeUseCase.mode
    val canSwitchAccessMode: Flow<Boolean> = accessModeUseCase.canSwitchMode

    private val edits = Mutex()
    private val toggles = Channel<RemoteControlSettingsResult>(Channel.BUFFERED)
    val results = toggles.receiveAsFlow()

    fun setListening(on: Boolean) {
        viewModelScope.launch {
            edits.withLock {
                try {
                    manage.setListening(on)
                    if (on) toggles.send(RemoteControlSettingsResult.OpenControllers)
                } catch (error: IOException) {
                    Timber.w(error, "Could not save the External control switch")
                    toggles.send(RemoteControlSettingsResult.SaveFailed)
                }
            }
        }
    }

    fun setAccessMode(mode: CircleMode) {
        viewModelScope.launch {
            edits.withLock {
                val saved = accessModeUseCase.setMode(mode)
                if (!saved) {
                    toggles.send(RemoteControlSettingsResult.SaveFailed)
                }
            }
        }
    }
}

enum class RemoteControlSettingsResult {
    OpenControllers,
    SaveFailed,
}
