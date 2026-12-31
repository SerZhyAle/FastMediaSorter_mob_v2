package com.sza.fastmediasorter.ui.settings.helpers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.AppSettings
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A size field that cannot hold the stored limit cuts it, and leaving the settings screen then saves the
 * shorter number: the 100 GB video limit became 1 GB without a single edit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SizeLimitFieldLengthTest {

    @Test
    fun `every default limit fits the size fields`() {
        val maxLength = ApplicationProvider.getApplicationContext<Context>().resources
            .getInteger(R.integer.input_max_length_filesize)
        val defaults = AppSettings()
        listOf(defaults.imageSizeMax, defaults.videoSizeMax, defaults.audioSizeMax).forEach { bytes ->
            val shown = (bytes / KB_TO_BYTES).toString()
            assertTrue("$shown needs ${shown.length} digits, the field holds $maxLength", shown.length <= maxLength)
        }
    }

    private companion object {
        const val KB_TO_BYTES = 1024L
    }
}
