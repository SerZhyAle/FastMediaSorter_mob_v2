package com.sza.fastmediasorter.domain.usecase.launcher

import com.sza.fastmediasorter.domain.repository.LauncherDesktopRepository
import javax.inject.Inject

/** Returns true when either orientation already has a seeded launcher desktop on disk. */
class GetLauncherDesktopSeededUseCase @Inject constructor(
    private val launcherDesktopRepository: LauncherDesktopRepository,
) {
    suspend operator fun invoke(): Boolean {
        val state = launcherDesktopRepository.state()
        return state.seededPortrait || state.seededLandscape
    }
}
