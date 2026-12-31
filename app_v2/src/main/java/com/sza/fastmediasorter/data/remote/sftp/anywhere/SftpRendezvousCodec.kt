package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.SftpRendezvousBroadcast
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousDriveMetadata
import com.sza.fastmediasorter.domain.model.SftpRendezvousPlayPair
import com.sza.fastmediasorter.domain.model.SftpRendezvousReceiver
import com.sza.fastmediasorter.domain.model.SftpRendezvousRecord
import com.sza.fastmediasorter.domain.model.SftpRendezvousRequest
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import java.math.BigDecimal
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The Drive file form of contract DEVICE-EXCHANGE: the section 8.1 wrapper
 * `{"schemaVersion":1,"type":..,"writtenAt":..,"ttlSeconds":..,"record":{..}}` around a section 6.1, 6.2,
 * 6.3 or 8.3 record. Members are additive: a reader ignores every member it does not know and skips a
 * `type`, a resource `kind` or a request `action` it does not know. It refuses a wrapper whose
 * `schemaVersion` is above its own, because such a writer may have changed the meaning of a known member,
 * and a file above the 16 KiB of section 6. Members are written in one fixed order, which is what the
 * rung 1 vectors `device-exchange/vectors/records-v1.json` freeze byte for byte.
 */
object SftpRendezvousCodec {

    const val SCHEMA_VERSION = 1
    private const val PROTECTED_SCHEMA_VERSION = 2
    const val MAX_RECORD_BYTES = 16 * 1_024

    const val TYPE_DEVICE = "device"
    const val TYPE_RESOURCE = "resource"
    const val TYPE_BROADCAST = "broadcast"
    const val TYPE_REQUEST = "request"

    private const val FILE_PREFIX = "fmsx-"
    private const val FILE_SUFFIX = ".json"
    private const val MAX_PORT = 65_535
    private const val MAX_VOLUME_LABEL_LEN = 64
    private const val MAX_CONTROL_CHAR_CODE = 0x1F

    private const val KEY_SCHEMA = "schemaVersion"
    private const val KEY_TYPE = "type"
    private const val KEY_WRITTEN_AT = "writtenAt"
    private const val KEY_TTL = "ttlSeconds"
    private const val KEY_RECORD = "record"
    private const val KEY_DEVICE_ID = "deviceId"
    private const val KEY_DEVICE_NAME = "deviceName"
    private const val KEY_PRODUCT = "product"
    private const val KEY_PRODUCT_VERSION = "productVersion"
    private const val KEY_PLATFORM = "platform"
    private const val KEY_ROLES = "roles"
    private const val KEY_RECEIVER = "receiver"
    private const val KEY_MODES = "modes"
    private const val KEY_TRANSPORTS = "transports"
    private const val KEY_PLAYS = "plays"
    private const val KEY_MODE = "mode"
    private const val KEY_TRANSPORT = "transport"
    private const val KEY_PRESENCE = "presence"
    private const val KEY_OFFLINE_REASON = "offlineReason"
    private const val KEY_CAPABILITIES = "capabilities"
    private const val KEY_SEALED_ACCESS = "sealedAccess"
    private const val KEY_SEALED = "sealed"
    private const val KEY_GRANT_ID = "grantId"
    private const val KEY_E2E_VERSION = "v"
    private const val KEY_E2E_KEM = "kem"
    private const val KEY_UPDATED_AT = "updatedAt"
    private const val KEY_LAST_SEEN = "lastSeen"
    private const val KEY_RESOURCE_ID = "resourceId"
    private const val KEY_KIND = "kind"
    private const val KEY_NAME = "name"
    private const val KEY_PROTECTION = "protection"
    private const val KEY_SCHEME = "scheme"
    private const val KEY_RECYCLE_BIN = "recycleBin"
    private const val KEY_DRIVE = "drive"
    private const val KEY_LETTER = "letter"
    private const val KEY_VOLUME_LABEL = "volumeLabel"
    private const val KEY_DRIVE_TYPE = "driveType"
    private const val KEY_FREE_BYTES = "freeBytes"
    private const val KEY_TOTAL_BYTES = "totalBytes"
    private const val KEY_ACCESS = "access"
    private const val KEY_DESCRIPTOR = "descriptor"
    private const val KEY_ROOT = "root"
    private const val KEY_HOST_KEY_FINGERPRINT = "hostKeyFingerprint"
    private const val KEY_SHARE_ID = "shareId"
    private const val KEY_PUBLIC_PORT = "publicPort"
    private const val KEY_BROADCAST_ID = "broadcastId"
    private const val KEY_TITLE = "title"
    private const val KEY_STARTED_AT = "startedAt"
    private const val KEY_TO_DEVICE_ID = "toDeviceId"
    private const val KEY_FROM_DEVICE_ID = "fromDeviceId"
    private const val KEY_ACTION = "action"
    private const val KEY_CIRCLE = "circle"
    private const val KEY_CIRCLE_VERSION = "v"
    private const val KEY_CIRCLE_ID = "id"
    private const val KEY_CIRCLE_EPOCH = "epoch"
    private const val KEY_CIRCLE_TAG = "tag"

