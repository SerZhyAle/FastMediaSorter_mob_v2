package com.sza.fastmediasorter.wear.data.exchange

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.sza.core.exchange.android.AndroidKeystoreKeyCipher
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.security.KeyCipher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.security.GeneralSecurityException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Watch Keystore-backed storage for per-device `circle-v1` membership state (`circleId`, `circleSecret`,
 * `epoch`, `epochBoxHash`, `previousIdentity`, `CircleMode`, trusted/removed sets). Strictly excluded from
 * backups, exports, Wear DataItems, and logs (DEVICE-EXCHANGE 1.43 section 67.3, 1.53 item JO).
 */
interface WearExchangeCircleStore {

    /** Emits `deviceId` whenever its circle state is saved or forgotten. */
    val stateChanges: Flow<String>
        get() = emptyFlow()

    /** Returns the persisted state for [deviceId], or null when absent or undecryptable. */
    suspend fun existing(deviceId: String): CircleMembershipState?

    /** Returns the persisted state for [deviceId], defaulting to [CircleMembershipState.strict]. */
    suspend fun state(deviceId: String): CircleMembershipState =
        existing(deviceId) ?: CircleMembershipState.strict()

    /** Persists [state] encrypted under the watch Keystore key; returns false if encryption fails. */
    suspend fun save(deviceId: String, state: CircleMembershipState): Boolean

    /** Erases all stored circle state for [deviceId]. */
    suspend fun forget(deviceId: String)

    /** Local-only devices evicted in a concurrent tie-breaker awaiting follow-up rotation `E' -> E'+1` (1.63 KD). */
    suspend fun pendingEvictionDeviceIds(deviceId: String): Set<String> = emptySet()

    /** Persists [deviceIds] encrypted in local circle storage; clears the key when empty. */
    suspend fun savePendingEvictionDeviceIds(deviceId: String, deviceIds: Set<String>): Boolean = true
}

/**
 * Keystore AES-256-GCM encrypted watch persistence for `circle-v1` state in dedicated
 * `wear_exchange_circle_v1.xml` (excluded in `backup_rules.xml` and `data_extraction_rules.xml`).
 */
