package com.sza.fastmediasorter.domain.usecase.tourist

import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.domain.repository.TouristHikeRepository
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** FMSAND-5666: reading and editing the Hike Log - rename, delete one, clear all. */
@Singleton
class EditTouristHikesUseCase @Inject constructor(
    private val repository: TouristHikeRepository,
) {

    val hikes: StateFlow<List<TouristHike>> = repository.hikes

    suspend fun load() = repository.ensureLoaded()

    suspend fun rename(id: String, title: String) = repository.rename(id, title)

    suspend fun delete(id: String) = repository.delete(id)

    suspend fun clear() = repository.clear()
}
