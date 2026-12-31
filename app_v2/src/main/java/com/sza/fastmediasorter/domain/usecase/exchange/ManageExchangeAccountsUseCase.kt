package com.sza.fastmediasorter.domain.usecase.exchange

import android.content.Context
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.broadcast.BroadcastMode
import com.sza.fastmediasorter.broadcast.BroadcastSourceController
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeNotEnrolledException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.ExchangeLocalFailureClassifier
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpRendezvousCodec
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeAddressChange
import com.sza.fastmediasorter.domain.model.DeviceExchangeCredential
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollment
import com.sza.fastmediasorter.domain.model.DeviceExchangeInvitation
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.DeviceExchangeRemoval
import com.sza.fastmediasorter.domain.model.ExchangeCastRules
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringCodec
import com.sza.fastmediasorter.domain.model.ExchangeDeviceNamePolicy
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.SftpExchangeConfig
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

/**
 * The account half of the "My devices" screen (S4116 phase 04): sign in to a server, list and revoke the
 * account's devices, issue a pairing code, move, share and remove an entry. Publishing through an entry is
 * [com.sza.fastmediasorter.domain.usecase.sftpserver.ManageExchangeProducerUseCase], the watch hand-over is
 * [com.sza.fastmediasorter.domain.usecase.wear.ConnectWatchToExchangeEntryUseCase].
 */
