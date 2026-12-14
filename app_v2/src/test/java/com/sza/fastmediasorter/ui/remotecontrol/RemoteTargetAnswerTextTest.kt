package com.sza.fastmediasorter.ui.remotecontrol

import android.content.Context
import android.content.res.Configuration
import com.google.gson.JsonParser
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteTargetAnswerText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteTargetAnswerTextTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun `unavailable Windows target includes Windows sign-in hint`() {
        val hint = context.getString(R.string.external_control_unavailable_windows_signin)
        val text = RemoteTargetAnswerText.text(
            context = context,
            outcome = RemoteSendOutcome.ServerRefused("unavailable"),
            targetProduct = "fms-windows",
        )
        assertTrue("expected Windows sign-in hint in '$text'", text.contains(hint))
    }

    @Test
    fun `unavailable Android target omits Windows sign-in hint`() {
        val hint = context.getString(R.string.external_control_unavailable_windows_signin)
        val text = RemoteTargetAnswerText.text(
            context = context,
            outcome = RemoteSendOutcome.ServerRefused("unavailable"),
            targetProduct = "fms-android",
        )
        assertFalse("unexpected Windows sign-in hint for Android in '$text'", text.contains(hint))
    }

    @Test
    fun `list verb answers do not print raw JSON arrays as text`() {
        val fixtures = listOf(
            """{"shares":[{"folder":"D:\\ExchangeLab\\share","state":"serving","writable":true}]}""",
            """{"broadcasts":[{"id":"live-1","title":"Kitchen radio","mode":"audio"}]}""",
            """{"schedules":[{"id":42,"type":"copy","source":"Phone","target":"NAS","startTime":"02:00"}]}""",
            """{"items":[{"name":"Item 1"}]}""",
        )
        fixtures.forEach { json ->
            val data = JsonParser.parseString(json).asJsonObject
            val text = RemoteTargetAnswerText.text(
                context = context,
                outcome = RemoteSendOutcome.Answered(
                    status = RemoteCommandAnswer.STATUS_DONE,
                    exit = RemoteCommandAnswer.EXIT_OK,
                    reason = null,
                    data = data,
                    truncated = false,
                ),
                targetProduct = "fms-windows",
            )
            assertFalse("unexpected raw JSON array in '$text' for $json", text.contains("[{"))
        }
    }

    @Test
    fun `accepted share add proposals yield three distinct plain sentences without accepted word`() {
        val locales = listOf(Locale.ENGLISH, Locale.forLanguageTag("ru"))
        locales.forEach { locale ->
            val localized = context.createConfigurationContext(
                Configuration(context.resources.configuration).apply { setLocale(locale) },
            )
            val acceptedWord = localized.getString(R.string.external_control_outcome_accepted)
            val fromMyDevices = localized.getString(R.string.add_resource_my_devices)

            val queued = formatProposal(localized, "queued")
            val duplicate = formatProposal(localized, "duplicate")
            val alreadyShared = formatProposal(localized, "already-shared")

            assertEquals(
                "expected three distinct sentences for locale ${locale.language}",
                THREE_DISTINCT_PROPOSALS,
                setOf(queued, duplicate, alreadyShared).size,
            )
            listOf(queued, duplicate, alreadyShared).forEach { sentence ->
                assertTrue("blank sentence for ${locale.language}", sentence.isNotBlank())
                assertFalse(
                    "unexpected '$acceptedWord' in '$sentence'",
                    sentence.contains(acceptedWord, ignoreCase = true),
                )
                assertFalse("unexpected raw proposal key in '$sentence'", sentence.contains("proposal:"))
            }
            assertTrue("queued must name '$fromMyDevices': '$queued'", queued.contains(fromMyDevices))
            assertTrue(
                "already-shared must name '$fromMyDevices': '$alreadyShared'",
                alreadyShared.contains(fromMyDevices),
            )
        }
    }

    @Test
    fun `accepted answer without proposal keeps default formatting`() {
        val data = JsonParser.parseString("""{"id":5,"queued":true}""").asJsonObject
        val text = RemoteTargetAnswerText.text(
            context = context,
            outcome = RemoteSendOutcome.Answered(
                status = RemoteCommandAnswer.STATUS_ACCEPTED,
                exit = RemoteCommandAnswer.EXIT_OK,
                reason = null,
                data = data,
                truncated = false,
            ),
            targetProduct = "fms-android",
        )
        assertTrue("expected accepted header in '$text'", text.contains("accepted"))
        assertTrue("expected id line in '$text'", text.contains("id: 5"))
    }

    private fun formatProposal(targetContext: Context, token: String): String = RemoteTargetAnswerText.text(
        context = targetContext,
        outcome = RemoteSendOutcome.Answered(
            status = RemoteCommandAnswer.STATUS_ACCEPTED,
            exit = RemoteCommandAnswer.EXIT_OK,
            reason = null,
            data = JsonParser.parseString("""{"proposal":"$token"}""").asJsonObject,
            truncated = false,
        ),
        targetProduct = "fms-windows",
    )

    private companion object {
        const val THREE_DISTINCT_PROPOSALS = 3
    }
}
