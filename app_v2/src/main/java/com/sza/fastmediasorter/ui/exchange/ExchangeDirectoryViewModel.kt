package com.sza.fastmediasorter.ui.exchange

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.AttachmentPin
import com.sza.fastmediasorter.domain.model.ExchangeAttachResult
import com.sza.fastmediasorter.domain.model.ExchangeAttachmentState
import com.sza.fastmediasorter.domain.model.ExchangeBinding
import com.sza.fastmediasorter.domain.model.ExchangeDirectorySource
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryView
import com.sza.fastmediasorter.domain.model.ExchangeListedDevice
import com.sza.fastmediasorter.domain.model.ExchangeListedResource
import com.sza.fastmediasorter.domain.model.ExchangePinAttempt
import com.sza.fastmediasorter.domain.model.ExchangeResourceAccess
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.transfer.DriveChannelSettings
import com.sza.fastmediasorter.domain.usecase.exchange.AttachExchangeResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ManagePersonalDevicesUseCase
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeServerCardAdapter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

/** One line of the "From my devices" list. */
sealed interface ExchangeDirectoryRow {

    /** Groups devices by their account/server or Google Drive so accounts on the same server stay distinct. */
    data class SourceHeader(
        val sourceKey: String,
        val label: String?,
        val isDrive: Boolean,
        val collapsible: Boolean = false,
        val expanded: Boolean = true,
        val hiddenDeviceCount: Int = 0,
    ) : ExchangeDirectoryRow

    /** One card grouping all file-sharing programs on the same computer or phone inside one source. */
    data class ComputerCard(
        val sourceKey: String,
        val stableKey: String,
        val computerName: String,
        val product: String?,
        val online: Boolean,
        /** Android paused the device's sharing (26 item DC): the card says so instead of plain offline. */
        val paused: Boolean = false,
        val lastSeenMs: Long? = null,
        val supportsCommandV1: Boolean = false,
        val resources: List<Resource> = emptyList(),
        val isWindows: Boolean = false,
    ) : ExchangeDirectoryRow

    data class Resource(
        val item: ExchangeListedResource,
        val attached: Boolean,
        val checked: Boolean,
        /** Attached, and its owner wants the PIN again (17 item AI). */
        val pinNeeded: Boolean = false,
        /** Protected, its access withheld because this entry never declared `pin-v1`: signing in again fixes it. */
        val signInNeeded: Boolean = false,
        /** Peer has not re-sealed access for this newly joined device yet; auto-refresh is retrying. */
        val awaitingSealRefresh: Boolean = false,
        /** Extra path hint shown when two folders on the same device share a name ignoring case. */
        val disambiguationHint: String? = null,
        /** Local Room resource id when already attached, enabling direct tap-to-open in Browse. */
        val attachedResourceId: Long? = null,
    ) : ExchangeDirectoryRow {
        val binding: ExchangeBinding get() = ExchangeBinding(item.sourceKey, item.record.resourceId)
        val checkable: Boolean
            get() = !attached &&
                (item.access == ExchangeResourceAccess.ATTACHABLE || item.access == ExchangeResourceAccess.PIN_REQUIRED)

        /** A tap on an attached resource that waits for its PIN opens the prompt. */
        val asksPin: Boolean get() = attached && pinNeeded

        /** A tap on an attached resource that needs no PIN opens it directly in Browse. */
        val canOpen: Boolean get() = attached && !pinNeeded && attachedResourceId != null
    }

    data object AttachedHeader : ExchangeDirectoryRow

    /** An attached resource the open listing does not show as live: offline, unread or gone (9.3). */
    data class Attached(
        val name: String,
        val state: ExchangeAttachmentState,
        val localId: Long? = null,
    ) : ExchangeDirectoryRow
}

sealed interface ExchangeDirectoryState {
    data object Closed : ExchangeDirectoryState
    data object Loading : ExchangeDirectoryState

    /** [unreachable] counts the stores that could not be read; [pending] - some have not answered yet. */
    data class Loaded(
        val rows: List<ExchangeDirectoryRow>,
        val unreachable: Int,
        val pending: Boolean,
        val anyAttachable: Boolean,
        val awaitingSealRefresh: Boolean = false,
        val selectedCount: Int = 0,
        val unreachableServerNames: List<String> = emptyList(),
    ) : ExchangeDirectoryState
}

/** Where the PIN request stands; the PIN itself is never part of a state (17 item AI). */
enum class ExchangePinPhase { IDLE, CHECKING, REFUSED, UNREACHABLE, FAILED }

