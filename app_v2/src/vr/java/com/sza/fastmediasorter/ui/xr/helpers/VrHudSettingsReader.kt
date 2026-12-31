package com.sza.fastmediasorter.ui.xr.helpers

import com.sza.fastmediasorter.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/** The stored settings the immersive strip reads once, at session start. */
class VrHudSettingsReader @Inject constructor(private val settingsRepository: SettingsRepository) {

    suspend fun showFps(): Boolean = settingsRepository.getSettings().first().vrShowFps
}
