package com.sza.fastmediasorter.wear.di

import com.sza.fastmediasorter.wear.complication.NoLegalHikingReadingsRefresher
import com.sza.fastmediasorter.wear.domain.tourist.WearHikingReadingsRefresher
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Binds the `noLegal` answer for [WearHikingReadingsRefresher] (FMSAND-5669). Mirrors
 * `StandardHikingReadingsModule`; exactly one of the two is compiled, so a missing declaration fails that
 * flavor's build rather than falling back to the withheld answer (S2457).
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class NoLegalHikingReadingsModule {

    @Binds
    abstract fun bindWearHikingReadingsRefresher(
        impl: NoLegalHikingReadingsRefresher
    ): WearHikingReadingsRefresher
}
