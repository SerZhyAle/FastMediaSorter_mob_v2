package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import java.io.IOException

/** The server answered `refused`; [reason] is a 7.10 reason or `unknown`. */
class DeviceExchangeRefusedException(val reason: String) : IOException("exchange server refused: $reason")

/** The entry holds no device token: it was never enrolled, or its token was revoked and forgotten. */
class DeviceExchangeNotEnrolledException : IOException("no device token for this exchange account entry")

/** An `admin-reply {ok:false}`: [code] is one of `administration-reply-codes`, never a `refused.reason`. */
class DeviceExchangeAdminReplyException(val code: String) : IOException("exchange admin reply: $code")

/** The administration session ended under the client: its token lapsed or the stream closed. */
class DeviceExchangeAdminSessionLapsedException : IOException("exchange admin session lapsed")

private const val KEY_ACCOUNT = "account"
private const val KEY_PUBLIC_ENDPOINT = "publicEndpoint"
private const val KEY_KEEPALIVE_SECONDS = "keepaliveSeconds"
private const val KEY_FEATURES = "features"
private const val KEY_SERVER_VERSION = "serverVersion"
private const val KEY_ACCOUNT_KIND = "accountKind"
private const val KEY_TICKET_BYTES = "ticketBytes"
private const val KEY_FILE_BYTES = "fileBytes"
private const val KEY_FILES_PER_ACCOUNT = "filesPerAccount"
private const val KEY_FILE_BYTES_PER_ACCOUNT = "fileBytesPerAccount"
private const val KEY_CIRCLE_BOXES_PER_ACCOUNT = "circleBoxesPerAccount"
private const val KEY_CIRCLE_BYTES_PER_ACCOUNT = "circleBytesPerAccount"

/** The members of `welcome` (7.2), which `enrolled` carries as well. */
internal fun DeviceExchangeEnvelope.toWelcome(): DeviceExchangeWelcome = DeviceExchangeWelcome(
    account = string(KEY_ACCOUNT),
    publicEndpoint = string(KEY_PUBLIC_ENDPOINT),
    keepaliveSeconds = int(KEY_KEEPALIVE_SECONDS),
    features = members.get(KEY_FEATURES)?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { element -> element.takeIf { it.isJsonPrimitive }?.asString }
        .orEmpty(),
    serverVersion = string(KEY_SERVER_VERSION),
    // 19 item AO: a server that sends no kind is a 0.20 server, and every account on it is `member`.
    accountKind = string(KEY_ACCOUNT_KIND) ?: DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    ticketBytes = long(KEY_TICKET_BYTES),
    fileBytes = long(KEY_FILE_BYTES),
    filesPerAccount = int(KEY_FILES_PER_ACCOUNT),
    fileBytesPerAccount = long(KEY_FILE_BYTES_PER_ACCOUNT),
    circleBoxesPerAccount = int(KEY_CIRCLE_BOXES_PER_ACCOUNT),
    circleBytesPerAccount = long(KEY_CIRCLE_BYTES_PER_ACCOUNT),
)
