package com.sza.fastmediasorter.ui.tourist.helpers

import android.content.ClipboardManager
import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.format.QuantityFormatter
import com.sza.fastmediasorter.domain.model.UnitSystem
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.tourist.TouristTileType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * FMSAND-5773: verifies copying any Tourist tile value to the clipboard, preserving Coordinates
 * formatting, and guarding empty ("--") tile values.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TouristTileCopyTest {

    private val context = RuntimeEnvironment.getApplication()
    private val formatter = TouristTileValueFormatter(context, QuantityFormatter(context)) { UnitSystem.METRIC }
    private val contentManager = TouristTileContentManager(context, formatter)
    private val actionsManager = TouristActionsManager(context)
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    @Test
    fun `copyTileValue copies dew point with label value and unit`() {
        val state = TouristDashboardState(dewPointCelsius = DEW_POINT_CELSIUS)
        val content = contentManager.content(TouristTileType.DEW_POINT, state)

        assertTrue(content.hasCopyableValue)
        val copied = actionsManager.copyTileValue(TouristTileType.DEW_POINT, content, state)

        assertTrue(copied)
        val label = context.getString(R.string.tourist_tile_dew_point)
        val expected = "$label: ${content.value} ${content.unit}"
        assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `copyTileValue copies unitless tile without trailing space`() {
        val state = TouristDashboardState(counterValue = COUNTER_SAMPLE)
        val content = contentManager.content(TouristTileType.COUNTER, state)

        assertTrue(content.hasCopyableValue)
        val copied = actionsManager.copyTileValue(TouristTileType.COUNTER, content, state)

        assertTrue(copied)
        val label = context.getString(R.string.tourist_tile_counter)
        assertEquals("$label: $COUNTER_SAMPLE", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `copyTileValue preserves existing Coordinates format`() {
        val state = TouristDashboardState(latitude = SAMPLE_LAT, longitude = SAMPLE_LON)
        val content = contentManager.content(TouristTileType.COORDINATES, state)

        assertTrue(content.hasCopyableValue)
        val copied = actionsManager.copyTileValue(TouristTileType.COORDINATES, content, state)

        assertTrue(copied)
        assertEquals(EXPECTED_COORDS, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `copyTileValue blocks empty dew point reading without touching clipboard`() {
        val state = TouristDashboardState(dewPointCelsius = null)
        val content = contentManager.content(TouristTileType.DEW_POINT, state)

        assertFalse(content.hasCopyableValue)
        assertNull(content.formatCopyText(context))
        val copied = actionsManager.copyTileValue(TouristTileType.DEW_POINT, content, state)

        assertFalse(copied)
        assertNull(clipboard.primaryClip)
    }

    @Test
    fun `copyTileValue blocks Coordinates without fix`() {
        val state = TouristDashboardState(latitude = null, longitude = null)
        val content = contentManager.content(TouristTileType.COORDINATES, state)

        assertFalse(content.hasCopyableValue)
        val copied = actionsManager.copyTileValue(TouristTileType.COORDINATES, content, state)

        assertFalse(copied)
        assertNull(clipboard.primaryClip)
    }

    private companion object {
        const val DEW_POINT_CELSIUS = 12f
        const val COUNTER_SAMPLE = 7L
        const val SAMPLE_LAT = 50.4501
        const val SAMPLE_LON = 30.5234
        const val EXPECTED_COORDS = "50.45010, 30.52340"
    }
}
