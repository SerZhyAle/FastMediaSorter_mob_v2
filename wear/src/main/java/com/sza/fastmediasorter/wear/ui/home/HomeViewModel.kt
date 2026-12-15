package com.sza.fastmediasorter.wear.ui.home

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.data.repository.WearFaviconAtlasStore
import com.sza.fastmediasorter.wear.domain.capability.WearDebugToolsGate
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.catalog.HomeSectionCatalog
import com.sza.fastmediasorter.wear.domain.catalog.WearAppCatalog
import com.sza.fastmediasorter.wear.domain.model.HomeSection
import com.sza.fastmediasorter.wear.domain.model.HomeSectionId
import com.sza.fastmediasorter.wear.domain.model.HomeSectionVisibility
import com.sza.fastmediasorter.wear.domain.model.LastUsedKind
import com.sza.fastmediasorter.wear.domain.model.LastUsedResource
import com.sza.fastmediasorter.wear.domain.model.WearApp
import com.sza.fastmediasorter.wear.domain.model.WearAppId
import com.sza.fastmediasorter.wear.domain.model.WearLaunchTarget
import com.sza.fastmediasorter.wear.domain.model.WearOpenUrlOnPhoneOutcome
import com.sza.fastmediasorter.wear.domain.model.WearTileTargetRef
import com.sza.fastmediasorter.wear.domain.model.WearViewMode
import com.sza.fastmediasorter.wear.domain.model.destinationFor
import com.sza.fastmediasorter.wear.domain.playback.WearBackgroundSessionState
import com.sza.fastmediasorter.wear.domain.repository.WearNowPlayingRepository
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.usecase.ResolveLastUsedResourceUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ResolveWearLaunchAddressUseCase
import com.sza.fastmediasorter.wear.service.WearPlaybackService
import com.sza.fastmediasorter.wear.ui.home.helpers.PhoneCompanionInputs
import com.sza.fastmediasorter.wear.ui.home.helpers.PhoneCompanionPromptManager
import com.sza.fastmediasorter.wear.ui.navigation.WearLaunchRoutes
import com.sza.fastmediasorter.wear.ui.navigation.WearRoutes
import com.sza.fastmediasorter.wear.ui.streams.WearFaviconAtlasSlicer
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

private const val SUBSCRIPTION_TIMEOUT_MS = 5_000L

/**
 * Turns the three visibility sources into the section list the home screen renders.
 *
 * The screen used to filter its own hardcoded chips; moving that here is what lets a new section be
 * added to the catalog without touching the screen at all.
 */
