package com.sza.fastmediasorter.identity.di

import com.sza.fastmediasorter.domain.identity.GoogleDriveScopePolicy
import com.sza.fastmediasorter.identity.DriveFileGoogleDriveScopePolicy
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class DriveFileScopeModule {

    @Binds
    @Singleton
    abstract fun bindGoogleDriveScopePolicy(impl: DriveFileGoogleDriveScopePolicy): GoogleDriveScopePolicy
}
