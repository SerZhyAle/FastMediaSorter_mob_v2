package com.sza.fastmediasorter.domain.usecase

import com.google.gson.Gson
import com.sza.fastmediasorter.domain.model.BackupPreference
import com.sza.fastmediasorter.domain.model.SettingsRestoreException
import com.sza.fastmediasorter.domain.model.SettingsRestoreFailure
import org.junit.Assert.assertEquals
import org.junit.Test

/** S5118: a backup file is untrusted input and is refused whole, with its own reason. */
class BackupPayloadReaderTest {

    @Test
    fun `a payload this build writes reads back`() {
        val payload = BackupPayload(rawSettings = listOf(BackupPreference("theme", "S", "dark")))

        assertEquals(payload, BackupPayloadReader.parse(Gson().toJson(payload)))
    }

    @Test
    fun `an unknown additive key is ignored`() {
        assertEquals(5, BackupPayloadReader.parse("""{"version":5,"from_the_future":{"a":[1]}}""").version)
    }

    @Test
    fun `hostile and malformed documents are refused as damaged`() {
        val documents = listOf(
            "",
            "null",
            "{\"version\":5",
            """{"version":5,"version":6}""",
            """{"version":5,"settings":{"language":"en","language":"ru"}}""",
            """{"version":"five"}""",
            """{"version":5,"rawSettings":[null]}""",
            """{"version":5,"rawSettings":[{"key":"a","type":"S","value":null}]}""",
            """{"rawSettings":[{"key":"a","type":"S","value":"1"},{"key":"a","type":"S","value":"2"}]}""",
            """{"deep":${"[".repeat(100_000)}${"]".repeat(100_000)}}"""
        )

        documents.forEach { json ->
            val reason = refusal { BackupPayloadReader.parse(json) }
            assertEquals(json.take(60), SettingsRestoreFailure.FILE_DAMAGED, reason)
        }
    }

    @Test
    fun `a newer version is refused with its own reason`() {
        val json = """{"version":${BackupPayload.CURRENT_VERSION + 1}}"""

        assertEquals(SettingsRestoreFailure.NEWER_VERSION, refusal { BackupPayloadReader.parse(json) })
    }

    @Test
    fun `a file over the limit is refused while it is being read`() {
        val endless = object : java.io.InputStream() {
            override fun read(): Int = 'a'.code
        }

        assertEquals(SettingsRestoreFailure.FILE_TOO_LARGE, refusal { BackupPayloadReader.readText(endless) })
    }

    private fun refusal(block: () -> Unit): SettingsRestoreFailure? =
        (runCatching(block).exceptionOrNull() as? SettingsRestoreException)?.reason
}
