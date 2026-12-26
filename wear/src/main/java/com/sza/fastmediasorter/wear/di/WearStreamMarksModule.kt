package com.sza.fastmediasorter.wear.di

import android.content.Context
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksLibrary
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordFile
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordStore
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksSyncRun
import com.sza.fastmediasorter.wear.data.repository.WearStreamMarksLibraryRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import java.io.File
import javax.inject.Singleton

/** STREAM-MARKS-SYNC on the watch: its library behind the engine's port, and its own record. */
@Module
@InstallIn(SingletonComponent::class)
abstract class WearStreamMarksModule {

    @Binds
    abstract fun bindLibrary(impl: WearStreamMarksLibraryRepository): StreamMarksLibrary

    companion object {
        private const val RECORD_FILE = "stream-marks.json"

        /** The repository key both programs of this repository write into every document (section 3). */
        private const val PRODUCER = "fms-android"

        @Provides
        @Singleton
        fun provideSyncRun(records: StreamMarksRecordStore, library: StreamMarksLibrary): StreamMarksSyncRun =
            StreamMarksSyncRun(records, library, PRODUCER)

        // Out of reach of a backup: a restored copy would make two installations of one (rule 2).
        @Provides
        @Singleton
        fun provideRecordStore(
            @ApplicationContext context: Context,
            @IoDispatcher io: CoroutineDispatcher,
        ): StreamMarksRecordStore = StreamMarksRecordFile({ File(context.noBackupFilesDir, RECORD_FILE) }, io)
    }
}
