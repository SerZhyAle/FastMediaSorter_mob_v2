package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eOpenFailure
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.domain.exchange.StandardSettingsSerializer
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice

/** How a sealed standard ended on read (DEVICE-EXCHANGE 1.28 item HB). */
sealed interface SealedSettingsOpening {
    /** [clearJson] is the item EQ object `{"version":1,"groups":{..}}`, ready to apply. */
    data class Opened(val clearJson: String) : SealedSettingsOpening

    /** No box entry names this device: it was added after the save (`settings-not-addressed`). */
    data object NotAddressed : SealedSettingsOpening

    /** The sender's key differs from the kept one (`key-changed`). */
    data object KeyChanged : SealedSettingsOpening

    data object SealedFailed : SealedSettingsOpening

    /** An inner `version` above 1 (`format-unsupported`). */
    data object FormatUnsupported : SealedSettingsOpening
}

/** The sealed standard of 1.28 items GZ and HB for the `fms_a` application id, free of any stream. */
object ExchangeSealedSettings {

    /**
     * The box's recipients: this device first so it can re-read what it saved, then the trusted `fms-android` devices
     * of the entry seen most recently, 40 boxes at most. Devices of another product are never recipients.
     */
    fun recipients(sealing: ExchangeSealing, devices: List<SftpRendezvousDevice>): List<E2eRecipient> {
        val self = sealing.self ?: return emptyList()
        val others = devices.asSequence()
            .filter { it.deviceId != self.deviceId && it.product == SftpRendezvousDevice.PRODUCT_FMS_ANDROID }
            .filter { sealing.states[it.deviceId] == ExchangeSealState.TRUSTED }
            .sortedByDescending { it.updatedAtMs }
            // A device without a readable key cannot open a box, so it must not take one of the places.
            .mapNotNull { device ->
                device.e2eKem?.let(E2eDeviceKey::decodeKem)?.let { E2eRecipient(device.deviceId, it) }
            }
            .take(E2eSealedBox.MAX_RECIPIENTS - 1)
        return listOf(E2eRecipient(self.deviceId, self.key.pair.publicKey)) + others
    }

    /** The outer `settingsPayload` for [clearJson]; null when this device holds no key or the bound is exceeded. */
    fun seal(clearJson: String, sealing: ExchangeSealing, devices: List<SftpRendezvousDevice>): String? {
        val self = sealing.self ?: return null
        val clear = runCatching { com.google.gson.JsonParser.parseString(clearJson).asJsonObject }.getOrNull()
        val box = clear?.let {
            E2eSealedBox.seal(it, context(), self, recipients(sealing, devices))
        }
        val payload = box?.let(ExchangeSettingsEnvelopes::buildSealedPayload)
        return payload?.takeIf {
            it.toByteArray(Charsets.UTF_8).size <= ExchangeSettingsEnvelopes.MAX_SEALED_PAYLOAD_BYTES
        }
    }

    /** Opens [settingsPayload] with the context computed here, never one read from the box (item GZ). */
    fun open(settingsPayload: String, sealing: ExchangeSealing): SealedSettingsOpening {
        val self = sealing.self
        val box = ExchangeSettingsEnvelopes.parseSealedBox(settingsPayload)
        if (self == null || box == null ||
            settingsPayload.toByteArray(Charsets.UTF_8).size > ExchangeSettingsEnvelopes.MAX_SEALED_PAYLOAD_BYTES
        ) {
            return SealedSettingsOpening.SealedFailed
        }
        val trusts = { from: String, fromKey: ByteArray ->
            if (from == self.deviceId) {
                E2eBytes.constantTimeEquals(fromKey, self.key.pair.publicKey)
            } else {
                sealing.trusts(from, fromKey)
            }
        }
        return when (val result = E2eSealedBox.open(box, context(), self, trusts)) {
            is E2eOpenResult.Opened -> classify(result.payload)
            is E2eOpenResult.Failed -> failure(result.reason, box, sealing)
        }
    }

    private fun classify(clear: JsonObject): SealedSettingsOpening {
        val json = clear.toString()
        return when (StandardSettingsSerializer.inspect(json)) {
            StandardSettingsSerializer.Inspection.OK -> SealedSettingsOpening.Opened(json)
            StandardSettingsSerializer.Inspection.UNSUPPORTED -> SealedSettingsOpening.FormatUnsupported
            StandardSettingsSerializer.Inspection.MALFORMED -> SealedSettingsOpening.SealedFailed
        }
    }

    private fun failure(reason: E2eOpenFailure, box: JsonObject, sealing: ExchangeSealing): SealedSettingsOpening =
        when (reason) {
            E2eOpenFailure.NO_ENTRY -> SealedSettingsOpening.NotAddressed
            E2eOpenFailure.UNTRUSTED_SENDER -> {
                val sender = E2eSealedBox.senderOf(box)
                if (sender != null && sealing.knowsOtherKey(sender.first, sender.second)) {
                    SealedSettingsOpening.KeyChanged
                } else {
                    SealedSettingsOpening.SealedFailed
                }
            }
            else -> SealedSettingsOpening.SealedFailed
        }

    private fun context(): String = E2eSealedBox.settingsContext(ExchangeSettingsEnvelopes.APP_ID_FMS_A)
}
