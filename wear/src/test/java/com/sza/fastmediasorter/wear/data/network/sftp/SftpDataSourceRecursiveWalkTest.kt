package com.sza.fastmediasorter.wear.data.network.sftp

import com.jcraft.jsch.SftpException
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeTunnelClient
import com.sza.fastmediasorter.wear.data.exchange.WearResourcePinStore
import com.sza.fastmediasorter.wear.data.network.FakeWearExchangeEntryStore
import com.sza.fastmediasorter.wear.data.network.FakeWearNetworkChannelMonitor
import com.sza.fastmediasorter.wear.data.network.WearEndpointResolver
import com.sza.fastmediasorter.wear.domain.model.WearNetworkEntry
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class SftpDataSourceRecursiveWalkTest {

    private val dataSource = SftpDataSource(
        endpointResolver = WearEndpointResolver(FakeWearNetworkChannelMonitor(), FakeWearExchangeEntryStore()),
        pinStore = mockk<WearResourcePinStore>(relaxed = true),
        tunnelClient = mockk<WearExchangeTunnelClient>(relaxed = true),
    )

    @Test
    fun `collectFilesRecursive finds nested photos and ignores folders, dot entries, cycles, and unreadable subdirs`() {
        val tree = mapOf(
            "/root" to listOf(
                dir("photos", "/root/photos"),
                dir("tree-deep", "/root/tree-deep"),
                dir(".hidden", "/root/.hidden"),
                file(".dot.jpg", "/root/.dot.jpg"),
            ),
            "/root/photos" to listOf(
                file("a.jpg", "/root/photos/a.jpg"),
                dir("loop", "/root"),
            ),
            "/root/tree-deep" to listOf(
                dir("a", "/root/tree-deep/a"),
                dir("locked", "/root/tree-deep/locked"),
            ),
            "/root/tree-deep/a" to listOf(
                file("b.png", "/root/tree-deep/a/b.png"),
            ),
            "/root/.hidden" to listOf(
                file("secret.jpg", "/root/.hidden/secret.jpg"),
            ),
        )

        val result = dataSource.collectFilesRecursive("/root") { path ->
            if (path == "/root/tree-deep/locked") throw SftpException(PERMISSION_DENIED_CODE, "denied")
            tree[path].orEmpty()
        }

        assertEquals(
            listOf("/root/photos/a.jpg", "/root/tree-deep/a/b.png"),
            result.map { it.path },
        )
    }

    private fun dir(name: String, path: String) = WearNetworkEntry(
        name = name,
        path = path,
        isDirectory = true,
        sizeBytes = 0L,
        dateModifiedEpochMillis = 0L,
    )

    private fun file(name: String, path: String) = WearNetworkEntry(
        name = name,
        path = path,
        isDirectory = false,
        sizeBytes = SAMPLE_FILE_BYTES,
        dateModifiedEpochMillis = SAMPLE_TIME_MS,
    )

    private companion object {
        const val PERMISSION_DENIED_CODE = 3
        const val SAMPLE_FILE_BYTES = 1024L
        const val SAMPLE_TIME_MS = 1_000L
    }
}
