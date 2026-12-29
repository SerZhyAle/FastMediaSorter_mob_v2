package com.sza.fastmediasorter.data.repository.settings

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
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.security.PrivateDiagnosticValues
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.security.GeneralSecurityException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keystore-encrypted persistence for per-device `circle-v1` membership state (`circleId`, `circleSecret`,
 * `epoch`, `epochBoxHash`, and [CircleMode]).
 *
 * Stored in its own [SharedPreferences] file (`device_exchange_circle_v1.xml`), excluded from Android cloud
 * backup and device-to-device transfer (`backup_rules.xml`, `data_extraction_rules.xml`), and completely
 * isolated from the settings DataStore, settings exports, `.fmscfg`, Wear DataItems, and logs.
 */
@Singleton
class KeystoreDeviceExchangeCircleStore internal constructor(
    private val preferences: SharedPreferences,
    private val cipher: KeyCipher,
    private val ioDispatcher: CoroutineDispatcher,
) : DeviceExchangeCircleStore {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        cipher = AndroidKeystoreKeyCipher(KEY_ALIAS),
        ioDispatcher = ioDispatcher,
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
                state.identity?.let { identity ->
                    PrivateDiagnosticValues.register(E2eBytes.b64url(identity.secret))
                }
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
                    .remove(retainedPrefKey(deviceId))
                    .commit()
            }
        }
        mutableStateChanges.tryEmit(deviceId)
    }

    override suspend fun retainedPeers(deviceId: String): Map<String, String> = mutex.withLock {
        withContext(ioDispatcher) {
            val stored = preferences.getString(retainedPrefKey(deviceId), null) ?: return@withContext emptyMap()
            decryptString(stored)?.let(::decodeRetainedPeers).orEmpty()
        }
    }

    override suspend fun saveRetainedPeers(deviceId: String, peers: Map<String, String>): Boolean {
        val saved = mutex.withLock {
            withContext(ioDispatcher) {
                if (peers.isEmpty()) {
                    preferences.edit().remove(retainedPrefKey(deviceId)).commit()
                } else {
                    encryptString(retainedPrefKey(deviceId), encodeRetainedPeers(peers))
                }
            }
        }
        if (saved) mutableStateChanges.tryEmit(deviceId)
        return saved
    }

    override suspend fun forgetRetainedPeers(deviceId: String) {
        mutex.withLock {
            withContext(ioDispatcher) {
                preferences.edit().remove(retainedPrefKey(deviceId)).commit()
            }
        }
        mutableStateChanges.tryEmit(deviceId)
    }

    private fun encryptString(key: String, raw: String): Boolean {
        val plaintext = raw.toByteArray(Charsets.UTF_8)
        return try {
            val sealed = cipher.encrypt(plaintext)
            val encoded = E2eBytes.b64url(sealed.iv) + SEPARATOR + E2eBytes.b64url(sealed.ciphertext)
            preferences.edit().putString(key, encoded).commit()
        } catch (e: GeneralSecurityException) {
            Timber.w(e, "Exchange circle store: Keystore encryption refused")
            false
        } finally {
            plaintext.fill(0)
        }
    }

    private fun decryptString(stored: String): String? {
        val separator = stored.indexOf(SEPARATOR)
        val plaintext = if (separator in 1 until (stored.length - 1)) {
            decryptPayload(stored.substring(separator + 1), stored.substring(0, separator))
        } else {
            null
        }
        return plaintext?.let { bytes ->
            try {
                String(bytes, Charsets.UTF_8)
            } finally {
                bytes.fill(0)
            }
        }
    }

    private fun decryptPayload(ctText: String, ivText: String): ByteArray? = try {
        cipher.decrypt(E2eBytes.fromB64url(ctText), E2eBytes.fromB64url(ivText))
    } catch (e: GeneralSecurityException) {
        Timber.w(e, "Exchange circle store: Keystore decryption failed, treating as absent")
        null
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "Exchange circle store: malformed ciphertext encoding, treating as absent")
        null
    }

    private fun decryptState(stored: String): CircleMembershipState? =
        decryptString(stored)?.let(::decodeState)

    private fun encodeRetainedPeers(peers: Map<String, String>): String = JsonObject().apply {
        peers.forEach { (id, kem) -> addProperty(id, kem) }
    }.toString()

    private fun decodeRetainedPeers(raw: String): Map<String, String> = try {
        val obj = JsonParser.parseString(raw).takeIf(JsonElement::isJsonObject)?.asJsonObject
        obj?.entrySet()?.mapNotNull { (k, v) ->
            v.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.let { k to it }
        }?.toMap().orEmpty()
    } catch (e: JsonParseException) {
        Timber.w(e, "Exchange circle store: unreadable retained peers JSON")
        emptyMap()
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
        add(
            FIELD_TRUSTED,
            JsonObject().apply { state.trusted.forEach { (id, kem) -> addProperty(id, kem) } },
        )
        add(FIELD_REMOVED, stringArray(state.removedDeviceIds))
        add(FIELD_EPOCH_REMOVALS, stringArray(state.epochRemovals))
        add(FIELD_REJECTED_BOX_IDS, stringArray(state.rejectedBoxIds))
    }.toString()

    private fun decodeState(raw: String): CircleMembershipState? {
        val root = try {
            JsonParser.parseString(raw).takeIf(JsonElement::isJsonObject)?.asJsonObject
        } catch (e: JsonParseException) {
            Timber.w(e, "Exchange circle store: unreadable JSON state")
            null
        }?.takeIf { it.intOrNull(FIELD_VERSION) == SCHEMA_VERSION }
        val mode = root?.stringOrNull(FIELD_MODE)?.let { name ->
            CircleMode.entries.firstOrNull { it.name == name }
        }
        val identity = root?.let(::decodeIdentity)
        val valid = root != null && mode != null && (mode != CircleMode.PERSONAL || identity != null)
        return if (valid) {
            val resolvedRoot = requireNotNull(root)
            identity?.let { PrivateDiagnosticValues.register(E2eBytes.b64url(it.secret)) }
            CircleMembershipState.restore(
                mode = requireNotNull(mode),
                identity = identity,
                trusted = resolvedRoot.stringMap(FIELD_TRUSTED),
                removedDeviceIds = resolvedRoot.stringList(FIELD_REMOVED).toSet(),
                epochRemovals = resolvedRoot.stringList(FIELD_EPOCH_REMOVALS).toSet(),
                rejectedBoxIds = resolvedRoot.stringList(FIELD_REJECTED_BOX_IDS),
            )
        } else {
            null
        }
    }

    private fun decodeIdentity(root: JsonObject): CircleIdentity? {
        val circleId = root.stringOrNull(FIELD_CIRCLE_ID)
        val secretText = root.stringOrNull(FIELD_CIRCLE_SECRET)
        val epoch = root.longOrNull(FIELD_EPOCH)
        val hashText = root.stringOrNull(FIELD_EPOCH_BOX_HASH)
        return if (circleId != null && secretText != null && epoch != null) {
            parseIdentity(circleId, secretText, epoch, hashText)
        } else {
            null
        }
    }

    private fun parseIdentity(
        circleId: String,
        secretText: String,
        epoch: Long,
        hashText: String?,
    ): CircleIdentity? = try {
        val secret = CircleCrypto.decode(secretText, CircleCrypto.SECRET_LENGTH)
        val hash = hashText?.let { CircleCrypto.decode(it, CircleCrypto.SECRET_LENGTH) }
        CircleIdentity(circleId, secret, epoch, hash)
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "Exchange circle store: invalid stored identity fields")
        null
    }

    private fun prefKey(deviceId: String): String {
        val digest = E2eBytes.sha256(E2eBytes.utf8(deviceId)).copyOf(KEY_HASH_BYTES)
        return KEY_PREFIX + E2eBytes.hex(digest)
    }

    private fun retainedPrefKey(deviceId: String): String {
        val digest = E2eBytes.sha256(E2eBytes.utf8(deviceId)).copyOf(KEY_HASH_BYTES)
        return RETAINED_KEY_PREFIX + E2eBytes.hex(digest)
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
        const val PREFS_NAME = "device_exchange_circle_v1"
        private const val KEY_ALIAS = "fms-device-exchange-circle-v1"
        private const val KEY_PREFIX = "device_exchange_circle_"
        private const val RETAINED_KEY_PREFIX = "device_exchange_circle_retained_"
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
        private const val FIELD_TRUSTED = "trusted"
        private const val FIELD_REMOVED = "removedDeviceIds"
        private const val FIELD_EPOCH_REMOVALS = "epochRemovals"
        private const val FIELD_REJECTED_BOX_IDS = "rejectedBoxIds"
    }
}