@Singleton
class KeystoreWearExchangeCircleStore internal constructor(
    private val preferences: SharedPreferences,
    private val cipher: KeyCipher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : WearExchangeCircleStore {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        cipher = AndroidKeystoreKeyCipher(KEY_ALIAS),
        ioDispatcher = Dispatchers.IO,
    )

    private val mutex = Mutex()
    private val mutableStateChanges = MutableSharedFlow<String>(extraBufferCapacity = CHANGE_BUFFER)

    override val stateChanges: SharedFlow<String> = mutableStateChanges.asSharedFlow()

    override suspend fun existing(deviceId: String): CircleMembershipState? = mutex.withLock {
        withContext(ioDispatcher) {
            val stored = preferences.getString(prefKey(deviceId), null) ?: return@withContext null
            decryptState(stored)
        }
    }

    override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean {
        val saved = mutex.withLock {
            withContext(ioDispatcher) {
                encryptString(prefKey(deviceId), encodeState(state))
            }
        }
        if (saved) mutableStateChanges.tryEmit(deviceId)
        return saved
    }

    override suspend fun forget(deviceId: String) {
        mutex.withLock {
            withContext(ioDispatcher) {
                preferences.edit()
                    .remove(prefKey(deviceId))
                    .remove(pendingEvictionPrefKey(deviceId))
                    .commit()
            }
        }
        mutableStateChanges.tryEmit(deviceId)
    }

    override suspend fun pendingEvictionDeviceIds(deviceId: String): Set<String> = mutex.withLock {
        withContext(ioDispatcher) {
            val stored = preferences.getString(pendingEvictionPrefKey(deviceId), null) ?: return@withContext emptySet()
            decryptString(stored)?.let(::decodePendingEvictions).orEmpty()
        }
    }

    override suspend fun savePendingEvictionDeviceIds(deviceId: String, deviceIds: Set<String>): Boolean =
        mutex.withLock {
            // Do not emit mutableStateChanges: pending evictions are internal tie-breaker bookkeeping.
            withContext(ioDispatcher) {
                if (deviceIds.isEmpty()) {
                    preferences.edit().remove(pendingEvictionPrefKey(deviceId)).commit()
                } else {
                    encryptString(pendingEvictionPrefKey(deviceId), encodePendingEvictions(deviceIds))
                }
            }
        }

    private fun encryptString(key: String, raw: String): Boolean {
        val plaintext = raw.toByteArray(Charsets.UTF_8)
        return try {
            val sealed = cipher.encrypt(plaintext)
            val encoded = E2eBytes.b64url(sealed.iv) + SEPARATOR + E2eBytes.b64url(sealed.ciphertext)
            preferences.edit().putString(key, encoded).commit()
        } catch (e: GeneralSecurityException) {
            Timber.w(e, "Wear circle store: Keystore encryption refused")
            false
        } finally {
            plaintext.fill(0)
        }
    }

    private fun decryptState(stored: String): CircleMembershipState? =
        decryptString(stored)?.let(::decodeState)

    private fun decryptString(stored: String): String? {
        val separator = stored.indexOf(SEPARATOR)
        return if (separator > 0 && separator < stored.length - 1) {
            val ivText = stored.substring(0, separator)
            val ctText = stored.substring(separator + 1)
            val plaintext = try {
                cipher.decrypt(E2eBytes.fromB64url(ctText), E2eBytes.fromB64url(ivText))
            } catch (e: GeneralSecurityException) {
                Timber.w(e, "Wear circle store: Keystore decryption failed, failing closed to STRICT")
                null
            } catch (e: IllegalArgumentException) {
                Timber.w(e, "Wear circle store: malformed ciphertext encoding, failing closed to STRICT")
                null
            }
            plaintext?.let { bytes ->
                try {
                    String(bytes, Charsets.UTF_8)
                } finally {
                    bytes.fill(0)
                }
            }
        } else {
            null
        }
    }

    private fun encodePendingEvictions(deviceIds: Set<String>): String = JsonObject().apply {
        addProperty(FIELD_VERSION, SCHEMA_VERSION)
        add(FIELD_PENDING_EVICTIONS, stringArray(deviceIds))
    }.toString()

    private fun decodePendingEvictions(raw: String): Set<String> {
        val root = try {
            JsonParser.parseString(raw).takeIf(JsonElement::isJsonObject)?.asJsonObject
        } catch (e: JsonParseException) {
            Timber.w(e, "Wear circle store: unreadable pending-evictions JSON")
            null
        }?.takeIf { it.intOrNull(FIELD_VERSION) == SCHEMA_VERSION }
        return root?.stringList(FIELD_PENDING_EVICTIONS)?.toSet().orEmpty()
    }

    private fun encodeState(state: CircleMembershipState): String = JsonObject().apply {
        addProperty(FIELD_VERSION, SCHEMA_VERSION)
        addProperty(FIELD_MODE, state.mode.name)
        state.identity?.let { identity ->
            addProperty(FIELD_CIRCLE_ID, identity.circleId)
            addProperty(FIELD_CIRCLE_SECRET, E2eBytes.b64url(identity.secret))
            addProperty(FIELD_EPOCH, identity.epoch)
            identity.epochBoxHash?.let { addProperty(FIELD_EPOCH_BOX_HASH, E2eBytes.b64url(it)) }
        }
        state.previousIdentity?.let { previous ->
            add(FIELD_PREVIOUS_IDENTITY, encodeIdentity(previous))
        }
        add(
            FIELD_TRUSTED,
            JsonObject().apply { state.trusted.forEach { (id, kem) -> addProperty(id, kem) } },
        )
        add(FIELD_REMOVED, stringArray(state.removedDeviceIds))
        add(FIELD_EPOCH_REMOVALS, stringArray(state.epochRemovals))
        add(FIELD_REJECTED_BOX_IDS, stringArray(state.rejectedBoxIds))
    }.toString()

    private fun encodeIdentity(identity: CircleIdentity): JsonObject = JsonObject().apply {
        addProperty(FIELD_CIRCLE_ID, identity.circleId)
        addProperty(FIELD_CIRCLE_SECRET, E2eBytes.b64url(identity.secret))
        addProperty(FIELD_EPOCH, identity.epoch)
        identity.epochBoxHash?.let { addProperty(FIELD_EPOCH_BOX_HASH, E2eBytes.b64url(it)) }
    }

    private fun decodeState(raw: String): CircleMembershipState? {
        val root = try {
            JsonParser.parseString(raw).takeIf(JsonElement::isJsonObject)?.asJsonObject
        } catch (e: JsonParseException) {
            Timber.w(e, "Wear circle store: unreadable JSON state")
            null
        }
        val mode = if (root != null && root.intOrNull(FIELD_VERSION) == SCHEMA_VERSION) {
            root.stringOrNull(FIELD_MODE)?.let { name ->
                CircleMode.entries.firstOrNull { it.name == name }
            }
        } else {
            null
        }
        val identity = if (root != null && mode != null) decodeIdentity(root) else null
        val previousIdentity = root?.let(::decodePreviousIdentity)
        val missingPersonalIdentity = mode == CircleMode.PERSONAL && identity == null
        val invalidPrevious = root?.let(::hasInvalidPreviousIdentity) == true && previousIdentity == null
        val stateInvalid = root == null || mode == null
        val payloadInvalid = missingPersonalIdentity || invalidPrevious
        return if (stateInvalid || payloadInvalid) {
            null
        } else {
            CircleMembershipState.restore(
                mode = mode,
                identity = identity,
                trusted = root.stringMap(FIELD_TRUSTED),
                removedDeviceIds = root.stringList(FIELD_REMOVED).toSet(),
                epochRemovals = root.stringList(FIELD_EPOCH_REMOVALS).toSet(),
                rejectedBoxIds = root.stringList(FIELD_REJECTED_BOX_IDS),
                previousIdentity = previousIdentity,
            )
        }
    }

    private fun hasInvalidPreviousIdentity(root: JsonObject): Boolean {
        val element = root.get(FIELD_PREVIOUS_IDENTITY) ?: return false
        return !element.isJsonNull
    }

    private fun decodePreviousIdentity(root: JsonObject): CircleIdentity? {
        val element = root.get(FIELD_PREVIOUS_IDENTITY)
        return when {
            element == null || element.isJsonNull -> null
            element.isJsonObject -> decodeIdentity(element.asJsonObject)
            else -> {
                Timber.w("Wear circle store: invalid previousIdentity field type")
                null
            }
        }
    }

    private fun decodeIdentity(root: JsonObject): CircleIdentity? {
        val circleId = root.stringOrNull(FIELD_CIRCLE_ID)
        val secretText = root.stringOrNull(FIELD_CIRCLE_SECRET)
        val epoch = root.longOrNull(FIELD_EPOCH)
        val hashText = root.stringOrNull(FIELD_EPOCH_BOX_HASH)
        return if (circleId == null || secretText == null || epoch == null) {
            null
        } else {
            try {
                val secret = CircleCrypto.decode(secretText, CircleCrypto.SECRET_LENGTH)
                val hash = hashText?.let { CircleCrypto.decode(it, CircleCrypto.SECRET_LENGTH) }
                CircleIdentity(circleId, secret, epoch, hash)
            } catch (e: IllegalArgumentException) {
                Timber.w(e, "Wear circle store: invalid stored identity fields")
                null
            }
        }
    }

    private fun prefKey(deviceId: String): String {
        val digest = E2eBytes.sha256(E2eBytes.utf8(deviceId)).copyOf(KEY_HASH_BYTES)
        return KEY_PREFIX + E2eBytes.hex(digest)
    }

    private fun pendingEvictionPrefKey(deviceId: String): String {
        val digest = E2eBytes.sha256(E2eBytes.utf8(deviceId)).copyOf(KEY_HASH_BYTES)
        return PENDING_EVICTION_KEY_PREFIX + E2eBytes.hex(digest)
    }

    private fun stringArray(values: Collection<String>): JsonArray =
        JsonArray().apply { values.forEach(::add) }

    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull()

    private fun JsonObject.longOrNull(key: String): Long? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toLongOrNull()

    private fun JsonObject.stringList(key: String): List<String> =
        (get(key) as? JsonArray)?.mapNotNull { element ->
            element.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        }.orEmpty()

    private fun JsonObject.stringMap(key: String): Map<String, String> =
        (get(key) as? JsonObject)?.entrySet()?.mapNotNull { (k, v) ->
            v.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.let { k to it }
        }?.toMap().orEmpty()

    companion object {
        const val PREFS_NAME = "wear_exchange_circle_v1"
        private const val KEY_ALIAS = "fms-wear-exchange-circle-v1"
        private const val KEY_PREFIX = "wear_exchange_circle_"
        private const val PENDING_EVICTION_KEY_PREFIX = "wear_exchange_circle_pending_eviction_"
        private const val KEY_HASH_BYTES = 8
        private const val CHANGE_BUFFER = 16
        private const val SEPARATOR = ':'
        private const val SCHEMA_VERSION = 1

        private const val FIELD_VERSION = "v"
        private const val FIELD_MODE = "mode"
        private const val FIELD_CIRCLE_ID = "circleId"
        private const val FIELD_CIRCLE_SECRET = "circleSecret"
        private const val FIELD_EPOCH = "epoch"
        private const val FIELD_EPOCH_BOX_HASH = "epochBoxHash"
        private const val FIELD_PREVIOUS_IDENTITY = "previousIdentity"
        private const val FIELD_TRUSTED = "trusted"
        private const val FIELD_REMOVED = "removedDeviceIds"
        private const val FIELD_EPOCH_REMOVALS = "epochRemovals"
        private const val FIELD_REJECTED_BOX_IDS = "rejectedBoxIds"
        private const val FIELD_PENDING_EVICTIONS = "pendingEvictionDeviceIds"
    }
}
