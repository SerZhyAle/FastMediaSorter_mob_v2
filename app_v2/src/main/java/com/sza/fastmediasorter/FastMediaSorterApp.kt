package com.sza.fastmediasorter

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.StrictMode
import androidx.core.os.ConfigurationCompat
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.bumptech.glide.Glide
import com.google.android.material.color.DynamicColors
import com.sza.fastmediasorter.core.apps.InstalledAppsChangeWatcher
import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.core.cache.TranslationCacheManager
import com.sza.fastmediasorter.core.debug.DebugToolsBridge
import com.sza.fastmediasorter.core.debug.StrictModeReportingCanary
import com.sza.fastmediasorter.core.debug.StrictModeViolationFilter
import com.sza.fastmediasorter.core.debug.StrictModeViolationReport
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.init.AppStartupInitializer
import com.sza.fastmediasorter.core.init.FirstFrameSignal
import com.sza.fastmediasorter.core.init.StartupWindowTimer
import com.sza.fastmediasorter.core.logging.LoggingHelper
import com.sza.fastmediasorter.core.memory.MemoryCheckpoint
import com.sza.fastmediasorter.core.memory.MemoryProbe
import com.sza.fastmediasorter.core.screencapture.ScreenGestureOverlayStartupCoordinator
import com.sza.fastmediasorter.core.util.AnimationPolicy
import com.sza.fastmediasorter.core.util.CacheStatusHelper
import com.sza.fastmediasorter.core.util.GmsAvailabilityChecker
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.data.network.ConnectionThrottleManager
import com.sza.fastmediasorter.data.network.glide.NetworkFileDataFetcher
import com.sza.fastmediasorter.domain.model.SensitiveSetting
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.PushWearClockStyleUseCase
import com.sza.fastmediasorter.domain.usecase.PushWearFaceSlotsUseCase
import com.sza.fastmediasorter.domain.usecase.PushWearSendToReceiversUseCase
import com.sza.fastmediasorter.domain.usecase.PushWearStreamPinsUseCase
import com.sza.fastmediasorter.worker.DeferredStartupWorker
import com.sza.fastmediasorter.worker.WorkManagerScheduler
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * S2750: open for exactly one subclass, the Robolectric test application in `src/test`, which grants
 * the synthetic `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` before this class registers its receivers.
 * Nothing in production extends it, and no behaviour here depends on the modifier.
 */
@HiltAndroidApp
open class FastMediaSorterApp : Application(), Configuration.Provider {

    companion object {
        // Static context for Glide ModelLoader factory (needed for Hilt EntryPoint access)
        lateinit var appContext: Context
            private set

        private const val ENABLE_DEBUG_STRICT_MODE = true
        private const val SETTINGS_HASH_INITIAL = 17
        private const val SETTINGS_HASH_MULTIPLIER = 31

        // Field-name fragments that mark a value as a credential / token.
        // Matched case-insensitively against lowercase AppSettings field names.
        // Extend (don't replace) when AppSettings gains a new credential-like field.
        private val SECRET_FIELD_HINTS = listOf(
            "password", "secret", "token", "apikey", "credential",
        )
    }
    
    // S0194: 13 Application-level singletons wrapped in dagger.Lazy<T> so Hilt
    // defers their construction until first .get(). The 4 fields below that
    // synchronously register lifecycle observers / OS callbacks in onCreate
    // intentionally stay eager - they are addressed separately by S0195.
    @Inject
    lateinit var workManagerScheduler: dagger.Lazy<WorkManagerScheduler>

    @Inject
    lateinit var workerFactory: dagger.Lazy<HiltWorkerFactory>

    @Inject
    lateinit var settingsRepository: dagger.Lazy<SettingsRepository>

    /** S2776: starts the collector that keeps the flashlight shade shortcut level with its setting. */
    @Inject
    lateinit var flashlightShortcutCoordinator:
        dagger.Lazy<com.sza.fastmediasorter.core.notification.FlashlightShortcutCoordinator>

    /** S4545: republishes the app-icon shortcuts when a program switch changes what the menu may show. */
    @Inject
    lateinit var appShortcutsRefreshCoordinator:
        dagger.Lazy<com.sza.fastmediasorter.core.AppShortcutsRefreshCoordinator>

    /** S4116: receives casts from the user's other devices while an exchange server is the outgoing one. */
    @Inject
    lateinit var exchangeCastCoordinator:
        dagger.Lazy<com.sza.fastmediasorter.domain.exchange.ExchangeCastCoordinator>

    /** Answers commands from the account's other devices that arrive on the same control streams. */
    @Inject
    lateinit var remoteCommandCoordinator:
        dagger.Lazy<com.sza.fastmediasorter.domain.exchange.RemoteCommandCoordinator>

    /** FMSAND-5693: answers sealed schedule-v1 requests arriving on the exchange control streams. */
    @Inject
    lateinit var remoteScheduleCoordinator:
        dagger.Lazy<com.sza.fastmediasorter.domain.exchange.RemoteScheduleCoordinator>

    /** S4572: syncs the notes when the notes entry connects and when the server pushes `notes_changed`. */
    @Inject
    lateinit var notesSyncTriggerManager:
        dagger.Lazy<com.sza.fastmediasorter.domain.exchange.NotesSyncTriggerManager>

    /** STREAM-MARKS-SYNC: syncs pinned and favourite stream channels automatically when an account is on. */
    @Inject
    lateinit var streamMarksSyncManager:
        dagger.Lazy<com.sza.fastmediasorter.domain.streams.StreamMarksSyncManager>

    /** FMSAND-5621: receives sealed `file-inbox` transfers on connect, `file-arrived`, and periodic sync. */
    @Inject
    lateinit var exchangeFileInboxCoordinator:
        dagger.Lazy<com.sza.fastmediasorter.domain.exchange.ExchangeFileInboxCoordinator>

    /** S4225: resumes the phone's sharing each time the app comes to the foreground, launcher mode included. */
    @Inject
    lateinit var sftpServerResumeCoordinator:
        dagger.Lazy<com.sza.fastmediasorter.data.remote.sftp.server.SftpServerResumeCoordinator>

    /** S4231: the Drive channels shared poll and its opt-in background worker follow the channel switches. */
    @Inject
    lateinit var driveChannelScheduler:
        dagger.Lazy<com.sza.fastmediasorter.worker.DriveChannelBackgroundScheduler>

    @Inject
    lateinit var playbackPositionRepository: dagger.Lazy<com.sza.fastmediasorter.domain.repository.PlaybackPositionRepository>

