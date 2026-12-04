package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.BuildConfig
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * S5021: sends the watch's settings report once per installed version, so the phone's companion screen
 * follows a watch update.
 *
 * The phone has no live source for the watch's version - it keeps the one carried by the last settings
 * report, and a report leaves the watch only on a phone push or the watch's own sync button. Installing
 * a newer build is neither, so without this the phone kept naming the build of the previous exchange.
 *
 * The version is recorded by [ReportWearSettingsUseCase] only after the Data Layer accepted the item, so
 * a send that failed leaves it unrecorded and the next process start tries again.
 */
class ReportWearVersionIfChangedUseCase @Inject constructor(
    private val preferencesRepository: WearPreferencesRepository,
    private val reportWearSettingsUseCase: ReportWearSettingsUseCase
) {

    /** @param currentVersionName the running build's version, a parameter so a test can vary it. */
    suspend operator fun invoke(currentVersionName: String = BuildConfig.VERSION_NAME) {
        if (preferencesRepository.reportedAppVersion.first() == currentVersionName) return
        reportWearSettingsUseCase()
    }
}
