package com.sza.fastmediasorter.wear

import android.app.Application
import android.util.Log
import com.sza.fastmediasorter.wear.core.logging.WearLogTree
import com.sza.fastmediasorter.wear.core.util.WearLocaleManager
import com.sza.fastmediasorter.wear.data.bodysensor.HeartRateSessionManager
import com.sza.fastmediasorter.wear.data.exchange.LegacyWearExchangeStartupMigration
import com.sza.fastmediasorter.wear.data.exchange.WearAppVisibility
import com.sza.fastmediasorter.wear.data.power.WearPowerStateObserver
import com.sza.fastmediasorter.wear.data.wear.WearForegroundWindowHolder
import com.sza.fastmediasorter.wear.domain.repository.WearNowPlayingRepository
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.usecase.DrainPendingVoiceNotesUseCase
import com.sza.fastmediasorter.wear.domain.usecase.RefreshVoiceNoteTitlesUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ReportWearVersionIfChangedUseCase
import com.sza.fastmediasorter.wear.domain.usecase.RequestWearComplicationRefreshUseCase
import com.sza.fastmediasorter.wear.service.helpers.WearExchangeRuntime
import com.sza.fastmediasorter.wear.ui.apps.sos.SosSoundGenerator
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class FastMediaSorterWearApp : Application() {

    @Inject lateinit var preferencesRepository: WearPreferencesRepository

    @Inject lateinit var nowPlayingRepository: Lazy<WearNowPlayingRepository>

    /**
     * S1862: Lazy, so opening the note database is not part of process start - the drain is the only
     * thing here that touches it, and it runs off the main thread a moment later.
     */
    @Inject lateinit var drainPendingVoiceNotesUseCase: Lazy<DrainPendingVoiceNotesUseCase>

    /**
     * S2626: Lazy for the same reason - it reads the note index, and on the usual start the language
     * has not changed, so it must not be a reason to open that database during process start.
     */
    @Inject lateinit var refreshVoiceNoteTitlesUseCase: Lazy<RefreshVoiceNoteTitlesUseCase>

    /**
     * S2536: folds the watch's own charge, the system saver and the synced trigger into one policy
     * level. Its battery observation starts with the first started activity, not with the process.
     */
    @Inject lateinit var powerStateObserver: WearPowerStateObserver

    /**
     * S3110: not `Lazy`. Registering it is the whole cost, and it has to be in place before the first
     * activity resumes, or the first screenshot request after a cold start finds no window.
     */
    @Inject lateinit var foregroundWindowHolder: WearForegroundWindowHolder

    /**
     * S3112: not `Lazy`. Registering it is the whole cost at process start - the manager touches no
     * sensor and opens no database until the first activity is started.
     */
    @Inject lateinit var heartRateSessionManager: HeartRateSessionManager

    /** Not `Lazy`: it must count the first started activity, and registering it is its whole cost. */
    @Inject lateinit var appVisibility: WearAppVisibility

    /** Lazy, so the encrypted entry store it reads is not opened on the main thread during process start. */
    @Inject lateinit var exchangeRuntime: Lazy<WearExchangeRuntime>

    /** Lazy, so the idempotent legacy-to-core migration runs off the main thread before runtime starts. */
    @Inject lateinit var legacyExchangeStartupMigration: Lazy<LegacyWearExchangeStartupMigration>

    /** Lazy, so nothing is built for it on the main thread during process start. */
    @Inject lateinit var requestComplicationRefresh: Lazy<RequestWearComplicationRefreshUseCase>

    /** S5021: Lazy, so the Data Layer client and the settings reads it uses stay off the process-start path. */
    @Inject lateinit var reportVersionIfChanged: Lazy<ReportWearVersionIfChangedUseCase>

    /** Lazy, so the signal's audio half is built off the main thread. */
    @Inject lateinit var sosSoundGenerator: Lazy<SosSoundGenerator>

    /**
     * Outlives every screen by construction: the drain must finish even if the user closes the app
     * while it is running. Never cancelled - an Application has no end short of the process ending.
     *
     * S3851: the handler is the failure boundary for the start-up launches. Complications, tiles and
     * the Data Layer listener all start this process, so an unhandled store read failure (a full disk,
     * a corrupted DataStore file) would otherwise turn each of those starts into a crash. The work is
     * best-effort and retried on the next start; cancellation never reaches a handler.
     */
    private val applicationScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            Timber.e(error, "FastMediaSorterWearApp: start-up work failed")
        }
    )

    override fun onCreate() {
        super.onCreate()

        // S1802: the buffer tree is planted in every build type, not only in debug. Until this ticket
        // the watch planted no tree outside debug at all, so every logging call in a release build had
        // no destination and the "send logs" action would have shipped an empty report.
        val minPriority = if (BuildConfig.DEBUG) RELEASE_MIN_PRIORITY_DEBUG else RELEASE_MIN_PRIORITY
        Timber.plant(WearLogTree(minPriority))

        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }

        registerActivityLifecycleCallbacks(powerStateObserver)
        registerActivityLifecycleCallbacks(foregroundWindowHolder)
        registerActivityLifecycleCallbacks(heartRateSessionManager)
        registerActivityLifecycleCallbacks(appVisibility)

        // S1814: apply persisted app language on startup
        applicationScope.launch(Dispatchers.Main.immediate) {
            try {
                preferencesRepository.appLanguage.firstOrNull()?.let { lang ->
                    WearLocaleManager.applyLocale(this@FastMediaSorterWearApp, lang)
                    // S2626: repairs titles a build that predates the refresh pass left in an
                    // abandoned language. Exits without touching the note index once they match.
                    // S4941: built off the main thread - the drain below builds the same note store
                    // there, and the main thread otherwise waits on its lock.
                    val refreshTitles = withContext(Dispatchers.IO) {
                        refreshVoiceNoteTitlesUseCase.get()
                    }
                    refreshTitles.invoke(lang)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                Timber.w(e, "FastMediaSorterWearApp: Failed to initialize app locale")
            }
        }

        // S1862: the second of the two drain triggers. The listener service covers the phone coming
        // back while the app is closed; this one covers the watch having been restarted since, which
        // leaves no capability change to observe.
        applicationScope.launch { drainPendingVoiceNotesUseCase.get().invoke() }

        // S2047: reset live playback flag on startup so a killed process doesn't leave stale complication state
        applicationScope.launch { nowPlayingRepository.get().clearPlayingFlag() }

        // A siren whose process was killed left the alarm volume at full.
        applicationScope.launch { sosSoundGenerator.get().restoreInterrupted(this@FastMediaSorterWearApp) }

        applicationScope.launch {
            legacyExchangeStartupMigration.get().runIfNeeded()
            exchangeRuntime.get().start()
        }

        // S4939: a button whose tap record the system dropped heals at the next process start.
        applicationScope.launch { requestComplicationRefresh.get().restoreDroppedTapActions() }

        // S5021: a freshly updated watch build tells the phone its version without waiting for a sync.
        applicationScope.launch { reportVersionIfChanged.get().invoke() }

        Timber.d("FastMediaSorter Wear OS app started")
    }

    private companion object {
        /** Release keeps warnings and errors only, matching what the phone persists in release. */
        const val RELEASE_MIN_PRIORITY = Log.WARN

        /** Debug retains everything the app emits, so a reproduction on a test watch is complete. */
        const val RELEASE_MIN_PRIORITY_DEBUG = Log.VERBOSE
    }
}