    @Inject
    lateinit var thumbnailCacheRepository: dagger.Lazy<com.sza.fastmediasorter.domain.repository.ThumbnailCacheRepository>

    @Inject
    lateinit var resourceRepository: dagger.Lazy<com.sza.fastmediasorter.domain.repository.ResourceRepository>

    // S0869: dereferenced by the onCreate IO warm-up so Room's open + migration ladder run off the
    // main thread, ahead of MainActivity's ViewModel-construction DB touch. Lazy so the field itself
    // does not force provideAppDatabase() during Hilt field injection on the main thread.
    @Inject
    lateinit var appDatabase: dagger.Lazy<com.sza.fastmediasorter.data.local.db.AppDatabase>

    // S4484: dereferenced by the onCreate IO warm-up so its preference file is loaded before
    // MainActivity's cold-start redirect check reads it on the main thread.
    @Inject
    lateinit var launcherStartWindowManager:
        dagger.Lazy<com.sza.fastmediasorter.core.launcher.LauncherStartWindowManager>

    @Inject
    lateinit var unifiedCache: dagger.Lazy<com.sza.fastmediasorter.core.cache.UnifiedFileCache>

    /** S0200 Phase 05: run-once legacy auth-state wipe. Injected via Hilt; called from onCreate. */
    @Inject
    lateinit var s0200AuthStateWipe: dagger.Lazy<com.sza.fastmediasorter.data.migration.S0200AuthStateWipe>

    /** S2101: restores sign-in state carried over from a previous device. Called off the main thread. */
    @Inject
    lateinit var restoreTransferredSignIn:
        dagger.Lazy<com.sza.fastmediasorter.domain.identity.transfer.RestoreTransferredSignInUseCase>

    /** S0386 Phase 13: run-once de-bundle upgrade reconciliation (force-OFF un-installed toggles). */
    @Inject
    lateinit var s0386UpgradeReconciliation: dagger.Lazy<com.sza.fastmediasorter.data.migration.S0386UpgradeReconciliation>

    /** S0981: run-once flip of linkAutoDownloadOpenInPlayer from the old ON default to OFF. */
    @Inject
    lateinit var s0981OpenInPlayerDefaultOff:
        dagger.Lazy<com.sza.fastmediasorter.data.migration.S0981OpenInPlayerDefaultOff>

    @Inject
    lateinit var cachedFileListRepository: dagger.Lazy<com.sza.fastmediasorter.data.repository.CachedFileListRepository>

    // S0195: the four network lifecycle hooks (NetworkStateMonitor / SmbConnectionManager /
    // SmbBackgroundLifecycleManager / NetworkLifecycleObserver) used to be @Inject'd here and
    // started in onCreate. They are now bootstrapped lazily by NetworkLifecycleBootstrapper
    // on first real remote use - see data.network.lifecycle.NetworkLifecycleBootstrapper.

    @Inject
    lateinit var tempFileManager: dagger.Lazy<com.sza.fastmediasorter.domain.transfer.TempFileManager>

    @Inject
    lateinit var renameVirtualResourcesUseCase: dagger.Lazy<com.sza.fastmediasorter.domain.usecase.RenameVirtualResourcesUseCase>

    @Inject
    lateinit var backfillSmbCredentialShareNameUseCase: dagger.Lazy<com.sza.fastmediasorter.domain.usecase.BackfillSmbCredentialShareNameUseCase>

    @Inject
    lateinit var inputBindingRepository: dagger.Lazy<com.sza.fastmediasorter.data.input.InputBindingRepository>

    @Inject
    lateinit var defaultsMapLoader: dagger.Lazy<com.sza.fastmediasorter.data.input.DefaultsMapLoader>

    // S0207 Phase 01: memory observability channel - emitted at fixed lifecycle anchors.
    // Direct (non-Lazy) injection: used at end of onCreate, before any background work runs.
    @Inject
    lateinit var memoryProbe: MemoryProbe

    @Inject
    lateinit var startupInitializer: dagger.Lazy<AppStartupInitializer>

    // S2149: publishes the phone's pinned stream set to the watch for the life of the process.
    // Field-injected here rather than added to AppStartupInitializer, whose constructor already sits
    // at detekt's parameter ceiling with twelve arguments.
    @Inject
    lateinit var pushWearStreamPins: dagger.Lazy<PushWearStreamPinsUseCase>

    // S2142: publishes the «Send to..» receiver list to the watch for the life of the process.
    // Beside the S2149 publisher above and started from the same place for the same reason: the
    // receiver toggles live on a settings screen that must not have to know a watch exists.
    @Inject
    lateinit var pushWearSendToReceivers: dagger.Lazy<PushWearSendToReceiversUseCase>

    // S3557: publishes the launcher clock dial and wallpaper style to the watch face. Beside the two
    // publishers above for the S2149 reason - AppStartupInitializer's constructor is at detekt's ceiling.
    @Inject
    lateinit var pushWearClockStyle: dagger.Lazy<PushWearClockStyleUseCase>

    // S3558: publishes what each watch face button is set to. Beside the clock-style publisher for its
    // reason - AppStartupInitializer's constructor is at detekt's ceiling.
    @Inject
    lateinit var pushWearFaceSlots: dagger.Lazy<PushWearFaceSlotsUseCase>

    // S3220: names the end of a camera session served to the watch. Field-injected beside the two
    // publishers above for the S2149 reason - AppStartupInitializer's constructor is at detekt's ceiling.
    @Inject
    lateinit var announceWatchCameraSessionEnd:
        dagger.Lazy<com.sza.fastmediasorter.broadcast.AnnounceWatchCameraSessionEndUseCase>

    // S3764: publishes the paired phone's battery charge to the watch face. Field-injected beside the
    // publishers above for the S2149 reason - AppStartupInitializer's constructor is at detekt's ceiling.
    @Inject
    lateinit var phoneBatteryReportSender:
        dagger.Lazy<com.sza.fastmediasorter.domain.repository.PhoneBatteryReportSender>

    // S2745: package installs and updates reach a runtime receiver only, so this registration is what
    // keeps the all-apps list, the quick-launch panel and the desktop from going stale. Field-injected
    // here for the S2149 reason above - AppStartupInitializer's constructor sits at detekt's ceiling.
    @Inject
    lateinit var installedAppsChangeWatcher: InstalledAppsChangeWatcher

    @Inject
    lateinit var screenGestureOverlayStartupCoordinator: dagger.Lazy<ScreenGestureOverlayStartupCoordinator>

