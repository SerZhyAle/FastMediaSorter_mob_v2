package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.data.network.HostReachabilityCheckerImpl
import com.sza.fastmediasorter.domain.usecase.HostReachabilityChecker
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class TransferModule {

    // S1025: pre-flight destination reachability probe for batch transfers.
    @Binds
    abstract fun bindHostReachabilityChecker(impl: HostReachabilityCheckerImpl): HostReachabilityChecker
}
