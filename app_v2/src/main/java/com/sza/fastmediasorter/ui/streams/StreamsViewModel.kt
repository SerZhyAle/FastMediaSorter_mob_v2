package com.sza.fastmediasorter.ui.streams

import android.app.Activity
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.DefaultDispatcher
import com.sza.fastmediasorter.core.network.NetworkContextAnalyzer
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.repository.settings.StreamsSessionStore
import com.sza.fastmediasorter.data.repository.streams.StreamFramePersistentStore
import com.sza.fastmediasorter.domain.delivery.ArtworkManifestSource
import com.sza.fastmediasorter.domain.identity.IdentityFailureReason
import com.sza.fastmediasorter.domain.identity.IdentitySignInResult
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.BackgroundAudioExitBehavior
import com.sza.fastmediasorter.domain.model.BroadcastStartState
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.StreamDefaultSort
import com.sza.fastmediasorter.domain.model.StreamMediaTypeFilter
import com.sza.fastmediasorter.domain.model.StreamResumeState
import com.sza.fastmediasorter.domain.model.StreamsCatalogRefreshPolicy
import com.sza.fastmediasorter.domain.model.transfer.DriveChannelOff
import com.sza.fastmediasorter.domain.model.transfer.DriveConsentRequired
import com.sza.fastmediasorter.domain.model.transfer.DriveDailyLimit
import com.sza.fastmediasorter.domain.model.transfer.DriveQueueFull
import com.sza.fastmediasorter.domain.model.transfer.DriveSignInRequired
import com.sza.fastmediasorter.domain.model.transfer.FavoritesAndPinsSyncReport
import com.sza.fastmediasorter.domain.model.transfer.IncompatibleTransferFile
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.StreamResumeStateRepository
import com.sza.fastmediasorter.domain.streams.StreamMarksAccountReport
import com.sza.fastmediasorter.domain.streams.StreamMarksSyncManager
import com.sza.fastmediasorter.domain.usecase.FavoritesUseCase
import com.sza.fastmediasorter.domain.usecase.SendStreamToWatchUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveLiveBroadcastSourcesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.AddStreamSourceUseCase
import com.sza.fastmediasorter.domain.usecase.streams.BuildWatchBroadcastHandoffUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ClearDownloadedStreamsUseCase
import com.sza.fastmediasorter.domain.usecase.streams.GetStreamSourceByUrlUseCase
import com.sza.fastmediasorter.domain.usecase.streams.HideStreamSourceUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ImportStreamBroadcastUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ImportStreamCatalogUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ImportStreamPlaylistUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ObserveHiddenStreamSourcesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ObserveStreamCollectionsUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ObserveStreamCollectionsUseCase.StreamCollection
import com.sza.fastmediasorter.domain.usecase.streams.ObserveStreamPlayOutcomesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ObserveStreamSourcesUseCase
import com.sza.fastmediasorter.domain.usecase.streams.PinStreamSourceUseCase
import com.sza.fastmediasorter.domain.usecase.streams.PinnedStreamMove
import com.sza.fastmediasorter.domain.usecase.streams.RecordStreamPlayOutcomeUseCase
import com.sza.fastmediasorter.domain.usecase.streams.RemoveStreamSourceUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ReorderPinnedStreamUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ResolveStreamCatalogOfferUseCase
import com.sza.fastmediasorter.domain.usecase.streams.StreamTrackPreferenceUseCase
import com.sza.fastmediasorter.domain.usecase.streams.UnpinStreamSourceUseCase
import com.sza.fastmediasorter.domain.usecase.streams.UpdateStreamSourceUseCase
import com.sza.fastmediasorter.domain.usecase.streams.WatchBroadcastStartUseCase
import com.sza.fastmediasorter.domain.usecase.transfer.SynchronizeFavoritesAndPinnedStreamsUseCase
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.ui.streams.helpers.StreamTopicLabelProvider
import com.sza.streams.catalog.facets.StreamDomainExtractor
import com.sza.streams.catalog.facets.StreamLanguageInference
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.InputStream
import javax.inject.Inject

/**
 * State holder for the "Трансляции" list screen. Observes the catalog and forwards user intents to
 * the use cases; maps typed use-case failures to one-shot localized [StreamsEvent]s. No Android View
 * types - the Activity resolves [StreamsEvent.Message.messageResId] to text (Clean layering, Rule 3).
 *
 * S0570: the raw source Flow is combined with a [StreamsFilter] (query + facets + [SortMode]) to
 * derive the list the UI renders; filtering/sorting lives here, not in the Activity. Pinned-first is
 * always the primary order key (matches the DAO ordering) before the chosen [SortMode].
 */