    // S0213 Pillar B: OOM-safe wrapper installed into media3 logging at process start so a
    // near-OOM stacktrace stringification cannot itself become a fatal crash.
    @Inject
    lateinit var media3Logger: com.sza.fastmediasorter.core.logging.Media3OomSafeLogger

    // S0213 Pillar C: release-safe signal channel wired into MemoryEnduranceTracker at process
    // start so verdict=FAIL / drift ≥ 50 % events reach the player UI in production builds.
    @Inject
    lateinit var memoryDegradationSignal: com.sza.fastmediasorter.core.memory.MemoryDegradationSignal

    // S0439: program-wide screen-rotation policy applier; registered as ActivityLifecycleCallbacks in onCreate.
    @Inject
    lateinit var appOrientationManager: com.sza.fastmediasorter.core.orientation.AppOrientationManager

    @Inject
    lateinit var appKeepScreenAwakeManager: com.sza.fastmediasorter.core.ui.AppKeepScreenAwakeManager

    // S4544: refuses a switched-off programs screen however it was reached; registered in onCreate.
    @Inject
    lateinit var programScreenGuardManager: com.sza.fastmediasorter.core.ui.ProgramScreenGuardManager

    // S2536: folds the charge, the system saver and the user's trigger into one policy level.
    // Injected directly: onCreate registers it as activity callbacks on every process start, so it
    // is always built here; its battery observation still starts only with the first started activity.
    @Inject
    lateinit var powerStateObserver: com.sza.fastmediasorter.core.power.PowerStateObserver

    // Held only so onTerminate can cancel the singletons' settings collectors started on it.
    @Inject
    @ApplicationScope
    lateinit var injectedApplicationScope: CoroutineScope

    // Application-scoped coroutine for background initialization
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Both app-lifetime scopes, so an emulated process can wait for their cancelled work to end. */
    internal val backgroundScopes: List<CoroutineScope>
        get() = if (::injectedApplicationScope.isInitialized) {
            listOf(applicationScope, injectedApplicationScope)
        } else {
            listOf(applicationScope)
        }

    // S4206: eagerly initialized to eliminate lazy delegate overhead and avoid NPE risk
    // during concurrent early startup.
    private val firstFrameSignal = FirstFrameSignal()
    
    // Track if app is in foreground
    @Volatile
    private var isInForeground = false

    @Volatile
    private var gestureOverlayRestoreScheduled = false

    override fun onCreate() {
        // Every ContentProvider has run by now; super.onCreate() below is Hilt's field injection.
        StartupWindowTimer.markOnCreateEnter()
        super.onCreate()
        StartupWindowTimer.markInjected()

        // S0213 Pillar B: install OOM-safe media3 logger BEFORE any media3 component is touched.
        // Timber was planted earlier in attachBaseContext via LoggingHelper.initialize(), so the
        // fallback Timber.w in the logger has a working sink.
        androidx.media3.common.util.Log.setLogger(media3Logger)
        Timber.i("FastMediaSorterApp: media3 OOM-safe logger installed")

        // Every startup step below opens the database or writes files; on a full partition each one
        // crashes the process, so the app runs nothing more and MainActivity shows the storage-full screen.
        if (com.sza.fastmediasorter.core.storage.StorageFullGate.probe(this)) {
            Timber.w("FastMediaSorterApp: storage full, startup work skipped")
            return
        }

        // S0869: warm-open Room off the main thread at the very start of onCreate. The first .get()
        // runs provideAppDatabase() - SQLite open + the full 1..38 migration ladder - so doing that
        // dereference here on Dispatchers.IO keeps it off MainActivity's main-thread ViewModel-
        // construction path. Deliberately NOT gated on firstFrameSignal (which only fires after
        // onCreate); the point is to start before MainActivity.onCreate touches the DB. The S0731
        // corruption-recovery contract inside provideAppDatabase is unchanged. Residual race accepted
        // (a main-thread .get() that still beats this warm-up blocks on the @Singleton lock) - S0869 §3.
        applicationScope.launch(Dispatchers.IO) {
            try {
                appDatabase.get()
            } catch (e: Exception) {
                // provideAppDatabase already owns backup+reset+notice recovery (S0731); this guard only
                // stops a genuine rebuild failure from crashing the process via the warm-up coroutine.
                Timber.e(e, "FastMediaSorterApp: Room warm-up failed")
            }
        }

        // S4484: MainActivity.onCreate decides the desktop-start redirect from a SharedPreferences flag,
        // and the first read of that file is a disk read on whichever thread asks. Loading it here, off
        // the main thread and not gated on firstFrameSignal, leaves the main-thread read memory-only.
        // Residual race accepted, as in the Room warm-up above - a main-thread read that still gets
        // there first waits for the load itself.
        applicationScope.launch(Dispatchers.IO) {
            launcherStartWindowManager.get().preload()
        }

        // S2250 / S2536: the only subscription that reaches AnimationPolicy in the process. Every
        // animation site reads the policy synchronously instead of carrying its own wiring, so this
        // collector is what makes that read cheap enough for a draw path. Started here rather than
        // behind firstFrameSignal because the first screen's own transition asks.
        //
        // S2536 moved the source from the raw setting to PowerStateObserver, which already folds the
        // setting together with the charge and the system saver. There is deliberately only one
        // writer: two collectors racing for the same field would have no rule about which wins.
        applicationScope.launch(Dispatchers.IO) {
            // No distinctUntilChanged: a StateFlow already conflates, and applying it here is a
            // deprecated no-op. AnimationPolicy.update ignores a repeat of the current level anyway,
            // which is what keeps the listeners below from firing on every battery tick.
            powerStateObserver.decision.collect { decision -> AnimationPolicy.update(decision) }
        }

        // S2776: the shade shortcut for the camera flashlight follows one setting, and this is where
        // its collector starts. Off the main thread because the first read opens the settings store.
        applicationScope.launch(Dispatchers.IO) {
            flashlightShortcutCoordinator.get().start()
        }
        applicationScope.launch(Dispatchers.IO) {
            appShortcutsRefreshCoordinator.get().start()
        }
        applicationScope.launch(Dispatchers.IO) {
            exchangeCastCoordinator.get().start()
            remoteCommandCoordinator.get().start()
            remoteScheduleCoordinator.get().start()
        }
        applicationScope.launch(Dispatchers.IO) {
            notesSyncTriggerManager.get().start()
            streamMarksSyncManager.get().start()
            exchangeFileInboxCoordinator.get().start()
        }
        applicationScope.launch(Dispatchers.IO) {
            sftpServerResumeCoordinator.get().start()
        }
        applicationScope.launch(Dispatchers.IO) {
            driveChannelScheduler.get().start()
        }

        // S0213 Pillar C: connect the release-safe degradation signal to MemoryEnduranceTracker so
        // verdict=FAIL events reach the player UI even in non-DEBUG builds.
        com.sza.fastmediasorter.core.debug.MemoryEnduranceTracker.wireDegradationSignal(memoryDegradationSignal)

        // S0328: apply the saved app color theme (Auto/Light/Dark) before any Activity inflates.
        com.sza.fastmediasorter.core.theme.ColorThemePrefs.applySavedMode(this)

        // Material You: apply wallpaper-based dynamic colors on Android 12+
        DynamicColors.applyToActivitiesIfAvailable(this)

        if (BuildConfig.DEBUG) {
            DebugToolsBridge.install(this)
        }

        setupDebugStrictMode()
        // S4884: the probe is binder IPC into PackageManager and Play Services. A process cold-started
        // for a WorkManager job runs this onCreate inside the service-start ANR window, so the check
        // never runs on the main thread. The cached status stays OK until it lands, which only delays
        // the advisory snackbar in BaseActivity.
        applicationScope.launch(Dispatchers.IO) {
            GmsAvailabilityChecker.check(this@FastMediaSorterApp)
        }

        // Initialize static context for Glide ModelLoader
        appContext = applicationContext
        
        // Monitor app lifecycle to optimize background behavior
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                // All activities stopped - app fully in background
                isInForeground = false
                Timber.d("App moved to BACKGROUND - optimizing resources")
                onAppBackgrounded()
            }
            
