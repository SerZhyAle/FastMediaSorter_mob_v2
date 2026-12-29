package com.sza.fastmediasorter.ui.settings.search

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.UiLanguageCatalog
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.model.PrefetchCacheMultiplier
import com.sza.fastmediasorter.domain.model.ResourceGridCellSize
import com.sza.fastmediasorter.domain.model.StreamingCacheCleanupMode
import com.sza.fastmediasorter.ui.browse.helpers.BrowseSwipeActionCatalog
import com.sza.fastmediasorter.ui.common.DeviceProfileUi
import com.sza.fastmediasorter.ui.dialog.UiLanguagePickerItems
import com.sza.fastmediasorter.ui.player.helpers.TranslationLanguageCatalog
import com.sza.fastmediasorter.ui.settings.SettingsOptionLabels
import com.sza.fastmediasorter.ui.settings.fragments.BroadcastSettingsOptions
import java.util.Locale

/**
 * Option names of the settings choice rows whose list is built in code, where the layout scan cannot
 * read them. A dropdown that declares `app:sdr_entries` in its layout needs no row here.
 *
 * Only fixed app-defined lists belong here: lists built from user data (resources, destinations,
 * accounts) and the numeric suggestions of free-input fields are not option names.
 */
object SettingsSearchOptionCatalog {

    private val sortModeLabels = SettingsOptionLabels.playbackSortModes.map(SettingsOptionLabels::sortModeLabel)
    private val gridCellSizeLabels = ResourceGridCellSize.entries.map(SettingsOptionLabels::gridCellSizeLabel)
    private val prefetchCacheLabels = PrefetchCacheMultiplier.entries.map(SettingsOptionLabels::prefetchCacheLabel)
    private val cleanupLabels = StreamingCacheCleanupMode.entries.map(SettingsOptionLabels::streamingCleanupLabel)
    private val deviceProfileLabels = DeviceProfileType.entries.map(DeviceProfileUi::titleRes)
    private val browseSwipeLabels =
        BrowseSwipeActionCatalog.orderedForPicker().map(BrowseSwipeActionCatalog::labelResFor)

    private val providers: Map<Int, (Context, Locale) -> List<String>> = mapOf(
        R.id.spinnerSortMode to strings(sortModeLabels),
        R.id.rowDefaultSort to strings(SettingsOptionLabels.streamsSort),
        R.id.rowDefaultMediaFilter to strings(SettingsOptionLabels.streamsMediaFilter),
        R.id.rowCatalogRefresh to strings(SettingsOptionLabels.streamsCatalogRefresh),
        R.id.rowDefaultAudioLanguage to strings(SettingsOptionLabels.streamsTrackLanguage),
        R.id.rowDefaultSubtitleLanguage to strings(SettingsOptionLabels.streamsTrackLanguage),
        R.id.rowLetterboxHaloSpeed to strings(SettingsOptionLabels.letterboxHaloSpeed),
        R.id.rowAudioEmptyStateMode to strings(SettingsOptionLabels.audioEmptyState),
        R.id.rowOcrFontSize to strings(SettingsOptionLabels.ocrFontSizes.map { it.second }),
        R.id.rowOcrFontFamily to strings(SettingsOptionLabels.ocrFontFamilies.map { it.second }),
        R.id.rowResourceGridCellSize to strings(gridCellSizeLabels),
        R.id.actvPrefetchCache to strings(prefetchCacheLabels),
        R.id.actvStreamingCleanup to strings(cleanupLabels),
        R.id.actvStreamingTtl to strings(SettingsOptionLabels.streamingTtl.map { it.second }),
        R.id.rowBrowseSwipeLeftAction to strings(browseSwipeLabels),
        R.id.rowBrowseSwipeRightAction to strings(browseSwipeLabels),
        R.id.rowBitRate to { localized, _ -> BroadcastSettingsOptions.bitRateLabels(localized) },
        R.id.rowAudioFormat to { localized, _ -> BroadcastSettingsOptions.audioFormatLabels(localized) },
        R.id.rowMicGain to { _, _ -> BroadcastSettingsOptions.micGainLabels() },
        R.id.rowDeviceProfile to strings(deviceProfileLabels),
        R.id.rowAccessMode to strings(listOf(R.string.access_mode_personal, R.string.access_mode_strict)),
        R.id.rowLanguage to ::interfaceLanguageNames,
        R.id.spinnerTranslationSourceLanguage to { localized, locale ->
            translationLanguageNames(locale) + localized.getString(R.string.language_auto_detect)
        },
        R.id.spinnerTranslationTargetLanguage to { _, locale -> translationLanguageNames(locale) }
    )

    /**
     * Option names of the row [viewId] as [localized] spells them; empty for a row with no code-built
     * list. [locale] is the same language, needed for names the platform provides rather than resources.
     */
    fun optionLabels(viewId: Int, localized: Context, locale: Locale): List<String> =
        providers[viewId]?.invoke(localized, locale).orEmpty()

    /**
     * Title of a dropdown whose caption sits on its enclosing `TextInputLayout`: the scan reads the
     * dropdown element alone and would drop the row as nameless.
     */
    fun borrowedTitleFor(viewId: Int): Int? = when (viewId) {
        R.id.actvStreamingCleanup -> R.string.pref_streaming_cleanup_title
        R.id.actvStreamingTtl -> R.string.pref_streaming_ttl_title
        R.id.etImageSizeMin -> R.string.setting_image_size_min_title
        R.id.etImageSizeMax -> R.string.setting_image_size_max_title
        R.id.etVideoSizeMin -> R.string.setting_video_size_min_title
        R.id.etVideoSizeMax -> R.string.setting_video_size_max_title
        R.id.etAudioSizeMin -> R.string.setting_audio_size_min_title
        R.id.etAudioSizeMax -> R.string.setting_audio_size_max_title
        else -> null
    }

    private fun strings(labelResIds: List<Int>): (Context, Locale) -> List<String> =
        { localized, _ -> labelResIds.map(localized::getString) }

    private fun interfaceLanguageNames(localized: Context, locale: Locale): List<String> {
        UiLanguageCatalog.ensureInitialized(localized)
        val names = UiLanguageCatalog.supportedTags.flatMap { tag ->
            val item = UiLanguagePickerItems.item(tag, locale)
            listOf(item.localizedName, item.nativeName)
        }
        return names + localized.getString(R.string.language_default)
    }

    private fun translationLanguageNames(locale: Locale): List<String> =
        TranslationLanguageCatalog.supportedCodes
            .mapNotNull { code -> TranslationLanguageCatalog.findLanguage(code, locale) }
            .flatMap { item -> listOf(item.localizedName, item.nativeName) }
}
