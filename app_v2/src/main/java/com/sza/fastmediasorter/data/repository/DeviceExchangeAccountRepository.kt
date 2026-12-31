package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTokenStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeWireException
import com.sza.fastmediasorter.data.remote.exchange.ExchangeLiveControlAccess
import com.sza.fastmediasorter.data.remote.exchange.ExchangeLiveControlRouter
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePinStore
import com.sza.fastmediasorter.data.remote.exchange.LiveControlLookup
import com.sza.fastmediasorter.data.remote.exchange.LiveControlStream
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeAddressChange
import com.sza.fastmediasorter.domain.model.DeviceExchangeCredential
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollment
import com.sza.fastmediasorter.domain.model.DeviceExchangeInvitation
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.DeviceExchangeRemoval
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import com.sza.fastmediasorter.domain.model.ExchangeBinding
import com.sza.fastmediasorter.domain.model.ExchangeConnectionString
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.SftpShareId
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The lifecycle of the exchange account entries a device holds: enrollment by identity, the in-place address
 * edit, removal, and the connection string an entry passes on. Contract DEVICE-EXCHANGE items AA, AB and AD
 * are the rules; a screen calls these operations and never re-derives them.
 */
@Singleton
@Suppress("LongParameterList") // Hilt injects each exchange collaborator; liveControl is the tenth.
class DeviceExchangeAccountRepository internal constructor(
    private val client: DeviceExchangeAccountClient,
    private val store: DeviceExchangeAccountStore,
    private val tokens: DeviceExchangeTokenStore,
    private val pins: ExchangeResourcePinStore,
    private val resourceDao: ResourceDao,
    private val e2eKeys: DeviceExchangeE2eKeyStore,
    private val remoteControl: RemoteControlRepository,
    private val deviceQuestions: DeviceQuestionRepository,
    private val ioDispatcher: CoroutineDispatcher,
    private val liveControl: ExchangeLiveControlAccess = ExchangeLiveControlAccess.NONE,
    private val forgetCircle: suspend (String) -> Unit = {},
) {

    @Inject
    @Suppress("LongParameterList") // Mirrors the internal constructor with lazy Hilt bindings.
    constructor(
        client: DeviceExchangeAccountClient,
        store: DeviceExchangeAccountStore,
        tokens: DeviceExchangeTokenStore,
        pins: ExchangeResourcePinStore,
        resourceDao: ResourceDao,
        e2eKeys: DeviceExchangeE2eKeyStore,
        remoteControl: RemoteControlRepository,
        deviceQuestions: DeviceQuestionRepository,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        liveControl: dagger.Lazy<ExchangeLiveControlRouter>,
        circleStore: dagger.Lazy<DeviceExchangeCircleStore>,
    ) : this(
        client = client,
        store = store,
        tokens = tokens,
        pins = pins,
        resourceDao = resourceDao,
        e2eKeys = e2eKeys,
        remoteControl = remoteControl,
        deviceQuestions = deviceQuestions,
        ioDispatcher = ioDispatcher,
        liveControl = ExchangeLiveControlAccess { identity -> liveControl.get().lookup(identity) },
        forgetCircle = { deviceId -> circleStore.get().forget(deviceId) },
    )

    private val directoryLocks = ConcurrentHashMap<String, Mutex>()

    internal var nowMs: () -> Long = System::currentTimeMillis

    val entries: Flow<List<DeviceExchangeAccountEntry>> = store.entries

    /** The entry the device publishes and broadcasts through (item AC); null only while no entry may produce (DS). */
    val outgoing: Flow<DeviceExchangeAccountEntry?> =
        store.entries.map { held -> held.firstOrNull { it.outgoing && it.isLive } }

    suspend fun outgoingEntry(): DeviceExchangeAccountEntry? = store.outgoing()

    /**
     * The outgoing entry while it may produce (19 item AO), null for a guest one: publish, broadcast and cast follow
     * this, while receiving keeps following [outgoing], which a guest may do.
     */
    val producer: Flow<DeviceExchangeAccountEntry?> = outgoing.map { entry -> entry?.takeIf { it.mayProduce } }

    suspend fun producerEntry(): DeviceExchangeAccountEntry? = outgoingEntry()?.takeIf { it.mayProduce }

    /** Makes [entry] the one outgoing entry; leaving the previous one as a producer is the caller's first step. */
    suspend fun setOutgoing(entry: DeviceExchangeAccountEntry) = store.setOutgoing(entry.identity)

    /** The one entry the notes sync uses (DEVICE-EXCHANGE 1.13 item FK); null while the option is off everywhere. */
    fun notesEntry(): Flow<DeviceExchangeAccountEntry?> =
        store.entries.map { held -> held.firstOrNull { it.syncNotes && it.isLive } }

    /**
     * The entry used for direct sealed tickets (DEVICE-EXCHANGE 1.20 item GI); prefers the outgoing entry when
     * it qualifies, otherwise the first qualifying entry, or null when none qualifies.
     */
    fun ticketEntry(): Flow<DeviceExchangeAccountEntry?> = store.entries.map { held ->
        held.firstOrNull { it.outgoing && it.takesPartInTickets }
            ?: held.firstOrNull { it.takesPartInTickets }
    }

    /**
     * Resolves a specific held entry by [identity] so an already-staged direct ticket keeps using the account
     * it was created with even after another account becomes outgoing.
     */
    suspend fun entryByIdentity(identity: String): DeviceExchangeAccountEntry? = store.entry(identity)

    /** On moves the option to [entry] from every other one; off clears it there and deletes nothing (item FK). */
    suspend fun setSyncNotes(entry: DeviceExchangeAccountEntry, enabled: Boolean) =
        store.setSyncNotes(entry.identity, enabled)

    /**
     * Enrolls [login] at [endpoint]. The same identity again re-enrolls the held entry with its `deviceId`, which
     * rotates its token (7.2); a new identity gets a fresh `deviceId`, regenerated once on `id-collision` (AD 3).
     * The entry is recorded only once a token was stored. [pin] is the leaf the user accepted, null to keep the
     * held one or to trust the platform.
     */
    @Suppress("LongParameterList")
    suspend fun enroll(
        endpoint: ExchangeEndpoint,
        login: String,
        pin: String?,
        credential: DeviceExchangeCredential,
        enrollment: DeviceExchangeEnrollment,
        pinFromString: Boolean = false,
        fixedDeviceId: String? = null,
        forceFreshIdentity: Boolean = false,
    ): DeviceExchangeEnrollResult = admit(
        endpoint = endpoint,
        login = login,
        pin = pin,
        pinFromString = pinFromString,
        enrollment = enrollment,
        fixedDeviceId = fixedDeviceId,
        forceFreshIdentity = forceFreshIdentity,
    ) { candidate, effective ->
        client.enroll(candidate, credential, effective)
    }

    /**
     * Registers a new account [login] at [endpoint] with an invitation and enrolls this device as its first one
     * (19 item AQ). The entry is recorded exactly as by [enroll], only once a token was stored.
     */
    suspend fun register(
        endpoint: ExchangeEndpoint,
        login: String,
        pin: String?,
        password: DeviceExchangeCredential.Password,
        invitation: DeviceExchangeInvitation,
        enrollment: DeviceExchangeEnrollment,
        pinFromString: Boolean = false,
    ): DeviceExchangeEnrollResult = admit(endpoint, login, pin, pinFromString, enrollment) { candidate, effective ->
        client.register(candidate, password, invitation, effective)
    }

    @Suppress("LongParameterList")
    private suspend fun admit(
        endpoint: ExchangeEndpoint,
        login: String,
        pin: String?,
        pinFromString: Boolean,
        enrollment: DeviceExchangeEnrollment,
        fixedDeviceId: String? = null,
        forceFreshIdentity: Boolean = false,
        exchange: suspend (DeviceExchangeAccountEntry, DeviceExchangeEnrollment) -> DeviceExchangeEnrollResult,
    ): DeviceExchangeEnrollResult {
        require(DeviceExchangeAccountEntry.isValidLogin(login)) { "login breaks the contract rule" }
        val explicitDeviceId = fixedDeviceId?.trim()?.takeIf(String::isNotEmpty)
        val fresh = DeviceExchangeAccountEntry(
            endpoint.host,
            endpoint.port,
            login,
            explicitDeviceId ?: SftpShareId.generate(),
            pin,
        )
        val held = store.entry(fresh.identity)
        val replaceHeldIdentity = held != null && (held.revoked || forceFreshIdentity)
        val isNewOrReplacing = held == null || replaceHeldIdentity
        if (isFixedIdCollision(explicitDeviceId, held, replaceHeldIdentity)) {
            // DEVICE-EXCHANGE 1.60 item KB: never reuse a pre-generated key or switch deviceId on collision.
            e2eKeys.forget(requireNotNull(explicitDeviceId))
            return DeviceExchangeEnrollResult.Refused(DeviceExchangeEnvelope.REASON_ID_COLLISION)
        }
        val effectivePin = resolveEffectivePin(held, pin, pinFromString)
        val effectiveDeviceName = resolveEnrollDeviceName(held, enrollment)
        val effectiveEnrollment = enrollment.copy(deviceName = effectiveDeviceName)
        val candidate = buildCandidateEntry(held, fresh, endpoint, login, effectivePin, replaceHeldIdentity)
        val (enrolled, rawResult) = executeEnrollWithRetry(
            candidate = candidate,
            effectiveEnrollment = effectiveEnrollment,
            retryAllowed = isNewOrReplacing && explicitDeviceId == null,
            exchange = exchange,
        )
        if (isNewOrReplacing && rawResult !is DeviceExchangeEnrollResult.Enrolled) {
            // A key lives as long as its deviceId (item DF); an id that never became an entry takes its key along.
            e2eKeys.forget(enrolled.deviceId)
        }
        val stringAnchor = pinFromString && held?.pinnedCertificate == null && pin != null
        val result = remapStringAnchorMismatch(rawResult, stringAnchor)
        if (result is DeviceExchangeEnrollResult.Enrolled) {
            recordEnrolled(
                endpoint = endpoint,
                held = held,
                enrolled = enrolled,
                enrollment = enrollment,
                effectiveDeviceName = effectiveDeviceName,
                result = result,
                replaceHeldIdentity = replaceHeldIdentity,
            )
        }
        Timber.d("Exchange enrollment finished: %s", result.javaClass.simpleName)
        return result
    }

    private suspend fun executeEnrollWithRetry(
        candidate: DeviceExchangeAccountEntry,
        effectiveEnrollment: DeviceExchangeEnrollment,
        retryAllowed: Boolean,
        exchange: suspend (DeviceExchangeAccountEntry, DeviceExchangeEnrollment) -> DeviceExchangeEnrollResult,
    ): Pair<DeviceExchangeAccountEntry, DeviceExchangeEnrollResult> {
        val first = withContext(ioDispatcher) { exchange(candidate, effectiveEnrollment) }
        return if (retryAllowed && first.isIdCollision()) {
            Timber.d("Exchange enrollment: id-collision, retrying with a new deviceId")
            e2eKeys.forget(candidate.deviceId)
            val retried = candidate.copy(deviceId = SftpShareId.generate())
            retried to withContext(ioDispatcher) { exchange(retried, effectiveEnrollment) }
        } else {
            candidate to first
        }
    }

    // DEVICE-EXCHANGE 1.44 section 68 item JA (DN-5): automatic or non-explicit re-enrollment keeps stored name.
    private fun resolveEnrollDeviceName(
        held: DeviceExchangeAccountEntry?,
        enrollment: DeviceExchangeEnrollment,
    ): String {
        val heldName = held?.deviceName?.takeIf(String::isNotBlank)
        return if (!enrollment.explicitDeviceName && heldName != null) heldName else enrollment.deviceName
    }

    @Suppress("LongParameterList")
    private fun buildCandidateEntry(
        held: DeviceExchangeAccountEntry?,
        fresh: DeviceExchangeAccountEntry,
        endpoint: ExchangeEndpoint,
        login: String,
        effectivePin: String?,
        replaceHeldIdentity: Boolean,
    ): DeviceExchangeAccountEntry {
        val keptPinKey = held?.pinnedKey.takeIf { effectivePin == held?.pinnedCertificate }
        return if (held != null && !replaceHeldIdentity) {
            held.copy(
                host = endpoint.host,
                port = endpoint.port,
                login = login,
                pinnedCertificate = effectivePin,
                pinnedKey = keptPinKey,
            )
        } else {
            fresh.copy(
                pinnedCertificate = effectivePin,
                pinnedKey = keptPinKey,
            )
        }
    }

    @Suppress("LongParameterList")
    private suspend fun recordEnrolled(
        endpoint: ExchangeEndpoint,
        held: DeviceExchangeAccountEntry?,
        enrolled: DeviceExchangeAccountEntry,
        enrollment: DeviceExchangeEnrollment,
        effectiveDeviceName: String,
        result: DeviceExchangeEnrollResult.Enrolled,
        replaceHeldIdentity: Boolean = false,
    ) {
        val pinCapable = DeviceExchangeEnrollment.CAPABILITY_PIN_V1 in enrollment.capabilities
        val keepFlags = held != null && replaceHeldIdentity && !held.revoked
        val finalEntry = enrolled.copy(
            publicEndpoint = result.welcome.publicEndpoint,
            pinCapable = pinCapable,
            features = result.welcome.features,
            accountKind = result.welcome.accountKind,
            serverVersion = result.welcome.serverVersion,
            deviceName = effectiveDeviceName,
            lastAnsweredAtMs = nowMs(),
            revoked = false,
            outgoing = if (keepFlags) requireNotNull(held).outgoing else enrolled.outgoing,
            autoAttach = if (keepFlags) requireNotNull(held).autoAttach else enrolled.autoAttach,
            syncNotes = if (keepFlags) requireNotNull(held).syncNotes else enrolled.syncNotes,
        ).withAcceptedCertificate(result)
        val revokedOnSameServer = store.snapshot().filter {
            it.identity != finalEntry.identity && it.sameServer(endpoint.host, endpoint.port) && it.revoked
        }
        if (held == null && revokedOnSameServer.isNotEmpty()) {
            store.replace(revokedOnSameServer.first().identity, finalEntry)
            revokedOnSameServer.drop(1).forEach { store.remove(it.identity) }
        } else {
            store.put(finalEntry)
            revokedOnSameServer.forEach { store.remove(it.identity) }
        }
        if (held != null && replaceHeldIdentity && held.deviceId != finalEntry.deviceId) {
            // Never forget tokens by identity here: enroll already wrote the new token under finalEntry.identity.
            if (!held.revoked) {
                try {
                    withContext(ioDispatcher) { client.revokeDevice(finalEntry, held.deviceId) }
                } catch (e: IOException) {
                    Timber.i(e, "Best-effort revoke of retired deviceId skipped")
                }
            }
            e2eKeys.forget(held.deviceId)
            forgetCircle(held.deviceId)
        }
        if (revokedOnSameServer.isNotEmpty()) {
            replaceRevokedWithLive(revokedOnSameServer, finalEntry)
        }
    }

    /**
     * Mints a fresh `(deviceId, e2eKey)` for an explicit re-join (`DEVICE-EXCHANGE` 1.63 item `KC`),
     * enrolling via a pairing code issued by [entry] and best-effort revoking the stale prior own `deviceId`.
     */
    suspend fun rotateIdentityForRejoin(
        entry: DeviceExchangeAccountEntry,
        enrollment: DeviceExchangeEnrollment,
    ): DeviceExchangeAccountEntry? {
        val code = try {
            issuePairingCode(entry)
        } catch (e: IOException) {
            Timber.i(e, "Could not issue pairing code to rotate identity for re-join")
            return null
        }
        val result = enroll(
            endpoint = ExchangeEndpoint(entry.host, entry.port),
            login = entry.login,
            pin = entry.pinnedCertificate,
            credential = DeviceExchangeCredential.PairingCode(code.code),
            enrollment = enrollment,
            pinFromString = false,
            forceFreshIdentity = true,
        )
        return if (result is DeviceExchangeEnrollResult.Enrolled) store.entry(entry.identity) else null
    }

    /**
     * Moves [entry] to [endpoint] in place: the `deviceId`, the token, the settings and every attached resource
     * follow it. The pin is kept, so a server presenting another leaf is refused until the user replaces it
     * explicitly (item D), never silently.
     */
    suspend fun changeAddress(
        entry: DeviceExchangeAccountEntry,
        endpoint: ExchangeEndpoint,
    ): DeviceExchangeAddressChange {
        val current = store.entry(entry.identity) ?: entry
        val moved = current.copy(host = endpoint.host, port = endpoint.port)
        val identityTaken = moved.identity != current.identity && store.entry(moved.identity) != null
        val token = tokens.token(current)
        val outcome = when {
            identityTaken -> DeviceExchangeAddressChange.IdentityTaken
            token != null && !tokens.save(moved, token) -> DeviceExchangeAddressChange.TokenNotMoved
            else -> DeviceExchangeAddressChange.Changed(moved)
        }
        if (outcome is DeviceExchangeAddressChange.Changed && moved.identity != current.identity) {
            tokens.forget(current)
            // The PINs follow the binding in the same branch, or every protected resource would ask again.
            val bound = resourceDao.getExchangeResourceIds(current.identity)
            pins.move(current.identity, moved.identity, bound)
            resourceDao.rebindExchangeAccount(current.identity, moved.identity)
        }
        return if (outcome is DeviceExchangeAddressChange.Changed) {
            val updated = store.changeAddress(current.identity, endpoint.host, endpoint.port) ?: moved
            DeviceExchangeAddressChange.Changed(updated)
        } else {
            outcome
        }
    }

    /** Persists revocation for [entry], retires its token/key/circle state, and marks bound resources unavailable. */
    suspend fun markEntryRevoked(entry: DeviceExchangeAccountEntry) {
        tokens.forget(entry)
        e2eKeys.forget(entry.deviceId)
        forgetCircle(entry.deviceId)
        store.markRevoked(entry.identity)
        resourceDao.markExchangeAccountUnavailable(entry.identity)
    }

    /**
     * Removes [revokedEntries] replaced by [liveEntry] on the same server, forgets their local secrets and circle
     * state, and rebinds attached resources that match [liveEntry]'s directory. Unmatched resources stay marked
     * unavailable.
     */
    suspend fun replaceRevokedWithLive(
        revokedEntries: List<DeviceExchangeAccountEntry>,
        liveEntry: DeviceExchangeAccountEntry,
        preFetchedDirectory: DeviceExchangeDirectory? = null,
    ) {
        val targets = revokedEntries.filter { it.identity != liveEntry.identity }
        if (targets.isEmpty()) return
        val boundByOld = targets.associate { it.identity to resourceDao.getByExchangeAccount(it.identity) }
        val needsDirectory = preFetchedDirectory == null && boundByOld.values.any { it.isNotEmpty() }
        val directory = preFetchedDirectory ?: if (needsDirectory) {
            try {
                directory(liveEntry)
            } catch (e: IOException) {
                Timber.i(e, "Could not fetch live directory while rebinding revoked exchange resources")
                null
            }
        } else {
            null
        }
        for (old in targets) {
            tokens.forget(old)
            e2eKeys.forget(old.deviceId)
            forgetCircle(old.deviceId)
            store.remove(old.identity)
            ExchangeAccountRebindHelper.rebindOrMarkUnavailable(
                oldIdentity = old.identity,
                newIdentity = liveEntry.identity,
                boundResources = boundByOld[old.identity].orEmpty(),
                newDirectory = directory,
                pins = pins,
                resourceDao = resourceDao,
            )
        }
    }

    /**
     * Removes [entry] (item AB): revokes its own device when the server answers, then forgets the token and the
     * entry either way, without retrying in the background. Its attached resources stay and show as unavailable
     * until the same identity is added again.
     */
    suspend fun remove(entry: DeviceExchangeAccountEntry): DeviceExchangeRemoval {
        val removal = if (entry.revoked) {
            DeviceExchangeRemoval.REVOKED
        } else {
            try {
                withContext(ioDispatcher) { client.revokeOwnDevice(entry) }
                DeviceExchangeRemoval.REVOKED
            } catch (e: IOException) {
                Timber.i(e, "Exchange entry removed locally; its device was not revoked on the server")
                DeviceExchangeRemoval.FORGOTTEN_LOCALLY
            }
        }
        tokens.forget(entry)
        e2eKeys.forget(entry.deviceId)
        forgetCircle(entry.deviceId)
        resourceDao.markExchangeAccountUnavailable(entry.identity)
        store.remove(entry.identity)
        revokeServerGrantsIfNoCommandAccount()
        return removal
    }

    /**
     * Changes [entry]'s account password (19 item AT); the fresh token replaces the held one and every other
     * device of the account signs in again.
     *
     * @throws IOException when the server cannot be reached or refused the change.
     */
    suspend fun changePassword(
        entry: DeviceExchangeAccountEntry,
        oldPassword: DeviceExchangeCredential.Password,
        newPassword: DeviceExchangeCredential.Password,
    ) = withContext(ioDispatcher) { client.changePassword(entry, oldPassword, newPassword) }

    /**
     * Deletes [entry]'s account on its server (19 item AU), then forgets the entry, its token and the PINs cached
     * for its resources. The attached resources stay and show as no longer published until the user removes them.
     *
     * @throws IOException when the server cannot be reached or refused the deletion; nothing is forgotten then.
     */
    suspend fun deleteAccount(entry: DeviceExchangeAccountEntry, password: DeviceExchangeCredential.Password) {
        withContext(ioDispatcher) { client.deleteAccount(entry, password) }
        resourceDao.getExchangeResourceIds(entry.identity)
            .forEach { resourceId -> pins.forget(ExchangeBinding(entry.identity, resourceId)) }
        tokens.forget(entry)
        e2eKeys.forget(entry.deviceId)
        forgetCircle(entry.deviceId)
        resourceDao.markExchangeAccountUnavailable(entry.identity)
        store.remove(entry.identity)
        revokeServerGrantsIfNoCommandAccount()
        // REMOTE-CONTROL rule 30: questions answered under the deleted account leave with it.
        deviceQuestions.clear()
    }

    private suspend fun revokeServerGrantsIfNoCommandAccount() {
        if (store.entries.first().any(DeviceExchangeAccountEntry::acceptsCommands)) return
        try {
            remoteControl.revokeCarrier(RemoteTransport.SERVER)
        } catch (error: IOException) {
            Timber.w(error, "Could not revoke exchange-server remote-control grants on sign-out")
        }
    }

    /**
     * A one-time pairing code of [entry]'s account for another device - the watch - to enroll with (5.3). It is
     * handed on and never stored here.
     *
     * @throws IOException when the server cannot be reached or refused the request.
     */
    suspend fun issuePairingCode(entry: DeviceExchangeAccountEntry): DeviceExchangePairingCode =
        withContext(ioDispatcher) { client.requestPairingCode(entry) }

    /**
     * Every device, resource and broadcast of [entry]'s account as its server lists them now (7.4).
     * Reuses the live persistent control stream when present and serializes standalone requests per identity so
     * concurrent `hello` handshakes for the same `deviceId` do not displace each other on the server (7.3).
     *
     * @throws IOException when the server cannot be reached or refused the request.
     */
    suspend fun directory(entry: DeviceExchangeAccountEntry): DeviceExchangeDirectory =
        withContext(ioDispatcher) {
            directoryLocks.computeIfAbsent(entry.identity) { Mutex() }.withLock {
                val live = awaitLiveControlOrNull(entry.identity)
                val delivered = if (live != null) {
                    listDirectoryOverLiveStream(entry, live)
                } else {
                    client.listDirectory(entry)
                }
                store.recordAnswered(entry.identity, nowMs())
                delivered
            }
        }

    private suspend fun awaitLiveControlOrNull(identity: String): LiveControlStream? {
        var lookup = liveControl.lookup(identity)
        var attempt = 0
        while (lookup == LiveControlLookup.Connecting && attempt < CONNECTING_WAIT_ATTEMPTS) {
            delay(CONNECTING_POLL_MS)
            attempt++
            lookup = liveControl.lookup(identity)
        }
        return (lookup as? LiveControlLookup.Live)?.stream
    }

    private suspend fun listDirectoryOverLiveStream(
        entry: DeviceExchangeAccountEntry,
        stream: LiveControlStream,
    ): DeviceExchangeDirectory {
        val answer = try {
            stream.request(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST), DIRECTORY_ANSWERS)
        } catch (error: IOException) {
            if (liveControl.lookup(entry.identity) == LiveControlLookup.None) {
                return client.listDirectory(entry)
            }
            throw error
        }
        return decodeDirectoryAnswer(answer)
    }

    private fun decodeDirectoryAnswer(answer: DeviceExchangeEnvelope): DeviceExchangeDirectory =
        when (answer.type) {
            DeviceExchangeEnvelope.TYPE_DIRECTORY -> DeviceExchangeDirectory.from(answer)
            DeviceExchangeEnvelope.TYPE_REFUSED -> throw DeviceExchangeRefusedException(
                answer.string(DeviceExchangeEnvelope.KEY_REASON) ?: DeviceExchangeAccountClient.REASON_UNKNOWN
            )
            else -> throw DeviceExchangeWireException("list was not answered with directory")
        }

    /**
     * Revokes another device of [entry]'s account (5.2). Revoking the entry's own device is [remove], which also
     * forgets the token and the entry.
     *
     * @throws IOException when the server cannot be reached or refused the token.
     */
    suspend fun revokeDevice(entry: DeviceExchangeAccountEntry, deviceId: String) {
        require(deviceId != entry.deviceId) { "the own device leaves through remove()" }
        withContext(ioDispatcher) { client.revokeDevice(entry, deviceId) }
    }

    suspend fun setAutoAttach(entry: DeviceExchangeAccountEntry, enabled: Boolean) {
        store.update(entry.identity) { it.copy(autoAttach = enabled) }
    }

    /** Records that [identity]'s server returned a valid response, throttled in [store]. */
    suspend fun recordAnswered(identity: String) = store.recordAnswered(identity, nowMs())

    /**
     * Remembers what the latest `welcome` announced: the address [announcedEndpoint] offers, the features and
     * account kind that decide whether the entry takes part in the clipboard (22 item BV), and the server version
     * the administration screen names. Writes nothing when all are unchanged, apart from the throttled stamp of
     * the last answer.
     */
    suspend fun rememberWelcome(entry: DeviceExchangeAccountEntry, welcome: DeviceExchangeWelcome) {
        // An equal list leaves the preferences equal, and DataStore skips the write of unchanged data.
        store.update(entry.identity) {
            it.copy(
                publicEndpoint = welcome.publicEndpoint,
                features = welcome.features,
                accountKind = welcome.accountKind,
                serverVersion = welcome.serverVersion,
            )
        }
        store.recordAnswered(entry.identity, nowMs())
    }

    /** The announced address when it differs from the one [entry] connects to; the user decides (item AA). */
    fun announcedEndpoint(entry: DeviceExchangeAccountEntry): ExchangeEndpoint? {
        val announced = entry.publicEndpoint?.let(ExchangeEndpoint::parse)
        return announced?.takeIf { it != heldEndpoint(entry) }
    }

    /**
     * The `FMSEXCH1` string [entry] passes on (item AE): `x` from the last announced address, else the held one;
     * `fp` only with a pinned certificate; never the login. Null when neither address is of the contract's form.
     */
    fun connectionString(entry: DeviceExchangeAccountEntry): ExchangeConnectionString? {
        val endpoint = entry.publicEndpoint?.let(ExchangeEndpoint::parse) ?: heldEndpoint(entry) ?: return null
        return try {
            ExchangeConnectionString(endpoint = endpoint, fingerprint = entry.pinnedCertificate)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Exchange entry cannot be written as a connection string")
            null
        }
    }

    /**
     * What the sign-in form is filled with to sign [entry] in again after `signed-out` or a revoke: the held
     * address, the held pin and the login, so the same identity re-enrolls its own `deviceId` (19 item AT). It
     * stays on this device and is never passed on, unlike [connectionString].
     */
    fun signInAgainString(entry: DeviceExchangeAccountEntry): ExchangeConnectionString? {
        val endpoint = heldEndpoint(entry) ?: return null
        return try {
            ExchangeConnectionString(
                endpoint = endpoint,
                fingerprint = entry.pinnedCertificate,
                loginHint = entry.login.lowercase(Locale.ROOT),
            )
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Exchange entry cannot fill the sign-in form")
            null
        }
    }

    private fun heldEndpoint(entry: DeviceExchangeAccountEntry): ExchangeEndpoint? {
        val host = if (':' in entry.host) "[${entry.host}]" else entry.host
        return ExchangeEndpoint.parse("$host:${entry.port}")
    }

    /**
     * A pinned entry keeps the leaf and key the enrolling stream accepted (19 item AY): the accepted leaf itself, or
     * a same-key renewal of the held one. A platform-trusted entry stays unpinned.
     */
    private fun DeviceExchangeAccountEntry.withAcceptedCertificate(
        result: DeviceExchangeEnrollResult.Enrolled,
    ): DeviceExchangeAccountEntry {
        val leaf = result.leafFingerprint
        val key = result.keyFingerprint
        return if (pinnedCertificate != null && leaf != null && key != null) {
            copy(pinnedCertificate = leaf, pinnedKey = key)
        } else {
            this
        }
    }

    private fun DeviceExchangeEnrollResult.isIdCollision(): Boolean =
        this is DeviceExchangeEnrollResult.Refused && reason == DeviceExchangeEnvelope.REASON_ID_COLLISION

    private companion object {
        const val CONNECTING_POLL_MS = 50L
        const val CONNECTING_WAIT_ATTEMPTS = 120
        val DIRECTORY_ANSWERS = setOf(
            DeviceExchangeEnvelope.TYPE_DIRECTORY,
            DeviceExchangeEnvelope.TYPE_REFUSED,
        )
    }
}

private fun resolveEffectivePin(held: DeviceExchangeAccountEntry?, pin: String?, pinFromString: Boolean): String? {
    val heldPin = held?.pinnedCertificate
    // Contract DEVICE-EXCHANGE item BN: a string pin never replaces a held entry's pin silently.
    return if (heldPin != null && pinFromString) heldPin else pin ?: heldPin
}

private fun remapStringAnchorMismatch(
    result: DeviceExchangeEnrollResult,
    stringAnchor: Boolean,
): DeviceExchangeEnrollResult = if (stringAnchor && result is DeviceExchangeEnrollResult.CertificateChanged) {
    DeviceExchangeEnrollResult.CertificateNotNamed(result.pinned, result.presented)
} else {
    result
}

private fun isFixedIdCollision(
    explicitDeviceId: String?,
    held: DeviceExchangeAccountEntry?,
    replaceHeldIdentity: Boolean,
): Boolean = explicitDeviceId != null && held != null && !replaceHeldIdentity && held.deviceId != explicitDeviceId