            override fun onStart(owner: LifecycleOwner) {
                // At least one activity visible - app in foreground
                isInForeground = true
                Timber.d("App moved to FOREGROUND")
                onAppForegrounded()
                scheduleGestureOverlayRestore()
                firstFrameSignal.signal()
            }
        })

        // S0439: apply the program-wide screen-rotation policy to every non-self-managed activity.
        registerActivityLifecycleCallbacks(appOrientationManager)
        registerActivityLifecycleCallbacks(appKeepScreenAwakeManager)
        registerActivityLifecycleCallbacks(programScreenGuardManager)
        registerActivityLifecycleCallbacks(powerStateObserver)
        // S0943: decorate the focused view in-place with the D-pad/TV focus outline on every Activity
        // window (opt-out via FocusDecorationExcluded); one controller per window, hidden in touch mode.
        registerActivityLifecycleCallbacks(
            com.sza.fastmediasorter.core.ui.focus.FocusDecorationActivityCallbacks(),
        )
        registerActivityLifecycleCallbacks(blankMsalRedirectFinisher)
        // S0195: SMB / protocol-neutral lifecycle observers are now registered lazily by
        // NetworkLifecycleBootstrapper on first remote use - formerly attached eagerly here.

        // Apply saved locale - SharedPreferences read already wrapped in StrictModeHelper
        LocaleHelper.applyLocale(this)
        // Below API 33 AppCompat forgets its locale when the process ends; hand the stored choice back
        // before the first activity is created.
        LocaleHelper.restoreForAppCompat(this)
        // Note: logging initialized early in attachBaseContext to capture startup crashes
        
        // Cast SDK is initialised lazily by CastController.init() (S0403 seam; GMS-backed
        // CastMediaManagerImpl in the castEnabled source set) when a player opens, not here.
        // Eager init loaded the cast.framework.dynamite module on every cold start - even on sessions
        // that never open a player - which both slowed startup and exposed the process to GMS forcing
        // a SIG 9 restart when it hot-swaps that dynamite module. The only thing lost is warm device
        // discovery before the first cast tap; the controller already creates the singleton on demand.

        Timber.d("FastMediaSorter v2 initialized with locale: ${LocaleHelper.getLanguage(this)}")

        // S1153: hasPreviousCrash() lists the log dir off disk. It only gates the warning log below
        // (nothing synchronous depends on it), so read it on IO instead of blocking Application.onCreate
        // on the main thread.
        applicationScope.launch(Dispatchers.IO) {
            if (LoggingHelper.hasPreviousCrash()) {
                Timber.w("=== PREVIOUS SESSION ENDED WITH A CRASH - use 'Export debug logs' to collect reports ===")
            }
        }

        // Keep only the genuinely early startup work here. Heavier maintenance tasks move behind
        // the shared first-frame/deferred-worker gate so cold start stays off the critical path.
        startupInitializer.get().initialize()

        // S2745: one registerReceiver call, on the eager path because an install that happens before
        // it lands stays invisible until the next start.
        installedAppsChangeWatcher.start()

        // S2149: the watch raises phone-pinned streams, which only works while the phone republishes
        // the set as it changes. Started from here rather than from a screen because pinning happens
        // on several screens and none of them should have to know a watch exists. Dereferenced inside
        // the coroutine so a phone with no watch paired never builds the Data Layer graph on the main
        // thread at startup.
        applicationScope.launch {
            runCatching { pushWearStreamPins.get().observeAndPush(applicationScope) }
                .onFailure { Timber.e(it, "Wear stream-pins publisher not started") }
        }

        // S2142: the watch offers the receivers the owner switched on here, which only works while
        // the phone republishes the list as those toggles change. Started here rather than from the
        // settings screen for the reason above it, and dereferenced inside the coroutine so a phone
        // with no watch paired never builds the Data Layer graph on the main thread at startup.
        applicationScope.launch {
            runCatching { pushWearSendToReceivers.get().observeAndPush(applicationScope) }
                .onFailure { Timber.e(it, "Wear send-to receivers publisher not started") }
        }

        // S3557: the desktop gadget and the dim clock gesture both change the dial, and neither should
        // have to know a watch exists. Dereferenced inside the coroutine for the reason above.
        applicationScope.launch {
            runCatching { pushWearClockStyle.get().observeAndPush(applicationScope) }
                .onFailure { Timber.e(it, "Wear clock style publisher not started") }
        }

        // S3558: the companion window only writes the record, so the watch face follows the record from
        // here whether or not that window is open. Dereferenced inside the coroutine for the reason above.
        applicationScope.launch {
            runCatching { pushWearFaceSlots.get().observeAndPush(applicationScope) }
                .onFailure { it.errorUnlessCancellation("Wear face slots publisher not started") }
        }

        // S3764: the watch face shows the paired phone's charge, which only works while the phone
        // republishes the report as its battery changes. Started from here rather than from a screen
        // because a battery tick happens everywhere and no screen should have to know a watch exists.
        // Dereferenced inside the coroutine for the reason above: a flavor with no watch must not
        // build the Data Layer graph on the main thread at startup.
        applicationScope.launch {
            runCatching { phoneBatteryReportSender.get().observeAndPush(applicationScope) }
                .onFailure { it.errorUnlessCancellation("Wear phone battery sender not started") }
        }

        // S3220: a broadcast can end while no screen is alive - the owner stops it from the tile, or the
        // capture dies - so the process is the only owner this collector can have. Dereferenced inside
        // the coroutine for the reason above: a flavor with no watch must not build the Data Layer graph
        // on the main thread at startup.
        applicationScope.launch {
            runCatching { announceWatchCameraSessionEnd.get().observe() }
                .onFailure { it.errorUnlessCancellation("Watch camera session-end announcer not started") }
        }

        // S1650: build Glide off the main thread. Deliberately NOT gated on firstFrameSignal, unlike
        // every launch below it - the first image load can happen on the very first screen, and that
        // load is exactly what this warm-up has to beat. It waits internally for the cache-size mirror
        // write started by initialize() above.
        applicationScope.launch(Dispatchers.IO) {
            startupInitializer.get().warmGlide()
        }

        // S2627: translate the persisted folder names to the current language. Ungated for the same
        // reason as the warm-up above: the resource list IS the first screen, so a pass that waited
        // for the first frame would be racing the very thing it has to correct. It ran from the
        // thirty-second DeferredStartupWorker until this ticket, which is why a language switch left
        // the list in the previous language until long after the user had read it.
        applicationScope.launch(Dispatchers.IO) {
            startupInitializer.get().renameVirtualResources()
        }

        // S4702: the pass above runs once per process, and a live language switch keeps the process.
        // The collector re-runs it for every later switch; it never completes, so it owns its own launch.
        applicationScope.launch(Dispatchers.IO) {
            startupInitializer.get().observeLanguageChanges()
        }

        applicationScope.launch(Dispatchers.IO) {
            firstFrameSignal.await(timeoutMs = 60_000)
            com.sza.fastmediasorter.core.cache.TranslationCacheManager.clearAll()
        }

        applicationScope.launch(Dispatchers.IO) {
            firstFrameSignal.await(timeoutMs = 60_000)
            logAppStartupInfo()
        }

        // S0200 Phase 05: legacy auth-state wipe - idempotent, runs once after upgrade then no-ops.
        applicationScope.launch(Dispatchers.IO) {
            firstFrameSignal.await(timeoutMs = 60_000)
            s0200AuthStateWipe.get().runIfNeeded()
            // S2101: restore sign-in state carried from a previous device. Sequenced AFTER the wipe
            // inside the same coroutine rather than launched beside it, deliberately - the wipe
            // clears the primary binding, so on a first launch that is both an upgrade and a
            // migration, a concurrent restore would race it and lose about half the time. Off the
            // main thread and behind firstFrameSignal, so it costs the first frame nothing.
            restoreTransferredSignIn.get().invoke()
        }

        // S0386 Phase 13: reconcile OCR/translation toggles after the de-bundle upgrade - run once,
        // idempotent, no downloads. Forces OFF a toggle that is ON but whose set is not installed.
        applicationScope.launch(Dispatchers.IO) {
            firstFrameSignal.await(timeoutMs = 60_000)
            s0386UpgradeReconciliation.get().runIfNeeded()
        }

        // S0981: run-once flip of linkAutoDownloadOpenInPlayer from the old ON default to OFF -
        // the field's code default changed but pre-existing installs already persisted `true`.
        applicationScope.launch(Dispatchers.IO) {
            firstFrameSignal.await(timeoutMs = 60_000)
            s0981OpenInPlayerDefaultOff.get().runIfNeeded()
        }

        // Phase 06: anchor startup scheduling on the shared first-frame signal instead of a
        // hard-coded delay so every deferred startup path follows the same gate.
        applicationScope.launch(Dispatchers.IO) {
            try {
                firstFrameSignal.await(timeoutMs = 60_000)
                val settings = settingsRepository.get().getSettings().first()
                logSettingsInfo(settings)
                // Sync the synchronous SP mirror so the player picks the right controls layout
                // on first inflate after upgrade from a build that didn't write the SP file yet.
                com.sza.fastmediasorter.ui.player.helpers.PlayerLayoutModePrefs.setCompact(
                    this@FastMediaSorterApp,
                    settings.useCompactElements
                )
                // S0328: keep the synchronous color-theme mirror in sync with the authoritative
                // DataStore value (covers upgrades / settings import where the mirror is stale).
                // Re-applying the mode here fixes the current process too; otherwise a stale mirror
                // can keep the UI light until the user fully kills the process.
                val normalizedColorTheme = com.sza.fastmediasorter.core.theme.ColorThemePrefs
                    .normalizeValue(settings.colorTheme)
                com.sza.fastmediasorter.core.theme.ColorThemePrefs.setMode(
                    this@FastMediaSorterApp,
                    normalizedColorTheme
                )
                kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                    com.sza.fastmediasorter.core.theme.ColorThemePrefs.applyMode(normalizedColorTheme)
                }
                // S0194: dereference Lazy<WorkManagerScheduler> once per coroutine entry.
                val scheduler = workManagerScheduler.get()
                if (settings.enableBackgroundSync) {
                    scheduler.scheduleResourcesSync(
                        settings.backgroundSyncIntervalHours.toLong()
                    )
                    Timber.i("FastMediaSorterApp: Background resource sync scheduled (${settings.backgroundSyncIntervalHours}h)")
                } else {
                    // Ensure legacy scheduled work is cleaned up on first launch after update
                    scheduler.cancelResourcesSync()
                    Timber.d("FastMediaSorterApp: Background sync is disabled, skipping scheduling")
                }
                // Orphan cleanup runs regardless of sync setting - lightweight maintenance task
                scheduler.scheduleOrphanCleanup()
                // Retry any OAuth token revocations that failed during sign-out (B5-T3)
                scheduler.schedulePendingRevocation()
                enqueueDeferredStartupWorker()
                // Streaming-offload cache GC (spec §5.7). TTL pulled from settings; 0 = off.
                scheduler.scheduleStreamingCacheGc(settings.streamingCacheTtlDays)
                // Reschedule all enabled scheduled file operations (survived force-stop / app update).
                // A durably-paused scheduler stays paused across process death (S0353).
                if (BuildConfig.ENABLE_SCHEDULED_OPERATIONS &&
                    settings.enableScheduledOperations &&
                    !settings.scheduledOperationsPaused
                ) {
                    scheduler.rescheduleAll()
                    Timber.d("FastMediaSorterApp: Scheduled operations rescheduled on startup")
                }
                // Ungated by build: a build without the program has no surface that flips the switch.
                scheduler.startFollowingScheduledOperationsSwitch()
            } catch (e: Exception) {
                Timber.e(e, "FastMediaSorterApp: Failed to apply background sync settings on startup")
            }
        }

        // S0207 Phase 01: APP_STARTED memory probe - last call in onCreate so the
        // measurement reflects the post-init state of the process.
        memoryProbe.record(MemoryCheckpoint.APP_STARTED)
    }

    private fun enqueueDeferredStartupWorker() {
        val request = OneTimeWorkRequestBuilder<DeferredStartupWorker>()
            .setInitialDelay(30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(this).enqueueUniqueWork(
            DeferredStartupWorker.WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
        Timber.i("FastMediaSorterApp: deferred startup worker enqueued")
    }

    private fun scheduleGestureOverlayRestore() {
        if (gestureOverlayRestoreScheduled) return
        gestureOverlayRestoreScheduled = true
        applicationScope.launch {
            try {
                screenGestureOverlayStartupCoordinator.get().restoreIfNeeded()
            } catch (e: Exception) {
                Timber.e(e, "FastMediaSorterApp: gesture overlay restore failed on startup")
            }
        }
    }

    private fun setupDebugStrictMode() {
        if (!BuildConfig.DEBUG || !ENABLE_DEBUG_STRICT_MODE) return

        // Configure StrictMode to detect issues while allowing necessary startup operations
        // Note: Early initialization (attachBaseContext, onCreate) wrapped in StrictModeHelper
        val threadPolicy = StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .detectNetwork()
        val canary = StrictModeReportingCanary()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // S2670: report violations through Timber so the platform's own (Samsung's Toast/Knox
            // disk reads, attributed to this app by Binder propagation) can be dropped before they
            // bury this app's. The listener runs on its own thread, which carries no policy, so
            // logging a violation cannot trigger another one.
            threadPolicy.penaltyListener(Executors.newSingleThreadExecutor()) { violation ->
                if (!canary.consume(violation) && !StrictModeViolationFilter.isPlatformNoise(violation)) {
                    logStrictModeViolation(violation)
                }
            }
        } else {
            // Below API 28 there is no listener to filter with; log everything rather than nothing.
            // penaltyLog() over penaltyDeath() keeps development going while real issues surface.
            threadPolicy.penaltyLog()
        }

        val builtThreadPolicy = threadPolicy.build()
        StrictMode.setThreadPolicy(builtThreadPolicy)
        // Below API 28 no listener exists to deliver the canary, so it would always read as silent.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            canary.arm(this, builtThreadPolicy)
        }

            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectLeakedSqlLiteObjects()
                .penaltyLog()
                .build()
            )
    }

    /**
     * S3129: the session file keeps a WARN to one line and drops the stack, so the call site goes into
     * the message. The throwable rides along on the first occurrence only, giving logcat one full stack
     * per site instead of one per touch.
     */
    private fun logStrictModeViolation(violation: Throwable) {
        val kind = violation.javaClass.simpleName
        val site = StrictModeViolationReport.describeSite(violation)
        val occurrence = StrictModeViolationReport.occurrence("$kind $site") ?: return
        val message = "StrictMode $kind $site (x$occurrence)"
        if (occurrence == 1) {
            Timber.w(violation, message)
        } else {
            Timber.w(message)
        }
    }

    // S0195: SMB auto-reset toast wiring moved verbatim into NetworkLifecycleBootstrapper.


    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory.get())
            .build()
    
    /**
     * Called when app moves to background (all activities stopped).
     * Optimize resource usage to reduce battery drain and memory pressure.
     */
    private fun onAppBackgrounded() {
        // Note: Don't stop NetworkStateMonitor - it's needed for automatic reconnection
        // when network changes while app is in background.
        // No explicit System.gc() here: ART already runs a full compacting collection when the
        // process becomes jank-imperceptible, and a forced one would pause the main thread.
        syncExchangeForegroundState()
        Timber.d("Background optimization complete")
    }
    
    /**
     * Called when app moves to foreground (at least one activity visible).
     * Restore any services stopped during backgrounding.
     */
    private fun onAppForegrounded() {
        // Wake control-stream reconnect loops immediately so background backoff never delays reachability.
        syncExchangeForegroundState()
        Timber.d("Foreground restoration complete")
    }

    private fun syncExchangeForegroundState() {
        applicationScope.launch(Dispatchers.IO) {
            val coordinator = exchangeCastCoordinator.get()
            if (isInForeground) coordinator.onForeground() else coordinator.onBackground()
        }
    }

    override fun attachBaseContext(base: Context) {
        StartupWindowTimer.markAttachStart()
        // S4603: do not wrap Application base context in a localized configuration context;
        // Application.resources must retain the system configuration so that below API 33
        // AppCompatDelegate calculateApplicationLocales correctly sees the OS locale when
        // resetting to follow-system. Activities are localized via BaseActivity.attachBaseContext.
        super.attachBaseContext(base)
        com.sza.fastmediasorter.core.util.UiLanguageCatalog.ensureInitialized(base)
        
        // Initialize logging as early as possible so file logging exists even if app
        // crashes during or before onCreate(). Fail-safe: don't throw if logging fails.
        com.sza.fastmediasorter.core.debug.StrictModeHelper.allowDiskIO {
            try {
                LoggingHelper.initialize(base)
                LoggingHelper.installCrashHandler()
            } catch (e: Exception) {
                Timber.tag("FastMediaSorterApp").e(e, "Early logging init failed")
            }
        }
        // After the logging init, so the stall sampler it starts has a file sink to write to.
        StartupWindowTimer.markAttachEnd()
    }
    
    /**
     * Handle system memory pressure events.
     * Foreground levels trim progressively; every level meaning "UI not visible" releases bitmap
     * memory, because Google Play's February 2027 quality thresholds judge bitmaps that stay
     * resident in background and cached states (S2100).
     * The image DISK cache is never touched here - it sits outside those metrics and dropping it
     * only costs reopening time.
     */
    /**
     * A device process is killed without this callback; only an emulated one - Robolectric, once per
     * test - delivers it. The settings collectors on both scopes would otherwise outlive the test and
     * read a torn-down Context, and the next test's runTest reports that as its own failure (S4072).
     */
    override fun onTerminate() {
        backgroundScopes.forEach { it.cancel() }
        super.onTerminate()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        LoggingHelper.recordTrimLevel(level)
        
        val levelName = when(level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
            ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
            else -> "UNKNOWN"
        }
        val memInfo = "${Runtime.getRuntime().totalMemory()/1024/1024}MB / ${Runtime.getRuntime().maxMemory()/1024/1024}MB"
        
        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                // App is running but system is CRITICALLY low on memory - clear memory cache
                Timber.w("CRITICAL memory: level=$level($levelName), mem=$memInfo, clearing Glide memory cache")
                Glide.get(this).clearMemory()
                releaseRecomputableCaches()
            }
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                // System is about to kill background processes
                // Clear ONLY memory cache, preserve disk cache for next launch!
                // Disk cache should persist for fast thumbnail loading on restart
                Timber.w("System killing processes: level=$level($levelName), mem=$memInfo, clearing Glide MEMORY cache only (preserving disk)")
                Glide.get(this).clearMemory()
                releaseRecomputableCaches()


                // Clean up all temp files under critical memory pressure (ML-007)
                applicationScope.launch(Dispatchers.IO) {
                    tempFileManager.get().cleanupAllTempFiles()
                    Timber.i("onTrimMemory(COMPLETE): All temp files cleaned up")
                }
                // DO NOT clear disk cache here - it should persist between app launches
                // Disk cache is cleared: manually in settings, on file delete/move/rename, or by FIFO eviction
            }
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                // App is FOREGROUND but system RAM is low - clear Glide memory cache to avoid OOM kill.
                // Disk cache is preserved for fast reload.
                Timber.w("LOW memory (foreground): level=$level($levelName), mem=$memInfo, clearing Glide memory cache")
                Glide.get(this).clearMemory()
            }
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                // App is FOREGROUND, moderate pressure - trim Glide to free LRU bitmaps.
                Timber.w("MODERATE memory (foreground): level=$level($levelName), mem=$memInfo, trimming Glide")
                Glide.get(this).trimMemory(level)
            }
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                // Every level here means the UI is not visible, so each one must release bitmap
                // memory: Play's 2027 thresholds judge bitmaps resident in background and cached
                // states. Disk cache is deliberately untouched - it is outside those metrics and
                // dropping it only costs reopening time (S2100, strategic ADR-3).
                Glide.get(this).trimMemory(level)
            }
        }
    }

    /**
     * S1299/S1300: until now onTrimMemory only trimmed Glide, so the app's own in-memory caches -
     * the media-file lists and the PDF translation cache - stayed fully resident even at
     * RUNNING_CRITICAL, including while backgrounded. Both hold recomputable data: dropping them
     * costs a rescan or a re-translation, never user data.
     */
    private fun releaseRecomputableCaches() {
        MediaFilesCacheManager.clearAllCaches()
        TranslationCacheManager.trimForMemoryPressure()
    }

    private fun logAppStartupInfo() {
        val sb = StringBuilder()
        sb.append("Startup info:\n==========================================\n")
        sb.append("   FAST MEDIA SORTER V2 - STARTUP INFO\n")
        sb.append("==========================================\n")

        // App Info
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Version Name", BuildConfig.VERSION_NAME))
        sb.append(String.format(Locale.US, "%-20s: %d\n", "Version Code", BuildConfig.VERSION_CODE))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "App ID", BuildConfig.APPLICATION_ID))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Build Type", BuildConfig.BUILD_TYPE))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Flavor", BuildConfig.FLAVOR))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Git Hash", BuildConfig.GIT_HASH))

        // Android & Device Info
        sb.append("------------------------------------------\n")
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Android Version", android.os.Build.VERSION.RELEASE))
        sb.append(String.format(Locale.US, "%-20s: %d\n", "SDK / API Level", android.os.Build.VERSION.SDK_INT))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Security Patch", android.os.Build.VERSION.SECURITY_PATCH))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Manufacturer", android.os.Build.MANUFACTURER))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Brand", android.os.Build.BRAND))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Model", android.os.Build.MODEL))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Device", android.os.Build.DEVICE))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Product", android.os.Build.PRODUCT))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Hardware", android.os.Build.HARDWARE))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Board", android.os.Build.BOARD))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Supported ABIs", android.os.Build.SUPPORTED_ABIS.joinToString()))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Fingerprint", android.os.Build.FINGERPRINT))

        // Screen Info
        sb.append("------------------------------------------\n")
        val dm = resources.displayMetrics
        sb.append(String.format(Locale.US, "%-20s: %d x %d px\n", "Screen Resolution", dm.widthPixels, dm.heightPixels))
        sb.append(String.format(Locale.US, "%-20s: %.1f\n", "Density", dm.density))
        sb.append(String.format(Locale.US, "%-20s: %d dpi\n", "DPI", dm.densityDpi))
        sb.append(String.format(Locale.US, "%-20s: %.1f x %.1f dp\n", "Screen (dp)", dm.widthPixels / dm.density, dm.heightPixels / dm.density))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Density Bucket", when {
            dm.densityDpi <= android.util.DisplayMetrics.DENSITY_LOW -> "ldpi"
            dm.densityDpi <= android.util.DisplayMetrics.DENSITY_MEDIUM -> "mdpi"
            dm.densityDpi <= android.util.DisplayMetrics.DENSITY_HIGH -> "hdpi"
            dm.densityDpi <= android.util.DisplayMetrics.DENSITY_XHIGH -> "xhdpi"
            dm.densityDpi <= android.util.DisplayMetrics.DENSITY_XXHIGH -> "xxhdpi"
            else -> "xxxhdpi"
        }))

        // Memory Info
        sb.append("------------------------------------------\n")
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)
        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val availRamMb = memInfo.availMem / (1024L * 1024L)
        sb.append(String.format(Locale.US, "%-20s: %d MB\n", "Total RAM", totalRamMb))
        sb.append(String.format(Locale.US, "%-20s: %d MB\n", "Available RAM", availRamMb))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Low Memory", if (memInfo.lowMemory) "YES" else "no"))
        val rt = Runtime.getRuntime()
        sb.append(String.format(Locale.US, "%-20s: %d MB\n", "Heap Max", rt.maxMemory() / (1024L * 1024L)))
        sb.append(String.format(Locale.US, "%-20s: %d MB\n", "Heap Total", rt.totalMemory() / (1024L * 1024L)))
        sb.append(String.format(Locale.US, "%-20s: %d MB\n", "Heap Free", rt.freeMemory() / (1024L * 1024L)))
        sb.append(String.format(Locale.US, "%-20s: %d\n", "Memory Class", activityManager.memoryClass))
        sb.append(String.format(Locale.US, "%-20s: %d\n", "Large Memory Class", activityManager.largeMemoryClass))

        // Storage Info
        sb.append("------------------------------------------\n")
        val stat = android.os.StatFs(android.os.Environment.getDataDirectory().path)
        val internalTotalGb = (stat.blockSizeLong * stat.blockCountLong) / (1024L * 1024L * 1024L)
        val internalFreeGb = (stat.blockSizeLong * stat.availableBlocksLong) / (1024L * 1024L * 1024L)
        sb.append(String.format(Locale.US, "%-20s: %d GB\n", "Internal Total", internalTotalGb))
        sb.append(String.format(Locale.US, "%-20s: %d GB\n", "Internal Free", internalFreeGb))

        // CPU Info
        sb.append("------------------------------------------\n")
        sb.append(String.format(Locale.US, "%-20s: %d\n", "CPU Cores", Runtime.getRuntime().availableProcessors()))

        // Locale & Timezone
        sb.append("------------------------------------------\n")
        val currentLocale = ConfigurationCompat.getLocales(resources.configuration)[0] ?: Locale.getDefault()
        sb.append(String.format(Locale.US, "%-20s: %s\n", "System Locale", currentLocale.toLanguageTag()))
        sb.append(String.format(Locale.US, "%-20s: %s\n", "Timezone", java.util.TimeZone.getDefault().id))

        sb.append("==========================================")

        Timber.i(sb.toString())
    }

    private fun logSettingsInfo(
        settings: com.sza.fastmediasorter.domain.model.AppSettings,
        forceFullDump: Boolean = false
    ) {
        val sb = StringBuilder()
        sb.append("Settings dump:\n==========================================\n")
        sb.append("   FAST MEDIA SORTER V2 - SETTINGS DUMP")
        if (!forceFullDump) {
            sb.append(" (NON-DEFAULT)")
        }
        sb.append("\n==========================================\n")
        sb.append(String.format(Locale.US, "%-36s: %s\n", "Flavor", BuildConfig.FLAVOR))
        sb.append(String.format(Locale.US, "%-36s: %s\n", "Build type", BuildConfig.BUILD_TYPE))
        sb.append("------------------------------------------\n")

        // S4387: print only settings differing from AppSettings defaults on startup.
        // Reflection-based dump of AppSettings fields. Adding a new field to
        // the data class auto-extends the dump on next launch - no edits here.
        // Java reflection avoids the kotlin-reflect runtime (not on classpath).
        val defaultSettings = com.sza.fastmediasorter.domain.model.AppSettings()
        var totalCount = 0
        var diffCount = 0
        var hash = SETTINGS_HASH_INITIAL

        try {
            // getDeclaredFields() preserves source order on HotSpot/ART for data classes.
            val fields = settings.javaClass.declaredFields
            for (field in fields) {
                if (field.isSynthetic) continue
                val mods = field.modifiers
                if (java.lang.reflect.Modifier.isStatic(mods)) continue
                field.isAccessible = true
                totalCount++

                val raw: Any? = field.get(settings)
                val defaultRaw: Any? = field.get(defaultSettings)

                hash = SETTINGS_HASH_MULTIPLIER * hash + (raw?.hashCode() ?: 0)

                val isDiff = raw != defaultRaw
                if (isDiff || forceFullDump) {
                    diffCount++
                    val name = field.name
                    val display = formatSettingValue(field, raw)
                    sb.append(String.format(Locale.US, "%-36s: %s\n", name, display))
                }
            }
        } catch (t: Throwable) {
            sb.append("[reflection failed: ").append(t.javaClass.simpleName)
                .append(": ").append(t.message).append("]\n")
        }

        val hexHash = String.format(Locale.US, "%08x", hash)
        if (!forceFullDump) {
            val omitted = totalCount - diffCount
            if (diffCount == 0) {
                sb.append(
                    String.format(
                        Locale.US,
                        "All %d settings match defaults (hash: %s)\n",
                        totalCount,
                        hexHash
                    )
                )
            } else {
                sb.append("------------------------------------------\n")
                sb.append(
                    String.format(
                        Locale.US,
                        "%d of %d settings differ from defaults (%d default settings omitted, hash: %s)\n",
                        diffCount,
                        totalCount,
                        omitted,
                        hexHash
                    )
                )
            }
        }

        sb.append("==========================================")
        Timber.i(sb.toString())
    }

    /**
     * Renders one AppSettings value for the dump. Masks credential-like fields
     * by field-name pattern. The matcher is intentionally broad so any future
     * `*password*`, `*secret*`, `*token*`, `*apiKey*` field is masked on day one.
     *
     * S1254: the name hints die silently when R8 renames fields (a real password reached
     * exported diagnostics twice), so [SensitiveSetting] presence - checked via class
     * identity, rename-proof - is the second, authoritative trigger.
     */
    private fun formatSettingValue(field: java.lang.reflect.Field, value: Any?): String {
        val nameLower = field.name.lowercase(Locale.US)
        val isSecret = field.isAnnotationPresent(SensitiveSetting::class.java) ||
            SECRET_FIELD_HINTS.any { it in nameLower }
        if (isSecret) {
            return when (value) {
                null -> "<null>"
                is CharSequence -> if (value.isEmpty()) "<empty>" else "<set>"
                else -> "<set>"
            }
        }
        return when (value) {
            null -> "null"
            is CharSequence -> if (value.isEmpty()) "<empty>" else value.toString()
            else -> value.toString()
        }
    }
}

// Matched by name because not every flavor links MSAL.
private const val MSAL_REDIRECT_ACTIVITY = "com.microsoft.identity.client.BrowserTabActivity"

// MSAL's exported redirect activity returns from onCreate without finish() when the intent carries
// no data, so any installed app could leave an empty window on top of this one.
private val blankMsalRedirectFinisher = object : Application.ActivityLifecycleCallbacks {
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (activity.javaClass.name == MSAL_REDIRECT_ACTIVITY && activity.intent?.dataString.isNullOrEmpty()) {
            activity.finish()
        }
    }

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit
}
