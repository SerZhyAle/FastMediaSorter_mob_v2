package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.data.compare.CompareImageModelFactoryImpl
import com.sza.fastmediasorter.domain.compare.CompareImageModelFactory
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class PhotoCompareModule {

    @Binds
    @Singleton
    abstract fun bindCompareImageModelFactory(
        impl: CompareImageModelFactoryImpl,
    ): CompareImageModelFactory
}
