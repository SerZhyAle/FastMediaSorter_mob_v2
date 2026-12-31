package com.sza.fastmediasorter.ui.xr.helpers

import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.xr.VrLegendPreferences
import com.sza.fastmediasorter.core.xr.runtime.DiagnosticXrRuntime
import com.sza.fastmediasorter.ui.player.StereoDetector
import com.sza.fastmediasorter.ui.player.helpers.BackgroundMusicManager
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import javax.inject.Inject

/** What an immersive host needs from the graph to build its [VrPlaybackPanel] and [VrPlaybackSession]. */
class VrPlaybackTools @Inject constructor(
    @param:ApplicationContext val context: Context,
    val runtime: Lazy<DiagnosticXrRuntime>,
    val stereoDetector: StereoDetector,
    val formatLookup: VrStereoFormatLookup,
    val music: Lazy<BackgroundMusicManager>,
    val legendPreferences: VrLegendPreferences,
    val hudSettingsReader: VrHudSettingsReader,
    @param:IoDispatcher val ioDispatcher: CoroutineDispatcher,
)
