package com.sza.fastmediasorter.data.remotecontrol

import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * S5240: the generated `vectors/drive-command-v1/` samples (DEVICE-EXCHANGE 1.30 item HK). The first test writes the
 * folder under `build/e2e-vectors/` for copying into the catalog; Robolectric supplies the real org.json.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DriveCommandVectorsTest {

    @Test
    fun `the drive command vectors are reproduced byte for byte`() {
        val first = rendered()
        assertEquals(first, rendered())
        val dir = File("build/e2e-vectors/drive-command-v1").apply { mkdirs() }
        first.forEach { (name, text) -> File(dir, name).writeText(text) }
    }

    @Test
    fun `the round trip runs the verb once and answers the box's sender`() {
        val trip = DriveCommandVectorsGenerator.generate().getValue(DriveCommandVectorsGenerator.ROUND_TRIP)
        val result = trip.getAsJsonObject("resultManifest")

        assertEquals(1, trip.get("verbRuns").asInt)
        assertEquals(RemoteCommandAnswer.STATUS_DONE, trip.getAsJsonObject("resultClear").get("status").asString)
        assertEquals("COMMAND_RESULT", result.get("payloadKind").asString)
        assertEquals(DriveCommandVectorsGenerator.REQUEST_PACKET_ID, result.get("inReplyTo").asString)
        assertEquals("dev-${RemoteCommandBench.CONTROLLER}", result.get("targetDeviceId").asString)
    }

    @Test
    fun `only a request past its life on Drive's clock is expired`() {
        val expired = DriveCommandVectorsGenerator.generate().getValue(DriveCommandVectorsGenerator.EXPIRED)
        val cases = expired.getAsJsonArray("cases").map { it.asJsonObject }

        assertEquals(listOf(false, true), cases.map { it.get("expired").asBoolean })
    }

    private fun rendered(): Map<String, String> =
        DriveCommandVectorsGenerator.generate().mapValues { DriveCommandVectorsGenerator.render(it.value) }
}
