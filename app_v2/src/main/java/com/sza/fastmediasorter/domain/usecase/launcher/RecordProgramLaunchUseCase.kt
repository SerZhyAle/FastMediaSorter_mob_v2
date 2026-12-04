package com.sza.fastmediasorter.domain.usecase.launcher

import com.sza.fastmediasorter.core.AppShortcutsManager
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.domain.repository.ProgramLaunchHistoryRepository
import javax.inject.Inject

/**
 * S5143: a program actually started from an app surface earns a place among the app-icon recents. Callers invoke
 * it only after the program itself opened - a tap that lands on a switched-off program's settings is no launch.
 */
class RecordProgramLaunchUseCase @Inject constructor(
    private val history: ProgramLaunchHistoryRepository,
    private val appShortcuts: dagger.Lazy<AppShortcutsManager>,
) {
    suspend operator fun invoke(routeKey: String) {
        if (InternalRouteCatalog.byKey(routeKey) == null) return
        history.record(routeKey, System.currentTimeMillis())
        appShortcuts.get().requestRefresh()
    }
}
