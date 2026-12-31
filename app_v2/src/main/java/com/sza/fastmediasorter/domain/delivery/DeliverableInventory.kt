package com.sza.fastmediasorter.domain.delivery

import com.sza.fastmediasorter.domain.ocr.OcrModelTier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Logical grouping the Extensions Manager screen renders as sections (S0386 Phase 11): OCR engines +
 * OCR language data, translation module + translation language packs, and media-playback assets.
 */
enum class ExtensionSection { OCR, TRANSLATION, MEDIA_PLAYBACK, STREAMS }

sealed class ExtensionItem {
    abstract val id: String
    abstract val displayNameRes: Int
    abstract val descriptionRes: Int
    abstract val sizeLabel: String
    abstract val section: ExtensionSection
    abstract val statusFlow: Flow<ExtensionStatus>

    /** A title built at runtime (a localized language name); null means [displayNameRes] is the title. */
    open val displayName: String? get() = null

    /**
     * S2652: the size actually shown, which for a payload republished outside the build is measured
     * rather than compiled. It opens on [sizeLabel] so the row is never blank, and re-emits once a
     * live source answers; a payload pinned by this build has no second source and stays on the one
     * value.
     */
    abstract val sizeLabelFlow: Flow<String>

    data class Module(
        override val id: String,
        val set: DeliverableSet,
        override val displayNameRes: Int,
        override val descriptionRes: Int,
        override val sizeLabel: String,
        override val section: ExtensionSection,
        override val statusFlow: Flow<ExtensionStatus>,
        override val sizeLabelFlow: Flow<String> = flowOf(sizeLabel)
    ) : ExtensionItem()

    data class LanguageData(
        override val id: String,
        val languageCode: String,
        val tier: OcrModelTier,
        override val displayName: String?,
        override val displayNameRes: Int,
        override val descriptionRes: Int,
        override val sizeLabel: String,
        override val section: ExtensionSection,
        override val statusFlow: Flow<ExtensionStatus>,
        override val sizeLabelFlow: Flow<String> = flowOf(sizeLabel)
    ) : ExtensionItem()

    /**
     * A downloaded translation language model (OCR-OVERLAY rule 6). The provider downloads it on demand
     * from the translation prompt, so the row exists only while the model is on the device and offers
     * removal alone.
     */
    data class TranslationLanguage(
        override val id: String,
        val languageCode: String,
        override val displayName: String?,
        override val displayNameRes: Int,
        override val descriptionRes: Int,
        override val sizeLabel: String,
        override val section: ExtensionSection,
        override val statusFlow: Flow<ExtensionStatus>,
        override val sizeLabelFlow: Flow<String> = flowOf(sizeLabel)
    ) : ExtensionItem()

    // S0575: a downloadable catalog of stream sources. Not a DeliverableSet - fetched directly via
    // ImportStreamCatalogUseCase, so it carries no `set` field.
    data class Catalog(
        override val id: String,
        override val displayNameRes: Int,
        override val descriptionRes: Int,
        override val sizeLabel: String,
        override val section: ExtensionSection,
        override val statusFlow: Flow<ExtensionStatus>,
        override val sizeLabelFlow: Flow<String> = flowOf(sizeLabel)
    ) : ExtensionItem()
}

sealed class ExtensionStatus {
    object Installed : ExtensionStatus()
    object NotInstalled : ExtensionStatus()

    /**
     * S1200: the payload is present and usable, but it was installed against different pins than this
     * build carries - a newer (or simply other) version is what the app now expects.
     */
    object UpdateAvailable : ExtensionStatus()
    data class Downloading(val percent: Int, val waitingForNetwork: Boolean = false) : ExtensionStatus()
    data class Failed(val error: String) : ExtensionStatus()
}

/**
 * Persists the registry/inventory of available deliverable items (modules and language data).
 * Displays statuses, sizes, and manages installation/uninstallation (S0386 Phase 08).
 */
interface DeliverableInventory {
    fun getExtensions(): List<ExtensionItem>

    /**
     * [getExtensions] plus the rows whose set is only known by asking the provider (downloaded translation
     * languages); re-emits after such a row is removed.
     */
    fun extensionsFlow(): Flow<List<ExtensionItem>> = flowOf(getExtensions())

    fun download(item: ExtensionItem): Flow<DownloadProgress>
    suspend fun cancelDownload(item: ExtensionItem) = Unit
    suspend fun uninstall(item: ExtensionItem)
}
