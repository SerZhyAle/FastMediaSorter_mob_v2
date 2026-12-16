package com.sza.fastmediasorter.domain.usecase.launcher

import com.sza.fastmediasorter.domain.launcher.ConfiguredWidgetInstanceCleaner
import com.sza.fastmediasorter.domain.repository.LauncherDesktopRepository
import com.sza.fastmediasorter.domain.repository.LauncherSectionVisibilityRepository
import javax.inject.Inject

/**
 * FMSAND-5678: the desktop and the two stores keyed by its cells, as one collaborator of
 * [ResetLauncherToDefaultsUseCase].
 *
 * The cells themselves, the configured widget instances behind widget cells and the fold state of
 * section headers share a key - a desktop cell - which is what makes them a group rather than a bag.
 * Grouped because the reset had reached detekt's constructor ceiling, and the shape the repo already
 * uses for this is a named dependency holder (`WearOutboundUseCases`), not a suppression. The reset
 * still calls each store itself, so its KDoc inventory stays the one place that lists them.
 */
class LauncherDesktopStores @Inject constructor(
    val desktop: LauncherDesktopRepository,
    val configuredWidgetInstances: ConfiguredWidgetInstanceCleaner,
    val sectionVisibility: LauncherSectionVisibilityRepository,
)
