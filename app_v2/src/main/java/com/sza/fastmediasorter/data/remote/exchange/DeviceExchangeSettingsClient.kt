package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.domain.exchange.StandardSettingsSerializer
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeSettingsGetResult
import com.sza.fastmediasorter.domain.model.ExchangeSettingsSaveResult
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/** Builds the sealing of one entry from the devices its own `directory` lists (DEVICE-EXCHANGE 1.28 item GZ). */
fun interface ExchangeSettingsSealingSource {
    suspend fun sealingFor(devices: List<SftpRendezvousDevice>): ExchangeSealing
}

/**
 * Client for standard settings exchange with Media Exchange Server: `formatVersion` 1 in clear, and `formatVersion` 2
 * sealed to the account's own devices when the caller passes a [ExchangeSettingsSealingSource].
 */
@Singleton
class DeviceExchangeSettingsClient @Inject constructor(
    private val accountClient: DeviceExchangeAccountClient
) {

    /** A null [sealing] keeps the clear `formatVersion` 1; a present one sends `formatVersion` 2 or nothing. */
    suspend fun saveStandard(
        entry: DeviceExchangeAccountEntry,
        payloadJson: String,
        sealing: ExchangeSettingsSealingSource? = null,
        timestamp: String = currentIsoTimestamp()
    ): ExchangeSettingsSaveResult = if (StandardSettingsSerializer.fitsClearBound(payloadJson)) {
        attemptSave(entry, payloadJson, sealing, timestamp)
    } else {
        ExchangeSettingsSaveResult.Refused(ExchangeSettingsEnvelopes.REASON_INVALID_PAYLOAD, null)
    }

    private suspend fun attemptSave(
        entry: DeviceExchangeAccountEntry,
        payloadJson: String,
        sealing: ExchangeSettingsSealingSource?,
        timestamp: String
    ): ExchangeSettingsSaveResult {
        var session: DeviceExchangeSession? = null
        return try {
            session = accountClient.openAuthenticated(entry)
            val wire = if (sealing == null) {
                WirePayload(ExchangeSettingsEnvelopes.CURRENT_FORMAT_VERSION, payloadJson)
            } else {
                when (val sealed = sealedPayload(session, payloadJson, sealing)) {
                    is Sealed.Ready -> sealed.wire
                    is Sealed.Unavailable -> return ExchangeSettingsSaveResult.NotSent(sealed.message)
                }
            }
            val envelope = ExchangeSettingsEnvelopes.buildSaveStandardEnvelope(
                appId = ExchangeSettingsEnvelopes.APP_ID_FMS_A,
                formatVersion = wire.formatVersion,
                payloadJson = wire.settingsPayload,
                timestamp = timestamp
            )
            session.send(envelope)
            val answer = session.receive() ?: throw IOException("Server closed connection without answer")
            saveResultOf(answer, sealed = sealing != null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Timber.w(e, "Exchange saveStandard IO error")
            ExchangeSettingsSaveResult.Error(e)
        } catch (e: IllegalStateException) {
            Timber.w(e, "Exchange saveStandard state error")
            ExchangeSettingsSaveResult.Error(e)
        } finally {
            session?.close()
        }
    }

    suspend fun getStandard(
        entry: DeviceExchangeAccountEntry,
        sealing: ExchangeSettingsSealingSource,
        appId: String = ExchangeSettingsEnvelopes.APP_ID_FMS_A
    ): ExchangeSettingsGetResult {
        var session: DeviceExchangeSession? = null
        return try {
            session = accountClient.openAuthenticated(entry)
            val envelope = ExchangeSettingsEnvelopes.buildGetStandardEnvelope(appId)
            session.send(envelope)
            val answer = session.receive() ?: throw IOException("Server closed connection without answer")
            when (answer.type) {
                ExchangeSettingsEnvelopes.TYPE_SETTINGS_STANDARD_PAYLOAD -> readPayload(session, answer, sealing)
                DeviceExchangeEnvelope.TYPE_REFUSED -> {
                    val reason = answer.string(DeviceExchangeEnvelope.KEY_REASON) ?: "unknown"
                    val message = answer.string(ExchangeSettingsEnvelopes.KEY_MESSAGE)
                    ExchangeSettingsGetResult.Refused(reason, message)
                }
                else -> {
                    ExchangeSettingsGetResult.Refused(
                        "unexpected-response",
                        "Unexpected envelope type: ${answer.type}"
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Timber.w(e, "Exchange getStandard IO error")
            ExchangeSettingsGetResult.Error(e)
        } catch (e: IllegalStateException) {
            Timber.w(e, "Exchange getStandard state error")
            ExchangeSettingsGetResult.Error(e)
        } finally {
            session?.close()
        }
    }

    private class WirePayload(val formatVersion: Int, val settingsPayload: String)

    private sealed interface Sealed {
        class Ready(val wire: WirePayload) : Sealed
        class Unavailable(val message: ExchangeMessage) : Sealed
    }

    // Item GY: a sealed save is made only against a server that lists the feature; nothing falls back to clear.
    private suspend fun sealedPayload(
        session: DeviceExchangeSession,
        payloadJson: String,
        source: ExchangeSettingsSealingSource
    ): Sealed {
        val features = session.welcome.features
        val offered = DeviceExchangeAccountEntry.FEATURE_SETTINGS_SEALED in features &&
            DeviceExchangeAccountEntry.FEATURE_SEALED in features
        if (!offered) return Sealed.Unavailable(ExchangeMessage.SERVER_NO_E2E)
        val devices = listDevices(session)
        val sealing = source.sealingFor(devices)
        val settingsPayload = ExchangeSealedSettings.seal(payloadJson, sealing, devices)
        return when {
            sealing.self == null -> Sealed.Unavailable(ExchangeMessage.E2E_MISSING)
            settingsPayload == null -> Sealed.Unavailable(ExchangeMessage.SETTINGS_INVALID_PAYLOAD)
            else -> Sealed.Ready(WirePayload(ExchangeSettingsEnvelopes.FORMAT_VERSION_SEALED, settingsPayload))
        }
    }

    private fun listDevices(session: DeviceExchangeSession): List<SftpRendezvousDevice> {
        session.send(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST))
        val answer = DeviceExchangeNotesClient.awaitAnswer(session, DIRECTORY_ANSWERS)
            ?.takeIf { it.type == DeviceExchangeEnvelope.TYPE_DIRECTORY }
            ?: throw DeviceExchangeWireException("list was not answered with a directory")
        return DeviceExchangeDirectory.from(answer).devices
    }

    private fun saveResultOf(answer: DeviceExchangeEnvelope, sealed: Boolean): ExchangeSettingsSaveResult =
        when (answer.type) {
            ExchangeSettingsEnvelopes.TYPE_SETTINGS_SAVED -> {
                val saved = ExchangeSettingsEnvelopes.parseSettingsSaved(answer)
                ExchangeSettingsSaveResult.Success(saved?.version, saved?.updatedAt, sealed)
            }
            DeviceExchangeEnvelope.TYPE_REFUSED -> {
                val reason = answer.string(DeviceExchangeEnvelope.KEY_REASON) ?: "unknown"
                val message = answer.string(ExchangeSettingsEnvelopes.KEY_MESSAGE)
                ExchangeSettingsSaveResult.Refused(reason, message)
            }
            else -> ExchangeSettingsSaveResult.Refused(
                "unexpected-response",
                "Unexpected envelope type: ${answer.type}"
            )
        }

    private suspend fun readPayload(
        session: DeviceExchangeSession,
        answer: DeviceExchangeEnvelope,
        source: ExchangeSettingsSealingSource
    ): ExchangeSettingsGetResult {
        val payload = ExchangeSettingsEnvelopes.parseStandardPayload(answer)
        val settingsPayload = payload?.settingsPayload
        if (payload == null || settingsPayload == null) {
            return ExchangeSettingsGetResult.Refused("invalid-payload", "Missing settingsPayload in response")
        }
        val formatVersion = payload.formatVersion ?: ExchangeSettingsEnvelopes.CURRENT_FORMAT_VERSION
        return when (formatVersion) {
            ExchangeSettingsEnvelopes.CURRENT_FORMAT_VERSION ->
                clearResult(formatVersion, settingsPayload, payload.updatedAt, sealed = false)
            ExchangeSettingsEnvelopes.FORMAT_VERSION_SEALED -> {
                val sealing = source.sealingFor(listDevices(session))
                when (val opened = ExchangeSealedSettings.open(settingsPayload, sealing)) {
                    is SealedSettingsOpening.Opened ->
                        ExchangeSettingsGetResult.Success(formatVersion, opened.clearJson, payload.updatedAt, true)
                    SealedSettingsOpening.NotAddressed ->
                        ExchangeSettingsGetResult.Unreadable(ExchangeMessage.SETTINGS_NOT_ADDRESSED)
                    SealedSettingsOpening.KeyChanged ->
                        ExchangeSettingsGetResult.Unreadable(ExchangeMessage.KEY_CHANGED)
                    SealedSettingsOpening.SealedFailed ->
                        ExchangeSettingsGetResult.Unreadable(ExchangeMessage.SEALED_FAILED)
                    SealedSettingsOpening.FormatUnsupported ->
                        ExchangeSettingsGetResult.Unreadable(ExchangeMessage.FORMAT_UNSUPPORTED)
                }
            }
            else -> ExchangeSettingsGetResult.Unreadable(ExchangeMessage.FORMAT_UNSUPPORTED)
        }
    }

    private fun clearResult(
        formatVersion: Int,
        settingsPayload: String,
        updatedAt: String?,
        sealed: Boolean
    ): ExchangeSettingsGetResult = when (StandardSettingsSerializer.inspect(settingsPayload)) {
        StandardSettingsSerializer.Inspection.OK ->
            ExchangeSettingsGetResult.Success(formatVersion, settingsPayload, updatedAt, sealed)
        StandardSettingsSerializer.Inspection.UNSUPPORTED ->
            ExchangeSettingsGetResult.Unreadable(ExchangeMessage.FORMAT_UNSUPPORTED)
        StandardSettingsSerializer.Inspection.MALFORMED ->
            ExchangeSettingsGetResult.Refused(ExchangeSettingsEnvelopes.REASON_INVALID_PAYLOAD, null)
    }

    private fun currentIsoTimestamp(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return format.format(Date())
    }

    private companion object {
        val DIRECTORY_ANSWERS = setOf(DeviceExchangeEnvelope.TYPE_DIRECTORY, DeviceExchangeEnvelope.TYPE_REFUSED)
    }
}