class ManageExchangeAccountsUseCase @Inject constructor(
    private val accounts: DeviceExchangeAccountRepository,
    private val capabilityAvailability: CapabilityAvailability,
    private val mediaCapabilities: MediaCapabilities,
    private val broadcastSource: BroadcastSourceController,
    private val e2e: ExchangeE2eRepository,
    @ApplicationContext private val context: Context,
) {

    val entries: Flow<List<DeviceExchangeAccountEntry>> get() = accounts.entries

    /** `host:port`, or a bare host on the contract's default port; null for anything else. */
    fun parseAddress(text: String): ExchangeEndpoint? {
        val trimmed = text.trim()
        return ExchangeEndpoint.parse(trimmed) ?: ExchangeEndpoint.parse("$trimmed:${SftpExchangeConfig.DEFAULT_PORT}")
    }

    fun isValidLogin(login: String): Boolean = DeviceExchangeAccountEntry.isValidLogin(login)

    /** Computed default `<host> (FMS)` name for pre-filling sign-in forms (DEVICE-EXCHANGE 1.44 DN-1/DN-4). */
    fun defaultDeviceName(): String = ExchangeDeviceNamePolicy.defaultPhoneDeviceName(context)

    /**
     * Enrolls with a password or a pairing code; [acceptedPin] is the leaf the user accepted after a
     * [DeviceExchangeEnrollResult.CertificateUntrusted] answer, null on the first attempt (amendment D).
     */
    @Suppress("LongParameterList")
    suspend fun signIn(
        endpoint: ExchangeEndpoint,
        login: String,
        secret: String,
        pairingCode: Boolean,
        acceptedPin: String?,
        pinFromString: Boolean = false,
        deviceName: String? = null,
        fixedDeviceId: String? = null,
        forceFreshIdentity: Boolean = false,
    ): DeviceExchangeEnrollResult {
        val credential = if (pairingCode) {
            DeviceExchangeCredential.PairingCode(secret)
        } else {
            DeviceExchangeCredential.Password(secret)
        }
        return accounts.enroll(
            endpoint = endpoint,
            login = login,
            pin = acceptedPin,
            credential = credential,
            enrollment = enrollment(deviceName),
            pinFromString = pinFromString,
            fixedDeviceId = fixedDeviceId,
            forceFreshIdentity = forceFreshIdentity,
        )
    }

    /** Mints a fresh `(deviceId, e2eKey)` for an explicit circle re-join (`DEVICE-EXCHANGE` 1.63 item `KC`). */
    suspend fun rotateIdentityForRejoin(entry: DeviceExchangeAccountEntry): DeviceExchangeAccountEntry? =
        accounts.rotateIdentityForRejoin(entry, enrollment())

    /**
     * Creates the account [login] with [password] and an invitation (19 item AQ): the one-time [invitation] of an
     * invitation string, else the shared [invitationPassword] the user typed. [acceptedPin] as for [signIn].
     */
    suspend fun register(
        endpoint: ExchangeEndpoint,
        login: String,
        password: String,
        invitation: DeviceExchangeInvitation,
        acceptedPin: String?,
        pinFromString: Boolean = false,
        deviceName: String? = null,
    ): DeviceExchangeEnrollResult {
        val secret = DeviceExchangeCredential.Password(password)
        return accounts.register(
            endpoint,
            login,
            acceptedPin,
            secret,
            invitation,
            enrollment(deviceName),
            pinFromString,
        )
    }

    suspend fun changePassword(
        entry: DeviceExchangeAccountEntry,
        oldPassword: String,
        newPassword: String,
    ): ExchangeServerCall<Unit> = call {
        accounts.changePassword(
            entry,
            DeviceExchangeCredential.Password(oldPassword),
            DeviceExchangeCredential.Password(newPassword),
        )
    }

    suspend fun deleteAccount(entry: DeviceExchangeAccountEntry, password: String): ExchangeServerCall<Unit> =
        call { accounts.deleteAccount(entry, DeviceExchangeCredential.Password(password)) }

    /** The held address, pin and login that fill the sign-in form for "Sign in again"; never passed on. */
    fun signInAgainString(entry: DeviceExchangeAccountEntry): String? =
        accounts.signInAgainString(entry)?.let(ExchangeConnectionStringCodec::encode)

    suspend fun directory(entry: DeviceExchangeAccountEntry): ExchangeServerCall<DeviceExchangeDirectory> =
        call { accounts.directory(entry) }

    /** How each of [devices] stands for sealed content (27 item DR), learning first-seen keys on the way. */
    suspend fun sealStates(
        entry: DeviceExchangeAccountEntry,
        devices: List<SftpRendezvousDevice>,
    ): Map<String, ExchangeSealState> = e2e.sealing(entry, devices).states

    suspend fun revokeDevice(entry: DeviceExchangeAccountEntry, deviceId: String): ExchangeServerCall<Unit> =
        call { accounts.revokeDevice(entry, deviceId) }

    suspend fun issuePairingCode(entry: DeviceExchangeAccountEntry): ExchangeServerCall<DeviceExchangePairingCode> =
        call { accounts.issuePairingCode(entry) }

    suspend fun changeAddress(
        entry: DeviceExchangeAccountEntry,
        endpoint: ExchangeEndpoint,
    ): DeviceExchangeAddressChange = accounts.changeAddress(entry, endpoint)

    /** The address the server announced when it differs from the held one; offered, never applied (item AA). */
    fun announcedEndpoint(entry: DeviceExchangeAccountEntry): ExchangeEndpoint? = accounts.announcedEndpoint(entry)

    suspend fun remove(entry: DeviceExchangeAccountEntry): DeviceExchangeRemoval = accounts.remove(entry)

    suspend fun setAutoAttach(entry: DeviceExchangeAccountEntry, enabled: Boolean) =
        accounts.setAutoAttach(entry, enabled)

    suspend fun setSyncNotes(entry: DeviceExchangeAccountEntry, enabled: Boolean) =
        accounts.setSyncNotes(entry, enabled)

    /** The `FMSEXCH1` text the entry passes on (item AE), never carrying the login; null when it cannot. */
    fun connectionString(entry: DeviceExchangeAccountEntry): String? =
        accounts.connectionString(entry)?.let(ExchangeConnectionStringCodec::encode)

    // A build with the streams player receives broadcasts and casts (7.8), so it declares what it plays.
    private fun enrollment(explicitDeviceName: String? = null): DeviceExchangeEnrollment {
        val receiver = capabilityAvailability.isStreamsAvailable()
        val sanitizedCustom = ExchangeDeviceNamePolicy.sanitizeUserInput(explicitDeviceName)
        return DeviceExchangeEnrollment(
            deviceName = sanitizedCustom ?: defaultDeviceName(),
            productVersion = BuildConfig.VERSION_NAME,
            roles = DeviceExchangeEnrollment.declaredRoles(
                producer = capabilityAvailability.isSftpServerAvailable(mediaCapabilities),
                broadcaster = broadcastSource.isAvailable,
                receiver = receiver,
                // 22 item BV: every build that enrolls carries the clipboard actions.
                clipboard = true,
                // Item AC: declared ahead of use, so turning the notes option on later needs no second enrollment;
                // a device with it off is addressed by boxes it never reads, which loses nothing.
                notes = mediaCapabilities.supportsDocuments,
                // 1.36 item HT: phone builds accept targeted sealed file deliveries into incoming/.
                fileInbox = true,
                // STREAM-MARKS-SYNC rule 30; declared ahead of use like the notes.
                streamMarks = receiver,
            ),
            receiver = if (receiver) {
                SftpRendezvousCodec.receiverBody(ExchangeCastRules.phoneReceiver(BroadcastMode.entries.map { it.name }))
            } else {
                null
            },
            explicitDeviceName = sanitizedCustom != null,
        )
    }

    private suspend fun <T> call(block: suspend () -> T): ExchangeServerCall<T> = try {
        ExchangeServerCall.Done(block())
    } catch (e: DeviceExchangeRefusedException) {
        Timber.w("Exchange server refused the request (%s)", e.reason)
        ExchangeServerCall.Refused(e.reason)
    } catch (e: DeviceExchangeNotEnrolledException) {
        Timber.i(e, "Exchange entry holds no device token")
        ExchangeServerCall.Refused(REASON_NOT_ENROLLED)
    } catch (e: IOException) {
        Timber.i(e, "Exchange server not reached")
        ExchangeServerCall.Unreachable(ExchangeLocalFailureClassifier.of(e))
    }

    companion object {
        /** Not a 7.10 reason: the entry's token is gone and only signing in again helps. */
        const val REASON_NOT_ENROLLED = "not-enrolled"
    }
}
