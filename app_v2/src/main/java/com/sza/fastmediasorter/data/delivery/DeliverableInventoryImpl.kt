package com.sza.fastmediasorter.data.delivery

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.domain.delivery.ArtworkManifestSource
import com.sza.fastmediasorter.domain.delivery.BundledDeliverableSets
import com.sza.fastmediasorter.domain.delivery.DeliverableCapability
import com.sza.fastmediasorter.domain.delivery.DeliverableCapabilityRepository
import com.sza.fastmediasorter.domain.delivery.DeliverableDownloadRunner
import com.sza.fastmediasorter.domain.delivery.DeliverableInventory
import com.sza.fastmediasorter.domain.delivery.DeliverableSet
import com.sza.fastmediasorter.domain.delivery.DeliverableSetDownloader
import com.sza.fastmediasorter.domain.delivery.DeliverableSourceDescriptor
import com.sza.fastmediasorter.domain.delivery.DeliveryAssetSizeSource
import com.sza.fastmediasorter.domain.delivery.DownloadProgress
import com.sza.fastmediasorter.domain.delivery.ExtensionItem
import com.sza.fastmediasorter.domain.delivery.ExtensionSection
import com.sza.fastmediasorter.domain.delivery.ExtensionStatus
import com.sza.fastmediasorter.domain.ocr.OcrLanguageCatalog
import com.sza.fastmediasorter.domain.ocr.OcrModelTier
import com.sza.fastmediasorter.domain.ocr.OcrPackDownloadResult
import com.sza.fastmediasorter.domain.ocr.OcrPackFailure
import com.sza.fastmediasorter.domain.translation.TranslationModelStore
import com.sza.fastmediasorter.domain.usecase.streams.ImportStreamCatalogUseCase
import com.sza.fastmediasorter.ui.player.helpers.TesseractModelManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Aggregates the deliverable modules (sets A/B/C/D) and OCR language data into a single inventory
 * for the Extensions Manager screen (S0386 Phase 08). Module state comes from
 * [DeliverableCapabilityRepository], language state from [TesseractModelManager]; download sizes are
 * read from the contributed [DeliverableSourceDescriptor] map when a flavor ships one, else from a
 * pinned estimate (the map is empty until the Phase 05 de-bundle lands).
 *
 * The inventory is flavor-scoped (S0401): a row is emitted only when its set is offered in the
 * running flavor, so lite/photos (no OCR/translation capability, no media-playback descriptor) never
 * show rows that could not install there. OCR rows additionally honour the device-runtime axis: a
 * device that cannot run OCR (DeviceCapabilities) never sees OCR downloads it could not use.
 */
