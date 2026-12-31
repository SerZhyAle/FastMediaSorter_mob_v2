package com.sza.fastmediasorter.domain.model.transfer

/**
 * Packet builders for the Google Drive `circle-v1` carrier (`DEVICE-EXCHANGE` 1.43 item IX, P23).
 *
 * All three kinds are payload-less `schemaVersion: 2` manifests stored under `cross_device_transfer`,
 * never carrying `circleSecret` or clear credentials. Expiry is judged on Drive's clock (item CR/HJ).
 */
object DriveCirclePackets {

    fun isValidEpoch(epoch: Long): Boolean =
        epoch in CrossDevicePacketCodec.MIN_CIRCLE_EPOCH..CrossDevicePacketCodec.MAX_CIRCLE_EPOCH

    fun fitsBoxBound(boxJson: String): Boolean =
        boxJson.toByteArray(Charsets.UTF_8).size <= CrossDevicePacketCodec.MAX_CIRCLE_BOX_BYTES

    @Suppress("LongParameterList")
    fun joinRequest(
        packetId: String,
        createdAtEpochMs: Long,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        linkId: String,
        proof: String,
    ): CrossDevicePacketManifest {
        require(linkId.isNotBlank()) { "CIRCLE_JOIN_REQUEST linkId must not be blank" }
        require(proof.isNotBlank()) { "CIRCLE_JOIN_REQUEST proof must not be blank" }
        return CrossDevicePacketManifest(
            packetId = packetId,
            createdAtEpochMs = createdAtEpochMs,
            senderDeviceName = sender.deviceName,
            targetDeviceName = target.deviceName,
            payloadKind = CrossDevicePayloadKind.CIRCLE_JOIN_REQUEST,
            fileNames = emptyList(),
            totalSizeBytes = 0L,
            schemaVersion = CrossDevicePacketManifest.SCHEMA_V2,
            senderDeviceId = sender.deviceId,
            targetDeviceId = target.deviceId,
            ttlSeconds = CrossDevicePacketExpiry.CIRCLE_JOIN_REQUEST_TTL_SECONDS,
            linkId = linkId,
            proof = proof,
        )
    }

    @Suppress("LongParameterList")
    fun joinBox(
        packetId: String,
        createdAtEpochMs: Long,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        contextRef: String,
        box: String,
    ): CrossDevicePacketManifest {
        require(contextRef.isNotBlank()) { "CIRCLE_JOIN_BOX contextRef must not be blank" }
        require(fitsBoxBound(box)) {
            "CIRCLE_JOIN_BOX box exceeds ${CrossDevicePacketCodec.MAX_CIRCLE_BOX_BYTES} bytes"
        }
        return CrossDevicePacketManifest(
            packetId = packetId,
            createdAtEpochMs = createdAtEpochMs,
            senderDeviceName = sender.deviceName,
            targetDeviceName = target.deviceName,
            payloadKind = CrossDevicePayloadKind.CIRCLE_JOIN_BOX,
            fileNames = emptyList(),
            totalSizeBytes = 0L,
            schemaVersion = CrossDevicePacketManifest.SCHEMA_V2,
            senderDeviceId = sender.deviceId,
            targetDeviceId = target.deviceId,
            ttlSeconds = CrossDevicePacketExpiry.CIRCLE_JOIN_BOX_TTL_SECONDS,
            contextRef = contextRef,
            box = box,
        )
    }

    @Suppress("LongParameterList")
    fun secretBox(
        packetId: String,
        createdAtEpochMs: Long,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        contextRef: String,
        epoch: Long,
        box: String,
    ): CrossDevicePacketManifest {
        require(contextRef.isNotBlank()) { "CIRCLE_SECRET_BOX contextRef must not be blank" }
        require(isValidEpoch(epoch)) { "CIRCLE_SECRET_BOX epoch out of range: $epoch" }
        require(fitsBoxBound(box)) {
            "CIRCLE_SECRET_BOX box exceeds ${CrossDevicePacketCodec.MAX_CIRCLE_BOX_BYTES} bytes"
        }
        return CrossDevicePacketManifest(
            packetId = packetId,
            createdAtEpochMs = createdAtEpochMs,
            senderDeviceName = sender.deviceName,
            targetDeviceName = target.deviceName,
            payloadKind = CrossDevicePayloadKind.CIRCLE_SECRET_BOX,
            fileNames = emptyList(),
            totalSizeBytes = 0L,
            schemaVersion = CrossDevicePacketManifest.SCHEMA_V2,
            senderDeviceId = sender.deviceId,
            targetDeviceId = target.deviceId,
            ttlSeconds = CrossDevicePacketExpiry.CIRCLE_SECRET_BOX_TTL_SECONDS,
            contextRef = contextRef,
            epoch = epoch,
            box = box,
        )
    }
}
