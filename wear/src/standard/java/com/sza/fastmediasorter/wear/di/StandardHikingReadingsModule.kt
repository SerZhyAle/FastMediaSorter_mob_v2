package com.sza.fastmediasorter.wear.di

import com.sza.fastmediasorter.wear.complication.WithheldHikingReadingsRefresher
import com.sza.fastmediasorter.wear.domain.tourist.WearHikingReadingsRefresher
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Binds the `standard` answer for [WearHikingReadingsRefresher] (FMSAND-5669). Its `noLegal` counterpart is
 * `NoLegalHikingReadingsModule`; the two are never on the classpath together, as with `StandardBodySensorModule`.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class StandardHikingReadingsModule {

    @Binds
    abstract fun bindWearHikingReadingsRefresher(
        impl: WithheldHikingReadingsRefresher
    ): WearHikingReadingsRefresher
}
