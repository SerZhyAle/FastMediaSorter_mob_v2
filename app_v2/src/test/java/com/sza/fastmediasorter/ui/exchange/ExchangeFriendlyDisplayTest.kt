package com.sza.fastmediasorter.ui.exchange

import android.content.Context
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.managers.BrowseUtilityManager
import com.sza.fastmediasorter.ui.main.ResourceAdapter
import com.sza.fastmediasorter.ui.main.helpers.ResourceTablePaneManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExchangeFriendlyDisplayTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun exchangeResource(deviceName: String? = "SZAMEDIA") = MediaResource(
        id = 1L,
        name = "PHOTO",
        path = "sftp://192.168.1.110:61422/PHOTO",
        type = ResourceType.SFTP,
        exchangeAccount = "srv:8443/u",
        exchangeResourceId = "res-1",
        exchangeDeviceName = deviceName,
    )

    @Test
    fun `resource adapter uses friendly device name for source label and display path`() {
        val resource = exchangeResource("SZAMEDIA")
        assertEquals("SZAMEDIA", ResourceAdapter.sourceLabel(context, resource))
        assertEquals("SZAMEDIA / PHOTO", ResourceAdapter.displayPath(resource))
    }

    @Test
    fun `browse utility manager shows friendly device name instead of raw sftp URL`() {
        val utility = BrowseUtilityManager(context)
        val info = utility.buildResourceInfo(
            BrowseState(
                resource = exchangeResource("SZAMEDIA"),
                totalFileCount = 12,
                currentPath = null,
                isSubfolderMode = false,
            )
        )
        assertTrue(info.contains("SZAMEDIA"))
        assertTrue(!info.contains("sftp://"))
    }

    @Test
    fun `browse utility manager hides raw sftp URL when device name not yet synced`() {
        val utility = BrowseUtilityManager(context)
        val info = utility.buildResourceInfo(
            BrowseState(
                resource = exchangeResource(deviceName = null),
                totalFileCount = 3,
                currentPath = null,
                isSubfolderMode = false,
            )
        )
        assertTrue(!info.contains("sftp://"))
        assertTrue(!info.contains("192.168.1.110"))
    }

    @Test
    fun `resource adapter hides raw sftp URL and SFTP protocol label when device name is missing`() {
        val resource = exchangeResource(deviceName = null)
        val shownPath = ResourceAdapter.displayPath(resource)
        val label = ResourceAdapter.sourceLabel(context, resource)

        assertEquals("PHOTO", shownPath)
        assertTrue(!shownPath.contains("sftp://"))
        assertTrue(!shownPath.contains("192.168.1.110"))
        assertTrue(!label.equals("SFTP", ignoreCase = true))
    }

    @Test
    fun `resource table pane fullAddress never appends raw sftp URL for exchange resources`() {
        val named = ResourceTablePaneManager.formatFullAddress(exchangeResource("SZAMEDIA"))
        val unnamed = ResourceTablePaneManager.formatFullAddress(exchangeResource(null))

        assertEquals("SZAMEDIA / PHOTO", named)
        assertEquals("PHOTO", unnamed)
        assertTrue(!named.contains("sftp://"))
        assertTrue(!unnamed.contains("sftp://"))
    }
}