// Pre-existing large state holder (already over the param threshold); S0712 adds the persistent
// frame store as one more injected dependency. Kept whole - each dep is a distinct stream use case.
// S2508 pushed this past the 40-function threshold with one screen intent. Splitting a state holder
// this wide is its own ticket - every function here is one user action on one screen.
@Suppress("LongParameterList", "TooManyFunctions")
@HiltViewModel
class StreamsViewModel @Inject constructor(
    observeStreamSources: ObserveStreamSourcesUseCase,
    private val addStreamSource: AddStreamSourceUseCase,
    private val updateStreamSource: UpdateStreamSourceUseCase,
    private val importStreamPlaylist: ImportStreamPlaylistUseCase,
    private val importStreamCatalog: ImportStreamCatalogUseCase,
    // S2508: the listener half of the phone-broadcast pair - a scanned or picked descriptor lands here.
    private val importStreamBroadcast: ImportStreamBroadcastUseCase,
    private val pinStreamSource: PinStreamSourceUseCase,
    private val unpinStreamSource: UnpinStreamSourceUseCase,
    // S0938: relative reorder of a pinned channel (up / down / to top) within the pinned set.
    private val reorderPinnedStream: ReorderPinnedStreamUseCase,
    private val removeStreamSource: RemoveStreamSourceUseCase,
    private val clearDownloadedStreams: ClearDownloadedStreamsUseCase,
    private val recordStreamPlayOutcome: RecordStreamPlayOutcomeUseCase,
    // S1502: outcomes arrive on their own table-scoped Flow, beside the catalog rather than inside it.
    observeStreamPlayOutcomes: ObserveStreamPlayOutcomesUseCase,
    private val getStreamSourceByUrl: GetStreamSourceByUrlUseCase,
    // S0783: shared Favorites - add/remove a channel and observe which channels are favorited.
    private val favoritesUseCase: FavoritesUseCase,
    private val settingsRepository: SettingsRepository,
    private val sessionStore: StreamsSessionStore,
    // S0659: same synchronous Wi-Fi/unmetered check that backs searchAudioCoversOnlyOnWifi -
    // injected so the PERIODIC_WIFI policy never touches ConnectivityManager from the ViewModel.
    private val networkContextAnalyzer: NetworkContextAnalyzer,
    // S0712: invalidate a channel's persisted last-frame thumbnail when it is removed.
    private val streamFramePersistentStore: StreamFramePersistentStore,
    // S1144: per-channel audio/subtitle preference, edited from the add/edit channel dialog.
    private val streamTrackPreferenceUseCase: StreamTrackPreferenceUseCase,
    // S1152: persists the last active stream so the next cold start can resume it (mirrors media resume).
    private val streamResumeStateRepository: StreamResumeStateRepository,
    // S1152: the exit clear must outlive this ViewModel - viewModelScope is already cancelled by the time
    // the host tears down, so a clear launched there would never reach the prefs.
    @ApplicationScope private val applicationScope: CoroutineScope,
    // S1477: resolves a catalog rubric to its localized label, so rubric sorting follows the alphabet
    // the user sees rather than the catalog's English ids.
    private val topicLabelProvider: StreamTopicLabelProvider,
    // S1502: the catalog pass runs here, not on the main thread. Injected rather than hardcoded so
    // the dispatcher can be swapped for a deterministic one in a test.
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
    // S1799: gates the per-channel "Send to watch" command on the build's watch bridge (Rule 14
    // surface - BuildConfig is never read here).
    private val mediaCapabilities: MediaCapabilities,
    // S1799: Lazy - the send path is cold until the user actually invokes the command (Rule 18).
    private val sendStreamToWatchUseCase: dagger.Lazy<SendStreamToWatchUseCase>,
    private val buildWatchBroadcastHandoff: dagger.Lazy<BuildWatchBroadcastHandoffUseCase>,
    // S2669: the curated collections delivered with the catalog, as one more pipeline input. The UI's
    // only door to them (S2103): it also serves the on-demand membership read below, so no UI file
    // needs the repository or the Room entity behind it.
    private val observeStreamCollections: ObserveStreamCollectionsUseCase,
    // S4392: own exchange account live broadcasts for the "Own" category filter.
    private val observeLiveBroadcastSources: ObserveLiveBroadcastSourcesUseCase,
    // S4459: the update banner is offered only for a catalog the mirror has published since the last import.
    private val resolveStreamCatalogOffer: ResolveStreamCatalogOfferUseCase,
    // S4247: asks a waiting row's relay for its broadcast's start while the wait dialog is shown.
    private val watchBroadcastStartUseCase: dagger.Lazy<WatchBroadcastStartUseCase>,
    // S4616: an explicit catalog refresh drops the process-long artwork manifest cache, so the atlas
    // offer that follows it judges the mirror as it is now and not as it was at the first read.
    private val artworkManifest: ArtworkManifestSource,
    // S5508, STREAM-BANK 2.17: reversible local Hide and restore for catalog channels.
    private val hideStreamSource: HideStreamSourceUseCase,
    observeHiddenStreamSources: ObserveHiddenStreamSourcesUseCase,
    // FMSAND-5743: Lazy so Drive sync dependencies stay cold until the user taps Sync.
    private val synchronizeFavoritesAndPinnedStreams: dagger.Lazy<SynchronizeFavoritesAndPinnedStreamsUseCase>,
    // STREAM-MARKS-SYNC rule 25: opening the channel list triggers automatic marks sync when an account is on.
    private val streamMarksSyncManager: dagger.Lazy<StreamMarksSyncManager>,
) : ViewModel() {

    private val _state = MutableStateFlow(StreamsUiState())
    val state: StateFlow<StreamsUiState> = _state.asStateFlow()
    private val _syncState = MutableStateFlow<StreamSyncUiState>(StreamSyncUiState.Idle)
    val syncState: StateFlow<StreamSyncUiState> = _syncState.asStateFlow()
    private var collectionSelectionJob: Job? = null

    // S0577: the streams screen reads the background-playback gate and exit preference to mirror the
    // player's behavior. Eager so `.value` is current when the Activity decides the playback path.
    val settings: StateFlow<AppSettings> = settingsRepository.getSettings()
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    // S0783: URLs of favorited channels, so the per-channel overflow can label its action add vs remove.
    // Eager so `.value` is current when the Activity pushes the state into the adapters.
    val favoriteStreamIdentities: StateFlow<Set<String>> = favoritesUseCase.observeFavoriteStreamIdentities()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /**
     * S1842: whether this channel is favourited. Matching is by channel identity, so a catalog that
     * re-published the channel under a cosmetically different address no longer darkens the star.
     * Call sites ask this instead of comparing the raw URL themselves.
     */
    fun isFavoriteChannel(source: StreamSourceEntity): Boolean =
        favoriteStreamIdentities.value.contains(favoritesUseCase.channelIdentity(source))

    /**
     * S1799: the canonical companion gate - the user's setting AND the build's watch bridge
     * (MainActivity ADR-1 shape). Either alone would offer a command that cannot run.
     */
    // S1944: a property, not a function - this class sits exactly on detekt's TooManyFunctions
    // ceiling, and a property accessor does not count against it. The value and its callers are
    // unchanged; only the shape is.
    val isWearSendAvailable: Boolean
        get() = settings.value.enableWearCompanion && mediaCapabilities.supportsWearCompanion

    /**
     * S1799: sends one channel to the watch and reports the outcome as a one-shot message.
     *
     * S1944: [openNow] asks the watch to end in a player rather than in its list. One function with a
     * parameter rather than two entry points on purpose - this class sits on detekt's
     * `TooManyFunctions` ceiling, and the menu already distinguishes the two intentions by which row
     * the user pressed.
     */
    fun sendStreamToWatch(source: StreamSourceEntity, openNow: Boolean = false) {
        viewModelScope.launch {
            // S4261: a broadcast with a server endpoint or `auth` travels with its descriptor and pass, never bare.
            val form = buildWatchBroadcastHandoff.get().forStoredChannel(source)
            if (form is BuildWatchBroadcastHandoffUseCase.Result.PasswordMissing) {
                _events.send(StreamsEvent.Message(R.string.stream_send_to_watch_password_first))
                return@launch
            }
            val outcome = sendStreamToWatchUseCase.get()(
                source.title,
                source.url,
                source.mediaKind,
                openNow,
                form as? BuildWatchBroadcastHandoffUseCase.Result.Handoff,
            )
            _events.send(StreamsEvent.Message(outcome.toMessageRes()))
        }
    }

    @StringRes
    private fun SendStreamToWatchUseCase.Outcome.toMessageRes(): Int = when (this) {
        is SendStreamToWatchUseCase.Outcome.Delivered ->
            if (updated) R.string.stream_send_to_watch_updated else R.string.stream_send_to_watch_done

        SendStreamToWatchUseCase.Outcome.WatchUnavailable ->
            R.string.stream_send_to_watch_watch_unavailable

        SendStreamToWatchUseCase.Outcome.NoReply -> R.string.stream_send_to_watch_no_reply
        is SendStreamToWatchUseCase.Outcome.Error -> R.string.stream_send_to_watch_failed
        SendStreamToWatchUseCase.Outcome.Opened -> R.string.stream_open_on_watch_opened
        SendStreamToWatchUseCase.Outcome.WatchAppNotOpen -> R.string.stream_open_on_watch_app_closed
        SendStreamToWatchUseCase.Outcome.Unplayable -> R.string.stream_send_to_watch_unplayable
        SendStreamToWatchUseCase.Outcome.NoReplyToBroadcast -> R.string.stream_send_to_watch_no_reply_update
    }

    // S1502: play outcome per channel id. Deliberately NOT part of StreamsUiState - folding it into
    // the combined state would put a per-probe signal back on the per-keystroke catalog pass that
    // Phases 02 and 03 just made cheap. Eager, mirroring favoriteStreamIdentities above.
    val playOutcomes: StateFlow<Map<String, String>> = observeStreamPlayOutcomes()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    // S5508, STREAM-BANK 2.17: locally hidden catalog channels exposed for the restore dialog.
    val hiddenSources: StateFlow<List<StreamSourceEntity>> = observeHiddenStreamSources()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _filter = MutableStateFlow(StreamsFilter())

    // S4392: each new value makes the live-broadcast source re-query the exchange directory.
    private val liveRefresh = MutableStateFlow(0L)

    // S0659: guards the one-shot session/defaults seed in init against clobbering an early user change.
    @Volatile
    private var initialFilterApplied = false

    // S0659: the catalog-refresh policy must run once per logical screen open, not once per Activity
    // instance - the ViewModel survives config-change recreation, so guarding here keeps a rotation from
    // re-suggesting / re-fetching.
    @Volatile
    private var catalogPolicyApplied = false

    // S4459: the published catalog stamp the visible update banner was offered for. Closing the banner
    // stores exactly this one, so a list published later is offered again and the same one is not.
    @Volatile
    private var pendingOfferStamp: String? = null

    private val _events = Channel<StreamsEvent>(Channel.BUFFERED)
    val events: Flow<StreamsEvent> = _events.receiveAsFlow()

    // S1476: facets depend only on the catalog, never on the filter, but the combine below re-runs on
    // every filter change - which is every keystroke in the search box. Recomputing them there means
    // four full passes with distinct+sort over the whole catalog per keystroke; at the catalog's
    // current size that is tens of thousands of rows of work for a result that cannot have changed.
    // The source list is an immutable snapshot from Room, so identity is a sound cache key.
    private var facetsSourceSnapshot: List<StreamSourceEntity>? = null
    private var facetsCache: StreamsFacets = StreamsFacets()

    private fun cachedFacetsOf(sources: List<StreamSourceEntity>): StreamsFacets {
        if (facetsSourceSnapshot === sources) return facetsCache
        val facets = facetsOf(sources)
        facetsSourceSnapshot = sources
        facetsCache = facets
        return facets
    }

    init {
        // S0659: restore the last session before the combine renders, falling back to the user defaults.
        // Applied once so a fast user interaction during the async DataStore read is never clobbered.
        viewModelScope.launch { seedInitialFilter() }

        // S1502: the transform below walks the whole catalog - filter, then partition, then sort -
        // and it re-runs on every keystroke. Measured on a 19,855-row catalog before this change,
        // typing four characters produced 21% janky frames, because viewModelScope collects on
        // Dispatchers.Main.immediate and the pass therefore competed with drawing. flowOn moves the
        // transform to the background; onEach and the _state write stay on the collector's context.
        // S2669: the collection list is a THIRD input, deliberately kept out of cachedFacetsOf below -
        // that cache keys on the reference identity of the catalog snapshot alone, and feeding it an
        // unrelated input would disable it on every collection emission over ~20k rows.
        // S4392: live broadcasts from the user's exchange account are combined as a fourth input, merged
        // into the catalog stream so the pure filter logic handles them without altering Room DB.
        combine(
            observeStreamSources(),
            observeLiveBroadcastSources(liveRefresh),
            _filter,
            observeStreamCollections()
        ) { sources, liveSources, filter, collections ->
            val allSources = if (filter.mediaKind == MediaKindFilter.OWN && liveSources.isNotEmpty()) {
                liveSources + sources
            } else {
                sources
            }
            val filtered = applyFilter(allSources, filter, topicLabelProvider::label)
            StreamsUiState(
                collections = collections,
                // The only join of the two halves: consumers that need the flat list read this, and the
                // ones that need the split read `pinned` / `unpinned` instead of partitioning it again.
                sources = filtered.pinned + filtered.unpinned,
                pinned = filtered.pinned,
                unpinned = filtered.unpinned,
                filter = filter,
                facets = cachedFacetsOf(sources),
                isLoading = false,
                hasStoredSources = sources.isNotEmpty(),
            )
        }
            .flowOn(defaultDispatcher)
            .onEach { newState ->
                _state.update {
                    newState.copy(
                        isImporting = it.isImporting,
                        displayMode = it.displayMode,
                        // A pass for an older filter leaves the newer one still pending.
                        isFiltering = newState.filter.copy(query = _filter.value.query) != _filter.value,
                    )
                }
                dropSelectionIfCollectionGone(newState)
                dropVanishedFacetSelection(newState)
            }
            .launchIn(viewModelScope)

        // Raised on the main thread the moment a facet changes, because the pass above runs off it. Typing
        // is left out: a bar flashing on every keystroke reads as a fault.
        _filter
            .onEach { filter ->
                _state.update {
                    it.copy(isFiltering = it.filter.copy(query = filter.query) != filter && !it.isLoading)
                }
            }
            .launchIn(viewModelScope)
    }

    /**
     * S0659: seed [_filter] from the persisted last session, else from the user defaults. Only sort and
     * media-kind come from the user defaults; the catalog-derived facets are restored below (S0697).
     * Skips if the user already changed the filter while the read was in flight.
     *
     * S1054: the free-text query is deliberately NOT restored - it stays empty on every open so the search
     * field and the applied text filter can never diverge (empty field + already-filtered list).
     */
    private suspend fun seedInitialFilter() {
        if (initialFilterApplied) return
        val session = sessionStore.read()
        // A user intent during the async read flips the flag and persists its own state; do not clobber it.
        if (initialFilterApplied) return
        val defaults = settings.value
        _filter.value = _filter.value.copy(
            sort = session.lastSort?.toSortMode() ?: defaults.streamsDefaultSort.toSortMode(),
            mediaKind = session.lastMediaFilter?.toMediaKind() ?: defaults.streamsDefaultMediaFilter.toMediaKind(),
            // S1054: query intentionally omitted - starts empty each open (default StreamsFilter().query).
            // S0697: restore the facet selections + pinned-only toggle too. S4133: a restored language or
            // country the catalog no longer carries is cleared back to "All" once the facets are known
            // (dropVanishedFacetSelection) - the vocabulary closing makes that case common, and an empty
            // list behind an active filter stopped being an acceptable way to show it.
            category = session.lastCategory,
            topic = session.lastTopic,
            language = session.lastLanguage,
            country = session.lastCountry,
            domain = session.lastDomain,
            pinnedOnly = session.lastPinnedOnly ?: false,
        )
        val restoredMode = session.lastDisplayMode?.toDisplayMode() ?: DisplayMode.LIST
        _state.update { it.copy(displayMode = restoredMode) }
        // S0699: ask the Activity to land on the remembered position once the list renders. A buffered
        // event survives init ordering, so it is delivered whether the read finishes before or after the
        // first list emission; the Activity applies it once the row at that position exists.
        session.lastScrollPosition?.let { _events.send(StreamsEvent.RestoreScroll(it)) }
        initialFilterApplied = true
    }

    /**
     * S0659: apply the catalog-refresh policy once per screen open. MANUAL does nothing; ON_OPEN offers a
     * dismissible suggestion; PERIODIC_WIFI auto-refreshes when on Wi-Fi/unmetered and the daily throttle has
     * elapsed. Opportunistic on-open only, no WorkManager job (strategic §3.2 "no heavy background work by
     * default").
     *
     * S4459: ON_OPEN offers only when the mirror has published a catalog that is neither the installed one
     * nor one whose offer the user closed ([ResolveStreamCatalogOfferUseCase]); a timer alone offered the
     * same unchanged list on almost every open. An unreachable mirror offers nothing.
     *
     * S4461: PERIODIC_WIFI downloads only when the published list differs from the installed one. The probe
     * is a cheap HEAD and is asked last, so it never runs without Wi-Fi or before the day has passed; an
     * unreachable mirror downloads nothing and the next open asks again.
     */
    fun onScreenOpened() = viewModelScope.launch {
        if (catalogPolicyApplied) return@launch
        catalogPolicyApplied = true
        streamMarksSyncManager.get().onStreamsListOpened()
        when (settings.value.streamsCatalogRefreshPolicy) {
            StreamsCatalogRefreshPolicy.MANUAL -> Unit
            StreamsCatalogRefreshPolicy.ON_OPEN -> resolveStreamCatalogOffer()?.let { stamp ->
                pendingOfferStamp = stamp
                _events.send(StreamsEvent.SuggestCatalogRefresh)
            }
            StreamsCatalogRefreshPolicy.PERIODIC_WIFI -> {
                val sinceRefresh = System.currentTimeMillis() - sessionStore.read().lastCatalogRefreshAt
                if (networkContextAnalyzer.hasWifi() &&
                    sinceRefresh > PERIODIC_THROTTLE_MS &&
                    resolveStreamCatalogOffer.isUpdateAvailable()
                ) {
                    onImportCatalog()
                }
            }
        }
    }

    /**
     * S4459: the user closed the update banner without taking it. The stamp it was offered for is stored so
     * the same published list is not offered again; a list published later has a different stamp and is.
     */
    fun onCatalogOfferDismissed() {
        val stamp = pendingOfferStamp ?: return
        pendingOfferStamp = null
        applicationScope.launch { sessionStore.writeCatalogDismissedStamp(stamp) }
    }

    /**
     * S1147: add a manual channel. Invalid-url and duplicate-url surface a one-shot message; success
     * stays silent (Room re-renders the list). The duplicate guard replaces the former unhandled
     * SQLiteConstraintException crash when the url already exists.
     *
     * S4606: [category] is the free-text label typed in the dialog; the use case trims it and stores blank as null.
     *
     * S4886: a manual row never lives in the Audio, Video or Recent bucket, so adding one under those left the
     * screen saying "no streams yet". The filter moves to wherever the new row is visible, and the user is told.
     */
    fun onAdd(url: String, title: String?, category: String?) = viewModelScope.launch {
        when (val result = addStreamSource(url, title, category = category)) {
            AddStreamSourceUseCase.AddResult.InvalidUrl ->
                _events.send(StreamsEvent.Message(R.string.streams_error_invalid_url))
            AddStreamSourceUseCase.AddResult.Duplicate ->
                _events.send(StreamsEvent.Message(R.string.streams_error_duplicate_url))
            is AddStreamSourceUseCase.AddResult.Success -> revealAdded(result.source)
        }
    }

    private suspend fun revealAdded(source: StreamSourceEntity) {
        val previousKind = _filter.value.mediaKind
        val revealed = revealFilterFor(source, _filter.value) ?: return
        _filter.value = revealed
        afterFilterApplied(previousKind, revealed.mediaKind)
        _events.send(StreamsEvent.Message(R.string.streams_added_shown_in_own))
    }

    /**
     * S0660/S1145: persist an in-place edit of a manual channel. [mediaKindOverride] carries an explicit
     * type (null = auto-derive). Invalid-url and duplicate-url surface a one-shot message; success and
     * not-editable stay silent (the list re-renders itself via Room on success).
     *
     * S4606: [category] is the whole category field of the dialog - blank clears the stored label.
     */
    fun onEdit(
        source: StreamSourceEntity,
        url: String,
        title: String?,
        mediaKindOverride: String? = null,
        category: String?,
    ) =
        viewModelScope.launch {
            when (updateStreamSource(source, url, title, mediaKindOverride, category)) {
                UpdateStreamSourceUseCase.UpdateResult.InvalidUrl ->
                    _events.send(StreamsEvent.Message(R.string.streams_error_invalid_url))
                UpdateStreamSourceUseCase.UpdateResult.Duplicate ->
                    _events.send(StreamsEvent.Message(R.string.streams_error_duplicate_url))
                UpdateStreamSourceUseCase.UpdateResult.Success,
                UpdateStreamSourceUseCase.UpdateResult.NotEditable -> Unit
            }
        }

    /** S1144: stored track preference for [url], null when the channel has none. */
    suspend fun readTrackPreference(url: String): StreamTrackPreferenceUseCase.TrackPreference? =
        streamTrackPreferenceUseCase.read(url)

    /** S1144: persist the audio/subtitle picks the channel dialog produced. */
    fun writeTrackPreference(
        url: String,
        audioIso: String?,
        subtitleIso: String?,
        subtitlesEnabled: Boolean?,
    ) {
        viewModelScope.launch {
            streamTrackPreferenceUseCase.writeAudio(url, audioIso)
            streamTrackPreferenceUseCase.writeSubtitle(url, subtitleIso, subtitlesEnabled)
        }
    }

    /**
     * S1152: record this radio station as the last active stream, so a cold start resumes it. Only
     * AUDIO is ever recorded: video playback does not survive the process anyway, and recording it
     * made every later launch reopen this screen for 48 h (owner report 2026-07-26).
     */
    fun persistStreamResume(source: StreamSourceEntity) {
        if (source.mediaKind != "AUDIO") return
        viewModelScope.launch {
            streamResumeStateRepository.save(
                StreamResumeState(
                    url = source.url,
                    title = source.title,
                    mediaKind = source.mediaKind,
                    wasPlaying = true,
                    savedAt = System.currentTimeMillis(),
                ),
            )
        }
    }

    /** S1152: drop the resume record when the user explicitly stops the current stream. */
    fun clearStreamResume() {
        viewModelScope.launch { streamResumeStateRepository.clear() }
    }

    /**
     * S1152: leaving the screen without anything still playing means there is nothing to resume - drop
     * the record so the next cold start opens the normal main screen. Runs on the application scope
     * because viewModelScope is already cancelled by the time the host is torn down.
     */
    fun clearStreamResumeOnExit() {
        applicationScope.launch { streamResumeStateRepository.clear() }
    }

    /** [openFile] is set for a picked local file; [listUrl] then only names it. */
    fun onImport(listUrl: String, openFile: (() -> InputStream?)? = null) = viewModelScope.launch {
        if (listUrl.isBlank()) {
            _events.send(StreamsEvent.ImportFailed(R.string.streams_error_invalid_url))
            return@launch
        }
        when (val result = importStreamPlaylist(listUrl, openFile)) {
            is ImportStreamPlaylistUseCase.ImportResult.Success ->
                _events.send(StreamsEvent.ImportFinished(result.inserted))
            ImportStreamPlaylistUseCase.ImportResult.Empty ->
                _events.send(StreamsEvent.ImportFinished(0))
            ImportStreamPlaylistUseCase.ImportResult.NotPlaylist ->
                _events.send(StreamsEvent.ImportFailed(R.string.streams_error_playlist_file))
            ImportStreamPlaylistUseCase.ImportResult.HlsManifest ->
                _events.send(StreamsEvent.ImportFailed(R.string.streams_error_playlist_hls_manifest))
            ImportStreamPlaylistUseCase.ImportResult.UnsupportedFormat ->
                _events.send(StreamsEvent.ImportFailed(R.string.streams_error_playlist_json_unsupported))
            is ImportStreamPlaylistUseCase.ImportResult.Failure -> _events.send(
                StreamsEvent.ImportFailed(
                    if (openFile == null) R.string.streams_error_network else R.string.streams_error_playlist_file
                )
            )
        }
    }

    /**
     * S1780: drops every downloaded channel, keeping the hand-added ones.
     *
     * The confirmation belongs to the screen, not here - by the time this runs the user has already
     * agreed, and a ViewModel that re-asked would put the question in two places.
     */
    fun onClearDownloaded() = viewModelScope.launch {
        val removed = clearDownloadedStreams()
        _events.send(StreamsEvent.DownloadedCleared(removed))
    }

    /** Downloads/refreshes the curated FastMediaSorter catalog; reports the added/updated/removed delta. */
    fun onImportCatalog() = viewModelScope.launch {
        _state.update { it.copy(isImporting = true) }
        try {
            when (val result = importStreamCatalog()) {
                is ImportStreamCatalogUseCase.CatalogImportResult.Success -> {
                    // S0659: advance the refresh throttle on a completed sync so the policy back-offs apply.
                    sessionStore.writeCatalogRefreshAt(System.currentTimeMillis())
                    // Before the event, never after: the Activity answers it by opening the atlas offers.
                    artworkManifest.invalidate()
                    _events.send(StreamsEvent.CatalogUpdated(result.added, result.updated, result.removed))
                }
                ImportStreamCatalogUseCase.CatalogImportResult.Empty -> {
                    // A reachable-but-empty catalog still counts as a refresh; advance the throttle too.
                    sessionStore.writeCatalogRefreshAt(System.currentTimeMillis())
                    _events.send(StreamsEvent.Message(R.string.streams_catalog_empty))
                }
                is ImportStreamCatalogUseCase.CatalogImportResult.Failure ->
                    _events.send(StreamsEvent.Message(R.string.streams_error_network))
            }
        } finally {
            _state.update { it.copy(isImporting = false) }
        }
    }

    /**
     * S2508 criterion 4: a descriptor arriving by QR or file becomes an ordinary channel, so the
     * payload goes straight to the shared import use case and only its verdict reaches the screen.
     */
    fun onImportBroadcastDescriptor(payload: String, password: String? = null) = viewModelScope.launch {
        // LIVE-BROADCAST item M: a protected descriptor with no pair on this device asks for the password first;
        // cancelling that question imports nothing.
        if (password == null && importStreamBroadcast.needsPassword(payload)) {
            _events.send(StreamsEvent.BroadcastPasswordRequired(payload))
            return@launch
        }
        val result = importStreamBroadcast(payload, password)
        if (result is ImportStreamBroadcastUseCase.ImportResult.Waiting) {
            _events.send(StreamsEvent.BroadcastWaiting(result.streamId))
            return@launch
        }
        val messageRes = when (result) {
            ImportStreamBroadcastUseCase.ImportResult.Success,
            is ImportStreamBroadcastUseCase.ImportResult.Waiting,
            -> R.string.broadcast_import_success
            ImportStreamBroadcastUseCase.ImportResult.Updated -> R.string.broadcast_import_refreshed
            ImportStreamBroadcastUseCase.ImportResult.Duplicate -> R.string.streams_error_duplicate_url
            ImportStreamBroadcastUseCase.ImportResult.InvalidUrl -> R.string.streams_error_invalid_url
            ImportStreamBroadcastUseCase.ImportResult.Expired -> R.string.stream_broadcast_link_expired
            ImportStreamBroadcastUseCase.ImportResult.InvalidDescriptor ->
                R.string.broadcast_import_malformed
            ImportStreamBroadcastUseCase.ImportResult.SecretStorageUnavailable ->
                R.string.broadcast_import_secret_storage_failed
            ImportStreamBroadcastUseCase.ImportResult.UnsupportedVersion -> {
                Timber.i("LIVE-BROADCAST: descriptor schema above supported refused as format-unsupported")
                ExchangeMessageText.what(ExchangeMessage.FORMAT_UNSUPPORTED)
            }
        }
        _events.send(StreamsEvent.Message(messageRes))
    }

    /**
     * S4444: [playedUrl] plays the broadcast row [source], stored at [storedUrl]. The player and the inline audio
     * see only the played address, often a loopback bridge, and learn the row here to read its end and to resolve
     * it again from the top (LIVE-BROADCAST item T, DEVICE-EXCHANGE 7.7).
     */
    fun onBroadcastResolved(source: StreamSourceEntity, playedUrl: String, storedUrl: String) =
        BroadcastPlaybackSessions.register(playedUrl, source.copy(url = storedUrl))

    /** A protected broadcast refused [source]'s pair: keep the typed [password] and play the row again. */
    fun onBroadcastPasswordEntered(source: StreamSourceEntity, password: String) = viewModelScope.launch {
        if (importStreamBroadcast.replacePassword(source.id, password)) {
            _events.send(StreamsEvent.PlayRequested(source))
        } else {
            _events.send(StreamsEvent.Message(R.string.broadcast_password_protected))
        }
    }

    // S3881: no persistSession() here - the query is never written (S1054), so a keystroke would only
    // re-write an unchanged filter and, landing before seedInitialFilter() reads the session, mark the
    // seed as applied and overwrite the saved sort/facets with the defaults.
    fun onQueryChanged(query: String) {
        _filter.update { it.copy(query = query) }
    }

    fun onFilter(
        category: String? = null,
        topic: String? = null,
        language: String? = null,
        country: String? = null,
        domain: String? = null,
        mediaKind: MediaKindFilter = MediaKindFilter.ALL,
        pinnedOnly: Boolean = false,
    ) {
        val previousKind = _filter.value.mediaKind
        _filter.update {
            it.copy(
                category = category,
                topic = topic,
                language = language,
                country = country,
                domain = domain,
                mediaKind = mediaKind,
                pinnedOnly = pinnedOnly,
            )
        }
        afterFilterApplied(previousKind, mediaKind)
    }

    /**
     * S1473: the tail every filter change shares - the video display switch, then the session write.
     * Both entry points run it so a single-facet change cannot drift away from the dialog path.
     */
    private fun afterFilterApplied(previousKind: MediaKindFilter, newKind: MediaKindFilter) {
        applyVideoFilterDisplayMode(previousKind, newKind)
        persistSession()
    }

    /**
     * S1473: change only the media-kind facet, carrying every other facet over untouched.
     *
     * [onFilter] defaults each unpassed facet, so calling it from the inline trigger would silently
     * clear category, topic, language, country and the pinned-only flag. No default value here - a
     * defaulted single-facet setter is exactly how that trap was built.
     */
    fun onMediaKindFilter(mediaKind: MediaKindFilter) {
        val previousKind = _filter.value.mediaKind
        if (previousKind == mediaKind) return
        _filter.update { it.copy(mediaKind = mediaKind) }
        afterFilterApplied(previousKind, mediaKind)
    }

    // S1154: video previews are only meaningful in GRID, so entering the VIDEO filter auto-switches to
    // GRID and remembers the prior mode; leaving VIDEO restores it. The auto mode is never persisted as
    // the user's default (only onToggleDisplayMode writes it), so a manual LIST choice is never lost.
    private var modeBeforeVideoFilter: DisplayMode? = null

    private fun applyVideoFilterDisplayMode(previousKind: MediaKindFilter, newKind: MediaKindFilter) {
        val enteringVideo = newKind == MediaKindFilter.VIDEO && previousKind != MediaKindFilter.VIDEO
        val leavingVideo = previousKind == MediaKindFilter.VIDEO && newKind != MediaKindFilter.VIDEO
        when {
            enteringVideo -> {
                modeBeforeVideoFilter = _state.value.displayMode
                if (_state.value.displayMode != DisplayMode.GRID) {
                    _state.update { it.copy(displayMode = DisplayMode.GRID) }
                }
            }
            leavingVideo -> {
                modeBeforeVideoFilter?.let { restore -> _state.update { it.copy(displayMode = restore) } }
                modeBeforeVideoFilter = null
            }
        }
    }

    fun onSort(mode: SortMode) {
        // S2669: an explicit sort is the user overriding the curator - the collection stays selected,
        // only its ordering yields.
        _filter.update { it.copy(sort = mode, collectionOrderApplied = false) }
        persistSession()
    }

    /**
     * S2669: select a curated collection, or pass null to return to the whole catalog. The membership
     * map is read here and only here - once per selection change - so the per-keystroke filter pass
     * stays a map lookup.
     */
    fun onCollectionSelected(collectionId: String?) {
        collectionSelectionJob?.cancel()
        collectionSelectionJob = viewModelScope.launch { applyCollectionSelection(collectionId) }
    }

    private suspend fun applyCollectionSelection(collectionId: String?) {
        if (_filter.value.collectionId == collectionId) return
        val memberOrder = collectionId
            ?.let { id -> observeStreamCollections.memberOrder(id) }
            .orEmpty()
        currentCoroutineContext().ensureActive()
        _filter.update {
            it.copy(
                collectionId = collectionId,
                collectionMemberOrder = memberOrder,
                collectionOrderApplied = collectionId != null,
            )
        }
    }

    /**
     * S2669: a refreshed catalog may no longer carry the selected collection. Leaving the id set would
     * filter the list against a membership map that can never be repopulated, i.e. show nothing with no
     * visible chip to clear.
     */
    private suspend fun dropSelectionIfCollectionGone(state: StreamsUiState) {
        val selected = state.filter.collectionId ?: return
        if (state.collections.none { it.id == selected }) onCollectionSelected(null)
    }

    /**
     * S4133: a saved language or country that the catalog no longer carries - its vocabulary was closed,
     * or a refresh dropped the last channel - would leave an empty list behind an active filter. It is
     * cleared back to "All" and the cleared state is persisted. An empty facet list (first run, import
     * not finished) proves nothing about the saved value, so it never clears.
     */
    private fun dropVanishedFacetSelection(state: StreamsUiState) {
        val language = state.filter.language
        val country = state.filter.country
        val domain = state.filter.domain
        val dropLanguage = language != null && state.facets.languages.isNotEmpty() &&
            state.facets.languages.none { it.equals(language, ignoreCase = true) }
        val dropCountry = country != null && state.facets.countries.isNotEmpty() &&
            country !in state.facets.countries
        val dropDomain = domain != null && state.facets.domains.isNotEmpty() &&
            state.facets.domains.none { it.equals(domain, ignoreCase = true) }
        if (!dropLanguage && !dropCountry && !dropDomain) return
        _filter.update { current ->
            current.copy(
                language = if (dropLanguage) null else current.language,
                country = if (dropCountry) null else current.country,
                domain = if (dropDomain) null else current.domain,
            )
        }
        persistSession()
    }

    /** S0675: flip list<->grid display mode, emit it, and persist the new mode for the next screen open. */
    fun onToggleDisplayMode() {
        val newMode = if (_state.value.displayMode == DisplayMode.GRID) DisplayMode.LIST else DisplayMode.GRID
        _state.update { it.copy(displayMode = newMode) }
        // S1154: a deliberate switch while the VIDEO filter is active becomes the new restore baseline,
        // so leaving the filter does not clobber the in-filter choice with the pre-video mode.
        if (_filter.value.mediaKind == MediaKindFilter.VIDEO && modeBeforeVideoFilter != null) {
            modeBeforeVideoFilter = newMode
        }
        viewModelScope.launch { sessionStore.writeDisplayMode(newMode.name) }
    }

    /**
     * S0659: persist the user-chosen sort/media-filter (plus facets) so the next open restores them. Marks
     * the seed as applied so the async init seed can never overwrite a change the user just made.
     * S1054: the free-text query is not written - it is a one-shot input that resets on every open.
     */
    private fun persistSession() {
        initialFilterApplied = true
        val filter = _filter.value
        viewModelScope.launch {
            sessionStore.writeFilterState(
                sort = filter.sort.name,
                mediaFilter = filter.mediaKind.name,
                category = filter.category,
                topic = filter.topic,
                language = filter.language,
                country = filter.country,
                pinnedOnly = filter.pinnedOnly,
            )
            sessionStore.writeDomainFilter(filter.domain)
        }
    }

    // S0659: bridge the persisted domain enums (StreamDefaultSort / StreamMediaTypeFilter) to the UI
    // enums the filter uses. Constant names are kept identical across the two enum families, but the
    // mapping is explicit (not name-based) so a future divergence is a compile error, not silent drift.

    private fun StreamDefaultSort.toSortMode(): SortMode = when (this) {
        StreamDefaultSort.NAME -> SortMode.NAME
        StreamDefaultSort.TOPIC -> SortMode.TOPIC
        StreamDefaultSort.LANGUAGE -> SortMode.LANGUAGE
        StreamDefaultSort.COUNTRY -> SortMode.COUNTRY
        StreamDefaultSort.RECENT -> SortMode.RECENT
    }

    private fun StreamMediaTypeFilter.toMediaKind(): MediaKindFilter = when (this) {
        StreamMediaTypeFilter.ALL -> MediaKindFilter.ALL
        StreamMediaTypeFilter.AUDIO -> MediaKindFilter.AUDIO
        StreamMediaTypeFilter.VIDEO -> MediaKindFilter.VIDEO
    }

    // Decode a persisted last-session enum name back to the UI enum; unknown/legacy names fall through
    // to the caller's default via the null result.
    private fun String.toSortMode(): SortMode? = SortMode.values().firstOrNull { it.name == this }

    private fun String.toMediaKind(): MediaKindFilter? =
        MediaKindFilter.values().firstOrNull { it.name == this }

    // Decode a persisted DisplayMode name; an unknown/legacy name yields null so the caller falls back to LIST.
    private fun String.toDisplayMode(): DisplayMode? =
        DisplayMode.values().firstOrNull { it.name == this }

    /** S0783: add or remove the channel from the shared Favorites (independent of pin). */
    fun toggleStreamFavorite(source: StreamSourceEntity) = viewModelScope.launch {
        favoritesUseCase.toggleStreamFavorite(source)
    }

    /** S0637: resolve a home-screen shortcut URL to its source and ask the Activity to play it. */
    fun playByUrl(url: String) = viewModelScope.launch {
        val source = getStreamSourceByUrl(url)
        if (source != null) {
            _events.send(StreamsEvent.PlayRequested(source))
        } else {
            _events.send(StreamsEvent.Message(R.string.streams_shortcut_channel_missing))
        }
    }

    /**
     * S0711: cheap synchronous snapshot of whether any network transport is active. A stream cannot
     * be reached with no Wi-Fi/cellular/ethernet, so the play path consults this to refuse fast
     * instead of letting ExoPlayer/the fullscreen player spin until a connection timeout.
     */
    // S1944: a property for the same reason as isWearSendAvailable above - the class is at detekt's
    // TooManyFunctions ceiling and a property accessor is not counted. Value and callers unchanged.
    val hasNetworkForStream: Boolean get() = networkContextAnalyzer.hasAnyNetwork()

    /** S0699: remember the user's current list position so the next screen open lands on the same channel. */
    fun onScrollPositionChanged(position: Int) = viewModelScope.launch {
        if (position >= 0) sessionStore.writeScrollPosition(position)
    }

    // S0695: the pin affordance is a toggle - re-tapping a pinned channel unpins it (the icon already
    // flips filled/outline on rebind, so the gesture is self-evident). Without this a pinned row could
    // only be unpinned via the overflow menu, contradicting the documented long-press toggle.
    fun onPin(source: StreamSourceEntity) = viewModelScope.launch {
        if (source.pinned) unpinStreamSource(source.id) else pinStreamSource(source.id)
    }

    /** S5508, STREAM-BANK 2.17: reversibly hide a catalog channel keeping pins, order, and history. */
    fun onHide(source: StreamSourceEntity) = viewModelScope.launch {
        hideStreamSource.hide(source)
    }

    /** S5508, STREAM-BANK 2.17: restore one locally hidden catalog channel. */
    fun onUnhide(source: StreamSourceEntity) = viewModelScope.launch {
        hideStreamSource.unhide(source)
    }

    /** S5508, STREAM-BANK 2.17: restore every locally hidden catalog channel. */
    fun onUnhideAll() = viewModelScope.launch {
        hideStreamSource.unhideAll()
    }

    /** S0938: move a pinned channel within the pinned set; the ordered DAO queries re-emit the new order. */
    fun onMovePinned(source: StreamSourceEntity, move: PinnedStreamMove) = viewModelScope.launch {
        reorderPinnedStream(source.id, move)
    }

    fun watchBroadcastStart(streamId: String, endpoints: String?): Flow<BroadcastStartState> =
        watchBroadcastStartUseCase.get()(streamId, endpoints)

    fun onRemove(source: StreamSourceEntity) = viewModelScope.launch {
        removeStreamSource(source)
        // S0712: drop the channel's persisted last-frame thumbnail so removed channels leave no orphan.
        streamFramePersistentStore.remove(source.url)
    }

    /** S0593: the inline-audio stream reached playback - green bullet, and counted as a play. */
    fun recordStreamPlaySuccess(id: String) =
        viewModelScope.launch { recordStreamPlayOutcome.recordPlaySuccess(id) }

    /** S0700: record a reachability-probe / grid-capture outcome - reachable -> green, else amber (not red). */
    fun recordStreamProbeOutcome(id: String, reachable: Boolean) =
        viewModelScope.launch { recordStreamPlayOutcome.recordProbe(id, reachable) }

    /**
     * S1509: record a terminal inline-audio failure, charging it to the channel only when the device
     * had a network. [hasNetwork] is passed in rather than sampled here so the row bullet and the
     * dialog the caller raises describe the same instant.
     */
    fun recordStreamPlayFailure(id: String, hasNetwork: Boolean) =
        viewModelScope.launch { recordStreamPlayOutcome.recordPlayFailure(id, hasNetwork) }

    /** S0577: persist the background-audio exit preference chosen from the streams exit dialog. */
    fun updateExitBehavior(behavior: BackgroundAudioExitBehavior) = viewModelScope.launch {
        settingsRepository.updateSettings { it.copy(backgroundAudioExitBehavior = behavior) }
    }

    /** S4392: re-polls live broadcasts of the exchange account on screen start or pull-to-refresh. */
    fun refreshLiveBroadcasts() {
        liveRefresh.value = System.currentTimeMillis()
    }

    companion object {
        // S0659: PERIODIC_WIFI opportunistically auto-refreshes at most once a day (no WorkManager periodic
        // job). S4459: ON_OPEN has no timer any more - what is published decides. S4461: the day only bounds
        // how often PERIODIC_WIFI asks; the download itself still waits for a changed published list.
        private const val PERIODIC_THROTTLE_MS = 24 * 60 * 60 * 1000L
        private const val SOURCE_ORIGIN_MANUAL = "MANUAL"
        private const val SOURCE_ORIGIN_LIVE_BROADCAST = "LIVE_BROADCAST"

        /**
         * Filters by case-insensitive query (title/topic/language substring) and the active facets, then
         * orders pinned-first followed by the chosen [SortMode]. Category, language and media-kind facets
         * are ANDed: each unset facet passes everything, so a separate ALL/ANY match-mode toggle is
         * redundant (selecting "All" on a facet already disables it). An active language facet now keeps
         * only rows whose language tokens explicitly contain that language, while rows without a language
         * stay visible only under "All". The category facet folds VIDEO and RTSP transports into a
         * single video bucket, while MANUAL rows belong only to Own. The incoming list is already
         * pinned-first from the DAO; re-sorting keeps that invariant explicit and stable. `internal` so
         * the pure filter logic is unit-testable without the ViewModel's injected graph.
         *
         * S1502: returns the two halves separately rather than concatenated. This is the only place the
         * catalog is partitioned - every downstream consumer reads the halves off the state instead of
         * walking all ~20k rows again to re-derive a split that was already computed here.
         */
        internal fun applyFilter(
            sources: List<StreamSourceEntity>,
            filter: StreamsFilter,
            // S1477: rubric sorting orders by the LABEL the user reads, not by the catalog's English id -
            // otherwise "По рубрике" lists Russian names in English alphabetical order, which reads as
            // no sorting at all. Identity by default so the pure filter stays testable without a Context.
            topicLabel: (String?) -> String? = { it },
        ): FilteredStreams {
            // S1502: the query is split into tokens but NOT lowercased - matching folds case per comparison
            // instead, so neither side allocates a lowercased copy per catalog row on every keystroke.
            val tokens = queryTokens(filter.query)
            // S4614: the free-text half reads the rubric label of every row on each keystroke, and the label
            // is a Resources lookup. Memoised per pass so each distinct topic is resolved once, not once per row.
            val labelCache = HashMap<String?, String?>()
            val labelOf: (String?) -> String? = { topic -> labelCache.getOrPut(topic) { topicLabel(topic) } }
            val matched = sources.filter { source -> matchesFacets(source, filter, tokens, labelOf) }
            // S4613: the Recent category is itself an ordering - a "played lately" list sorted by name
            // would hide the one property it exists to show - so it outranks the sort mode and the
            // curator's order for as long as it is active.
            val secondary: Comparator<StreamSourceEntity> = when {
                filter.mediaKind == MediaKindFilter.RECENT -> lastPlayedOrder()
                filter.collectionOrderApplied -> curatorOrder(filter.collectionMemberOrder)
                else -> sortModeOrder(filter.sort, topicLabel)
            }
            // S0938: pinned rows keep their manual order (the incoming list is already sortIndex-ordered
            // within pinned by the DAO), so the reorder menu commands are visible here; only the unpinned
            // catalog rows follow the chosen secondary sort. `partition` preserves the input order.
            val (pinned, unpinned) = matched.partition { it.pinned }
            return FilteredStreams(pinned = pinned, unpinned = unpinned.sortedWith(secondary))
        }

        /**
         * One row against every active facet, ANDed. Split out of [applyFilter] so each half stays
         * within the complexity budget: this is the facet logic, [applyFilter] is the ordering, and
         * the free-text half lives in [matchesQuery].
         */
        private fun matchesFacets(
            source: StreamSourceEntity,
            filter: StreamsFilter,
            tokens: List<String>,
            labelOf: (String?) -> String?,
        ): Boolean {
            val queryHit = matchesQuery(source, tokens, labelOf)
            val categoryHit = filter.category == null || source.category == filter.category
            val languageHit = filter.language == null ||
                StreamLanguageInference.effectiveLanguages(source.language, source.country, source.url)
                    .any { it.equals(filter.language, ignoreCase = true) }
            // Country is a single code, so a plain equality (like category), not token matching.
            val countryHit = filter.country == null || source.country == filter.country
            val domainHit = filter.domain == null ||
                StreamDomainExtractor.extractTld(source.url).equals(filter.domain, ignoreCase = true)
            val mediaHit = matchesMediaCategory(source, filter.mediaKind)
            val topicHit = filter.topic == null || source.topic == filter.topic
            // S0696: pinned-only keeps just the user-pinned rows when the facet is on.
            val pinnedHit = !filter.pinnedOnly || source.pinned
            val collectionHit = matchesCollection(source, filter)
            return queryHit && categoryHit && languageHit && countryHit && domainHit &&
                mediaHit && topicHit && pinnedHit && collectionHit
        }

        /**
         * S4886: the filter that shows a row the user has just added, or null when [filter] already shows it.
         *
         * Own is the one bucket every manual row belongs to, so it is tried first and keeps the dialog facets.
         * Those facets are cleared only when Own alone still hides the row. The query and the selected
         * collection are left alone: their own widgets display them, and the filter state cannot reset them.
         */
        internal fun revealFilterFor(source: StreamSourceEntity, filter: StreamsFilter): StreamsFilter? {
            val passes: (StreamsFilter) -> Boolean = {
                matchesFacets(source, it, queryTokens(it.query)) { label -> label }
            }
            val own = filter.copy(mediaKind = MediaKindFilter.OWN)
            return when {
                passes(filter) -> null
                passes(own) -> own
                else -> own.copy(
                    category = null,
                    topic = null,
                    language = null,
                    country = null,
                    domain = null,
                    pinnedOnly = false,
                )
            }
        }

        private fun matchesMediaCategory(
            source: StreamSourceEntity,
            category: MediaKindFilter,
        ): Boolean {
            val isManual = source.sourceOrigin == SOURCE_ORIGIN_MANUAL
            val isLive = source.sourceOrigin == SOURCE_ORIGIN_LIVE_BROADCAST
            // AUDIO and VIDEO judge the kind alone (STREAM-BANK 05 section 5): a channel the user typed
            // in is still audio, and Own is an extra way to find it rather than its only bucket.
            return when (category) {
                MediaKindFilter.ALL -> !isLive
                MediaKindFilter.AUDIO -> !isLive && source.mediaKind == "AUDIO"
                MediaKindFilter.VIDEO ->
                    !isLive && (source.mediaKind == "VIDEO" || source.mediaKind == "RTSP")
                MediaKindFilter.OWN -> isManual || isLive
                MediaKindFilter.RECENT -> !isLive && source.lastPlayedAt != null
            }
        }

        private val QUERY_SEPARATORS = Regex("[^\\p{L}\\p{M}\\p{N}]+")

        /**
         * The words of a search query, punctuation and brackets dropped. A query with no letter or digit
         * at all stays one token, so that it still narrows the list.
         */
        private fun queryTokens(query: String): List<String> {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return emptyList()
            return trimmed.split(QUERY_SEPARATORS).filter(String::isNotEmpty).ifEmpty { listOf(trimmed) }
        }

        /**
         * The free-text half of [matchesFacets], split out for the same reason that function was
         * split out of `applyFilter`: each half stays within the complexity budget. Every token must
         * be found, each in any of the searched fields, folding case per comparison instead of
         * allocating a lowercased copy of the row.
         */
        private fun matchesQuery(
            source: StreamSourceEntity,
            tokens: List<String>,
            labelOf: (String?) -> String?,
        ): Boolean = tokens.all { token ->
            source.title.contains(token, ignoreCase = true) ||
                source.topic?.contains(token, ignoreCase = true) == true ||
                // S4614: a reader of the localized list types the rubric word the row shows, not the catalog id.
                labelOf(source.topic)?.contains(token, ignoreCase = true) == true ||
                source.language?.contains(token, ignoreCase = true) == true
        }

        /**
         * S2669: membership is a map lookup, never a scan. The map was built once when the selection
         * changed; rebuilding it here would put a membership pass over the whole bank behind every
         * keystroke, which is the failure the strategic risk table names.
         */
        private fun matchesCollection(source: StreamSourceEntity, filter: StreamsFilter): Boolean =
            filter.collectionId == null || filter.collectionMemberOrder.containsKey(source.url)

        /**
         * S2669: the curator's reading order, ties broken by name. A row with no entry cannot reach
         * this comparator while a collection is selected - [matchesCollection] already dropped it - so
         * the fallback rung only guards a selection cleared between the filter and the sort.
         */
        private fun curatorOrder(memberOrder: Map<String, Int>): Comparator<StreamSourceEntity> =
            compareBy<StreamSourceEntity> { memberOrder[it.url] ?: Int.MAX_VALUE }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }

        private fun sortModeOrder(
            sort: SortMode,
            topicLabel: (String?) -> String?,
        ): Comparator<StreamSourceEntity> = when (sort) {
            SortMode.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }
            SortMode.TOPIC -> compareBy(nullsLast(String.CASE_INSENSITIVE_ORDER)) { topicLabel(it.topic) }
            SortMode.LANGUAGE -> compareBy(nullsLast(String.CASE_INSENSITIVE_ORDER)) { it.language }
            SortMode.COUNTRY -> compareBy(nullsLast(String.CASE_INSENSITIVE_ORDER)) { it.country }
            SortMode.RECENT -> compareByDescending { it.addedAt }
        }

        /** S4613: newest play first, ties by name; the category has already dropped unstamped rows. */
        private fun lastPlayedOrder(): Comparator<StreamSourceEntity> =
            compareByDescending<StreamSourceEntity> { it.lastPlayedAt }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }

        internal fun facetsOf(sources: List<StreamSourceEntity>): StreamsFacets {
            val facets = StreamsFacets(
                categories = sources.mapNotNull { it.category?.takeIf(String::isNotBlank) }.distinct().sorted(),
                topics = sources.mapNotNull { it.topic?.takeIf(String::isNotBlank) }.distinct().sorted(),
                // Catalog language cells can be comma-separated (e.g. "russian,ukrainian"), and
                // rows with blank language infer primary language(s) from country or national ccTLD.
                languages = sources.asSequence()
                    .flatMap {
                        StreamLanguageInference.effectiveLanguages(it.language, it.country, it.url).asSequence()
                    }
                    .map { it.lowercase() }
                    .distinct()
                    .sorted()
                    .toList(),
                // Country is a single ISO 3166-1 alpha-2 code per row (never comma-split, unlike language).
                countries = sources.mapNotNull { it.country?.takeIf(String::isNotBlank) }.distinct().sorted(),
                // Top-level domain extracted from each stream URL (e.g. ".ua", ".com").
                domains = sources.asSequence()
                    .mapNotNull { StreamDomainExtractor.extractTld(it.url) }
                    .distinct()
                    .sorted()
                    .toList(),
            )
            return facets
        }
    }

    /**
     * S1502: the filter's two halves, kept apart all the way to the adapters. Concatenating them is a
     * one-line join at the single point that needs a flat list; re-deriving the split by partitioning
     * that flat list is a full catalog walk, which is what this type exists to stop.
     */
    internal data class FilteredStreams(
        val pinned: List<StreamSourceEntity>,
        val unpinned: List<StreamSourceEntity>,
    )

    data class StreamsUiState(
        val sources: List<StreamSourceEntity> = emptyList(),
        // S1502: the pinned/unpinned split as applyFilter computed it - never re-derived from `sources`.
        val pinned: List<StreamSourceEntity> = emptyList(),
        val unpinned: List<StreamSourceEntity> = emptyList(),
        val filter: StreamsFilter = StreamsFilter(),
        val facets: StreamsFacets = StreamsFacets(),
        // S2669: the delivered curated collections, still carrying their raw locale maps - the display
        // name depends on the app locale, which is resolved at the presentation edge. The domain model,
        // not the Room entity, so screens stay decoupled from the schema (S2103).
        val collections: List<StreamCollection> = emptyList(),
        val isLoading: Boolean = true,
        val isImporting: Boolean = false,
        // A facet change is being applied and the list still shows the previous selection.
        val isFiltering: Boolean = false,
        val displayMode: DisplayMode = DisplayMode.LIST,
        // Tells an empty catalog from a filter that hid everything - the two need different remedies.
        val hasStoredSources: Boolean = false,
    ) {
        val isEmpty: Boolean get() = !isLoading && sources.isEmpty()
        val isFilteredEmpty: Boolean get() = isEmpty && hasStoredSources
    }

    /** Distinct facet values present in the catalog, surfaced for the filter UI. */
    data class StreamsFacets(
        val categories: List<String> = emptyList(),
        val topics: List<String> = emptyList(),
        val languages: List<String> = emptyList(),
        val countries: List<String> = emptyList(),
        val domains: List<String> = emptyList(),
    )

    data class StreamsFilter(
        val query: String = "",
        val category: String? = null,
        val topic: String? = null,
        val language: String? = null,
        val country: String? = null,
        val domain: String? = null,
        val mediaKind: MediaKindFilter = MediaKindFilter.ALL,
        // S0696: when true, keep only the streams the user personally pinned.
        val pinnedOnly: Boolean = false,
        val sort: SortMode = SortMode.NAME,
        // S2669: the curated collection the user selected, or null for the whole catalog.
        val collectionId: String? = null,
        // S2669: stream url -> the curator's position, for the selected collection only. Carried in the
        // filter rather than looked up per row because the filter pass walks ~20k rows on every
        // keystroke; a per-application membership query there is exactly the cost this map avoids.
        val collectionMemberOrder: Map<String, Int> = emptyMap(),
        // S2669: true while the collection's own order governs the unpinned half. An explicit sort
        // clears it, which is how "the user's sort wins over the curator's order" is expressed.
        val collectionOrderApplied: Boolean = false,
    )

    enum class SortMode { NAME, TOPIC, LANGUAGE, COUNTRY, RECENT }

    /** Category facet: media buckets exclude manual rows; OWN contains every manual row regardless of kind. */
    enum class MediaKindFilter { ALL, AUDIO, VIDEO, OWN, RECENT }

    // STREAM-MARKS-SYNC rule 27: the marks outcome of the current menu run, shown with the file outcome.
    private var syncMarks: List<StreamMarksAccountReport> = emptyList()

    fun onSyncRequested() {
        val current = _syncState.value
        val active = current is StreamSyncUiState.Preparing ||
            current is StreamSyncUiState.PreviewReady ||
            current is StreamSyncUiState.Committing
        if (active) return
        viewModelScope.launch {
            _syncState.value = StreamSyncUiState.Preparing
            syncMarks = streamMarksSyncManager.get().syncNowAndAwait()
            // A server account alone asks for no Drive sign-in, so the file favourites stay out of this run.
            if (syncMarks.isNotEmpty() && syncMarks.none { it.isDrive }) {
                _syncState.value = StreamSyncUiState.Result(report = null, marks = syncMarks)
                return@launch
            }
            val sync = synchronizeFavoritesAndPinnedStreams.get()
            if (!sync.ensureAuthenticated()) {
                _syncState.value = StreamSyncUiState.SignInRequired
                return@launch
            }
            sync.prepare()
                .onSuccess { preview ->
                    if (preview.favoritesPreview != null) {
                        _syncState.value = StreamSyncUiState.PreviewReady(preview)
                    } else {
                        runSyncCommit(preview)
                    }
                }
                .onFailure { _syncState.value = mapStreamSyncFailure(it, syncMarks) }
        }
    }

    fun onSyncPreviewConfirmed(preview: SynchronizeFavoritesAndPinnedStreamsUseCase.SyncPreview) {
        if (_syncState.value !is StreamSyncUiState.PreviewReady) return
        viewModelScope.launch { runSyncCommit(preview) }
    }

    private suspend fun runSyncCommit(preview: SynchronizeFavoritesAndPinnedStreamsUseCase.SyncPreview) {
        _syncState.value = StreamSyncUiState.Committing
        synchronizeFavoritesAndPinnedStreams.get().commit(preview)
            .onSuccess { _syncState.value = StreamSyncUiState.Result(it, syncMarks) }
            .onFailure { _syncState.value = mapStreamSyncFailure(it, syncMarks) }
    }

    fun onSyncSignInRequested(activity: Activity) {
        viewModelScope.launch {
            val mapped = mapStreamSyncSignInResult(synchronizeFavoritesAndPinnedStreams.get().signIn(activity))
            _syncState.value = mapped ?: StreamSyncUiState.Idle
            if (mapped == null) onSyncRequested()
        }
    }

    fun onSyncConsentRequested(activity: Activity) {
        viewModelScope.launch {
            val granted = synchronizeFavoritesAndPinnedStreams.get().grantAppFolder(activity)
            _syncState.value = StreamSyncUiState.Idle
            if (granted) onSyncRequested()
        }
    }

    /** True while the current menu run carried the marks sync, so the pinned half stays out of its texts. */
    fun hasMarksRun(): Boolean = syncMarks.isNotEmpty()

    fun onSyncDismissed() {
        _syncState.value = StreamSyncUiState.Idle
    }

    sealed interface StreamsEvent {
        data class Message(@StringRes val messageResId: Int) : StreamsEvent
        data class ImportFinished(val inserted: Int) : StreamsEvent

        /** A playlist import that added nothing because it failed; the reason needs more than a toast. */
        data class ImportFailed(@StringRes val messageResId: Int) : StreamsEvent

        /** S1780: how many downloaded channels the clear actually removed. */
        data class DownloadedCleared(val removed: Int) : StreamsEvent
        data class CatalogUpdated(val added: Int, val updated: Int, val removed: Int) : StreamsEvent
        data class PlayRequested(val source: StreamSourceEntity) : StreamsEvent

        /** S0699: ask the Activity to restore the saved list position once the row at [position] exists. */
        data class RestoreScroll(val position: Int) : StreamsEvent

        /** S0659: ON_OPEN policy asks the Activity to surface a dismissible catalog-refresh suggestion. */
        data object SuggestCatalogRefresh : StreamsEvent

        /** LIVE-BROADCAST item M: the descriptor is protected and this device has no password for it yet. */
        data class BroadcastPasswordRequired(val payload: String) : StreamsEvent

        /** S4247: the imported link names a broadcast that has not started; row [streamId] waits for it. */
        data class BroadcastWaiting(val streamId: String) : StreamsEvent
    }
}

