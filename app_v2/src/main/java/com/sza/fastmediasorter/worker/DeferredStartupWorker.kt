package com.sza.fastmediasorter.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.sza.fastmediasorter.core.init.AppStartupInitializer
import com.sza.fastmediasorter.core.init.DefaultPlayerStateBootstrapper
import com.sza.fastmediasorter.core.launcher.LauncherRoleManager
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.transfer.TempFileManager
import com.sza.fastmediasorter.domain.usecase.BackfillSmbCredentialShareNameUseCase
import com.sza.fastmediasorter.domain.usecase.PruneWatchLocalFavoritesUseCase
import com.sza.fastmediasorter.domain.usecase.apps.RefreshInstalledAppsUseCase
import com.sza.fastmediasorter.domain.usecase.streams.MigrateStreamShortcutsUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ProtectBroadcastEndpointSecretsUseCase
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import timber.log.Timber

/**
 * Best-effort Phase 06 startup maintenance worker.
 *
 * Finite cleanup/migration tasks run sequentially here. The ConnectionThrottleManager collector is
 * bootstrapped indirectly through [AppStartupInitializer.runDeferredStartupTasks], which launches
 * that long-lived settings flow into the application scope exactly once.
 */
@Suppress("LongParameterList") // one Lazy per startup task; each is a distinct use case the sequence runs once
@HiltWorker
class DeferredStartupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val appStartupInitializer: dagger.Lazy<AppStartupInitializer>,
    private val settingsRepository: dagger.Lazy<SettingsRepository>,
    private val tempFileManager: dagger.Lazy<TempFileManager>,
    private val backfillSmbCredentialShareNameUseCase: dagger.Lazy<BackfillSmbCredentialShareNameUseCase>,
    private val refreshInstalledApps: dagger.Lazy<RefreshInstalledAppsUseCase>,
    private val migrateStreamShortcuts: dagger.Lazy<MigrateStreamShortcutsUseCase>,
    private val pruneWatchLocalFavorites: dagger.Lazy<PruneWatchLocalFavoritesUseCase>,
    private val protectBroadcastEndpointSecrets: dagger.Lazy<ProtectBroadcastEndpointSecretsUseCase>,
    private val launcherRoleManager: dagger.Lazy<LauncherRoleManager>,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // S1323: no "clear-failed-video-cache" task here. VideoExtractionFailurePersistence exists
        // to survive restarts - it stamps every entry and expires it after seven days - and wiping
        // it on every launch made that storage dead weight: a video whose frame extraction timed
        // out (10 s per file over SFTP) paid the same timeout again on the next start. The reset
        // now happens only on an explicit refresh gesture.
        runTask("cleanup-old-temp-files") {
            tempFileManager.get().cleanupOldTempFiles(24 * 60 * 60 * 1000L)
        }
        // S3161: idempotent and finite, so it needs no "already done" flag - a second run reads the
        // favourites table once and finds nothing to delete.
        runTask("prune-watch-local-favorites") {
            pruneWatchLocalFavorites.get().invoke()
        }
        // S4675: idempotent like the task above; rows saved before relay keys were sealed are moved behind the
        // device's box here, not at first play, so a broadcast nobody opens is protected as well.
        runTask("protect-broadcast-endpoint-secrets") {
            protectBroadcastEndpointSecrets.get().invoke()
        }
        runTask("backfill-smb-credential-share-name") {
            backfillSmbCredentialShareNameUseCase.get().invoke()
        }
        runTask("default-player-state-bootstrap") {
            DefaultPlayerStateBootstrapper.apply(
                applicationContext,
                settingsRepository.get(),
                launcherRoleManager.get(),
            )
        }
        // S1650: the cache-status log and the Glide warm-up moved to AppStartupInitializer.warmGlide(),
        // launched from Application.onCreate. S1480 put them here, but this worker starts thirty seconds
        // after launch, so the first thumbnail grid always built Glide on the main thread first.
        runTask("run-app-startup-initializer-deferred-tasks") {
            appStartupInitializer.get().runDeferredStartupTasks()
        }
        // S1471: ahead of the app-cache seed below, which is the slowest task here - a shortcut the user
        // may tap at any moment should not wait behind it.
        runTask("migrate-stream-shortcuts") {
            migrateStreamShortcuts.get().invoke()
        }
        // S1401: last, and here rather than in AppStartupInitializer - this is the deferred-work host,
        // and the cache must be filled before the user asks for a list, not while they wait for one.
        runTask("seed-installed-app-cache") {
            refreshInstalledApps.get().refreshIfStale()
        }
        return Result.success()
    }

    companion object {
        const val WORK_NAME = "deferred_startup"

        /**
         * One task of the sequence. A real failure is logged and the sequence moves on; cancellation
         * is rethrown, so a stopped worker neither starts its remaining tasks nor reports success -
         * every task is idempotent, and the next enqueued run picks up whatever this one skipped.
         * The catch is broad on purpose: one task's unknown failure must not starve the ones after it.
         */
        @Suppress("TooGenericExceptionCaught")
        internal suspend fun runTask(label: String, block: suspend () -> Unit) {
            try {
                block()
                Timber.i("DeferredStartupWorker: completed %s", label)
            } catch (e: Exception) {
                e.errorUnlessCancellation("DeferredStartupWorker: failed %s", label)
            }
        }
    }
}