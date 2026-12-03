package com.sza.fastmediasorter.wear.di

import com.sza.fastmediasorter.wear.data.preferences.PreferencesWearSectionExpansionRepository
import com.sza.fastmediasorter.wear.domain.repository.WearSectionExpansionRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Binds the memory of open groups. Kept out of [WearSystemInfoModule], which is about report content. */
@Module
@InstallIn(SingletonComponent::class)
abstract class WearSectionExpansionModule {

    @Binds
    abstract fun bindSectionExpansionRepository(
        impl: PreferencesWearSectionExpansionRepository
    ): WearSectionExpansionRepository
}
