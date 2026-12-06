package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.ticket.TicketPacketRefusal
import com.sza.fastmediasorter.domain.model.ticket.TicketPacketResult
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import kotlinx.coroutines.flow.Flow
import java.io.File

/** Result of putting one sealed ticket packet onto the account's exchange server (S4806). */
sealed interface TicketChannelPutOutcome {
    data class Stored(val storedAt: String?) : TicketChannelPutOutcome
    data object Duplicate : TicketChannelPutOutcome
    data object NoReceiver : TicketChannelPutOutcome
    data object LimitReached : TicketChannelPutOutcome
    data object Capacity : TicketChannelPutOutcome
    data object NotOffered : TicketChannelPutOutcome
    data object NotSealed : TicketChannelPutOutcome
    data object Guest : TicketChannelPutOutcome
    data class Unavailable(val reason: String) : TicketChannelPutOutcome
    data class Refused(val reason: String) : TicketChannelPutOutcome
}

/** Result of reading the computer's verdict or stage for a directly delivered packet (S4806). */
sealed interface TicketChannelResultOutcome {
    data object Stored : TicketChannelResultOutcome
    data object Received : TicketChannelResultOutcome
    data class Answered(val result: TicketPacketResult) : TicketChannelResultOutcome
    data class Refused(val refusal: TicketPacketRefusal) : TicketChannelResultOutcome
    data object NotFound : TicketChannelResultOutcome
    data object Unavailable : TicketChannelResultOutcome
}

/**
 * S4806: domain port for the sealed ticket channel on the exchange server. Allows the delivery repository
 * to send packets and read verdicts and projects without depending on wire or E2E data types.
 */
interface TicketChannelRemote {

    /**
     * Emits true only while an exchange account entry supports `tickets` + `sealed` and its directory lists
     * at least one device with the `ticket-inbox` role and a trusted `e2eKey`.
     */
    val available: Flow<Boolean>

    suspend fun put(packetFolder: File, manifestBytes: ByteArray): TicketChannelPutOutcome

    suspend fun readResult(packetId: String): TicketChannelResultOutcome

    suspend fun readProjects(): List<TicketProject>?
}
