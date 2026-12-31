package com.sza.fastmediasorter.ui.exchange

import android.content.ContentResolver
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import com.sza.fastmediasorter.ui.companionimport.CompanionConfigImportActivity
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.util.queryIntentActivitiesCompat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import timber.log.Timber
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LinkDeviceIntentTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val linkActivity = LinkDeviceActivity::class.java.name
    private val intakeActivity = CompanionConfigImportActivity::class.java.name
    private val exchangeActivity = ExchangeSignInActivity::class.java.name
    private val intakeActivities = setOf(linkActivity, intakeActivity, exchangeActivity)

    @Test
    fun `manifest resolves single intake activity for fmslink fmsexch and fmscfg intents`() {
        val cases = listOf(
            viewIntent("content://com.example.files/download/invite.fmslink", "application/octet-stream") to
                intakeActivity,
            viewIntent("content://com.example.files/download/invite.fmslink", "application/x-fmslink") to
                intakeActivity,
            viewIntent("content://com.google.android.gm.sapi/acc/attachments/0.1", "application/octet-stream") to
                intakeActivity,
            viewIntent("content://com.example.files/download/my.pc.fmslink", "application/x-unknown") to
                intakeActivity,
            viewIntent("content://com.example.files/download/my.pc.fmslink", "text/plain") to intakeActivity,
            viewIntent(
                "content://com.example.files/download/config.fmscfg",
                "application/vnd.fms.companion-config+json",
            ) to intakeActivity,
            viewIntent("file:///sdcard/Download/config.fmscfg", "application/octet-stream") to intakeActivity,
            Intent(Intent.ACTION_VIEW).setData(
                Uri.parse("content://com.example.files/download/my.pc.fmslink"),
            ) to linkActivity,
            viewIntent("file:///sdcard/Download/invite.fmslink", "application/x-unknown") to linkActivity,
            viewIntent("file:///sdcard/Download/invite.fmslink", "application/octet-stream") to linkActivity,
            viewIntent("file:///sdcard/Download/invite.fmslink", "application/x-fmslink") to linkActivity,
            Intent(Intent.ACTION_SEND).apply {
                type = "application/x-fmslink"
                putExtra(Intent.EXTRA_STREAM, Uri.parse("content://com.example.files/download/invite.fmslink"))
            } to linkActivity,
            viewIntent(
                "content://com.example.files/download/server.fmsexch",
                "application/vnd.fms.exchange-connection+text",
            ) to exchangeActivity,
            viewIntent("file:///sdcard/Download/server.fmsexch", "application/octet-stream") to exchangeActivity,
        )
        for ((intent, expected) in cases) {
            val resolved = resolveActivities(intent)
            assertEquals("Expected single match $expected for $intent", listOf(expected), resolved)
        }
    }

    // A query typed */* matches every filter that declares any type, so several intake rows answer it by
    // design. What the manifest still owes: the right screen is offered and the link name adds no second row.
    @Test
    fun `manifest offers the matching intake for wildcard typed files`() {
        val typedContent = resolveActivities(
            viewIntent("content://com.example.files/download/my.pc.fmslink", "*/*"),
        )
        assertTrue(intakeActivity in typedContent)
        assertFalse(linkActivity in typedContent)

        val cases = listOf(
            "file:///sdcard/Download/invite.fmslink" to linkActivity,
            "file:///sdcard/Download/config.fmscfg" to intakeActivity,
            "file:///sdcard/Download/server.fmsexch" to exchangeActivity,
        )
        for ((uri, expected) in cases) {
            val resolved = resolveActivities(viewIntent(uri, "*/*"))
            assertTrue("Expected $expected among $resolved for $uri", expected in resolved)
        }
    }

    @Test
    fun `manifest excludes intake activities for ordinary files`() {
        val ordinaryCases = listOf(
            viewIntent("content://com.example.files/download/photo.jpg", "image/jpeg"),
            viewIntent("content://com.example.files/download/note.txt", "text/plain"),
            viewIntent("content://com.example.files/download/doc.pdf", "application/pdf"),
        )
        for (intent in ordinaryCases) {
            val resolved = resolveActivities(intent)
            assertTrue(
                "Ordinary file $intent must not match intake activities, got $resolved",
                resolved.none { it in intakeActivities },
            )
        }
    }

    private fun resolveActivities(intent: Intent): List<String> =
        context.packageManager.queryIntentActivitiesCompat(intent).mapNotNull { it.activityInfo?.name }

    private fun viewIntent(uri: String, mimeType: String): Intent =
        Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), mimeType)

    @Test
    fun `extractIncomingLinkUri supports VIEW data and SEND EXTRA_STREAM`() {
        val uri = Uri.parse("content://com.example.files/download/invite.fmslink")
        val viewIntent = Intent(Intent.ACTION_VIEW, uri)
        val sendIntent = Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uri) }
        val otherIntent = Intent(Intent.ACTION_MAIN, uri)

        assertEquals(uri, LinkDeviceActivity.extractIncomingLinkUri(viewIntent))
        assertEquals(uri, LinkDeviceActivity.extractIncomingLinkUri(sendIntent))
        assertNull(LinkDeviceActivity.extractIncomingLinkUri(otherIntent))
        assertNull(LinkDeviceActivity.extractIncomingLinkUri(null))
    }

    @Test
    fun `isLinkFile detects extension and header without logging file text`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val captured = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                captured += message
            }
        }
        Timber.plant(tree)
        try {
            val secretPayload = "FMSLINK1:x=host%3A8443&ls=SECRET_VALUE_SHOULD_NOT_LOG"
            val byNameUri = Uri.parse("content://com.example.files/attachments/1")
            val byNameResolver = mockResolver(byNameUri, "invite.fmslink", "ignored".toByteArray(Charsets.UTF_8))
            assertTrue(LinkDeviceActivity.isLinkFile(byNameResolver, byNameUri, dispatcher))

            val opaqueV1Uri = Uri.parse("content://com.google.android.gm.sapi/acc/attachments/0.1")
            val bomV1Bytes = "\uFEFF  $secretPayload".toByteArray(Charsets.UTF_8)
            val opaqueV1Resolver = mockResolver(opaqueV1Uri, "attachment.bin", bomV1Bytes)
            assertTrue(LinkDeviceActivity.isLinkFile(opaqueV1Resolver, opaqueV1Uri, dispatcher))

            val opaqueV2Uri = Uri.parse("content://com.google.android.gm.sapi/acc/attachments/0.2")
            val v2Bytes = "FMSLINK2:lid=abc".toByteArray(Charsets.UTF_8)
            val opaqueV2Resolver = mockResolver(opaqueV2Uri, "attachment.bin", v2Bytes)
            assertTrue(LinkDeviceActivity.isLinkFile(opaqueV2Resolver, opaqueV2Uri, dispatcher))

            val nonLinkUri = Uri.parse("content://com.example.files/download/config.fmscfg")
            val nonLinkResolver = mockResolver(nonLinkUri, "config.fmscfg", "{\"host\":\"a\"}".toByteArray())
            assertFalse(LinkDeviceActivity.isLinkFile(nonLinkResolver, nonLinkUri, dispatcher))

            assertTrue(
                "sniffer must not log file content",
                captured.none { it.contains("FMSLINK") || it.contains("SECRET_VALUE_SHOULD_NOT_LOG") },
            )
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun `isExchangeConnectionFile detects extension and header without logging file text`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val captured = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                captured += message
            }
        }
        Timber.plant(tree)
        try {
            val secretPayload = "FMSEXCH1:x=host%3A8443&i=SECRET_INVITE_SHOULD_NOT_LOG"
            val byNameUri = Uri.parse("content://com.example.files/attachments/10")
            val byNameResolver = mockResolver(byNameUri, "server.fmsexch", "ignored".toByteArray(Charsets.UTF_8))
            assertTrue(ExchangeSignInActivity.isExchangeConnectionFile(byNameResolver, byNameUri, dispatcher))

            val opaqueV1Uri = Uri.parse("content://com.google.android.gm.sapi/acc/attachments/1.1")
            val bomV1Bytes = "\uFEFF  $secretPayload".toByteArray(Charsets.UTF_8)
            val opaqueV1Resolver = mockResolver(opaqueV1Uri, "attachment.bin", bomV1Bytes)
            assertTrue(ExchangeSignInActivity.isExchangeConnectionFile(opaqueV1Resolver, opaqueV1Uri, dispatcher))

            val opaqueV2Uri = Uri.parse("content://com.google.android.gm.sapi/acc/attachments/1.2")
            val v2Bytes = "FMSEXCH2:x=host".toByteArray(Charsets.UTF_8)
            val opaqueV2Resolver = mockResolver(opaqueV2Uri, "attachment.bin", v2Bytes)
            assertTrue(ExchangeSignInActivity.isExchangeConnectionFile(opaqueV2Resolver, opaqueV2Uri, dispatcher))

            val configUri = Uri.parse("content://com.example.files/download/config.fmscfg")
            val configResolver = mockResolver(configUri, "config.fmscfg", "{\"host\":\"a\"}".toByteArray())
            assertFalse(ExchangeSignInActivity.isExchangeConnectionFile(configResolver, configUri, dispatcher))

            val linkUri = Uri.parse("content://com.example.files/download/invite.fmslink")
            val linkResolver = mockResolver(linkUri, "invite.fmslink", "FMSLINK1:x=host".toByteArray())
            assertFalse(ExchangeSignInActivity.isExchangeConnectionFile(linkResolver, linkUri, dispatcher))

            assertTrue(
                "sniffer must not log file content",
                captured.none { it.contains("FMSEXCH") || it.contains("SECRET_INVITE_SHOULD_NOT_LOG") },
            )
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun `app navigation intents build MainActivity plus MyDevicesActivity stack for external launch`() {
        val stack = LinkDeviceActivity.createAppMyDevicesTaskStack(context)
        assertEquals(2, stack.size)
        assertEquals(MainActivity::class.java.name, stack[0].component?.className)
        assertTrue(stack[0].flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(stack[0].flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertEquals(MyDevicesActivity::class.java.name, stack[1].component?.className)

        val inApp = LinkDeviceActivity.createInAppMyDevicesIntent(context)
        assertEquals(MyDevicesActivity::class.java.name, inApp.component?.className)
        assertTrue(inApp.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(inApp.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
    }

    private fun mockResolver(uri: Uri, displayName: String, content: ByteArray): ContentResolver {
        val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
            addRow(arrayOf(displayName))
        }
        return mockk {
            every { query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null) } returns cursor
            every { openInputStream(uri) } answers { ByteArrayInputStream(content) }
        }
    }
}
