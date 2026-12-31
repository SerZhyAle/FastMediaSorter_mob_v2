package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.data.remote.sftp.server.OfferedStorageEnumerator
import com.sza.fastmediasorter.data.remote.sftp.server.PlatformOfferedStorageEnumerator
import com.sza.fastmediasorter.data.repository.SftpServerRepositoryImpl
import com.sza.fastmediasorter.domain.repository.SftpServerRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the embedded SFTP server repository and P10a enumerator; the server itself is only built when it starts. */
@Module
@InstallIn(SingletonComponent::class)
abstract class SftpServerModule {

    @Binds
    @Singleton
    abstract fun bindSftpServerRepository(impl: SftpServerRepositoryImpl): SftpServerRepository

    @Binds
    @Singleton
    abstract fun bindOfferedStorageEnumerator(impl: PlatformOfferedStorageEnumerator): OfferedStorageEnumerator
}
