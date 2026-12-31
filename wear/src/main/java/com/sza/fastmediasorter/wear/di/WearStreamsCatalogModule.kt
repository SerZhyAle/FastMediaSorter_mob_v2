package com.sza.fastmediasorter.wear.di

import com.sza.streams.catalog.StreamCatalogCsvParser
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** The shared catalog parser of `com.sza.streams:streams-catalog`, which declares no injectable constructor. */
@Module
@InstallIn(SingletonComponent::class)
object WearStreamsCatalogModule {

    @Provides
    fun provideCatalogParser(): StreamCatalogCsvParser = StreamCatalogCsvParser()
}
