package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.io.IOException

/**
 * One envelope of the exchange-server wire of contract DEVICE-EXCHANGE section 7 (`schemaVersion` 2).
 * [members] holds every member except `schemaVersion` and `type`, in the order they are written; which
 * members are meaningful depends on [type]. Records of section 6 travel inside it as JSON objects built by
 * the shared record codec, so the server wire and the Drive files carry the same bodies.
 */
data class DeviceExchangeEnvelope(
    val type: String,
    val members: JsonObject = JsonObject(),
) {

    /** An unknown type is not an error (section 7.1): the caller ignores it. */
    val isKnown: Boolean get() = type in KNOWN_TYPES

    fun string(key: String): String? = primitive(key)?.takeIf(JsonPrimitive::isString)?.asString

    fun int(key: String): Int? = primitive(key)?.takeIf(JsonPrimitive::isNumber)?.asString?.toIntOrNull()

    fun long(key: String): Long? = primitive(key)?.takeIf(JsonPrimitive::isNumber)?.asString?.toLongOrNull()

    fun boolean(key: String): Boolean? = primitive(key)?.takeIf(JsonPrimitive::isBoolean)?.asBoolean

    fun obj(key: String): JsonObject? = members.get(key)?.takeIf(JsonElement::isJsonObject)?.asJsonObject

    private fun primitive(key: String): JsonPrimitive? =
        members.get(key)?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive

    fun encode(): String {
        val json = JsonObject()
        json.addProperty(KEY_SCHEMA_VERSION, SCHEMA_VERSION)
        json.addProperty(KEY_TYPE, type)
        members.entrySet().forEach { (key, value) ->
            if (key != KEY_SCHEMA_VERSION && key != KEY_TYPE) json.add(key, value)
        }
        return json.toString()
    }

    // Passwords, pairing codes, tokens, share ids and broadcast ids must never reach a log (section 7.9).
    override fun toString(): String = "DeviceExchangeEnvelope(type=$type)"

    companion object {
        const val SCHEMA_VERSION = 2

        /** The only older version a peer may speak; it is answered, any other is closed silently (7.1). */
        const val SCHEMA_VERSION_LEGACY = 1

        const val TYPE_ENROLL = "enroll"
        const val TYPE_ENROLLED = "enrolled"
        const val TYPE_HELLO = "hello"
        const val TYPE_WELCOME = "welcome"
        const val TYPE_REFUSED = "refused"
        const val TYPE_KEEPALIVE = "keepalive"
        const val TYPE_BYE = "bye"
        const val TYPE_SESSION_REPLACED = "session-replaced"
        const val TYPE_LIST = "list"
        const val TYPE_DIRECTORY = "directory"
        const val TYPE_SUBSCRIBE = "subscribe"
        const val TYPE_CHANGED = "changed"
        const val TYPE_PUBLISH = "publish"
        const val TYPE_PUBLISHED = "published"
        const val TYPE_UNPUBLISH = "unpublish"
        const val TYPE_BROADCAST_START = "broadcast-start"
        const val TYPE_BROADCAST_STARTED = "broadcast-started"
        const val TYPE_BROADCAST_UPDATE = "broadcast-update"
        const val TYPE_BROADCAST_END = "broadcast-end"
        const val TYPE_BROADCAST_KEYFRAME_HINT = "broadcast-keyframe-hint"
        const val TYPE_PAIRING_REQUEST = "pairing-request"
        const val TYPE_PAIRING_CODE = "pairing-code"
        const val TYPE_REVOKE = "revoke"
        const val TYPE_CONNECT = "connect"
        const val TYPE_CONNECTED = "connected"
        const val TYPE_OPEN = "open"
        const val TYPE_ATTACH = "attach"
        const val TYPE_UPLOAD = "upload"
        const val TYPE_UPLOAD_ACCEPTED = "upload-accepted"
        const val TYPE_CAST = "cast"
        const val TYPE_CAST_OFFER = "cast-offer"
        const val TYPE_CAST_ANSWER = "cast-answer"
        const val TYPE_CAST_RESULT = "cast-result"
        const val TYPE_CAST_STOP = "cast-stop"
        const val TYPE_REGISTER = "register"
        const val TYPE_PASSWORD_CHANGE = "password-change"
        const val TYPE_PASSWORD_CHANGED = "password-changed"
        const val TYPE_ACCOUNT_DELETE = "account-delete"
        const val TYPE_ACCOUNT_DELETED = "account-deleted"
        const val TYPE_GRANT = "grant"
        const val TYPE_GRANTED = "granted"
        const val TYPE_UNGRANT = "ungrant"

        // 22 items BW and BY: `put`, `get` and their answers ride data streams; `info` rides the control stream.
        const val TYPE_CLIPBOARD_PUT = "clipboard-put"
        const val TYPE_CLIPBOARD_READY = "clipboard-ready"
        const val TYPE_CLIPBOARD_STORED = "clipboard-stored"
        const val TYPE_CLIPBOARD_INFO = "clipboard-info"
        const val TYPE_CLIPBOARD_STATE = "clipboard-state"
        const val TYPE_CLIPBOARD_GET = "clipboard-get"
        const val TYPE_CLIPBOARD_VALUE = "clipboard-value"
        const val TYPE_CLIPBOARD_EMPTY = "clipboard-empty"

        // REMOTE-ADMIN native-administration-stream: an operator stream that belongs to no account or device.
        const val TYPE_ADMIN_AUTH = "admin-auth"
        const val TYPE_ADMIN_AUTH_OK = "admin-auth-ok"
        const val TYPE_ADMIN_REQUEST = "admin-request"
        const val TYPE_ADMIN_REPLY = "admin-reply"

        /** DEVICE-EXCHANGE 1.18 item GC: a sealed command for this device, and the sealed answer to it. */
        const val TYPE_COMMAND_REQUEST = "command-request"
        const val TYPE_COMMAND_RESULT = "command-result"

        /** DEVICE-EXCHANGE 1.15 item FQ: a sealed remote-schedule request and its answer. */
        const val TYPE_SCHEDULE_REQUEST = "schedule-request"
        const val TYPE_SCHEDULE_RESULT = "schedule-result"

        // DEVICE-EXCHANGE 1.20 items GI-GO & 1.21 items GQ-GS: sealed ticket channel between phone and ticket-inbox.
        const val TYPE_TICKET_PUT = "ticket-put"
        const val TYPE_TICKET_READY = "ticket-ready"
        const val TYPE_TICKET_STORED = "ticket-stored"
        const val TYPE_TICKET_ARRIVED = "ticket-arrived"
        const val TYPE_TICKET_LIST = "ticket-list"
        const val TYPE_TICKET_QUEUE = "ticket-queue"
        const val TYPE_TICKET_GET = "ticket-get"
        const val TYPE_TICKET_DATA = "ticket-data"
        const val TYPE_TICKET_ACK = "ticket-ack"
        const val TYPE_TICKET_RESULT = "ticket-result"
        const val TYPE_TICKET_STATE = "ticket-state"
        const val TYPE_TICKET_STATES = "ticket-states"
        const val TYPE_TICKET_PROJECTS_PUT = "ticket-projects-put"
        const val TYPE_TICKET_PROJECTS_GET = "ticket-projects-get"
        const val TYPE_TICKET_PROJECTS = "ticket-projects"
        const val TYPE_TICKET_OK = "ticket-ok"

        // DEVICE-EXCHANGE 1.36 items HT-HZ: targeted sealed file delivery channel.
        const val TYPE_FILE_PUT = "file-put"
        const val TYPE_FILE_READY = "file-ready"
        const val TYPE_FILE_STORED = "file-stored"
        const val TYPE_FILE_ARRIVED = "file-arrived"
        const val TYPE_FILE_STATUS = "file-status"
        const val TYPE_FILE_LIST = "file-list"
        const val TYPE_FILE_QUEUE = "file-queue"
        const val TYPE_FILE_OUTGOING = "file-outgoing"
        const val TYPE_FILE_OUTGOING_LIST = "file-outgoing-list"
        const val TYPE_FILE_GET = "file-get"
        const val TYPE_FILE_DATA = "file-data"
        const val TYPE_FILE_ACK = "file-ack"
        const val TYPE_FILE_CANCEL = "file-cancel"
        const val TYPE_FILE_STATE = "file-state"
        const val TYPE_FILE_STATES = "file-states"
        const val TYPE_FILE_OK = "file-ok"

        // DEVICE-EXCHANGE 1.43 section 67 (`circle-v1`): personal access circle frames.
        const val TYPE_CIRCLE_RECORD_PUT = "circle-record-put"
        const val TYPE_CIRCLE_OK = "circle-ok"
        const val TYPE_CIRCLE_JOIN_REQUEST = "circle-join-request"
        const val TYPE_CIRCLE_SAS_START = "circle-sas-start"
        const val TYPE_CIRCLE_SAS_ACCEPT = "circle-sas-accept"
        const val TYPE_CIRCLE_SAS_REVEAL = "circle-sas-reveal"
        const val TYPE_CIRCLE_SAS_ABORT = "circle-sas-abort"
        const val TYPE_CIRCLE_BOX_PUT = "circle-box-put"
        const val TYPE_CIRCLE_BOX_ARRIVED = "circle-box-arrived"
        const val TYPE_CIRCLE_BOX_LIST = "circle-box-list"
        const val TYPE_CIRCLE_BOX_QUEUE = "circle-box-queue"
        const val TYPE_CIRCLE_BOX_ACK = "circle-box-ack"

        const val KEY_GRANT_ID = "grantId"
        const val KEY_GUEST = "guest"
        const val KEY_KIND = "kind"
        const val KEY_PACKET_ID = "packetId"
        const val KEY_PACKET_IDS = "packetIds"
        const val KEY_TRANSFER_ID = "transferId"
        const val KEY_TARGET_DEVICE_ID = "targetDeviceId"
        const val KEY_SOURCE_DEVICE_ID = "sourceDeviceId"
        const val KEY_TO_DEVICE_ID = "toDeviceId"
        const val KEY_FROM_DEVICE_ID = "fromDeviceId"
        const val KEY_TO_DEVICE_IDS = "toDeviceIds"
        const val KEY_AT = "at"
        const val KEY_BOX = "box"
        const val KEY_STAGE = "stage"
        const val KEY_COUNT = "count"
        const val KEY_RECORDS = "records"
        const val KEY_MORE = "more"
        const val KEY_SINCE = "since"
        const val KEY_SIZE = "size"
        const val KEY_OFFSET = "offset"
        const val KEY_STORED_AT = "storedAt"
        const val KEY_KEYFRAME_HINT = "keyframeHint"

        // DEVICE-EXCHANGE 1.43 circle-v1 and keepDevices keys.
        const val KEY_CIRCLE = "circle"
        const val KEY_KEEP_DEVICES = "keepDevices"
        const val KEY_LINK_ID = "linkId"
        const val KEY_PROOF = "proof"
        const val KEY_SESSION_ID = "sessionId"
        const val KEY_COMMIT = "commit"
        const val KEY_NONCE = "nonce"
        const val KEY_BOX_ID = "boxId"
        const val KEY_CONTEXT_REF = "contextRef"
        const val KEY_EPOCH = "epoch"

        const val REASON_BAD_CREDENTIALS = "bad-credentials"
        const val REASON_DEVICE_REVOKED = "device-revoked"
        const val REASON_VERSION_UNSUPPORTED = "version-unsupported"
        const val REASON_TLS_REQUIRED = "tls-required"
        const val REASON_ID_COLLISION = "id-collision"
        const val REASON_CAPACITY = "capacity"
        const val REASON_PORT_UNAVAILABLE = "port-unavailable"
        const val REASON_UNAVAILABLE = "unavailable"

        /** 1.10 item DY: a tunnel `connect {broadcastId}` for a broadcast the server remembers as ended. */
        const val REASON_ENDED = "ended"
        const val REASON_RATE_LIMITED = "rate-limited"
        const val REASON_DECLINED = "declined"
        const val REASON_TIMEOUT = "timeout"
        const val REASON_UNSUPPORTED = "unsupported"
        const val REASON_SIGNED_OUT = "signed-out"
        const val REASON_NOT_PERMITTED = "not-permitted"
        const val REASON_LIMIT_REACHED = "limit-reached"
        const val REASON_ADMIN_DISABLED = "admin-disabled"
        const val REASON_NO_RECEIVER = "no-receiver"
        const val REASON_DUPLICATE = "duplicate"
        const val REASON_NOT_FOUND = "not-found"
        const val REASON_INVALID_PAYLOAD = "invalid-payload"
        const val REASON_PIN_REQUIRED = "pin-required"

        const val KEY_REASON = "reason"

        private const val KEY_SCHEMA_VERSION = "schemaVersion"
        private const val KEY_TYPE = "type"

        val KNOWN_TYPES: Set<String> = setOf(
            TYPE_ENROLL, TYPE_ENROLLED, TYPE_HELLO, TYPE_WELCOME, TYPE_REFUSED, TYPE_KEEPALIVE, TYPE_BYE,
            TYPE_LIST, TYPE_DIRECTORY, TYPE_SUBSCRIBE, TYPE_CHANGED, TYPE_PUBLISH, TYPE_PUBLISHED,
            TYPE_UNPUBLISH, TYPE_BROADCAST_START, TYPE_BROADCAST_STARTED, TYPE_BROADCAST_UPDATE,
            TYPE_BROADCAST_END, TYPE_BROADCAST_KEYFRAME_HINT, TYPE_PAIRING_REQUEST, TYPE_PAIRING_CODE,
            TYPE_REVOKE, TYPE_CONNECT,
            TYPE_CONNECTED, TYPE_OPEN, TYPE_ATTACH, TYPE_UPLOAD, TYPE_UPLOAD_ACCEPTED, TYPE_CAST,
            TYPE_CAST_OFFER, TYPE_CAST_ANSWER, TYPE_CAST_RESULT, TYPE_CAST_STOP, TYPE_REGISTER,
            TYPE_PASSWORD_CHANGE, TYPE_PASSWORD_CHANGED, TYPE_ACCOUNT_DELETE, TYPE_ACCOUNT_DELETED,
            TYPE_CLIPBOARD_PUT, TYPE_CLIPBOARD_READY, TYPE_CLIPBOARD_STORED, TYPE_CLIPBOARD_INFO,
            TYPE_CLIPBOARD_STATE, TYPE_CLIPBOARD_GET, TYPE_CLIPBOARD_VALUE, TYPE_CLIPBOARD_EMPTY,
            TYPE_ADMIN_AUTH, TYPE_ADMIN_AUTH_OK, TYPE_ADMIN_REQUEST, TYPE_ADMIN_REPLY,
            TYPE_COMMAND_REQUEST, TYPE_COMMAND_RESULT,
            TYPE_SCHEDULE_REQUEST, TYPE_SCHEDULE_RESULT,
            TYPE_TICKET_PUT, TYPE_TICKET_READY, TYPE_TICKET_STORED, TYPE_TICKET_ARRIVED,
            TYPE_TICKET_LIST, TYPE_TICKET_QUEUE, TYPE_TICKET_GET, TYPE_TICKET_DATA,
            TYPE_TICKET_ACK, TYPE_TICKET_RESULT, TYPE_TICKET_STATE, TYPE_TICKET_STATES,
            TYPE_TICKET_PROJECTS_PUT, TYPE_TICKET_PROJECTS_GET, TYPE_TICKET_PROJECTS, TYPE_TICKET_OK,
            TYPE_FILE_PUT, TYPE_FILE_READY, TYPE_FILE_STORED, TYPE_FILE_ARRIVED, TYPE_FILE_STATUS,
            TYPE_FILE_LIST, TYPE_FILE_QUEUE, TYPE_FILE_OUTGOING, TYPE_FILE_OUTGOING_LIST,
            TYPE_FILE_GET, TYPE_FILE_DATA, TYPE_FILE_ACK, TYPE_FILE_CANCEL,
            TYPE_FILE_STATE, TYPE_FILE_STATES, TYPE_FILE_OK,
            TYPE_CIRCLE_RECORD_PUT, TYPE_CIRCLE_OK, TYPE_CIRCLE_JOIN_REQUEST,
            TYPE_CIRCLE_SAS_START, TYPE_CIRCLE_SAS_ACCEPT, TYPE_CIRCLE_SAS_REVEAL, TYPE_CIRCLE_SAS_ABORT,
            TYPE_CIRCLE_BOX_PUT, TYPE_CIRCLE_BOX_ARRIVED, TYPE_CIRCLE_BOX_LIST,
            TYPE_CIRCLE_BOX_QUEUE, TYPE_CIRCLE_BOX_ACK,
        )

        /** An envelope of [type] whose members [build] writes, in the order it writes them. */
        fun of(type: String, build: JsonObject.() -> Unit = {}): DeviceExchangeEnvelope =
            DeviceExchangeEnvelope(type, JsonObject().apply(build))

        /** `refused` with [reason]; the version refusal carries this side's `schemaVersion` (amendment P). */
        fun refused(reason: String): DeviceExchangeEnvelope = of(TYPE_REFUSED) { addProperty(KEY_REASON, reason) }

        /**
         * Parses one frame body. Throws [DeviceExchangeLegacyPeerException] for a `schemaVersion` 1 peer,
         * which the caller answers with `refused {reason:"version-unsupported"}` before closing, and
         * [DeviceExchangeWireException] for everything else that ends the stream: not one JSON object, any
         * other `schemaVersion`, no `type`. Unknown members are kept and ignored.
         */
        fun decode(body: String): DeviceExchangeEnvelope {
            val json = runCatching { JsonParser.parseString(body) }.getOrNull()
                ?.takeIf(JsonElement::isJsonObject)?.asJsonObject
            val schema = json?.get(KEY_SCHEMA_VERSION)?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive
                ?.takeIf(JsonPrimitive::isNumber)?.asString?.toIntOrNull()
            val type = json?.get(KEY_TYPE)?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive
                ?.takeIf(JsonPrimitive::isString)?.asString?.takeIf(String::isNotEmpty)
            val violation = when {
                json == null -> DeviceExchangeWireException("envelope is not one JSON object")
                schema == SCHEMA_VERSION_LEGACY -> DeviceExchangeLegacyPeerException()
                schema != SCHEMA_VERSION -> DeviceExchangeWireException("unsupported schemaVersion")
                type == null -> DeviceExchangeWireException("envelope has no type")
                else -> null
            }
            if (violation != null || json == null || type == null) {
                throw violation ?: DeviceExchangeWireException("invalid envelope")
            }
            val members = json.deepCopy().apply {
                remove(KEY_SCHEMA_VERSION)
                remove(KEY_TYPE)
            }
            return DeviceExchangeEnvelope(type, members)
        }
    }
}

/** A wire violation that ends the stream (contract DEVICE-EXCHANGE section 7.1). */
open class DeviceExchangeWireException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The peer speaks the superseded `schemaVersion` 1 wire; section 7.1 answers it before closing. */
class DeviceExchangeLegacyPeerException : DeviceExchangeWireException("peer speaks schemaVersion 1")
