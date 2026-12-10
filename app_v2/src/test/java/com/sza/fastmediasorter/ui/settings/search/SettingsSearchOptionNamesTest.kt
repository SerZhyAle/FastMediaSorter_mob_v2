package com.sza.fastmediasorter.ui.settings.search

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.settings.SettingsSearchIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

/** Option names of choice rows are searchable in every interface language, not only the authored three. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsSearchOptionNamesTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    private val rawEntries by lazy { LayoutSettingsSearchSource(context).collect() }

    private val collector = LocalizedKeywordCollector(context)

    @Test
    fun `options declared in a layout array are searchable in a non authored language`() {
        val keywords = entryFor(R.id.spinnerColorTheme).keywords

        localized("de").getStringArray(R.array.color_theme_options).forEach { option ->
            assertTrue("$option is not searchable", normalized(option) in keywords)
        }
    }

    @Test
    fun `options filled from code are searchable`() {
        val option = localized("fr").getString(R.string.streams_sort_recent)

        assertTrue(normalized(option) in entryFor(R.id.rowDefaultSort).keywords)
    }

    @Test
    fun `a dropdown captioned by its enclosing layout borrows that title`() {
        val entry = entryFor(R.id.actvStreamingCleanup)

        assertEquals(context.getString(R.string.pref_streaming_cleanup_title), entry.title)
        assertTrue(normalized(context.getString(R.string.pref_streaming_cleanup_auto_delete)) in entry.keywords)
    }

    @Test
    fun `media size limit inputs borrow localized titles and enter search`() {
        val expected = mapOf(
            R.id.etImageSizeMin to R.string.setting_image_size_min_title,
            R.id.etImageSizeMax to R.string.setting_image_size_max_title,
            R.id.etVideoSizeMin to R.string.setting_video_size_min_title,
            R.id.etVideoSizeMax to R.string.setting_video_size_max_title,
            R.id.etAudioSizeMin to R.string.setting_audio_size_min_title,
            R.id.etAudioSizeMax to R.string.setting_audio_size_max_title,
        )
        expected.forEach { (viewId, titleRes) ->
            assertEquals(titleRes, SettingsSearchOptionCatalog.borrowedTitleFor(viewId))
            assertEquals(context.getString(titleRes), entryFor(viewId).title)
        }
    }

    private fun entryFor(viewId: Int): SettingsSearchIndex {
        val raw = rawEntries.first { it.viewId == viewId }
        return requireNotNull(collector.enrich(raw, "en"))
    }

    private fun localized(tag: String): Resources {
        val configuration = Configuration(context.resources.configuration)
        configuration.setLocale(Locale.forLanguageTag(tag))
        return context.createConfigurationContext(configuration).resources
    }

    private fun normalized(value: String): String = value.trim().lowercase()
}
