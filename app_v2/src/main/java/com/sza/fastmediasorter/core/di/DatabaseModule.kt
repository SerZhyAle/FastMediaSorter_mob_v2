package com.sza.fastmediasorter.core.di

import android.content.Context
import androidx.room.Room
import com.sza.fastmediasorter.core.db.DatabaseResetNotice
import com.sza.fastmediasorter.core.storage.StorageFullGate
import com.sza.fastmediasorter.core.util.CachedMediaMetadataExtractor
import com.sza.fastmediasorter.data.local.db.AppDatabase
import com.sza.fastmediasorter.data.local.db.AppLaunchPanelTileDao
import com.sza.fastmediasorter.data.local.db.AutoSortRuleDao
import com.sza.fastmediasorter.data.local.db.CachedFileListDao
import com.sza.fastmediasorter.data.local.db.DeviceProfileDao
import com.sza.fastmediasorter.data.local.db.FavoritesDao
import com.sza.fastmediasorter.data.local.db.FileMetadataCacheDao
import com.sza.fastmediasorter.data.local.db.InstalledAppDao
import com.sza.fastmediasorter.data.local.db.LauncherCellConfigDao
import com.sza.fastmediasorter.data.local.db.LauncherCellDao
import com.sza.fastmediasorter.data.local.db.LauncherJournalDao
import com.sza.fastmediasorter.data.local.db.LauncherLaunchStatsDao
import com.sza.fastmediasorter.data.local.db.LauncherPinDao
import com.sza.fastmediasorter.data.local.db.LauncherStateDao
import com.sza.fastmediasorter.data.local.db.MIGRATION_31_32
import com.sza.fastmediasorter.data.local.db.MIGRATION_32_33
import com.sza.fastmediasorter.data.local.db.MIGRATION_33_34
import com.sza.fastmediasorter.data.local.db.MIGRATION_34_35
import com.sza.fastmediasorter.data.local.db.MIGRATION_35_36
import com.sza.fastmediasorter.data.local.db.MIGRATION_36_37
import com.sza.fastmediasorter.data.local.db.MIGRATION_37_38
import com.sza.fastmediasorter.data.local.db.MIGRATION_38_39
import com.sza.fastmediasorter.data.local.db.MIGRATION_39_40
import com.sza.fastmediasorter.data.local.db.MIGRATION_40_41
import com.sza.fastmediasorter.data.local.db.MIGRATION_41_42
import com.sza.fastmediasorter.data.local.db.MIGRATION_42_43
import com.sza.fastmediasorter.data.local.db.MIGRATION_43_44
import com.sza.fastmediasorter.data.local.db.MIGRATION_44_45
import com.sza.fastmediasorter.data.local.db.MIGRATION_45_46
import com.sza.fastmediasorter.data.local.db.MIGRATION_46_47
import com.sza.fastmediasorter.data.local.db.MIGRATION_47_48
import com.sza.fastmediasorter.data.local.db.MIGRATION_48_49
import com.sza.fastmediasorter.data.local.db.MIGRATION_49_50
import com.sza.fastmediasorter.data.local.db.MIGRATION_50_51
import com.sza.fastmediasorter.data.local.db.MIGRATION_51_52
import com.sza.fastmediasorter.data.local.db.MIGRATION_52_53
import com.sza.fastmediasorter.data.local.db.MIGRATION_53_54
import com.sza.fastmediasorter.data.local.db.MIGRATION_54_55
import com.sza.fastmediasorter.data.local.db.MIGRATION_55_56
import com.sza.fastmediasorter.data.local.db.MIGRATION_56_57
import com.sza.fastmediasorter.data.local.db.MIGRATION_57_58
import com.sza.fastmediasorter.data.local.db.MIGRATION_58_59
import com.sza.fastmediasorter.data.local.db.MIGRATION_59_60
import com.sza.fastmediasorter.data.local.db.MIGRATION_60_61
import com.sza.fastmediasorter.data.local.db.MIGRATION_61_62
import com.sza.fastmediasorter.data.local.db.MIGRATION_62_63
import com.sza.fastmediasorter.data.local.db.MIGRATION_63_64
import com.sza.fastmediasorter.data.local.db.MIGRATION_64_65
import com.sza.fastmediasorter.data.local.db.MIGRATION_65_66
import com.sza.fastmediasorter.data.local.db.MIGRATION_66_67
import com.sza.fastmediasorter.data.local.db.MIGRATION_67_68
import com.sza.fastmediasorter.data.local.db.MIGRATION_68_69
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsDao
import com.sza.fastmediasorter.data.local.db.NetworkMeasurementDao
import com.sza.fastmediasorter.data.local.db.PendingRevocationDao
import com.sza.fastmediasorter.data.local.db.PlaybackPositionDao
import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.data.local.db.ScheduledOperationDao
import com.sza.fastmediasorter.data.local.db.SensorSeriesDao
import com.sza.fastmediasorter.data.local.db.StereoFormatOverrideDao
import com.sza.fastmediasorter.data.local.db.StreamCollectionDao
import com.sza.fastmediasorter.data.local.db.StreamHiddenChannelDao
import com.sza.fastmediasorter.data.local.db.StreamQualityMemoryDao
import com.sza.fastmediasorter.data.local.db.StreamSourceDao
import com.sza.fastmediasorter.data.local.db.StreamUserStateDao
import com.sza.fastmediasorter.data.local.db.StreamingCacheDao
import com.sza.fastmediasorter.data.local.db.ThumbnailCacheDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import timber.log.Timber
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    private const val DB_NAME = "fastmediasorter_v2.db"

    @Provides
    @Singleton
    fun provideAppDatabase(@ApplicationContext context: Context): AppDatabase {
        return try {
            val db = buildDatabase(context)
            // Force-open to trigger migrations now (catch failures early)
            db.openHelper.writableDatabase
            db
        } catch (e: Exception) {
            // A full disk, a lock or an unopenable file says nothing about the data: wiping it would
            // turn a transient failure into permanent loss. Rethrowing leaves the file for the next launch.
            if (!DatabaseResetNotice.isResettableOpenFailure(e)) {
                // Rethrowing here kills Application injection on every launch while the disk stays full.
                // The unopened instance lets the process reach the storage-full screen; the gate keeps
                // startup work and MainActivity from querying it, and Room opens it lazily once space is back.
                if (StorageFullGate.isStorageExhausted(context, e)) {
                    StorageFullGate.activate("database open failed: ${e.javaClass.simpleName}")
                    Timber.e(e, "Database open failed on exhausted storage, deferring open")
                    return buildDatabase(context)
                }
                Timber.e(e, "Database open failed with a non-schema error, keeping the database")
                throw e
            }
            Timber.e(e, "Database open/migration failed, resetting database: ${e.message}")
            // Back up the existing DB and record a notice so the first Activity can inform the user
            // (reason + backup location) instead of the prior silent Toast (S0731). recordReset never throws.
            if (!DatabaseResetNotice.recordReset(context, DB_NAME, e)) {
                throw IllegalStateException("Database reset refused: no backup of $DB_NAME could be made", e)
            }
            context.deleteDatabase(DB_NAME)
            buildDatabase(context)
        }
    }

    private fun buildDatabase(context: Context): AppDatabase {
        return Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            DB_NAME
        )
            .addMigrations(
                AppDatabase.MIGRATION_1_18,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5,
                AppDatabase.MIGRATION_5_6,
                AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8,
                AppDatabase.MIGRATION_8_9,
                AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11,
                AppDatabase.MIGRATION_11_12,
                AppDatabase.MIGRATION_12_13,
                AppDatabase.MIGRATION_13_14,
                AppDatabase.MIGRATION_14_15,
                AppDatabase.MIGRATION_15_16,
                AppDatabase.MIGRATION_16_17,
                AppDatabase.MIGRATION_17_18,
                AppDatabase.MIGRATION_18_19,
                AppDatabase.MIGRATION_19_20,
                AppDatabase.MIGRATION_20_21,
                AppDatabase.MIGRATION_21_22,
                AppDatabase.MIGRATION_22_23,
                AppDatabase.MIGRATION_23_24,
                AppDatabase.MIGRATION_24_25,
                AppDatabase.MIGRATION_25_26,
                AppDatabase.MIGRATION_26_27,
                AppDatabase.MIGRATION_27_28,
                AppDatabase.MIGRATION_28_29,
                AppDatabase.MIGRATION_29_30,
                AppDatabase.MIGRATION_30_31,
                MIGRATION_31_32,
                MIGRATION_32_33,
                MIGRATION_33_34,
                MIGRATION_34_35,
                MIGRATION_35_36,
                MIGRATION_36_37,
                MIGRATION_37_38,
                MIGRATION_38_39,
                MIGRATION_39_40,
                MIGRATION_40_41,
                MIGRATION_41_42,
                MIGRATION_42_43,
                MIGRATION_43_44,
                MIGRATION_44_45,
                MIGRATION_45_46,
                MIGRATION_46_47,
                MIGRATION_47_48,
                MIGRATION_48_49,
                MIGRATION_49_50,
                MIGRATION_50_51,
                MIGRATION_51_52,
                MIGRATION_52_53,
                MIGRATION_53_54,
                MIGRATION_54_55,
                MIGRATION_55_56,
                MIGRATION_56_57,
                MIGRATION_57_58,
                MIGRATION_58_59,
                MIGRATION_59_60,
                MIGRATION_60_61,
                MIGRATION_61_62,
                MIGRATION_62_63,
                MIGRATION_63_64,
                MIGRATION_64_65,
                MIGRATION_65_66,
                MIGRATION_66_67,
                MIGRATION_67_68,
                MIGRATION_68_69
            )
            // No fallbackToDestructiveMigration: a missing/failed migration now throws and is routed
            // through provideAppDatabase's recovery (backup + reset + user notice), not a silent
            // Room-internal table drop (S0731).
            .build()
    }

    @Provides
    @Singleton
    fun provideResourceDao(database: AppDatabase): ResourceDao {
        return database.resourceDao()
    }

    @Provides
    @Singleton
    fun provideNetworkCredentialsDao(database: AppDatabase): NetworkCredentialsDao {
        return database.networkCredentialsDao()
    }

    @Provides
    @Singleton
    fun provideFavoritesDao(database: AppDatabase): FavoritesDao {
        return database.favoritesDao()
    }

    @Provides
    @Singleton
    fun provideStreamSourceDao(database: AppDatabase): StreamSourceDao {
        return database.streamSourceDao()
    }

    @Provides
    @Singleton
    fun provideStreamQualityMemoryDao(database: AppDatabase): StreamQualityMemoryDao {
        return database.streamQualityMemoryDao()
    }

    @Provides
    @Singleton
    fun provideStreamUserStateDao(database: AppDatabase): StreamUserStateDao {
        return database.streamUserStateDao()
    }

    @Provides
    @Singleton
    fun provideStreamCollectionDao(database: AppDatabase): StreamCollectionDao {
        return database.streamCollectionDao()
    }

    @Provides
    @Singleton
    fun provideStreamHiddenChannelDao(database: AppDatabase): StreamHiddenChannelDao {
        return database.streamHiddenChannelDao()
    }

    @Provides
    @Singleton
    fun providePlaybackPositionDao(database: AppDatabase): PlaybackPositionDao {
        return database.playbackPositionDao()
    }

    @Provides
    @Singleton
    fun provideThumbnailCacheDao(database: AppDatabase): ThumbnailCacheDao {
        return database.thumbnailCacheDao()
    }

    @Provides
    @Singleton
    fun provideCachedFileListDao(database: AppDatabase): CachedFileListDao {
        return database.cachedFileListDao()
    }

    @Provides
    @Singleton
    fun provideFileMetadataCacheDao(database: AppDatabase): FileMetadataCacheDao {
        return database.fileMetadataCacheDao()
    }

    @Provides
    @Singleton
    fun provideStereoFormatOverrideDao(database: AppDatabase): StereoFormatOverrideDao {
        return database.stereoFormatOverrideDao()
    }

    @Provides
    @Singleton
    fun providePendingRevocationDao(database: AppDatabase): PendingRevocationDao {
        return database.pendingRevocationDao()
    }

    @Provides
    @Singleton
    fun provideScheduledOperationDao(database: AppDatabase): ScheduledOperationDao {
        return database.scheduledOperationDao()
    }

    @Provides
    @Singleton
    fun provideDuplicateHashCacheDao(
        database: AppDatabase
    ): com.sza.fastmediasorter.data.local.db.DuplicateHashCacheDao {
        return database.duplicateHashCacheDao()
    }

    @Provides
    @Singleton
    fun provideStreamingCacheDao(database: AppDatabase): StreamingCacheDao {
        return database.streamingCacheDao()
    }

    @Provides
    @Singleton
    fun provideCachedMediaMetadataExtractor(
        dao: FileMetadataCacheDao
    ): CachedMediaMetadataExtractor = CachedMediaMetadataExtractor(dao)

    @Provides
    @Singleton
    fun provideDeviceProfileDao(database: AppDatabase): DeviceProfileDao {
        return database.deviceProfileDao()
    }

    @Provides
    @Singleton
    fun provideAppLaunchPanelTileDao(database: AppDatabase): AppLaunchPanelTileDao {
        return database.appLaunchPanelTileDao()
    }

    @Provides
    @Singleton
    fun provideLauncherCellDao(database: AppDatabase): LauncherCellDao {
        return database.launcherCellDao()
    }

    @Provides
    @Singleton
    fun provideLauncherJournalDao(database: AppDatabase): LauncherJournalDao {
        return database.launcherJournalDao()
    }

    @Provides
    @Singleton
    fun provideLauncherPinDao(database: AppDatabase): LauncherPinDao {
        return database.launcherPinDao()
    }

    @Provides
    @Singleton
    fun provideLauncherStateDao(database: AppDatabase): LauncherStateDao {
        return database.launcherStateDao()
    }

    @Provides
    @Singleton
    fun provideInstalledAppDao(database: AppDatabase): InstalledAppDao {
        return database.installedAppDao()
    }

    @Provides
    @Singleton
    fun provideLauncherLaunchStatsDao(database: AppDatabase): LauncherLaunchStatsDao {
        return database.launcherLaunchStatsDao()
    }

    @Provides
    @Singleton
    fun provideSensorSeriesDao(database: AppDatabase): SensorSeriesDao {
        return database.sensorSeriesDao()
    }

    @Provides
    @Singleton
    fun provideNetworkMeasurementDao(database: AppDatabase): NetworkMeasurementDao {
        return database.networkMeasurementDao()
    }

    @Provides
    @Singleton
    fun provideLauncherCellConfigDao(database: AppDatabase): LauncherCellConfigDao {
        return database.launcherCellConfigDao()
    }

    @Provides
    @Singleton
    fun provideAutoSortRuleDao(database: AppDatabase): AutoSortRuleDao {
        return database.autoSortRuleDao()
    }
}