// Every parameter is a distinct collaborator of the inventory (state, download, capability, catalog,
// freshness); folding them into a holder would hide the graph without removing a dependency.
@Suppress("LongParameterList")
@Singleton
class DeliverableInventoryImpl @Inject constructor(
    private val runner: DeliverableDownloadRunner,
    private val downloader: DeliverableSetDownloader,
    private val repository: DeliverableCapabilityRepository,
    private val tesseractModelManager: TesseractModelManager,
    private val capabilityAvailability: CapabilityAvailability,
    private val importStreamCatalogUseCase: ImportStreamCatalogUseCase,
    private val bundled: BundledDeliverableSets,
    private val descriptors: Map<DeliverableSet, @JvmSuppressWildcards DeliverableSourceDescriptor>,
    // S1483: the freshness signal for the unpinned artwork payloads, read from the mirror.
    private val artworkManifest: ArtworkManifestSource,
    // S2652: the live size of the stream-catalog archive, which no descriptor describes.
    private val assetSize: DeliveryAssetSizeSource,
    private val translationModelStore: TranslationModelStore,
    @ApplicationContext private val appContext: Context
) : DeliverableInventory {

    // Bumped after a translation language is removed so extensionsFlow() asks the provider again.
    private val translationRefresh = MutableStateFlow(0)

    // One status flow per item id; shared between the UI status flow and the download driver so
    // progress emitted during a download is observed by the list row.
    private val activeDownloads = ConcurrentHashMap<String, MutableStateFlow<ExtensionStatus>>()

    // Ordered + sectioned for the grouped screen (S0386 Phase 11/12): OCR (engines + OCR languages),
    // then Translation (module), then Media Playback (audio-viz + FFmpeg DTS). Each row is gated on
    // whether its set is offered in the running flavor (S0401): lite/photos compile in no OCR/
    // translation capability and contribute no media-playback descriptor, so those rows are dropped
    // rather than shown as non-installable.
    override fun getExtensions(): List<ExtensionItem> = buildList {
        if (isOcrOffered()) {
            add(
                ExtensionItem.Module(
                    id = moduleKey(DeliverableSet.OCR_ENGINES),
                    set = DeliverableSet.OCR_ENGINES,
                    displayNameRes = R.string.ext_ocr_engines_title,
                    descriptionRes = R.string.ext_ocr_engines_desc,
                    sizeLabel = moduleSizeLabel(DeliverableSet.OCR_ENGINES),
                    section = ExtensionSection.OCR,
                    statusFlow = moduleStatusFlow(DeliverableSet.OCR_ENGINES)
                )
            )
            // OCR language data is unusable without the OCR engine, so it follows the engine row.
            addAll(ocrLanguageRows())
        }
        if (capabilityAvailability.isTranslationAvailable(appContext)) {
            add(
                ExtensionItem.Module(
                    id = moduleKey(DeliverableSet.TRANSLATION),
                    set = DeliverableSet.TRANSLATION,
                    displayNameRes = R.string.ext_translation_title,
                    descriptionRes = R.string.ext_translation_desc,
                    sizeLabel = moduleSizeLabel(DeliverableSet.TRANSLATION),
                    section = ExtensionSection.TRANSLATION,
                    statusFlow = moduleStatusFlow(DeliverableSet.TRANSLATION)
                )
            )
        }
        if (isSetOffered(DeliverableSet.AUDIO_VISUALIZATIONS)) {
            add(
                ExtensionItem.Module(
                    id = moduleKey(DeliverableSet.AUDIO_VISUALIZATIONS),
                    set = DeliverableSet.AUDIO_VISUALIZATIONS,
                    displayNameRes = R.string.ext_audio_viz_title,
                    descriptionRes = R.string.ext_audio_viz_desc,
                    sizeLabel = moduleSizeLabel(DeliverableSet.AUDIO_VISUALIZATIONS),
                    section = ExtensionSection.MEDIA_PLAYBACK,
                    statusFlow = moduleStatusFlow(DeliverableSet.AUDIO_VISUALIZATIONS)
                )
            )
        }
        if (isSetOffered(DeliverableSet.FFMPEG_DTS)) {
            add(
                ExtensionItem.Module(
                    id = moduleKey(DeliverableSet.FFMPEG_DTS),
                    set = DeliverableSet.FFMPEG_DTS,
                    displayNameRes = R.string.ext_ffmpeg_dts_title,
                    descriptionRes = R.string.ext_ffmpeg_dts_desc,
                    sizeLabel = moduleSizeLabel(DeliverableSet.FFMPEG_DTS),
                    section = ExtensionSection.MEDIA_PLAYBACK,
                    statusFlow = moduleStatusFlow(DeliverableSet.FFMPEG_DTS)
                )
            )
        }
        // S1971: only noLegal contributes a libVLC descriptor, so `isSetOffered` is what keeps the row
        // out of the six flavors that carry no such dependency at all - every one of the seven
        // declared except noLegal itself.
        if (isSetOffered(DeliverableSet.VLC_ENGINE)) {
            add(
                ExtensionItem.Module(
                    id = moduleKey(DeliverableSet.VLC_ENGINE),
                    set = DeliverableSet.VLC_ENGINE,
                    displayNameRes = R.string.ext_vlc_engine_title,
                    descriptionRes = R.string.ext_vlc_engine_desc,
                    sizeLabel = moduleSizeLabel(DeliverableSet.VLC_ENGINE),
                    section = ExtensionSection.MEDIA_PLAYBACK,
                    statusFlow = moduleStatusFlow(DeliverableSet.VLC_ENGINE)
                )
            )
        }
        if (capabilityAvailability.isStreamsAvailable()) {
            add(
                ExtensionItem.Catalog(
                    id = STREAM_CATALOG_ID,
                    displayNameRes = R.string.ext_streams_title,
                    descriptionRes = R.string.ext_streams_desc,
                    sizeLabel = formatBytes(STREAM_CATALOG_SIZE),
                    section = ExtensionSection.STREAMS,
                    statusFlow = catalogStatusFlow(STREAM_CATALOG_ID),
                    sizeLabelFlow = liveSizeLabel(STREAM_CATALOG_SIZE) { assetSize.streamCatalogBytes() }
                )
            )
            add(
                ExtensionItem.Module(
                    id = moduleKey(DeliverableSet.CHANNEL_PREVIEW_ATLAS),
                    set = DeliverableSet.CHANNEL_PREVIEW_ATLAS,
                    displayNameRes = R.string.ext_channel_preview_atlas_title,
                    descriptionRes = R.string.ext_channel_preview_atlas_desc,
                    sizeLabel = moduleSizeLabel(DeliverableSet.CHANNEL_PREVIEW_ATLAS),
                    section = ExtensionSection.STREAMS,
                    statusFlow = moduleStatusFlow(DeliverableSet.CHANNEL_PREVIEW_ATLAS),
                    sizeLabelFlow = manifestSizeLabel(DeliverableSet.CHANNEL_PREVIEW_ATLAS)
                )
            )
            add(
                ExtensionItem.Module(
                    id = moduleKey(DeliverableSet.STREAM_LOGO_ATLAS),
                    set = DeliverableSet.STREAM_LOGO_ATLAS,
                    displayNameRes = R.string.ext_stream_logo_atlas_title,
                    descriptionRes = R.string.ext_stream_logo_atlas_desc,
                    sizeLabel = moduleSizeLabel(DeliverableSet.STREAM_LOGO_ATLAS),
                    section = ExtensionSection.STREAMS,
                    statusFlow = moduleStatusFlow(DeliverableSet.STREAM_LOGO_ATLAS),
                    sizeLabelFlow = manifestSizeLabel(DeliverableSet.STREAM_LOGO_ATLAS)
                )
            )
        }
    }

    // OCR_ENGINES + TRANSLATION are gated by compile-time capability (the .so / DFM may be delivered
    // on demand with no descriptor at this point), while data-payload sets (AUDIO_VISUALIZATIONS) and
    // the DTS decoder are gated by whether the flavor contributes a descriptor or bundles the set -
    // lite/photos contribute neither.
    // OCR additionally folds in the device-runtime axis: a device that cannot run OCR (API too old or
    // RAM too low, see DeviceCapabilities) must not be offered OCR downloads it could never use, so the
    // engine + OCR language rows are dropped there even on an OCR-compiled flavor.
    private fun isOcrOffered(): Boolean = capabilityAvailability.isOcrAvailable(appContext)

    private fun isSetOffered(set: DeliverableSet): Boolean =
        descriptors.containsKey(set) || bundled.contains(set)

    override fun download(item: ExtensionItem): Flow<DownloadProgress> {
        val statusFlow = statusFlowFor(item)
        return flow {
            val progressFlow = when (item) {
                is ExtensionItem.Module -> {
                    // S1200: force past the runner's installed-payload guard when the copy on disk is
                    // not the one this build pins - otherwise "update" silently does nothing.
                    runner.enqueue(item.set, force = isStale(item.set))
                    runner.progressOf(item.set)
                }
                is ExtensionItem.LanguageData -> downloadTesseractModel(item.languageCode, item.tier)
                is ExtensionItem.Catalog -> importStreamCatalog()
                // The row exists only while the model is on the device; the provider downloads it on demand.
                is ExtensionItem.TranslationLanguage -> flowOf(DownloadProgress.Installed)
            }
            var reachedTerminal = false
            try {
                collectInto(item, progressFlow, statusFlow) { reachedTerminal = true }
            } finally {
                // S3827: the collector dies with the screen while WorkManager keeps downloading. A
                // `Downloading` left in this process-wide flow would outrank the repository's
                // INSTALLED for the rest of the process, so drop it and let the persisted state decide.
                if (!reachedTerminal && statusFlow.value is ExtensionStatus.Downloading) {
                    statusFlow.value = ExtensionStatus.NotInstalled
                }
            }
        }
    }

    private suspend fun FlowCollector<DownloadProgress>.collectInto(
        item: ExtensionItem,
        progressFlow: Flow<DownloadProgress>,
        statusFlow: MutableStateFlow<ExtensionStatus>,
        onTerminal: () -> Unit
    ) {
        progressFlow.collect { progress ->
            statusFlow.value = progress.toExtensionStatus()
            if (progress == DownloadProgress.Installed || progress is DownloadProgress.Failed) onTerminal()
            // Persist the installed marker on success so the capability flow re-emits and the row
            // flips to Installed even for a set whose downloader does not write the marker itself -
            // the translation Play dynamic-feature path (the file-set downloader already marks it;
            // re-marking is idempotent).
            if (progress == DownloadProgress.Installed && item is ExtensionItem.Module) {
                // S1200: the stamp comes from the descriptor this flavor contributes. A set with no
                // descriptor here is the Play dynamic-feature path, which has no pinned payload to
                // identify - an empty stamp records "installed, nothing to compare".
                // S1483: an artwork set records the manifest's stamp instead, because that is what
                // the next staleness check compares against - recording the descriptor's here would
                // make the payload read as stale the moment it finished installing.
                repository.markInstalled(item.set, expectedStamp(item.set).orEmpty())
            }
            emit(progress)
        }
    }

    override suspend fun cancelDownload(item: ExtensionItem) {
        when (item) {
            is ExtensionItem.Module -> runner.cancel(item.set)
            is ExtensionItem.LanguageData -> tesseractModelManager.cancelDownload(item.languageCode, item.tier)
            is ExtensionItem.Catalog, is ExtensionItem.TranslationLanguage -> Unit
        }
        val status = statusFlowFor(item)
        if (status.value is ExtensionStatus.Downloading) {
            status.value = ExtensionStatus.NotInstalled
        }
    }

    override suspend fun uninstall(item: ExtensionItem) {
        when (item) {
            is ExtensionItem.Module -> {
                // Cancel first: a job that outlived its screen would promote its payload over the empty slot.
                runner.cancel(item.set)
                repository.uninstall(item.set)
            }
            is ExtensionItem.LanguageData -> tesseractModelManager.deleteModel(item.languageCode, item.tier)
            // S0575: catalog rows are re-importable; uninstall only resets the row status below and
            // never deletes manually-added stream sources (strategic decision: off keeps data).
            is ExtensionItem.Catalog -> Unit
            is ExtensionItem.TranslationLanguage -> {
                if (!translationModelStore.delete(item.languageCode)) {
                    statusFlowFor(item).value =
                        ExtensionStatus.Failed(appContext.getString(R.string.translation_model_remove_failed))
                    return
                }
                translationRefresh.update { it + 1 }
            }
        }
        statusFlowFor(item).value = ExtensionStatus.NotInstalled
    }

    override fun extensionsFlow(): Flow<List<ExtensionItem>> {
        val base = getExtensions()
        if (!capabilityAvailability.isTranslationAvailable(appContext)) return flowOf(base)
        return translationRefresh.map {
            val rows = translationLanguageRows()
            val moduleIndex = base.indexOfFirst {
                it is ExtensionItem.Module && it.set == DeliverableSet.TRANSLATION
            }
            if (rows.isEmpty() || moduleIndex < 0) {
                base
            } else {
                base.take(moduleIndex + 1) + rows + base.drop(moduleIndex + 1)
            }
        }
    }

    /** One removable row per downloaded translation language, after the translation module row. */
    private suspend fun translationLanguageRows(): List<ExtensionItem.TranslationLanguage> {
        val locale = appContext.resources.configuration.locales[0]
        return translationModelStore.downloadedLanguages().map { code ->
            val id = "lang_translation_$code"
            // A row removed earlier left NotInstalled behind; a model downloaded again since is installed.
            val status = activeDownloads.getOrPut(id) {
                MutableStateFlow(ExtensionStatus.Installed)
            }
            status.value = ExtensionStatus.Installed
            ExtensionItem.TranslationLanguage(
                id = id,
                languageCode = code,
                displayName = OcrLanguageCatalog.displayName(code, locale),
                displayNameRes = R.string.ext_translation_title,
                descriptionRes = R.string.translation_model_remove_note,
                sizeLabel = formatBytes(TRANSLATION_MODEL_SIZE),
                section = ExtensionSection.TRANSLATION,
                statusFlow = status
            )
        }
    }

    // Merges the persisted capability state with any in-flight download so the row reflects both:
    // a live download (or its failure) wins, otherwise the repository's installed/not state shows.
    private fun moduleStatusFlow(set: DeliverableSet): Flow<ExtensionStatus> {
        // S0971: a bundled set ships inside the APK, so it is always installed - never surface a
        // (Play-forbidden) download for it. Short-circuit before the repository/marker state.
        if (bundled.contains(set)) return flowOf(ExtensionStatus.Installed)
        // Seeded NotInstalled without a payload stat: getExtensions() runs on the main thread, and the
        // seed is never shown - the combine below reads this flow only for Downloading/Failed, while
        // Installed comes from the repository's state flow.
        val active = activeDownloads.getOrPut(moduleKey(set)) {
            MutableStateFlow(ExtensionStatus.NotInstalled)
        }
        return combine(repository.stateOf(set), active) { cap, download ->
            when {
                download is ExtensionStatus.Downloading || download is ExtensionStatus.Failed -> download
                cap != DeliverableCapability.INSTALLED -> ExtensionStatus.NotInstalled
                // S1200: installed, but is it the payload this build pins? A set this flavor ships no
                // descriptor for cannot be compared, so it stays plainly Installed.
                isStale(set) -> ExtensionStatus.UpdateAvailable
                else -> ExtensionStatus.Installed
            }
        }.distinctUntilChanged()
    }

    /** S1200: true when this flavor pins a payload for [set] and the installed copy is a different one. */
    private suspend fun isStale(set: DeliverableSet): Boolean {
        val expected = expectedStamp(set) ?: return false
        val stale = repository.isStale(set, expected)
        return stale
    }

    /**
     * S1483: which identity an installed payload is judged against.
     *
     * A pinned set is judged against the descriptor compiled into this build - the mirror is not
     * allowed to change what a native library is expected to be. The artwork sets carry no pin, so
     * their identity comes from the published manifest; that is what lets a rebuilt pack be offered
     * to a copy that was installed before the rebuild. A manifest that cannot be read yields null and
     * the set is simply not stale, never an error.
     */
    private suspend fun expectedStamp(set: DeliverableSet): String? =
        artworkManifest.stampOf(set) ?: descriptors[set]?.stamp

    private fun languageStatusFlow(languageCode: String, tier: OcrModelTier): Flow<ExtensionStatus> = flow {
        val status = activeDownloads.getOrPut(languageKey(languageCode, tier)) {
            MutableStateFlow(ExtensionStatus.NotInstalled)
        }
        if (status.value !is ExtensionStatus.Downloading) {
            val installed = tesseractModelManager.verifyModelIntegrity(languageCode, tier)
            if (status.value !is ExtensionStatus.Downloading) {
                status.value = if (installed) ExtensionStatus.Installed else ExtensionStatus.NotInstalled
            }
        }
        emitAll(status)
    }

    private fun statusFlowFor(item: ExtensionItem): MutableStateFlow<ExtensionStatus> =
        activeDownloads.getOrPut(item.id) { MutableStateFlow(ExtensionStatus.NotInstalled) }

    private fun catalogStatusFlow(id: String): Flow<ExtensionStatus> =
        activeDownloads.getOrPut(id) { MutableStateFlow(ExtensionStatus.NotInstalled) }

    // S0575: the stream catalog is fetched directly (not a DeliverableSet), so map its one-shot import
    // result to the terminal DownloadProgress the shared row machinery already understands.
    private fun importStreamCatalog(): Flow<DownloadProgress> = flow {
        emit(DownloadProgress.Queued)
        emit(
            when (val result = importStreamCatalogUseCase()) {
                is ImportStreamCatalogUseCase.CatalogImportResult.Success -> DownloadProgress.Installed
                ImportStreamCatalogUseCase.CatalogImportResult.Empty -> DownloadProgress.Failed("empty")
                is ImportStreamCatalogUseCase.CatalogImportResult.Failure -> DownloadProgress.Failed(result.reason)
            }
        )
    }

    private fun downloadTesseractModel(languageCode: String, tier: OcrModelTier): Flow<DownloadProgress> =
        channelFlow {
            send(DownloadProgress.Queued)
            val result = tesseractModelManager.downloadModel(languageCode, tier) { percent, _, _ ->
                trySend(DownloadProgress.Running(percent, 0, 0))
            }
            send(
                when (result) {
                    OcrPackDownloadResult.Installed -> DownloadProgress.Installed
                    is OcrPackDownloadResult.Failed -> DownloadProgress.Failed(failureMessage(result.failure))
                }
            )
        }

    // OCR-OVERLAY 1.5 F112 rule 7: each failure names its cause and the action that fixes it.
    private fun failureMessage(failure: OcrPackFailure): String = appContext.getString(
        when (failure) {
            OcrPackFailure.OFFLINE -> R.string.ocr_pack_failed_offline
            OcrPackFailure.SOURCE_UNREACHABLE -> R.string.ocr_pack_failed_source_unreachable
            OcrPackFailure.NO_SPACE -> R.string.ocr_pack_failed_no_space
            OcrPackFailure.CORRUPT -> R.string.ocr_pack_failed_corrupt
            OcrPackFailure.UNSUPPORTED_LANGUAGE -> R.string.ocr_language_unsupported
            OcrPackFailure.ENGINE_MISSING -> R.string.ocr_engine_missing
            OcrPackFailure.INTERRUPTED, OcrPackFailure.PACK_MISSING -> R.string.ocr_pack_failed_interrupted
        }
    )

    /** One row per catalogue language and model tier (OCR-OVERLAY 1.5 F112 rules 1 and 5). */
    private fun ocrLanguageRows(): List<ExtensionItem.LanguageData> {
        val locale = appContext.resources.configuration.locales[0]
        return OcrLanguageCatalog.languages.flatMap { language ->
            language.artifacts.sortedBy { it.tier }.map { artifact ->
                val tierRes = if (artifact.tier == OcrModelTier.BEST) {
                    R.string.ocr_pack_tier_accurate
                } else {
                    R.string.ocr_pack_tier_fast
                }
                ExtensionItem.LanguageData(
                    id = languageKey(language.tesseractCode, artifact.tier),
                    languageCode = language.tesseractCode,
                    tier = artifact.tier,
                    displayName = appContext.getString(tierRes, OcrLanguageCatalog.displayName(language.tag, locale)),
                    displayNameRes = tierRes,
                    descriptionRes = R.string.ocr_pack_source_note,
                    sizeLabel = formatBytes(artifact.sizeBytes),
                    section = ExtensionSection.OCR,
                    statusFlow = languageStatusFlow(language.tesseractCode, artifact.tier)
                )
            }
        }
    }

    private fun DownloadProgress.toExtensionStatus(): ExtensionStatus = when (this) {
        DownloadProgress.Queued -> ExtensionStatus.Downloading(0)
        DownloadProgress.WaitingForNetwork -> ExtensionStatus.Downloading(0, waitingForNetwork = true)
        is DownloadProgress.Running -> ExtensionStatus.Downloading(percent)
        DownloadProgress.Verifying -> ExtensionStatus.Downloading(99)
        DownloadProgress.Installed -> ExtensionStatus.Installed
        is DownloadProgress.Failed -> ExtensionStatus.Failed(
            if (reason == DownloadProgress.Failed.REASON_NO_SPACE) {
                appContext.getString(R.string.delivery_state_no_space)
            } else {
                reason
            }
        )
    }

    // S2652: `minSize` is the truncation guard, not a size. For a pinned payload the two coincide -
    // the descriptor is generated from the very file it pins - but an unpinned one carries a floor
    // (1 MB for a tile pack) that used to reach the screen as the estimate, promising 1 MB for a
    // download measured at 14 MB. An unpinned set therefore falls through to FALLBACK_SIZE here and
    // is corrected by the published manifest in [manifestSizeLabel].
    private fun moduleSizeLabel(set: DeliverableSet): String {
        val fromDescriptor = descriptors[set]?.files
            ?.filter { it.sha256.isNotBlank() }
            ?.sumOf { it.minSize }
            ?: 0L
        return formatBytes(if (fromDescriptor > 0L) fromDescriptor else FALLBACK_SIZE[set] ?: 0L)
    }

    /**
     * S2652: the artwork rows' size, taken from the manifest the publisher writes beside the payload.
     *
     * These packs are rebuilt outside the build, so the only number that cannot go stale is the one
     * published with them. The compiled estimate opens the row and is replaced when the manifest
     * answers; an unreachable mirror simply leaves the estimate standing.
     */
    private fun manifestSizeLabel(set: DeliverableSet): Flow<String> =
        liveSizeLabel(FALLBACK_SIZE[set] ?: 0L) { artworkManifest.sizeOf(set) }

    private fun liveSizeLabel(fallbackBytes: Long, live: suspend () -> Long?): Flow<String> = flow {
        emit(formatBytes(fallbackBytes))
        val measured = live()
        if (measured != null && measured > 0L && measured != fallbackBytes) {
            emit(formatBytes(measured))
        }
    }

    // S1110: "%.0f MB" collapses any sub-MB value to "0 MB" (the growing, non-pinned stream catalog
    // hit this). Render < 1 MB in KB so no deliverable ever shows "0 MB"; whole MB for pinned modules.
    private fun formatBytes(bytes: Long): String {
        val megabytes = bytes / BYTES_PER_MB
        val (value, unitRes) = if (megabytes < 1) {
            bytes / BYTES_PER_KB to R.string.unit_size_kb
        } else {
            megabytes to R.string.unit_size_mb
        }
        return appContext.getString(unitRes, String.format(Locale.getDefault(), "%.0f", value))
    }

    private fun moduleKey(set: DeliverableSet): String = "set_${set.name.lowercase(Locale.ROOT)}"

    // BEST keeps the pre-tier key so a row's in-flight status survives the upgrade.
    private fun languageKey(languageCode: String, tier: OcrModelTier): String =
        if (tier == OcrModelTier.BEST) "lang_ocr_$languageCode" else "lang_ocr_${languageCode}_fast"

    companion object {
        // Estimated arm64-v8a download sizes (bytes) shown until a flavor contributes a real
        // descriptor; values mirror temp/S0386_B3_so_staging.md (strategic §5.4).
        private const val STREAM_CATALOG_ID = "stream_catalog"

        // S2652: the OFFLINE FALLBACK only - the live size comes from the asset itself
        // (DeliveryAssetSizeSource) and wins whenever the mirror answers. Kept honest by the
        // release-scope gate assert-delivery-size-estimates.ps1, because the July value stood at
        // 2_500_000 against a 6_994_765-byte archive for seven weeks with nothing comparing the two.
        // Measured 2026-09-06 off the published delivery-so-v1 asset.
        private const val STREAM_CATALOG_SIZE = 7_000_000L

        // ML Kit does not report a model's size; this matches the "~30 MB" its download prompt states.
        private const val TRANSLATION_MODEL_SIZE = 30L * 1024 * 1024
        private const val BYTES_PER_KB = 1024.0
        private const val BYTES_PER_MB = 1024.0 * 1024.0

        private val FALLBACK_SIZE = mapOf(
            DeliverableSet.OCR_ENGINES to 7_514_856L,
            DeliverableSet.TRANSLATION to 17_380_608L,
            DeliverableSet.AUDIO_VISUALIZATIONS to 6_100_000L,
            DeliverableSet.FFMPEG_DTS to 7_675_704L,
            // S1445: the tile packs replaced the sprite sheets as the fetched payload - pack + sidecar.
            // S2652: these two are republished outside the build, so these are offline fallbacks and
            // the manifest wins when it answers. Measured 2026-09-06 off the published assets
            // (pack + coords sidecar) and kept honest by assert-delivery-size-estimates.ps1.
            DeliverableSet.CHANNEL_PREVIEW_ATLAS to 14_806_317L,
            DeliverableSet.STREAM_LOGO_ATLAS to 10_232_740L,
            DeliverableSet.VLC_ENGINE to 45_976_496L
        )
    }
}