sealed interface StreamSyncUiState {
    data object Idle : StreamSyncUiState
    data object Preparing : StreamSyncUiState
    data class PreviewReady(val preview: SynchronizeFavoritesAndPinnedStreamsUseCase.SyncPreview) :
        StreamSyncUiState
    data object Committing : StreamSyncUiState
    data object SignInRequired : StreamSyncUiState
    data object ConsentRequired : StreamSyncUiState

    /** [report] is null when only the marks ran; [marks] is empty while the marks sync is off. */
    data class Result(
        val report: FavoritesAndPinsSyncReport?,
        val marks: List<StreamMarksAccountReport> = emptyList(),
    ) : StreamSyncUiState
    data class Failure(
        val kind: StreamSyncErrorKind,
        val freeBytes: Long? = null,
        val marks: List<StreamMarksAccountReport> = emptyList(),
    ) : StreamSyncUiState
}

enum class StreamSyncErrorKind {
    DRIVE_UNAVAILABLE,
    CHANNEL_OFF,
    DAILY_LIMIT,
    NOT_ENOUGH_SPACE,
    INCOMPATIBLE_FILE,
    SIGN_IN_CANCELLED,
    NETWORK_ERROR,
    PLAY_SERVICES_UNAVAILABLE,
    AUTH_FAILED,
}

