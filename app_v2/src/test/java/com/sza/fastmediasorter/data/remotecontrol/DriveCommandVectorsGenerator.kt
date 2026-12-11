package com.sza.fastmediasorter.data.remotecontrol

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eVectorsGenerator
import com.sza.fastmediasorter.data.security.e2e.FixedRandom
import com.sza.fastmediasorter.domain.exchange.RemoteCommandAnswerManager
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketCodec
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketExpiry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketManifest
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandPackets
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandParty
import java.util.concurrent.TimeUnit

/**
 * Producer of `vectors/drive-command-v1/`, owed by the first Drive command implementation (DEVICE-EXCHANGE 1.30
 * item HK): both manifest kinds, a sealed round trip judged by the target's own rules, and a request expired on
 * Drive's clock. Keys are the vector devices of `e2e-v1.json`, every random input is [FixedRandom] and the clocks
 * are fixed, so a run reproduces each file byte for byte. Needs the real org.json the packet codec is built on.
 */
object DriveCommandVectorsGenerator {

    const val REQUEST_PACKET_ID = "drive-cmd-req-0001"
    const val RESULT_PACKET_ID = "drive-cmd-res-0001"
    const val ROUND_TRIP = "round-trip.json"
    const val EXPIRED = "expired-request.json"
    private const val CONTROLLER_NAME = "Tablet"
    private const val TARGET_NAME = "Phone"
    private const val PAST_THE_LIMIT_MS = 1_000L

    /** File name to content, in the order the folder lists them. */
    fun generate(): Map<String, JsonObject> {
        val trip = roundTrip()
        return linkedMapOf(
            "command-request-manifest.json" to sample("COMMAND_REQUEST, no payload file, sealed command", trip.request),
            "command-result-manifest.json" to sample("COMMAND_RESULT, sealed to the controller alone", trip.result),
            ROUND_TRIP to trip.json,
            EXPIRED to expired(trip.requestManifest),
        )
    }

    fun render(root: JsonObject): String =
        GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root) + "\n"

    private class RoundTrip(
        val requestManifest: CrossDevicePacketManifest,
        val request: JsonObject,
        val result: JsonObject,
        val json: JsonObject,
    )

    private fun roundTrip(): RoundTrip {
        val bench = RemoteCommandBench(FixedRandom("drive-command target"))
        bench.listenAndGrant()
        val payload = bench.payload()
        val box = E2eSealedBox.seal(
            payload,
            E2eSealedBox.commandContext(REQUEST_PACKET_ID),
            bench.controller,
            listOf(E2eVectorsGenerator.recipient(RemoteCommandBench.TARGET)),
            FixedRandom("drive-command controller"),
        )
        val requestManifest = DriveCommandPackets.request(
            packetId = REQUEST_PACKET_ID,
            createdAtEpochMs = bench.clockMs,
            sender = DriveCommandParty(bench.controller.deviceId, CONTROLLER_NAME),
            target = DriveCommandParty(bench.target.deviceId, TARGET_NAME),
            command = box.toString(),
        )
        // The target reads the manifest as written and hands the rules only the box, as DriveCommandIntake does.
        val read = requireNotNull(CrossDevicePacketCodec.fromJson(CrossDevicePacketCodec.toJson(requestManifest)))
        val envelope = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_COMMAND_REQUEST) {
            addProperty(RemoteCommandAnswerManager.KEY_REQUEST_ID, read.packetId)
            read.command?.let { add(RemoteCommandAnswerManager.KEY_BOX, JsonParser.parseString(it)) }
        }
        val reply = requireNotNull(bench.answer(envelope))
        val controllerId = requireNotNull(reply.envelope.string(RemoteCommandAnswerManager.KEY_TO_DEVICE_ID))
        val resultManifest = DriveCommandPackets.result(
            packetId = RESULT_PACKET_ID,
            createdAtEpochMs = bench.clockMs,
            sender = DriveCommandParty(bench.target.deviceId, TARGET_NAME),
            controller = DriveCommandParty(controllerId, CONTROLLER_NAME),
            inReplyTo = REQUEST_PACKET_ID,
            result = requireNotNull(reply.envelope.obj(RemoteCommandAnswerManager.KEY_BOX)).toString(),
        )
        val request = manifestJson(requestManifest)
        val result = manifestJson(resultManifest)
        val json = header().apply {
            addProperty("title", "a sealed round trip: the target takes the controller from the box, not the manifest")
            addProperty("clockMs", bench.clockMs)
            addProperty("from", RemoteCommandBench.CONTROLLER)
            addProperty("to", RemoteCommandBench.TARGET)
            add("requestManifest", request)
            add("requestClear", payload)
            add("resultManifest", result)
            add("resultClear", bench.open(reply.envelope, REQUEST_PACKET_ID))
            addProperty("verbRuns", bench.safeVerb.runs)
            addProperty("requestDeletedBy", RemoteCommandBench.TARGET)
            addProperty("resultDeletedBy", RemoteCommandBench.CONTROLLER)
        }
        return RoundTrip(requestManifest, request, result, json)
    }

    private fun expired(manifest: CrossDevicePacketManifest): JsonObject {
        val created = manifest.createdAtEpochMs
        val lifeMs = TimeUnit.SECONDS.toMillis(requireNotNull(manifest.ttlSeconds))
        return header().apply {
            addProperty(
                "title",
                "item HJ: Drive createdTime against the Date of Drive's response, plus ttlSeconds; " +
                    "past it the request is refused unread and deleted",
            )
            add("manifest", manifestJson(manifest))
            add(
                "cases",
                JsonArray().apply {
                    add(expiryCase("at-the-limit", manifest, created, created + lifeMs))
                    add(expiryCase("past-the-limit", manifest, created, created + lifeMs + PAST_THE_LIMIT_MS))
                },
            )
        }
    }

    private fun expiryCase(name: String, manifest: CrossDevicePacketManifest, createdMs: Long, dateMs: Long) =
        JsonObject().apply {
            val expired = CrossDevicePacketExpiry.isExpired(
                manifest.payloadKind,
                createdMs,
                dateMs,
                manifest.ttlSeconds,
                manifest.ttlDays,
            )
            addProperty("case", name)
            addProperty("driveCreatedTimeMs", createdMs)
            addProperty("driveDateMs", dateMs)
            addProperty("expired", expired)
            addProperty("expected", if (expired) "refused unread and deleted, nothing run" else "opened and judged")
        }

    private fun sample(title: String, manifest: JsonObject) = header().apply {
        addProperty("title", title)
        add("manifest", manifest)
    }

    private fun header() = JsonObject().apply {
        addProperty("contract", "DEVICE-EXCHANGE 1.30 items HH-HK, REMOTE-CONTROL 0.11")
        addProperty("producer", "FastMediaSorter Android, ticket S5240")
        addProperty("note", "Keys are the vector devices of e2e-v1.json; manifest-last, so the manifest is the commit.")
    }

    private fun manifestJson(manifest: CrossDevicePacketManifest): JsonObject =
        JsonParser.parseString(CrossDevicePacketCodec.toJson(manifest)).asJsonObject
}