    private val KNOWN_PRESENCE = setOf(SftpRendezvousDevice.PRESENCE_ONLINE, SftpRendezvousDevice.PRESENCE_OFFLINE)
    private val KNOWN_OFFLINE_REASONS = setOf(SftpRendezvousDevice.OFFLINE_REASON_TIME_LIMIT)

    /** The section 8.1 file name of the record of [type] keyed by [id]: `fmsx-<type>-<id>.json`. */
    fun fileName(type: String, id: String): String = filePrefix(type) + id + FILE_SUFFIX

    /** The name prefix every file of [type] shares, which is how a listing tells the record types apart. */
    fun filePrefix(type: String): String = "$FILE_PREFIX$type-"

    fun encode(record: SftpRendezvousRecord): String {
        val type = when (record) {
            is SftpRendezvousDevice -> TYPE_DEVICE
            is SftpRendezvousResource -> TYPE_RESOURCE
            is SftpRendezvousBroadcast -> TYPE_BROADCAST
            is SftpRendezvousRequest -> TYPE_REQUEST
        }
        return JsonObject().apply {
            addProperty(
                KEY_SCHEMA,
                if (record is SftpRendezvousResource && record.pinProtected) {
                    PROTECTED_SCHEMA_VERSION
                } else {
                    SCHEMA_VERSION
                },
            )
            addProperty(KEY_TYPE, type)
            addProperty(KEY_WRITTEN_AT, Iso8601Utc.format(record.writtenAtMs))
            addProperty(KEY_TTL, record.ttlSeconds)
            add(KEY_RECORD, body(record))
        }.toString()
    }

    /**
     * The section 6 record body alone, without the Drive wrapper - what an exchange server envelope carries
     * (`publish {resource}`, `broadcast-start {broadcast}`), so both stores carry one body (ADR-1 of S4116).
     */
    fun body(record: SftpRendezvousRecord): JsonObject = when (record) {
        is SftpRendezvousDevice -> deviceBody(record)
        is SftpRendezvousResource -> resourceBody(record)
        is SftpRendezvousBroadcast -> broadcastBody(record)
        is SftpRendezvousRequest -> requestBody(record)
    }

    /**
     * A section 6 record body as an exchange server envelope carries it (`directory`, `changed`), without the
     * Drive wrapper. The server's own presence is the clock, so no `writtenAt` or `ttlSeconds` applies.
     */
    fun decodeBody(type: String, body: JsonObject): SftpRendezvousRecord? = when (type) {
        TYPE_DEVICE -> decodeDevice(body, 0L, 0L)
        TYPE_RESOURCE -> decodeResource(body, 0L, 0L)
        TYPE_BROADCAST -> decodeBroadcast(body, 0L, 0L)
        else -> null
    }

    /**
     * Why [decodeBody] reads a broadcast body as nothing, for the log; null when it reads. Kept beside
     * [decodeBroadcast] because the two must agree, which the codec test asserts.
     */
    fun broadcastRejection(body: JsonObject): String? = when {
        body.string(KEY_BROADCAST_ID).isNullOrBlank() -> "no-broadcast-id"
        body.string(KEY_DEVICE_ID).isNullOrBlank() -> "no-device-id"
        body.string(KEY_MODE).isNullOrBlank() -> "no-mode"
        body.get(KEY_DESCRIPTOR) !is JsonObject -> "descriptor-not-an-object"
        else -> null
    }

