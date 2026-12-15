package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.data.trim.ClipSourceResolverImpl
import com.sza.fastmediasorter.data.trim.Media3ClipTrimmer
import com.sza.fastmediasorter.domain.trim.ClipSourceResolver
import com.sza.fastmediasorter.domain.trim.MediaClipTrimmer
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class ClipTrimModule {

    @Binds
    @Singleton
    abstract fun bindMediaClipTrimmer(impl: Media3ClipTrimmer): MediaClipTrimmer

    @Binds
    @Singleton
    abstract fun bindClipSourceResolver(impl: ClipSourceResolverImpl): ClipSourceResolver
}