/** What the PIN dialog shows. [renewing] is a resource that is already attached and asks for its PIN again. */
sealed interface ExchangePinPrompt {
    data object None : ExchangePinPrompt

    /** [ticket] tells one request from the next one for a resource of the same name. */
    data class Asking(
        val resourceName: String,
        val renewing: Boolean,
        val ticket: Int,
        val phase: ExchangePinPhase = ExchangePinPhase.IDLE,
    ) : ExchangePinPrompt
}

/**
 * The "From my devices" dialog of the add-resource wizard (S4116 phase 05, strategic 6.3): the account's resources
 * by device with presence, marks, and attach. The directory is watched only between [open] and [close].
 *
 * A protected resource is attached through the PIN prompt (S4201): after the unprotected marks are attached,
 * each protected one asks for its PIN in list order; a skipped one stays unattached.
 */
@HiltViewModel
class ExchangeDirectoryViewModel @Inject constructor(
    private val directory: AttachExchangeResourcesUseCase,
    driveChannelSettings: DriveChannelSettings,
) : ViewModel() {

    /** S4231: with the Drive channel on, a resource listed only by its Drive record is marked so. */
    val driveChannelOn: StateFlow<Boolean> = driveChannelSettings.enabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _state = MutableStateFlow<ExchangeDirectoryState>(ExchangeDirectoryState.Closed)
    val state: StateFlow<ExchangeDirectoryState> = _state.asStateFlow()

    private val _includeSubfolders = MutableStateFlow(true)
    val includeSubfolders: StateFlow<Boolean> = _includeSubfolders.asStateFlow()

    private val _pinPrompt = MutableStateFlow<ExchangePinPrompt>(ExchangePinPrompt.None)
    val pinPrompt: StateFlow<ExchangePinPrompt> = _pinPrompt.asStateFlow()

    private val _messages = Channel<MyDevicesMessage>(Channel.BUFFERED)
    val messages: Flow<MyDevicesMessage> = _messages.receiveAsFlow()

    private val _attachmentsCompleted = Channel<List<Long>>(Channel.BUFFERED)
    val attachmentsCompleted: Flow<List<Long>> = _attachmentsCompleted.receiveAsFlow()

    private var view: ExchangeDirectoryView = ExchangeDirectoryView.EMPTY
    internal var nowMs: () -> Long = System::currentTimeMillis
    private val selection = MutableStateFlow<Set<ExchangeBinding>>(emptySet())
    private var watch: Job? = null
    private var sealRefreshJob: Job? = null
    private val timedOutSealedBindings = mutableSetOf<ExchangeBinding>()
    private val expandedCollapsedSources = mutableSetOf<String>()

    // Set before the collector starts: a listing that is already there is delivered while launch is still running.
    private var watching = false
    private var proving: Job? = null
    private val waiting = ArrayDeque<ExchangeBinding>()
    private var promptFor: ExchangeBinding? = null
    private var renewing = false
    private var tickets = 0
    private var attaching: Job? = null
    private var batchSucceeded = false
    private var batchAdded = false
    private val batchCreatedResourceIds = mutableListOf<Long>()

    fun open() {
        watch?.cancel()
        sealRefreshJob?.cancel()
        sealRefreshJob = null
        timedOutSealedBindings.clear()
        expandedCollapsedSources.clear()
        selection.value = emptySet()
        _includeSubfolders.value = true
        _state.value = ExchangeDirectoryState.Loading
        watching = true
        watch = viewModelScope.launch {
            directory.observe().collect { fresh ->
                if (shouldHoldDisplayedListingDuringRefresh(fresh)) return@collect
                view = fresh
                syncSealRefresh(fresh)
                render()
            }
        }
    }

    fun close() {
        attaching?.cancel()
        sealRefreshJob?.cancel()
        sealRefreshJob = null
        timedOutSealedBindings.clear()
        expandedCollapsedSources.clear()
        batchSucceeded = false
        batchAdded = false
        batchCreatedResourceIds.clear()
        while (_attachmentsCompleted.tryReceive().isSuccess) { /* Discard completion from the closed dialog. */ }
        watch?.cancel()
        watch = null
        watching = false
        proving?.cancel()
        waiting.clear()
        promptFor = null
        _pinPrompt.value = ExchangePinPrompt.None
        view = ExchangeDirectoryView.EMPTY
        selection.value = emptySet()
        _includeSubfolders.value = true
        _state.value = ExchangeDirectoryState.Closed
    }

    fun setIncludeSubfolders(include: Boolean) {
        _includeSubfolders.value = include
    }

    fun toggleSourceExpanded(sourceKey: String) {
        if (!expandedCollapsedSources.add(sourceKey)) {
            expandedCollapsedSources.remove(sourceKey)
        }
        render()
    }

    fun toggle(row: ExchangeDirectoryRow.Resource, checked: Boolean) {
        if (!row.checkable) return
        selection.update { if (checked) it + row.binding else it - row.binding }
        render()
    }

    fun attachSelected() {
        val chosen = selection.value
        val items = attachable().filter { ExchangeBinding(it.sourceKey, it.record.resourceId) in chosen }
        if (items.isEmpty()) {
            _messages.trySend(MyDevicesMessage(R.string.exchange_directory_nothing_selected))
            return
        }
        attach(items)
    }

    fun attachAll() {
        val items = attachable()
        if (items.isEmpty()) {
            _messages.trySend(MyDevicesMessage(R.string.exchange_directory_empty))
            return
        }
        attach(items)
    }

    /** Presents [pin] for the resource the prompt is open for; the PIN is not kept here. */
    fun submitPin(pin: String) {
        val binding = promptFor
        val item = binding?.let { view.listing.resource(it.sourceKey, it.resourceId) }
        if (item == null) {
            skipPin()
        } else if (pin.isNotEmpty() && proving?.isActive != true) {
            setPhase(ExchangePinPhase.CHECKING)
            proving = viewModelScope.launch { present(item, binding, pin) }
        }
    }

    /** Drops the open prompt; the resource stays unattached, or keeps asking from the list. */
    fun skipPin() {
        proving?.cancel()
        batchSucceeded = false
        nextPrompt()
    }

    /** A tap on an attached resource that waits for its PIN. */
    fun askPin(row: ExchangeDirectoryRow.Resource) {
        if (!row.asksPin || proving?.isActive == true) return
        waiting.clear()
        promptFor = row.binding
        renewing = true
        _pinPrompt.value = ExchangePinPrompt.Asking(row.item.record.name, renewing = true, ticket = ++tickets)
    }

    /** Returns and clears resource ids created in the open dialog session that were not yet reported on completion. */
    fun consumePendingCreatedResourceIds(): List<Long> {
        if (batchCreatedResourceIds.isEmpty()) return emptyList()
        val ids = batchCreatedResourceIds.distinct()
        batchCreatedResourceIds.clear()
        return ids
    }

    private fun attach(items: List<ExchangeListedResource>) {
        if (attaching?.isActive == true || _pinPrompt.value != ExchangePinPrompt.None) return
        attaching = viewModelScope.launch {
            val result = directory.attach(items, _includeSubfolders.value)
            batchSucceeded = result.failed == 0
            batchAdded = result.attached > 0
            batchCreatedResourceIds.addAll(result.createdResourceIds)
            report(result)
            selection.value = emptySet()
            view = directory.sync(view.listing)
            render()
            waiting.addAll(result.needPin)
            if (_pinPrompt.value == ExchangePinPrompt.None) nextPrompt()
        }
    }

    private suspend fun present(item: ExchangeListedResource, binding: ExchangeBinding, pin: String) {
        val outcome = if (renewing) {
            directory.renewPin(item, pin)
        } else {
            directory.attachProtected(item, pin, _includeSubfolders.value)
        }
        when (outcome) {
            ExchangePinAttempt.ACCEPTED -> {
                if (!renewing) {
                    batchAdded = true
                    _messages.trySend(MyDevicesMessage(R.string.exchange_directory_attached_result, listOf(1)))
                }
                selection.update { it - binding }
                view = directory.sync(view.listing)
                if (!renewing) {
                    view.attachment(binding)?.localId?.let(batchCreatedResourceIds::add)
                }
                render()
                nextPrompt()
            }
            ExchangePinAttempt.REFUSED -> setPhase(ExchangePinPhase.REFUSED)
            ExchangePinAttempt.UNREACHABLE -> setPhase(ExchangePinPhase.UNREACHABLE)
            ExchangePinAttempt.FAILED -> setPhase(ExchangePinPhase.FAILED)
        }
    }

    // A resource the listing no longer shows cannot be proven, so its prompt is dropped without asking.
    private fun nextPrompt() {
        var next = waiting.removeFirstOrNull()
        while (next != null && view.listing.resource(next.sourceKey, next.resourceId) == null) {
            batchSucceeded = false
            next = waiting.removeFirstOrNull()
        }
        promptFor = next
        renewing = false
        val name = next?.let { view.listing.resource(it.sourceKey, it.resourceId)?.record?.name }
        _pinPrompt.value = name?.let { ExchangePinPrompt.Asking(it, renewing = false, ticket = ++tickets) }
            ?: ExchangePinPrompt.None
        if (next == null && batchSucceeded && batchAdded) {
            batchSucceeded = false
            _attachmentsCompleted.trySend(consumePendingCreatedResourceIds())
        }
    }

    private fun setPhase(phase: ExchangePinPhase) {
        _pinPrompt.update { current ->
            if (current is ExchangePinPrompt.Asking) current.copy(phase = phase) else current
        }
    }

    private fun report(result: ExchangeAttachResult) {
        if (result.attached > 0) {
            _messages.trySend(MyDevicesMessage(R.string.exchange_directory_attached_result, listOf(result.attached)))
        }
        if (result.failed > 0) {
            _messages.trySend(MyDevicesMessage(R.string.exchange_directory_attach_failed, listOf(result.failed)))
        }
    }

    private fun attachable(): List<ExchangeListedResource> = view.listing.devices
        .flatMap { it.resources }
        .filter {
            (it.access == ExchangeResourceAccess.ATTACHABLE || it.access == ExchangeResourceAccess.PIN_REQUIRED) &&
                !view.isAttached(it)
        }

    private fun shouldHoldDisplayedListingDuringRefresh(fresh: ExchangeDirectoryView): Boolean =
        sealRefreshJob?.isActive == true &&
            fresh.listing.pending &&
            fresh.listing.devices.isEmpty() &&
            fresh.listing.unreachableSources.isEmpty() &&
            view.listing.devices.isNotEmpty()

    private fun syncSealRefresh(fresh: ExchangeDirectoryView) {
        val awaiting = awaitingSealedBindings(fresh)
        timedOutSealedBindings.retainAll(awaiting)
        val active = awaiting - timedOutSealedBindings
        if (active.isEmpty()) {
            sealRefreshJob?.cancel()
            sealRefreshJob = null
        } else if (sealRefreshJob?.isActive != true) {
            sealRefreshJob = viewModelScope.launch { runSealRefreshLoop() }
        }
    }

    private suspend fun runSealRefreshLoop() {
        repeat(SEAL_REFRESH_MAX_ATTEMPTS) {
            delay(SEAL_REFRESH_INTERVAL_MS)
            if (!watching) return
            directory.refresh()
        }
        delay(SEAL_REFRESH_INTERVAL_MS)
        if (!watching) return
        timedOutSealedBindings.addAll(awaitingSealedBindings(view))
        sealRefreshJob = null
        render()
    }

    private fun awaitingSealedBindings(current: ExchangeDirectoryView): Set<ExchangeBinding> =
        current.listing.devices
            .flatMap { it.resources }
            .filter { it.awaitingReseal && !current.isAttached(it) }
            .mapTo(HashSet()) { ExchangeBinding(it.sourceKey, it.record.resourceId) }

    private fun render() {
        if (!watching) return
        val chosen = selection.value
        val activeUnreachableKeys = activeUnreachableSourceKeys()
        val unreachableNames = activeUnreachableKeys.map { key ->
            view.sourceEntries[key]?.serverLabel() ?: key
        }
        val awaitingBindings = if (sealRefreshJob?.isActive == true) {
            awaitingSealedBindings(view) - timedOutSealedBindings
        } else {
            emptySet()
        }
        val groupedBySource = view.listing.devices
            .groupBy { it.sourceKey }
            .mapValues { (_, list) -> list.filter(::canShareFiles) }
            .filterValues { it.isNotEmpty() }
        val listed = buildSourceRows(groupedBySource, chosen, awaitingBindings)
        // A listed attachment is already its own row above; only the ones the listing lacks need one here.
        val elsewhere = view.attachments
            .filter { view.listing.resource(it.binding.sourceKey, it.binding.resourceId) == null }
            .map { ExchangeDirectoryRow.Attached(it.name, it.state, it.localId) }
        val rows = if (elsewhere.isEmpty()) listed else listed + ExchangeDirectoryRow.AttachedHeader + elsewhere
        val attachableList = attachable()
        val attachableBindings = attachableList.mapTo(HashSet()) { ExchangeBinding(it.sourceKey, it.record.resourceId) }
        _state.value = ExchangeDirectoryState.Loaded(
            rows = rows,
            unreachable = activeUnreachableKeys.size,
            pending = view.listing.pending,
            anyAttachable = attachableList.isNotEmpty(),
            awaitingSealRefresh = awaitingBindings.isNotEmpty(),
            selectedCount = chosen.count { it in attachableBindings },
            unreachableServerNames = unreachableNames,
        )
    }

    private fun buildSourceRows(
        groupedBySource: Map<String, List<ExchangeListedDevice>>,
        chosen: Set<ExchangeBinding>,
        awaitingBindings: Set<ExchangeBinding>,
    ): List<ExchangeDirectoryRow> {
        val sourceGroups = groupedBySource.entries.mapIndexed { index, (sourceKey, devices) ->
            val isDrive = sourceKey == ExchangeDirectorySource.DRIVE_SOURCE
            val label = if (isDrive) {
                null
            } else {
                view.sourceEntries[sourceKey]?.let(ExchangeServerCardAdapter::entryLabel) ?: sourceKey
            }
            val cards = devices
                .groupBy { device ->
                    val rawName = device.device?.deviceName?.takeIf(String::isNotBlank) ?: device.deviceId
                    ManagePersonalDevicesUseCase.extractComputerName(rawName).lowercase(Locale.ROOT)
                }
                .values
                .map { members -> buildComputerCard(sourceKey, members, chosen, awaitingBindings) }
                .sortedWith(
                    compareByDescending<ExchangeDirectoryRow.ComputerCard> { it.online && it.resources.isNotEmpty() }
                        .thenByDescending { it.resources.isNotEmpty() }
                        .thenByDescending { it.online }
                        .thenBy { it.computerName.lowercase(Locale.ROOT) }
                        .thenBy { it.stableKey },
                )
            SourceGroup(
                originalIndex = index,
                sourceKey = sourceKey,
                isDrive = isDrive,
                label = label,
                cards = cards,
            )
        }.sortedWith(
            compareByDescending<SourceGroup> { it.hasOnlineOpen }
                .thenByDescending { it.hasOpenResources }
                .thenByDescending { it.hasOnline }
                .thenBy { it.originalIndex },
        )
        return sourceGroups.flatMap { group ->
            // Omit raw login - host:port header when a single non-Drive source owns the whole list.
            val showSourceHeader = group.isDrive || sourceGroups.size > 1
            val collapsible = !group.hasOnline && sourceGroups.size > 1
            val expanded = !collapsible || group.sourceKey in expandedCollapsedSources
            val header = if (showSourceHeader) {
                listOf<ExchangeDirectoryRow>(
                    ExchangeDirectoryRow.SourceHeader(
                        sourceKey = group.sourceKey,
                        label = group.label,
                        isDrive = group.isDrive,
                        collapsible = collapsible,
                        expanded = expanded,
                        hiddenDeviceCount = group.cards.size,
                    ),
                )
            } else {
                emptyList()
            }
            if (expanded) header + group.cards else header
        }
    }

    private fun activeUnreachableSourceKeys(): List<String> {
        val unreachableKeys = view.listing.unreachableSources.filter { it != ExchangeDirectorySource.DRIVE_SOURCE }
        val hasOnlineServer = view.listing.listedSources.any { it != ExchangeDirectorySource.DRIVE_SOURCE }
        return if (hasOnlineServer) {
            unreachableKeys.filterNot { key ->
                view.sourceEntries[key]?.isStaleServerAt(
                    nowMs = nowMs(),
                    isOffline = true,
                    hasAnotherOnlineServer = true,
                ) == true
            }
        } else {
            unreachableKeys
        }
    }

    private fun canShareFiles(device: ExchangeListedDevice): Boolean {
        val record = device.device
        return when {
            device.resources.isNotEmpty() -> true
            record == null -> false
            SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER in record.roles -> true
            else -> record.roles.isEmpty() && record.product in FILE_SHARING_PRODUCTS
        }
    }

    private fun buildComputerCard(
        sourceKey: String,
        members: List<ExchangeListedDevice>,
        chosen: Set<ExchangeBinding>,
        awaitingBindings: Set<ExchangeBinding>,
    ): ExchangeDirectoryRow.ComputerCard {
        val rawNames = members.map { it.device?.deviceName?.takeIf(String::isNotBlank) ?: it.deviceId }
        val bareName = rawNames.firstOrNull {
            it.trim() == ManagePersonalDevicesUseCase.extractComputerName(it)
        }?.trim()
        val computerName = bareName ?: ManagePersonalDevicesUseCase.extractComputerName(rawNames.first())
        val relevantMembers = members.filter { it.resources.isNotEmpty() }.ifEmpty { members }
        val online = relevantMembers.any { it.online }
        val paused = !online && relevantMembers.any { it.paused }
        val lastSeenMs = relevantMembers.mapNotNull { it.device?.lastSeenMs?.takeIf { ms -> ms > 0L } }.maxOrNull()
        val supportsCommandV1 = relevantMembers.any {
            it.device?.capabilities?.contains(SftpRendezvousDevice.CAPABILITY_COMMAND_V1) == true
        }
        val product = relevantMembers.firstNotNullOfOrNull { it.device?.product }
        val isWindows = relevantMembers.any {
            it.device?.platform.equals(WINDOWS_PLATFORM, ignoreCase = true) ||
                it.device?.product?.endsWith(WINDOWS_PRODUCT_SUFFIX, ignoreCase = true) == true
        }
        val allResources = members.flatMap { it.resources }
        val orderedResources = if (allResources.any { it.record.isDrive }) {
            allResources.sortedWith(
                compareBy<ExchangeListedResource>(
                    {
                        when {
                            it.record.drive?.letter != null -> 0
                            it.record.isDrive -> 1
                            else -> 2
                        }
                    },
                    { it.record.drive?.letter.orEmpty() },
                    { it.record.name.lowercase(Locale.ROOT) },
                    { it.record.resourceId },
                ),
            )
        } else {
            allResources
        }
        val nameCounts = orderedResources
            .groupingBy { it.record.name.trim().lowercase(Locale.ROOT) }
            .eachCount()
        val resourceRows = orderedResources.map { item ->
            val duplicateName = (nameCounts[item.record.name.trim().lowercase(Locale.ROOT)] ?: 0) > 1
            val hint = if (duplicateName) formatDisambiguationHint(item) else null
            resourceRow(item, chosen, awaitingBindings, hint)
        }
        return ExchangeDirectoryRow.ComputerCard(
            sourceKey = sourceKey,
            stableKey = "$sourceKey|${computerName.lowercase(Locale.ROOT)}",
            computerName = computerName,
            product = product,
            online = online,
            paused = paused,
            lastSeenMs = lastSeenMs,
            supportsCommandV1 = supportsCommandV1,
            resources = resourceRows,
            isWindows = isWindows,
        )
    }

    private fun resourceRow(
        item: ExchangeListedResource,
        chosen: Set<ExchangeBinding>,
        awaitingBindings: Set<ExchangeBinding>,
        disambiguationHint: String?,
    ): ExchangeDirectoryRow.Resource {
        val binding = ExchangeBinding(item.sourceKey, item.record.resourceId)
        val attachment = view.attachment(binding)
        val attached = attachment != null
        return ExchangeDirectoryRow.Resource(
            item = item,
            attached = attached,
            checked = binding in chosen,
            pinNeeded = attachment?.pin == AttachmentPin.NEEDED,
            signInNeeded = item.access == ExchangeResourceAccess.PIN_NO_ACCESS &&
                item.sourceKey in view.signInSources,
            awaitingSealRefresh = !attached && binding in awaitingBindings,
            disambiguationHint = disambiguationHint,
            attachedResourceId = attachment?.localId,
        )
    }

    private fun formatDisambiguationHint(item: ExchangeListedResource): String {
        val root = (item.record.root ?: item.record.identityRoot)?.trim()?.takeIf { it.isNotEmpty() }
        return if (root != null) {
            if (root.startsWith('/')) root else "/$root"
        } else {
            item.record.resourceId.take(SHORT_ID_LEN)
        }
    }

    private data class SourceGroup(
        val originalIndex: Int,
        val sourceKey: String,
        val isDrive: Boolean,
        val label: String?,
        val cards: List<ExchangeDirectoryRow.ComputerCard>,
    ) {
        val hasOnline: Boolean get() = cards.any { it.online }
        val hasOpenResources: Boolean get() = cards.any { it.resources.isNotEmpty() }
        val hasOnlineOpen: Boolean get() = cards.any { it.online && it.resources.isNotEmpty() }
    }

    companion object {
        internal const val SEAL_REFRESH_INTERVAL_MS = 5_000L
        internal const val SEAL_REFRESH_MAX_ATTEMPTS = 11
        private const val SHORT_ID_LEN = 8
        private const val WINDOWS_PLATFORM = "windows"
        private const val WINDOWS_PRODUCT_SUFFIX = "-windows"
        private val FILE_SHARING_PRODUCTS = setOf("fms-windows", "fms-android")
    }
}
