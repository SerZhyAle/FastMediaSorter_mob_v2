package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.data.cloud.CloudCachedAccountSourceImpl
import com.sza.fastmediasorter.domain.cloud.CloudCachedAccountSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds [CloudCachedAccountSource] so UI view models read SDK-cached accounts via the domain seam. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CloudCachedAccountModule {

    @Binds
    @Singleton
    abstract fun bindCloudCachedAccountSource(impl: CloudCachedAccountSourceImpl): CloudCachedAccountSource
}