    /** The broadcast id and device id a body names as written, for a log line about a body that did not read. */
    fun broadcastIdsOf(body: JsonObject): Pair<String?, String?> =
        body.string(KEY_BROADCAST_ID) to body.string(KEY_DEVICE_ID)

    /** Null for anything this build cannot use: refused, skipped, damaged or foreign. */
    fun decode(raw: String): SftpRendezvousRecord? {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_RECORD_BYTES) return null
        // A file half-written by an interrupted upload or a foreign file is skipped, never fatal.
        val wrapper = runCatching { JsonParser.parseString(raw) }.getOrNull() as? JsonObject
        return wrapper?.let(::decodeWrapper)
    }

    private fun decodeWrapper(wrapper: JsonObject): SftpRendezvousRecord? {
        val schema = wrapper.long(KEY_SCHEMA)?.takeIf { it in SCHEMA_VERSION..PROTECTED_SCHEMA_VERSION }
        val ttl = wrapper.long(KEY_TTL)
        val writtenAt = wrapper.string(KEY_WRITTEN_AT)?.takeIf { schema != null }?.let(Iso8601Utc::parse)
        val body = (wrapper.get(KEY_RECORD) as? JsonObject)?.takeIf { ttl != null }
        val invalidProtectedWrapper = schema == PROTECTED_SCHEMA_VERSION.toLong() &&
            (wrapper.string(KEY_TYPE) != TYPE_RESOURCE || body?.has(KEY_PROTECTION) != true)
        val missingFields = writtenAt == null || ttl == null || body == null
        if (missingFields || invalidProtectedWrapper) {
            return null
        }
        return when (wrapper.string(KEY_TYPE)) {
            TYPE_DEVICE -> decodeDevice(body, writtenAt, ttl)
            TYPE_RESOURCE -> decodeResource(body, writtenAt, ttl)
            TYPE_BROADCAST -> decodeBroadcast(body, writtenAt, ttl)
            TYPE_REQUEST -> decodeRequest(body, writtenAt, ttl)
            else -> null
        }
    }

    private fun deviceBody(device: SftpRendezvousDevice) = JsonObject().apply {
        addProperty(KEY_DEVICE_ID, device.deviceId)
        addProperty(KEY_DEVICE_NAME, device.deviceName)
        addProperty(KEY_PRODUCT, device.product)
        device.productVersion?.let { addProperty(KEY_PRODUCT_VERSION, it) }
        device.platform?.let { addProperty(KEY_PLATFORM, it) }
        add(KEY_ROLES, stringArray(device.roles))
        // Both absent unless declared, so the records the rung 1 vectors freeze keep their byte form.
        if (device.capabilities.isNotEmpty()) add(KEY_CAPABILITIES, stringArray(device.capabilities))
        device.receiver?.let { add(KEY_RECEIVER, receiverBody(it)) }
        device.e2eKem?.let { kem ->
            add(
                E2eDeviceKey.KEY_E2E_KEY,
                JsonObject().apply {
                    addProperty(KEY_E2E_VERSION, E2eDeviceKey.VERSION)
                    addProperty(KEY_E2E_KEM, kem)
                },
            )
        }
        addProperty(KEY_PRESENCE, device.presence)
        // Absent unless offline, so every record without a reason keeps the byte form the rung 1 vectors freeze.
        device.offlineReason?.takeIf { !device.isOnline }?.let { addProperty(KEY_OFFLINE_REASON, it) }
        addProperty(KEY_UPDATED_AT, Iso8601Utc.format(device.updatedAtMs))
        // Serialized only when present, after updatedAt, so rung 1 records-v1 golden vectors stay byte-identical.
        device.circle?.let { circle ->
            val circleObj = circleBody(circle)
            val circleBytes = circleObj.toString().toByteArray(Charsets.UTF_8).size
            require(circleBytes <= DeviceExchangeCircleRecord.MAX_JSON_BYTES) {
                "circle member exceeds ${DeviceExchangeCircleRecord.MAX_JSON_BYTES} bytes"
            }
            add(KEY_CIRCLE, circleObj)
        }
    }

    /** Encodes a `circle-v1` membership proof member (DEVICE-EXCHANGE 1.43 section 67). */
    fun circleBody(circle: DeviceExchangeCircleRecord): JsonObject = JsonObject().apply {
        addProperty(KEY_CIRCLE_VERSION, circle.version)
        addProperty(KEY_CIRCLE_ID, circle.id)
        addProperty(KEY_CIRCLE_EPOCH, circle.epoch)
        addProperty(KEY_CIRCLE_TAG, circle.tag)
    }

    /** Decodes a `circle-v1` member if valid and within 256 UTF-8 bytes; unknown members are ignored. */
    fun decodeCircle(element: JsonElement?): DeviceExchangeCircleRecord? {
        val obj = element?.takeIf { it.isJsonObject }?.asJsonObject
            ?.takeIf { it.toString().toByteArray(Charsets.UTF_8).size <= DeviceExchangeCircleRecord.MAX_JSON_BYTES }
        val version = obj?.long(KEY_CIRCLE_VERSION)?.takeIf { it == DeviceExchangeCircleRecord.VERSION.toLong() }
        val id = obj?.string(KEY_CIRCLE_ID)?.takeIf(String::isNotBlank)
        val epoch = obj?.long(KEY_CIRCLE_EPOCH)?.takeIf {
            it in DeviceExchangeCircleRecord.MIN_EPOCH..DeviceExchangeCircleRecord.MAX_EPOCH
        }
        val tag = obj?.string(KEY_CIRCLE_TAG)?.takeIf(String::isNotBlank)
        val hasCoords = version != null && id != null
        return if (hasCoords && epoch != null && tag != null) {
            DeviceExchangeCircleRecord(version = version.toInt(), id = id, epoch = epoch, tag = tag)
        } else {
            null
        }
    }

    /** The 6.1 `receiver` object, also what `enroll` declares (7.2). */
    fun receiverBody(receiver: SftpRendezvousReceiver): JsonObject = JsonObject().apply {
        add(KEY_MODES, stringArray(receiver.modes))
        add(KEY_TRANSPORTS, stringArray(receiver.transports))
        receiver.plays?.let { plays ->
            add(
                KEY_PLAYS,
                JsonArray().apply {
                    plays.forEach { pair ->
                        add(
                            JsonObject().apply {
                                addProperty(KEY_MODE, pair.mode)
                                addProperty(KEY_TRANSPORT, pair.transport)
                            }
                        )
                    }
                }
            )
        }
    }

    private fun resourceBody(resource: SftpRendezvousResource) = JsonObject().apply {
        addProperty(KEY_RESOURCE_ID, resource.resourceId)
        addProperty(KEY_DEVICE_ID, resource.deviceId)
        addProperty(KEY_KIND, resource.kind)
        addProperty(KEY_NAME, resource.name)
        addProperty(KEY_UPDATED_AT, Iso8601Utc.format(resource.updatedAtMs))
        resource.presence?.let { addProperty(KEY_PRESENCE, it) }
        if (resource.pinProtected) {
            add(KEY_PROTECTION, JsonObject().apply { addProperty(KEY_SCHEME, resource.protectionScheme) })
        }
        // A lock this build cannot prove never re-publishes the access material it was handed.
        val open = !resource.pinProtected || resource.protectionScheme == SftpRendezvousResource.PROTECTION_PIN_V1
        resource.descriptor?.takeIf { open }?.let { descriptor ->
            add(
                KEY_ACCESS,
                JsonObject().apply {
                    addProperty(KEY_DESCRIPTOR, descriptor)
                    resource.root?.let { addProperty(KEY_ROOT, it) }
                }
            )
        }
        resource.sealedAccess?.takeIf { open }?.let { add(KEY_SEALED_ACCESS, JsonParser.parseString(it)) }
        resource.shareId?.takeIf { open }?.let { addProperty(KEY_SHARE_ID, it) }
        resource.publicPort?.takeIf { open }?.let { addProperty(KEY_PUBLIC_PORT, it) }
        // Item BA: identities, not secrets - written whatever the lock, last, so a record without them keeps the
        // byte form the rung 1 vectors freeze.
        resource.hostKeyFingerprint?.let { addProperty(KEY_HOST_KEY_FINGERPRINT, it) }
        resource.identityRoot?.let { addProperty(KEY_ROOT, it) }
        // Section 73 item JI: emitted only when true so existing rung 1 vectors stay byte-identical.
        if (resource.recycleBin) addProperty(KEY_RECYCLE_BIN, true)
        // Section 78 item JV: emitted only when non-null so existing rung 1 vectors stay byte-identical.
        resource.drive?.let { add(KEY_DRIVE, driveBody(it)) }
    }

    private fun driveBody(drive: SftpRendezvousDriveMetadata) = JsonObject().apply {
        drive.letter?.let { addProperty(KEY_LETTER, it) }
        drive.volumeLabel?.let { addProperty(KEY_VOLUME_LABEL, it) }
        addProperty(KEY_DRIVE_TYPE, drive.driveType)
        drive.freeBytes?.let { addProperty(KEY_FREE_BYTES, it) }
        drive.totalBytes?.let { addProperty(KEY_TOTAL_BYTES, it) }
    }

    private fun broadcastBody(broadcast: SftpRendezvousBroadcast) = JsonObject().apply {
        addProperty(KEY_BROADCAST_ID, broadcast.broadcastId)
        addProperty(KEY_DEVICE_ID, broadcast.deviceId)
        broadcast.title?.let { addProperty(KEY_TITLE, it) }
        addProperty(KEY_MODE, broadcast.mode)
        broadcast.startedAtMs?.let { addProperty(KEY_STARTED_AT, Iso8601Utc.format(it)) }
        addProperty(KEY_UPDATED_AT, Iso8601Utc.format(broadcast.updatedAtMs))
        add(KEY_DESCRIPTOR, JsonParser.parseString(broadcast.descriptorJson))
        broadcast.sealed?.let { add(KEY_SEALED, JsonParser.parseString(it)) }
    }

    private fun requestBody(request: SftpRendezvousRequest) = JsonObject().apply {
        addProperty(KEY_TO_DEVICE_ID, request.toDeviceId)
        addProperty(KEY_ACTION, request.action)
        request.fromDeviceId?.let { addProperty(KEY_FROM_DEVICE_ID, it) }
    }

    private fun decodeDevice(body: JsonObject, writtenAt: Long, ttl: Long): SftpRendezvousDevice? {
        val deviceId = body.string(KEY_DEVICE_ID)
        val name = body.string(KEY_DEVICE_NAME)
        val product = body.string(KEY_PRODUCT)
        if (deviceId.isNullOrBlank() || name == null || product.isNullOrBlank()) return null
        val presence = body.presence()
        // 26 item DC: an unknown value, or one beside `online`, reads as no reason at all.
        val offlineReason = body.string(KEY_OFFLINE_REASON)
            ?.takeIf { it in KNOWN_OFFLINE_REASONS && presence == SftpRendezvousDevice.PRESENCE_OFFLINE }
        return SftpRendezvousDevice(
            deviceId = deviceId,
            deviceName = name,
            product = product,
            productVersion = body.string(KEY_PRODUCT_VERSION),
            platform = body.string(KEY_PLATFORM),
            roles = body.strings(KEY_ROLES),
            presence = presence,
            updatedAtMs = body.string(KEY_UPDATED_AT)?.let(Iso8601Utc::parse) ?: writtenAt,
            writtenAtMs = writtenAt,
            ttlSeconds = ttl,
            receiver = (body.get(KEY_RECEIVER) as? JsonObject)?.let(::decodeReceiver),
            offlineReason = offlineReason,
            capabilities = body.strings(KEY_CAPABILITIES),
            e2eKem = E2eDeviceKey.kemOf(body.get(E2eDeviceKey.KEY_E2E_KEY)),
            lastSeenMs = body.string(KEY_LAST_SEEN)?.let(Iso8601Utc::parse),
            circle = decodeCircle(body.get(KEY_CIRCLE)),
        )
    }

    private fun decodeReceiver(receiver: JsonObject): SftpRendezvousReceiver {
        // A pair with a blank member names nothing a broadcaster could match, so only that pair is dropped.
        val plays = (receiver.get(KEY_PLAYS) as? JsonArray)?.mapNotNull { element ->
            val pair = element as? JsonObject
            val mode = pair?.string(KEY_MODE)?.takeIf(String::isNotBlank)
            val transport = pair?.string(KEY_TRANSPORT)?.takeIf(String::isNotBlank)
            if (mode != null && transport != null) SftpRendezvousPlayPair(mode, transport) else null
        }
        return SftpRendezvousReceiver(receiver.strings(KEY_MODES), receiver.strings(KEY_TRANSPORTS), plays)
    }

    /**
     * A record without `access.descriptor` still decodes: its producer kept the credentials off Drive
     * (section 15 item X), so the share is listed and cannot be attached from this record.
     */
    private fun decodeResource(body: JsonObject, writtenAt: Long, ttl: Long): SftpRendezvousResource? {
        val isShare = body.string(KEY_KIND) == SftpRendezvousResource.KIND_SFTP_SHARE
        val name = body.string(KEY_NAME)
        val resourceId = body.string(KEY_RESOURCE_ID)?.takeIf { it.isNotBlank() && name != null && isShare }
        val deviceId = body.string(KEY_DEVICE_ID)?.takeIf { it.isNotBlank() }
        if (resourceId == null || deviceId == null) return null
        // Presence of `protection`, malformed or future included, closes every access path - except for the one
        // scheme this client proves (17 item AG): its access is kept, and the proof alone decides the attach.
        val protected = body.has(KEY_PROTECTION)
        val scheme = (body.get(KEY_PROTECTION) as? JsonObject)?.string(KEY_SCHEME)
        val open = !protected || scheme == SftpRendezvousResource.PROTECTION_PIN_V1
        val access = (body.get(KEY_ACCESS) as? JsonObject)?.takeIf { open }
        val descriptor = access?.string(KEY_DESCRIPTOR)?.takeIf(String::isNotBlank)
        return SftpRendezvousResource(
            resourceId = resourceId,
            deviceId = deviceId,
            kind = SftpRendezvousResource.KIND_SFTP_SHARE,
            name = name.orEmpty(),
            descriptor = descriptor,
            pinProtected = protected,
            protectionScheme = scheme,
            updatedAtMs = body.string(KEY_UPDATED_AT)?.let(Iso8601Utc::parse) ?: writtenAt,
            writtenAtMs = writtenAt,
            ttlSeconds = ttl,
            shareId = body.string(KEY_SHARE_ID)?.takeIf { open && it.isNotBlank() },
            publicPort = body.long(KEY_PUBLIC_PORT)?.takeIf { open && it in 1..MAX_PORT }?.toInt(),
            root = access?.string(KEY_ROOT)?.takeIf { descriptor != null && it.isNotBlank() },
            presence = body.get(KEY_PRESENCE)?.let { body.presence() },
            hostKeyFingerprint = body.string(KEY_HOST_KEY_FINGERPRINT)?.takeIf(String::isNotBlank),
            identityRoot = body.string(KEY_ROOT)?.takeIf(String::isNotBlank),
            // A granted record carries its box as `sealed` (27 item DJ), a published one as `sealedAccess` (item DI).
            sealedAccess = ((body.get(KEY_SEALED_ACCESS) ?: body.get(KEY_SEALED)) as? JsonObject)
                ?.takeIf { open }?.toString(),
            grantId = body.string(KEY_GRANT_ID)?.takeIf(String::isNotBlank),
            recycleBin = body.boolean(KEY_RECYCLE_BIN),
            drive = (body.get(KEY_DRIVE) as? JsonObject)?.let(::decodeDriveMetadata),
        )
    }

    private fun decodeDriveMetadata(obj: JsonObject): SftpRendezvousDriveMetadata {
        val letter = obj.string(KEY_LETTER)
            ?.trim()
            ?.removeSuffix(":\\")
            ?.removeSuffix(":/")
            ?.removeSuffix(":")
            ?.uppercase(Locale.ROOT)
            ?.takeIf { it.length == 1 && it[0] in 'A'..'Z' }
        val volumeLabel = obj.string(KEY_VOLUME_LABEL)
            ?.filter { it.code > MAX_CONTROL_CHAR_CODE }
            ?.trim()
            ?.take(MAX_VOLUME_LABEL_LEN)
            ?.takeIf(String::isNotEmpty)
        val driveType = obj.string(KEY_DRIVE_TYPE)
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it in SftpRendezvousDriveMetadata.KNOWN_DRIVE_TYPES }
            ?: SftpRendezvousDriveMetadata.DRIVE_TYPE_OTHER
        val totalBytes = obj.wholeLong(KEY_TOTAL_BYTES)?.takeIf { it > 0L }
        val rawFreeBytes = obj.wholeLong(KEY_FREE_BYTES)?.takeIf { it >= 0L }
        val freeBytes = if (rawFreeBytes != null && totalBytes != null && rawFreeBytes > totalBytes) {
            totalBytes
        } else {
            rawFreeBytes
        }
        return SftpRendezvousDriveMetadata(
            letter = letter,
            volumeLabel = volumeLabel,
            driveType = driveType,
            freeBytes = freeBytes,
            totalBytes = totalBytes,
        )
    }

    private fun decodeBroadcast(body: JsonObject, writtenAt: Long, ttl: Long): SftpRendezvousBroadcast? {
        val broadcastId = body.string(KEY_BROADCAST_ID)?.takeIf(String::isNotBlank)
        val deviceId = body.string(KEY_DEVICE_ID)?.takeIf(String::isNotBlank)
        val mode = body.string(KEY_MODE)?.takeIf(String::isNotBlank)
        val descriptor = (body.get(KEY_DESCRIPTOR) as? JsonObject)?.takeIf { mode != null }
        if (broadcastId == null || deviceId == null || descriptor == null) return null
        return SftpRendezvousBroadcast(
            broadcastId = broadcastId,
            deviceId = deviceId,
            title = body.string(KEY_TITLE),
            mode = checkNotNull(mode),
            startedAtMs = body.string(KEY_STARTED_AT)?.let(Iso8601Utc::parse),
            updatedAtMs = body.string(KEY_UPDATED_AT)?.let(Iso8601Utc::parse) ?: writtenAt,
            descriptorJson = descriptor.toString(),
            writtenAtMs = writtenAt,
            ttlSeconds = ttl,
            sealed = (body.get(KEY_SEALED) as? JsonObject)?.toString(),
            grantId = body.string(KEY_GRANT_ID)?.takeIf(String::isNotBlank),
        )
    }

    private fun decodeRequest(body: JsonObject, writtenAt: Long, ttl: Long): SftpRendezvousRequest? {
        val to = body.string(KEY_TO_DEVICE_ID)
        val action = body.string(KEY_ACTION)
        if (to.isNullOrBlank() || action != SftpRendezvousRequest.ACTION_ANNOUNCE) return null
        return SftpRendezvousRequest(to, action, body.string(KEY_FROM_DEVICE_ID), writtenAt, ttl)
    }

    // An unknown presence value proves nothing about now, so it reads as offline.
    private fun JsonObject.presence(): String =
        string(KEY_PRESENCE)?.takeIf { it in KNOWN_PRESENCE } ?: SftpRendezvousDevice.PRESENCE_OFFLINE

    private fun stringArray(values: List<String>) = JsonArray().apply { values.forEach(::add) }

    private fun JsonObject.strings(key: String): List<String> =
        (get(key) as? JsonArray)?.mapNotNull { it.stringOrNull() }.orEmpty()

    private fun JsonObject.string(key: String): String? = get(key)?.stringOrNull()

    private fun JsonElement.stringOrNull(): String? =
        takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.long(key: String): Long? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong

    private fun JsonObject.wholeLong(key: String): Long? {
        val primitive = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asJsonPrimitive
            ?: return null
        return try {
            val number = BigDecimal(primitive.asString).stripTrailingZeros()
            if (number.scale() <= 0) number.longValueExact() else null
        } catch (_: NumberFormatException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun JsonObject.boolean(key: String): Boolean =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true

    /** UTC ISO 8601 with `Z` (section 6); written with milliseconds, read with or without them. */
    private object Iso8601Utc {
        private const val WITH_MILLIS = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"
        private const val WITHOUT_MILLIS = "yyyy-MM-dd'T'HH:mm:ss'Z'"

        fun format(epochMs: Long): String = formatter(WITH_MILLIS).format(Date(epochMs))

        fun parse(value: String): Long? = listOf(WITH_MILLIS, WITHOUT_MILLIS).firstNotNullOfOrNull { pattern ->
            try {
                formatter(pattern).parse(value)?.time
            } catch (_: ParseException) {
                null
            }
        }

        // SimpleDateFormat is not thread-safe, so every call gets its own instance.
        private fun formatter(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
    }
}