private fun mapStreamSyncSignInResult(result: IdentitySignInResult): StreamSyncUiState? = when (result) {
    is IdentitySignInResult.Success -> null
    IdentitySignInResult.Cancelled -> StreamSyncUiState.Failure(StreamSyncErrorKind.SIGN_IN_CANCELLED)
    is IdentitySignInResult.Failed -> {
        val kind = when (result.reason) {
            IdentityFailureReason.UserCancelled -> StreamSyncErrorKind.SIGN_IN_CANCELLED
            IdentityFailureReason.NetworkError -> StreamSyncErrorKind.NETWORK_ERROR
            IdentityFailureReason.PlayServicesUnavailable -> StreamSyncErrorKind.PLAY_SERVICES_UNAVAILABLE
            else -> StreamSyncErrorKind.AUTH_FAILED
        }
        StreamSyncUiState.Failure(kind)
    }
}

private fun mapStreamSyncFailure(
    error: Throwable,
    marks: List<StreamMarksAccountReport>,
): StreamSyncUiState {
    Timber.e(error, "Streams Drive sync failed")
    val mapped = when (error) {
        is DriveSignInRequired -> StreamSyncUiState.SignInRequired
        is DriveConsentRequired -> StreamSyncUiState.ConsentRequired
        is DriveChannelOff -> StreamSyncUiState.Failure(StreamSyncErrorKind.CHANNEL_OFF)
        is DriveDailyLimit -> StreamSyncUiState.Failure(StreamSyncErrorKind.DAILY_LIMIT)
        is DriveQueueFull -> StreamSyncUiState.Failure(StreamSyncErrorKind.NOT_ENOUGH_SPACE, error.freeBytes)
        is IncompatibleTransferFile -> StreamSyncUiState.Failure(StreamSyncErrorKind.INCOMPATIBLE_FILE)
        else -> StreamSyncUiState.Failure(StreamSyncErrorKind.DRIVE_UNAVAILABLE)
    }
    return if (mapped is StreamSyncUiState.Failure) mapped.copy(marks = marks) else mapped
}
