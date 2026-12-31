package com.sza.fastmediasorter.wear.ui.tile

import android.graphics.Bitmap
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.wear.data.repository.WearFaviconAtlasStore
import com.sza.fastmediasorter.wear.data.repository.WearStreamPinsRepository
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.model.NetworkSource
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.model.WearTileKind
import com.sza.fastmediasorter.wear.domain.model.WearTileTargetRef
import com.sza.fastmediasorter.wear.domain.model.carriesAssignableTarget
import com.sza.fastmediasorter.wear.domain.model.foldWearStreamIdentity
import com.sza.fastmediasorter.wear.domain.model.streamTargetRef
import com.sza.fastmediasorter.wear.domain.repository.NetworkSourceRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import com.sza.fastmediasorter.wear.domain.repository.WearTileAssignmentRepository
import com.sza.fastmediasorter.wear.domain.usecase.RequestWearTileRefreshUseCase
import com.sza.fastmediasorter.wear.ui.navigation.WearRoutes
import com.sza.fastmediasorter.wear.ui.streams.WearFaviconAtlasSlicer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface PickerRow {
    data class ResourceRow(val source: NetworkSource) : PickerRow
    data class StreamRow(val channel: WearStreamChannel) : PickerRow
}

data class TileTargetPickerUiState(
    val kind: WearTileKind = WearTileKind.RESOURCE,
    val rows: List<PickerRow> = emptyList(),
    val query: String = "",
    val hasAnyChannels: Boolean = false,
    val isLoading: Boolean = true
)

/**
 * S1955: ViewModel for choosing a tile target (resource or stream).
 */
@HiltViewModel
@Suppress("LongParameterList")
class TileTargetPickerViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val networkSourceRepository: NetworkSourceRepository,
    private val wearStreamChannelRepository: WearStreamChannelRepository,
    private val wearTileAssignmentRepository: WearTileAssignmentRepository,
    private val requestWearTileRefreshUseCase: RequestWearTileRefreshUseCase,
    private val capabilities: WearRestrictedCapabilities,
    private val streamPinsRepository: WearStreamPinsRepository,
    faviconAtlasStore: WearFaviconAtlasStore
) : ViewModel() {

    private val faviconSlicer = WearFaviconAtlasSlicer { faviconAtlasStore.atlasFile() }

    private val kindString: String? = savedStateHandle.get<String>(WearRoutes.ARG_TILE_KIND)
    val kind: WearTileKind = kindString?.let { name ->
        runCatching { WearTileKind.valueOf(name) }.getOrNull()
    } ?: WearTileKind.RESOURCE

    private val _uiState = MutableStateFlow(TileTargetPickerUiState(kind = kind))
    val uiState: StateFlow<TileTargetPickerUiState> = _uiState.asStateFlow()

    private val _doneEvent = Channel<Unit>(Channel.BUFFERED)
    val doneEvent: Flow<Unit> = _doneEvent.receiveAsFlow()

    private var allChannels: List<WearStreamChannel> = emptyList()
    private var selectionJob: Job? = null

    init {
        // S2511: keyed on the kind's own answer rather than on a list of kinds, so a kind added later is
        // classified once, beside the enum, instead of in every screen that branches on it.
        // S3178: every assignable target is a network resource or a stream channel, so where remote
        // sources have no path the picker leaves immediately - the same exit an unassignable kind takes.
        if (!kind.carriesAssignableTarget || !capabilities.offersRemoteSources) {
            viewModelScope.launch {
                _doneEvent.send(Unit)
            }
        } else {
            loadRows()
        }
    }

    private fun loadRows() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)
            when (kind) {
                WearTileKind.RESOURCE -> {
                    val rows = networkSourceRepository.getAllSources().map { PickerRow.ResourceRow(it) }
                    _uiState.value = TileTargetPickerUiState(
                        kind = kind,
                        rows = rows,
                        hasAnyChannels = false,
                        isLoading = false
                    )
                }
                WearTileKind.STREAM -> {
                    allChannels = pinnedFirst(wearStreamChannelRepository.getAllChannels())
                    publishFiltered(_uiState.value.query)
                }
                // Unreachable - the init above sends every kind with no assignable target straight out.
                WearTileKind.FAVOURITES,
                WearTileKind.PROGRAMS,
                WearTileKind.SECTIONS -> {
                    _uiState.value = TileTargetPickerUiState(
                        kind = kind,
                        rows = emptyList(),
                        isLoading = false
                    )
                }
            }
        }
    }

    /** Watch pins, then phone pins, then the rest; stable so each group keeps its original order. */
    private fun pinnedFirst(channels: List<WearStreamChannel>): List<WearStreamChannel> {
        val watchPins = streamPinsRepository.getWatchPins()
        val phonePins = streamPinsRepository.observePhonePins().value
        if (watchPins.isEmpty() && phonePins.isEmpty()) return channels
        // Fold each identity once per row rather than once per comparison.
        return channels.map { channel ->
            val identity = foldWearStreamIdentity(channel.url)
            val rank = when {
                identity in watchPins -> WATCH_PIN_RANK
                identity in phonePins -> PHONE_PIN_RANK
                else -> UNPINNED_RANK
            }
            channel to rank
        }.sortedBy { it.second }.map { it.first }
    }

    fun setQuery(query: String) {
        if (kind == WearTileKind.STREAM) {
            publishFiltered(query)
        }
    }

    fun clearQuery() {
        if (kind == WearTileKind.STREAM) {
            publishFiltered("")
        }
    }

    private fun publishFiltered(query: String) {
        val needle = query.trim()
        val filtered = if (needle.isEmpty()) {
            allChannels
        } else {
            allChannels.filter { channel ->
                channel.name.contains(needle, ignoreCase = true) ||
                    channel.url.contains(needle, ignoreCase = true)
            }
        }
        _uiState.value = TileTargetPickerUiState(
            kind = kind,
            rows = filtered.map { PickerRow.StreamRow(it) },
            query = query,
            hasAnyChannels = allChannels.isNotEmpty(),
            isLoading = false
        )
    }

    /** Cached favicon tile for [channel], or null for the fallback glyph; never downloads here. */
    suspend fun getChannelArtwork(channel: WearStreamChannel): Bitmap? =
        channel.faviconIndex?.let { faviconSlicer.tileFor(it) }

    override fun onCleared() {
        faviconSlicer.releaseNow()
        super.onCleared()
    }

    fun selectResource(source: NetworkSource) {
        val ref = WearTileTargetRef.Resource(
            id = source.id,
            type = source.type,
            server = source.server,
            port = source.port,
            shareName = source.shareName,
            basePath = source.basePath
        )
        selectTarget(WearTileKind.RESOURCE, ref)
    }

    fun selectStream(channel: WearStreamChannel) {
        val ref = streamTargetRef(channel.url)
        selectTarget(WearTileKind.STREAM, ref)
    }

    private fun selectTarget(kind: WearTileKind, ref: WearTileTargetRef) {
        // One selection per picker: every doneEvent pops one screen, so a second tap would pop the
        // screen under the picker as well.
        if (selectionJob != null) return
        selectionJob = viewModelScope.launch {
            wearTileAssignmentRepository.assign(kind, ref)
            requestWearTileRefreshUseCase(kind)
            _doneEvent.send(Unit)
        }
    }

    private companion object {
        const val WATCH_PIN_RANK = 0
        const val PHONE_PIN_RANK = 1
        const val UNPINNED_RANK = 2
    }
}
