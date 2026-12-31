package com.sza.fastmediasorter.di

import com.sza.streams.catalog.M3uPlaylistParser
import com.sza.streams.catalog.StreamCatalogCsvParser
import com.sza.streams.catalog.StreamCatalogFacetNormalizer
import com.sza.streams.catalog.StreamCollectionsJsonParser
import com.sza.streams.catalog.StreamMediaKindClassifier
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * The stream catalog rules of `com.sza.streams:streams-catalog`, which is plain Kotlin and declares no
 * injectable constructor. Unscoped on purpose: every class here is stateless.
 */
@Module
@InstallIn(SingletonComponent::class)
object StreamsCatalogModule {

    @Provides
    fun providePlaylistParser(): M3uPlaylistParser = M3uPlaylistParser()

    @Provides
    fun provideCatalogParser(): StreamCatalogCsvParser = StreamCatalogCsvParser()

    @Provides
    fun provideCollectionsParser(): StreamCollectionsJsonParser = StreamCollectionsJsonParser()

    @Provides
    fun provideFacetNormalizer(): StreamCatalogFacetNormalizer = StreamCatalogFacetNormalizer()

    @Provides
    fun provideMediaKindClassifier(): StreamMediaKindClassifier = StreamMediaKindClassifier()
}
