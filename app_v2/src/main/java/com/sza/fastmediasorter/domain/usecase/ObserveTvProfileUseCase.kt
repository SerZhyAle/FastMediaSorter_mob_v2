package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.repository.DeviceProfileRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** True while the stored device profile is TV / media box, which hides phone-only controls and resource types. */
class ObserveTvProfileUseCase @Inject constructor(
    private val deviceProfileRepository: DeviceProfileRepository,
) {
    operator fun invoke(): Flow<Boolean> = deviceProfileRepository.getCurrentProfile()
        .map { it.type == DeviceProfileType.TV_MEDIA_BOX }
        .distinctUntilChanged()
}