@Suppress("LongParameterList")
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val preferencesRepository: WearPreferencesRepository,
    private val resolveLastUsedResource: ResolveLastUsedResourceUseCase,
    private val resolveLaunchAddress: ResolveWearLaunchAddressUseCase,
    private val backgroundSessionState: WearBackgroundSessionState,
    private val faviconAtlasStore: WearFaviconAtlasStore,
    // S3116: decides whether the program stored as "opened last" exists in this build at all.
    private val capabilities: WearRestrictedCapabilities,
    private val debugToolsGate: WearDebugToolsGate,
    @ApplicationContext private val context: Context,
    nowPlayingRepository: WearNowPlayingRepository,
    // S4011: the paired phone's answer, which the phone-bound rows and the install offer follow.
    private val companionPrompts: PhoneCompanionPromptManager
) : ViewModel() {

    init {
        // S4011: asked on every creation of the home screen, which is every launch - no verdict from an
        // earlier process is trusted, since a phone out of range makes the rows useless regardless.
        companionPrompts.refresh()
    }

    private val faviconSlicer = WearFaviconAtlasSlicer { faviconAtlasStore.atlasFile() }

    override fun onCleared() {
        super.onCleared()
        faviconSlicer.releaseNow()
    }

    suspend fun getFaviconTile(faviconIndex: Int?): Bitmap? {
        if (faviconIndex == null) return null
        return faviconSlicer.tileFor(faviconIndex)
    }

    /**
     * S2472: whether sound is alive right now, for the home affordance's cross/chevron choice.
     *
     * False until the store answers on purpose: a chevron drawn on a guess would promise the user
     * their playback survived when it may not have. The flag this reads is the one the playback
     * service itself keeps truthful across the hand-off (it clears the flag in its own teardown),
     * so composition never has to poll anything.
     */
    val isBackgroundPlaybackActive: StateFlow<Boolean> = nowPlayingRepository.nowPlaying
        .map { it.isPlaying }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
            initialValue = false
        )

    /**
     * S2524: what is playing in the background, named, or null when nothing is.
     *
     * Two sources rather than one: the session says a background player exists and which file it
     * holds, the store says what that file is called. Neither alone can draw the row - the session
     * carries no title and the store keeps its last title after the sound ends, on purpose, so the
     * watch face complication can still say what played last.
     *
     * Null is the whole visibility rule. Reading [isBackgroundPlaybackActive] here instead would tie
     * the row to the exit affordance's flag, which answers a different question.
     */
    val nowPlaying: StateFlow<HomeNowPlaying?> = combine(
        backgroundSessionState.session,
        nowPlayingRepository.nowPlaying
    ) { session, playing ->
        if (session == null || !playing.hasContent) {
            null
        } else {
            HomeNowPlaying(
                title = playing.title,
                subtitle = playing.subtitle,
                // A session with no library file has no player address, so the row offers stop alone
                // rather than navigating to a route that resolves to nothing.
                fileId = session.fileId.takeIf { it != WearPlaybackService.NO_FILE_ID }
            )
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
        initialValue = null
    )

    val uiState: StateFlow<HomeUiState> = combine(
        // S4942: the menu must not wait for the channel catalog to be read, only the channel shortcuts do.
        resolveLastUsedResource.observeProgressively(),
        preferencesRepository.streamsSectionEnabled,
        preferencesRepository.viewMode,
        preferencesRepository.lastUsedApp,
        companionPrompts.inputs
    ) { lastUsedResources, streamsEnabled, viewMode, lastUsedApp, companion ->
        HomeSources(lastUsedResources, streamsEnabled, viewMode, availableApp(lastUsedApp), companion)
    }.map { sources ->
        val visibility = homeVisibility(sources)
        HomeUiState(
            lastUsedResources = sources.lastUsedResources
                // S2499: the shortcut obeys the setting that hides the Streams section itself -
                // otherwise switching the section off leaves the feature on the first screen.
                .filter { sources.streamsEnabled || it.kind == LastUsedKind.RESOURCE }
                .map(::shortcutSection),
            sections = HomeSectionCatalog.sectionsFor(visibility),
            viewMode = sources.viewMode,
            companionHint = HomeSectionCatalog.companionHintFor(visibility)
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
        initialValue = HomeUiState()
    )

    /** S4011: whether the one-time offer to install FastMediaSorter on the phone is up. */
    val showInstallOffer: StateFlow<Boolean> = companionPrompts.showInstallOffer.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
        initialValue = false
    )

    private val _installOutcome = MutableStateFlow<WearOpenUrlOnPhoneOutcome?>(null)

    /** S4011: what became of the accepted offer, shown once and then cleared by the screen. */
    val installOutcome: StateFlow<WearOpenUrlOnPhoneOutcome?> = _installOutcome.asStateFlow()

    fun acceptInstallOffer() {
        viewModelScope.launch {
            _installOutcome.value = companionPrompts.acceptInstallOffer()
        }
    }

    fun dismissInstallOffer() {
        viewModelScope.launch { companionPrompts.dismissInstallOffer() }
    }

    fun clearInstallOutcome() {
        _installOutcome.value = null
    }

    private fun homeVisibility(sources: HomeSources) = HomeSectionVisibility(
        streamsEnabled = sources.streamsEnabled,
        lastUsedApp = sources.lastUsedApp,
        // S3178: the store variant's home screen is the boundary made visible - an origin
        // whose permissions this artifact does not declare gets no row at all.
        offersMediaAccess = capabilities.offersMediaAccess,
        offersRemoteSources = capabilities.offersRemoteSources,
        offersContentTransfer = capabilities.offersContentTransfer,
        offersVoiceRecording = capabilities.offersVoiceRecording,
        phoneCompanion = sources.companion.state,
        hasNetworkSources = sources.companion.hasNetworkSources
    )

    /**
     * S2524 (strategic ADR-2): asks the service to stop and clears nothing itself.
     *
     * The session state is cleared by the service in its own teardown, on every path that ends a
     * session. A second writer here would let the row decide the sound is over before it is, which
     * strategic §7 names as the defect to design against.
     */
    fun stopBackgroundPlayback() {
        context.startService(WearPlaybackService.stopIntent(context))
    }

    /**
     * S3116: the program record behind a stored id, or null when this build does not offer it.
     *
     * Read out of the very catalog the Apps screen draws, so a program withheld from this flavor -
     * recorded before an update, or by a sibling build sharing the watch - has no record to be found
     * and the row falls back to the broadcast entrance rather than opening a screen the build hides.
     */
    private fun availableApp(id: WearAppId?): WearApp? {
        val app = id?.let { stored ->
            WearAppCatalog.apps(capabilities, debugToolsGate.offersTicketComposer).firstOrNull { it.id == stored }
        }
        return app
    }

    /**
     * S2499: the address a shortcut opens, resolved at the moment it is tapped.
     *
     * A resource answers instantly with the route it already carries. A channel has none to carry -
     * its player address holds a number that playback preparation hands out, and that preparation has
     * not run on a cold start - so it goes through the same resolver a stream tile uses, which finds
     * the channel, prepares the playback and only then answers. One path for both entrances is what
     * keeps them from becoming two answers to "open this channel".
     */
    suspend fun resolveShortcutRoute(section: HomeSection): String? {
        val route = section.route
            // S3116: the program the row carries, addressed through the table every other entrance to
            // that program uses, so this row and its cell in the Apps list open one screen.
            ?: section.appId?.let { destinationFor(it) }?.let(WearLaunchRoutes::routeFor)
            ?: destinationFor(section.id)?.let(WearLaunchRoutes::routeFor)
            ?: section.targetRef
                ?.let { resolveLaunchAddress(WearLaunchTarget.Open(it)) }
                ?.let(WearLaunchRoutes::routeFor)
        if (route == null) {
            Timber.w("Home shortcut no longer resolves, staying put: %s", section.dynamicLabel)
        }
        return route
    }

    /**
     * S1836: the same route builder a tap in the sources list uses, so the shortcut and the list
     * cannot drift into two entrances to one resource.
     *
     * S2499: a channel takes the second form instead - a target reference resolved on tap.
     */
    private fun shortcutSection(resource: LastUsedResource) = when (resource.kind) {
        LastUsedKind.RESOURCE -> HomeSection(
            id = HomeSectionId.LAST_USED_RESOURCE,
            labelRes = R.string.wear_section_last_used,
            route = WearRoutes.sourceMediaType(resource.id, resource.name),
            dynamicLabel = resource.name,
            iconId = resource.iconId
        )

        LastUsedKind.STREAM -> HomeSection(
            id = HomeSectionId.LAST_USED_STREAM,
            labelRes = R.string.wear_section_last_used,
            route = null,
            dynamicLabel = resource.name,
            faviconIndex = resource.faviconIndex,
            targetRef = WearTileTargetRef.Stream(resource.id)
        )
    }
}

/** Carries the three observed preferences into one emission so the mapping reads by name. */
private data class HomeSources(
    val lastUsedResources: List<LastUsedResource>,
    val streamsEnabled: Boolean,
    val viewMode: WearViewMode,
    /** S3116: already resolved to a program this build offers, or null when there is none. */
    val lastUsedApp: WearApp?,
    val companion: PhoneCompanionInputs
)
