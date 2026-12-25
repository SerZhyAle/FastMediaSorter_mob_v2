package com.sza.fastmediasorter.di

import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.repository.StreamMarksLibraryRepository
import com.sza.fastmediasorter.data.streams.DefaultStreamMarksAccountSources
import com.sza.fastmediasorter.data.streams.StreamMarksAccountSources
import com.sza.fastmediasorter.data.streams.StreamMarksAccountStore
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksLibrary
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordFile
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordStore
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRun
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import java.io.File
import javax.inject.Singleton

/** STREAM-MARKS-SYNC: the marks of the stream channels, the same on all of a person's devices. */
@Module
@InstallIn(SingletonComponent::class)
abstract class StreamMarksModule {

    @Binds
    abstract fun bindStreamMarksLibrary(impl: StreamMarksLibraryRepository): StreamMarksLibrary

    @Binds
    abstract fun bindStreamMarksAccountSources(impl: DefaultStreamMarksAccountSources): StreamMarksAccountSources

    companion object {
        private const val RECORD_FILE = "stream-marks.json"
        private const val ACCOUNTS_FILE = "stream-marks-accounts.json"

        /** The repository key of this program, which every document names (section 3). */
        private const val PRODUCER = "fms-android"

        // Out of the system backup: a restored record would make two installations of one.
        @Provides
        @Singleton
        fun provideStreamMarksRecordStore(
            @ApplicationContext context: Context,
            @IoDispatcher io: CoroutineDispatcher,
        ): StreamMarksRecordStore = StreamMarksRecordFile({ File(context.noBackupFilesDir, RECORD_FILE) }, io)

        // Out of the system backup: a restored choice must not turn sync on silently on a new device.
        @Provides
        @Singleton
        fun provideStreamMarksAccountStore(
            @ApplicationContext context: Context,
            @IoDispatcher io: CoroutineDispatcher,
            records: StreamMarksRecordStore,
            sources: StreamMarksAccountSources,
        ): StreamMarksAccountStore = StreamMarksAccountStore(
            location = { File(context.noBackupFilesDir, ACCOUNTS_FILE) },
            io = io,
            records = records,
            sources = sources,
        )

        @Provides
        @Singleton
        fun provideStreamMarksSyncRun(
            records: StreamMarksRecordStore,
            library: StreamMarksLibrary,
        ): StreamMarksSyncRun = StreamMarksSyncRun(records, library, PRODUCER)
    }
}
