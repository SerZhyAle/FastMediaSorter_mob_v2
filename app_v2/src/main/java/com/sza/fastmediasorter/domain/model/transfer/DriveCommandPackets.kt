package com.sza.fastmediasorter.domain.model.transfer

/**
 * S5240: the packet shapes of the Drive command carrier (contract DEVICE-EXCHANGE 1.30 items HH to HJ).
 * Neither kind carries a payload file - the manifest is the commit marker, written last by the
 * repository - and the sealed box travels as the one manifest member that decides everything: the
 * target takes the controller from the box it opens, never from the manifest.
 */

/** One end of a command packet as the manifest addresses it; the name is display only (1.30 item HH). */
data class DriveCommandParty(val deviceId: String, val deviceName: String)

object DriveCommandPackets {

    /**
     * A sealed `COMMAND_REQUEST` addressed to the one target device. The `requestId` of the box context
     * is the packet id itself, in the share id form at most 64 characters, chosen by the controller.
     */
    fun request(
        packetId: String,
        createdAtEpochMs: Long,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        command: String
    ): CrossDevicePacketManifest = CrossDevicePacketManifest(
        packetId = packetId,
        createdAtEpochMs = createdAtEpochMs,
        senderDeviceName = sender.deviceName,
        targetDeviceName = target.deviceName,
        payloadKind = CrossDevicePayloadKind.COMMAND_REQUEST,
        fileNames = emptyList(),
        totalSizeBytes = 0L,
        schemaVersion = CrossDevicePacketManifest.SCHEMA_V2,
        senderDeviceId = sender.deviceId,
        targetDeviceId = target.deviceId,
        ttlSeconds = CrossDevicePacketExpiry.COMMAND_REQUEST_TTL_SECONDS,
        command = command
    )

    /** A sealed `COMMAND_RESULT` addressed to the controller alone; [inReplyTo] is the request's id (item HH). */
    fun result(
        packetId: String,
        createdAtEpochMs: Long,
        sender: DriveCommandParty,
        controller: DriveCommandParty,
        inReplyTo: String,
        result: String
    ): CrossDevicePacketManifest = CrossDevicePacketManifest(
        packetId = packetId,
        createdAtEpochMs = createdAtEpochMs,
        senderDeviceName = sender.deviceName,
        targetDeviceName = controller.deviceName,
        payloadKind = CrossDevicePayloadKind.COMMAND_RESULT,
        fileNames = emptyList(),
        totalSizeBytes = 0L,
        schemaVersion = CrossDevicePacketManifest.SCHEMA_V2,
        senderDeviceId = sender.deviceId,
        targetDeviceId = controller.deviceId,
        inReplyTo = inReplyTo,
        ttlSeconds = CrossDevicePacketExpiry.COMMAND_RESULT_TTL_SECONDS,
        result = result
    )
}
