package com.sza.fastmediasorter.data.remotecontrol

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCarrierReconcileInput
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConsentMode
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerVerbUpdate
import com.sza.fastmediasorter.domain.remotecontrol.RemoteNewDeviceTemplateUpdate
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteTrustedController
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The person's remote-control decisions: the listening switch and the grants per controller.
 *
 * Its own DataStore file on purpose: the `settings` store is exported, imported, sent to Drive and to a
 * new device, and a restored switch would let a device accept commands nobody allowed on it
 * (REMOTE-CONTROL rule 8). Files under `datastore/` are excluded from Android backup by the rules files.
 */
private val Context.remoteControlDataStore by preferencesDataStore(
    name = RemoteControlDecisionStore.STORE_NAME,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

@Singleton
class RemoteControlDecisionStore @Inject constructor(
    @ApplicationContext private val context: Context,
    // Provider avoids a DI cycle with StatusRemoteVerb injecting RemoteControlRepository.
    private val handlers: Provider<Set<@JvmSuppressWildcards RemoteVerbHandler>>,
) {
    val listening: Flow<Boolean> = context.remoteControlDataStore.data.map { it[KEY_LISTENING] ?: false }

    val grants: Flow<List<RemoteControllerGrant>> =
        context.remoteControlDataStore.data.map { readGrants(it, currentSpecs()) }

    val newDeviceTemplates: Flow<Map<RemoteTransport, Map<String, RemoteAccessLevel>>> =
        context.remoteControlDataStore.data.map { prefs ->
            RemoteNewDeviceTemplateCodec.decodeTemplates(prefs[KEY_NEW_DEVICE_TEMPLATES])
        }

    val firstSignInPrompted: Flow<Boolean> =
        context.remoteControlDataStore.data.map { it[KEY_FIRST_SIGN_IN_PROMPTED] ?: false }

    val refusalReofferDismissed: Flow<Boolean> =
        context.remoteControlDataStore.data.map { it[KEY_REFUSAL_REOFFER_DISMISSED] ?: false }

    val optedInViaPrompt: Flow<Boolean> =
        context.remoteControlDataStore.data.map { it[KEY_OPTED_IN_VIA_PROMPT] ?: false }

    val offeredDeviceIds: Flow<Set<String>> =
        context.remoteControlDataStore.data.map { it[KEY_OFFERED_DEVICES].orEmpty() }

    val lastView: Flow<String> =
        context.remoteControlDataStore.data.map { it[KEY_LAST_VIEW] ?: VIEW_CONTROL }

    val lastPickedTargetId: Flow<String?> =
        context.remoteControlDataStore.data.map { it[KEY_LAST_PICKED_TARGET] }

    private fun currentSpecs(): List<RemoteVerbSpec> = handlers.get().map(RemoteVerbHandler::spec)

    suspend fun ensureMigrated() {
        context.remoteControlDataStore.edit { prefs ->
            val hasV3 = !prefs[KEY_GRANTS_V3].isNullOrBlank()
            val hasLegacy = !prefs[KEY_GRANTS_V2].isNullOrBlank() || !prefs[KEY_GRANTS].isNullOrBlank()
            if (!hasV3 && hasLegacy) {
                val specs = currentSpecs()
                val migrated = readGrants(prefs, specs)
                writeGrants(prefs, migrated, specs)
            }
        }
    }

    suspend fun setListening(on: Boolean) {
        context.remoteControlDataStore.edit { it[KEY_LISTENING] = on }
    }

    suspend fun markFirstSignInPrompted(accepted: Boolean) {
        context.remoteControlDataStore.edit { prefs ->
            prefs[KEY_FIRST_SIGN_IN_PROMPTED] = true
            if (accepted) {
                prefs[KEY_OPTED_IN_VIA_PROMPT] = true
                prefs[KEY_REFUSAL_REOFFER_DISMISSED] = true
            }
        }
    }

    suspend fun markRefusalReofferDismissed() {
        context.remoteControlDataStore.edit { it[KEY_REFUSAL_REOFFER_DISMISSED] = true }
    }

    suspend fun markDevicesOffered(deviceIds: Set<String>) {
        if (deviceIds.isEmpty()) return
        context.remoteControlDataStore.edit { prefs ->
            prefs[KEY_OFFERED_DEVICES] = prefs[KEY_OFFERED_DEVICES].orEmpty() + deviceIds
        }
    }

    suspend fun setLastView(view: String) {
        context.remoteControlDataStore.edit { it[KEY_LAST_VIEW] = view }
    }

    suspend fun setLastPickedTargetId(deviceId: String?) {
        context.remoteControlDataStore.edit { prefs ->
            if (deviceId.isNullOrBlank()) {
                prefs.remove(KEY_LAST_PICKED_TARGET)
            } else {
                prefs[KEY_LAST_PICKED_TARGET] = deviceId
            }
        }
    }

    suspend fun updateGrants(
        transform: (List<RemoteControllerGrant>, List<RemoteVerbSpec>) -> List<RemoteControllerGrant>,
    ) {
        context.remoteControlDataStore.edit { prefs ->
            val specs = currentSpecs()
            val current = readGrants(prefs, specs)
            val updated = transform(current, specs).map { grant ->
                if (grant.verbs.isEmpty()) {
                    RemoteCommandGrantTable.migrateLegacyGrant(grant, specs)
                } else {
                    grant.copy(classes = RemoteCommandGrantTable.legacyClassSummary(grant.verbs, specs))
                }
            }
            writeGrants(prefs, updated, specs)
        }
    }

    suspend fun grantController(deviceId: String, deviceName: String, transport: RemoteTransport) {
        context.remoteControlDataStore.edit { prefs ->
            val specs = currentSpecs()
            val current = readGrants(prefs, specs)
            val key = RemoteControllerKey(deviceId, transport)
            val updated = if (current.any { it.key == key }) {
                current
            } else {
                current + RemoteControllerGrant.defaultFor(deviceId, deviceName, specs, transport)
            }
            writeGrants(prefs, updated, specs)
            val blocked = RemoteNewDeviceTemplateCodec.decodeKeySet(prefs[KEY_BLOCKED_AUTO_INHERIT])
            if (key in blocked) {
                prefs[KEY_BLOCKED_AUTO_INHERIT] = RemoteNewDeviceTemplateCodec.encodeKeySet(blocked - key)
            }
        }
    }

    suspend fun revokeController(deviceId: String, transport: RemoteTransport) {
        context.remoteControlDataStore.edit { prefs ->
            val specs = currentSpecs()
            val key = RemoteControllerKey(deviceId, transport)
            val updated = readGrants(prefs, specs).filterNot { it.key == key }
            writeGrants(prefs, updated, specs)
            val seen = RemoteNewDeviceTemplateCodec.decodeSeen(prefs[KEY_SEEN_CONTROLLERS])
            if (key in seen) {
                prefs[KEY_SEEN_CONTROLLERS] = RemoteNewDeviceTemplateCodec.encodeSeen(seen - key)
            }
            val blocked = RemoteNewDeviceTemplateCodec.decodeKeySet(prefs[KEY_BLOCKED_AUTO_INHERIT])
            prefs[KEY_BLOCKED_AUTO_INHERIT] = RemoteNewDeviceTemplateCodec.encodeKeySet(blocked + key)
        }
    }

    suspend fun revokeCarrierScope(transport: RemoteTransport) {
        context.remoteControlDataStore.edit { prefs ->
            val specs = currentSpecs()
            val updated = readGrants(prefs, specs).filterNot { it.transport == transport }
            writeGrants(prefs, updated, specs)
            val templates = RemoteNewDeviceTemplateCodec.decodeTemplates(prefs[KEY_NEW_DEVICE_TEMPLATES])
            if (transport in templates) {
                val nextTemplates = templates - transport
                prefs[KEY_NEW_DEVICE_TEMPLATES] = RemoteNewDeviceTemplateCodec.encodeTemplates(nextTemplates)
            }
            val seen = RemoteNewDeviceTemplateCodec.decodeSeen(prefs[KEY_SEEN_CONTROLLERS])
                .filterKeys { it.transport != transport }
            prefs[KEY_SEEN_CONTROLLERS] = RemoteNewDeviceTemplateCodec.encodeSeen(seen)
            val blocked = RemoteNewDeviceTemplateCodec.decodeKeySet(prefs[KEY_BLOCKED_AUTO_INHERIT])
                .filterNot { it.transport == transport }.toSet()
            prefs[KEY_BLOCKED_AUTO_INHERIT] = RemoteNewDeviceTemplateCodec.encodeKeySet(blocked)
        }
    }

    suspend fun applyGrantChanges(
        updates: List<RemoteControllerVerbUpdate>,
        templateUpdates: List<RemoteNewDeviceTemplateUpdate>,
    ) {
        if (updates.isEmpty() && templateUpdates.isEmpty()) return
        context.remoteControlDataStore.edit { prefs ->
            val specs = currentSpecs()
            if (updates.isNotEmpty()) {
                val byKey = readGrants(prefs, specs).associateBy(RemoteControllerGrant::key).toMutableMap()
                val blocked = RemoteNewDeviceTemplateCodec.decodeKeySet(prefs[KEY_BLOCKED_AUTO_INHERIT]).toMutableSet()
                for (update in updates) {
                    val updated = RemoteCommandGrantTable.applyVerbUpdates(
                        current = byKey[update.key],
                        deviceId = update.deviceId,
                        deviceName = update.deviceName,
                        changes = update.changes,
                        allSpecs = specs,
                        transport = update.transport,
                    )
                    if (updated == null) {
                        byKey.remove(update.key)
                    } else {
                        byKey[update.key] = updated
                        blocked.remove(update.key)
                    }
                }
                writeGrants(prefs, byKey.values.toList(), specs)
                prefs[KEY_BLOCKED_AUTO_INHERIT] = RemoteNewDeviceTemplateCodec.encodeKeySet(blocked)
            }
            if (templateUpdates.isNotEmpty()) {
                val templates = RemoteNewDeviceTemplateCodec
                    .decodeTemplates(prefs[KEY_NEW_DEVICE_TEMPLATES])
                    .toMutableMap()
                for (update in templateUpdates) {
                    val next = RemoteCommandGrantTable.applyTemplateUpdates(
                        currentVerbs = templates[update.transport].orEmpty(),
                        changes = update.changes,
                        allSpecs = specs,
                    )
                    if (next.isEmpty()) {
                        templates.remove(update.transport)
                    } else {
                        templates[update.transport] = next
                    }
                }
                prefs[KEY_NEW_DEVICE_TEMPLATES] = RemoteNewDeviceTemplateCodec.encodeTemplates(templates)
            }
        }
    }

    suspend fun restoreGrantSnapshots(
        grantSnapshots: Map<RemoteControllerKey, RemoteControllerGrant?>,
        templateSnapshots: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
    ) {
        if (grantSnapshots.isEmpty() && templateSnapshots.isEmpty()) return
        context.remoteControlDataStore.edit { prefs ->
            val specs = currentSpecs()
            if (grantSnapshots.isNotEmpty()) {
                val byKey = readGrants(prefs, specs).associateBy(RemoteControllerGrant::key).toMutableMap()
                for ((key, snapshot) in grantSnapshots) {
                    if (snapshot == null) {
                        byKey.remove(key)
                    } else {
                        byKey[key] = snapshot
                    }
                }
                writeGrants(prefs, byKey.values.toList(), specs)
            }
            if (templateSnapshots.isNotEmpty()) {
                val templates = RemoteNewDeviceTemplateCodec
                    .decodeTemplates(prefs[KEY_NEW_DEVICE_TEMPLATES])
                    .toMutableMap()
                for ((transport, snapshot) in templateSnapshots) {
                    if (snapshot.isEmpty()) {
                        templates.remove(transport)
                    } else {
                        templates[transport] = snapshot
                    }
                }
                prefs[KEY_NEW_DEVICE_TEMPLATES] = RemoteNewDeviceTemplateCodec.encodeTemplates(templates)
            }
        }
    }

    suspend fun clearNewDeviceTemplates() {
        context.remoteControlDataStore.edit { prefs ->
            prefs.remove(KEY_NEW_DEVICE_TEMPLATES)
        }
    }

    suspend fun reconcileControllers(
        transport: RemoteTransport,
        trusted: List<RemoteTrustedController>,
        changedKeyDeviceIds: Set<String>,
        complete: Boolean,
    ): List<RemoteControllerGrant> {
        var inherited = emptyList<RemoteControllerGrant>()
        context.remoteControlDataStore.edit { prefs ->
            val specs = currentSpecs()
            val result = RemoteCommandGrantTable.reconcileCarrierState(
                RemoteCarrierReconcileInput(
                    transport = transport,
                    listening = prefs[KEY_LISTENING] ?: false,
                    trustedControllers = trusted,
                    changedKeyDeviceIds = changedKeyDeviceIds,
                    complete = complete,
                    currentGrants = readGrants(prefs, specs),
                    templatesByTransport = RemoteNewDeviceTemplateCodec.decodeTemplates(
                        prefs[KEY_NEW_DEVICE_TEMPLATES],
                    ),
                    seenControllers = RemoteNewDeviceTemplateCodec.decodeSeen(prefs[KEY_SEEN_CONTROLLERS]),
                    blockedAutoInherit = RemoteNewDeviceTemplateCodec.decodeKeySet(prefs[KEY_BLOCKED_AUTO_INHERIT]),
                    offeredDeviceIds = prefs[KEY_OFFERED_DEVICES].orEmpty(),
                    allSpecs = specs,
                ),
            )
            if (result.changed) {
                writeGrants(prefs, result.grants, specs)
                prefs[KEY_SEEN_CONTROLLERS] = RemoteNewDeviceTemplateCodec.encodeSeen(result.seen)
                prefs[KEY_BLOCKED_AUTO_INHERIT] = RemoteNewDeviceTemplateCodec.encodeKeySet(result.blocked)
                prefs[KEY_OFFERED_DEVICES] = result.offered
                inherited = result.inheritedGrants
            }
        }
        return inherited
    }

    private fun readGrants(prefs: Preferences, specs: List<RemoteVerbSpec>): List<RemoteControllerGrant> {
        val v3Raw = prefs[KEY_GRANTS_V3]
        val v2Raw = prefs[KEY_GRANTS_V2]
        return when {
            !v3Raw.isNullOrBlank() -> RemoteControllerGrantCodec.decodeV3(v3Raw)
            !v2Raw.isNullOrBlank() -> RemoteControllerGrantCodec.decodeV2(v2Raw)
            else -> RemoteControllerGrantCodec.decode(prefs[KEY_GRANTS]).map {
                RemoteCommandGrantTable.migrateLegacyGrant(it, specs)
            }
        }
    }

    private fun writeGrants(
        prefs: MutablePreferences,
        grants: List<RemoteControllerGrant>,
        specs: List<RemoteVerbSpec>,
    ) {
        val normalized = grants.map { grant ->
            grant.copy(classes = RemoteCommandGrantTable.legacyClassSummary(grant.verbs, specs))
        }
        prefs[KEY_GRANTS_V3] = RemoteControllerGrantCodec.encodeV3(normalized)
        // Older builds do not distinguish carriers, so mirror only SERVER grants into v1/v2.
        val serverOnly = normalized.filter { it.transport == RemoteTransport.SERVER }
        prefs[KEY_GRANTS_V2] = RemoteControllerGrantCodec.encodeV2(serverOnly)
        prefs[KEY_GRANTS] = RemoteControllerGrantCodec.encode(serverOnly.filter { it.classes.isNotEmpty() })
    }

    companion object {
        const val STORE_NAME = "remote_control"
        const val VIEW_CONTROL = "control"
        const val VIEW_THIS = "this"
        private val KEY_LISTENING = booleanPreferencesKey("listening")
        private val KEY_GRANTS = stringPreferencesKey("grants_v1")
        private val KEY_GRANTS_V2 = stringPreferencesKey("grants_v2")
        private val KEY_GRANTS_V3 = stringPreferencesKey("grants_v3")
        private val KEY_NEW_DEVICE_TEMPLATES = stringPreferencesKey("new_devices_templates_v1")
        private val KEY_SEEN_CONTROLLERS = stringPreferencesKey("seen_controllers_v1")
        private val KEY_BLOCKED_AUTO_INHERIT = stringSetPreferencesKey("blocked_auto_inherit_v1")
        private val KEY_FIRST_SIGN_IN_PROMPTED = booleanPreferencesKey("first_sign_in_prompted")
        private val KEY_REFUSAL_REOFFER_DISMISSED = booleanPreferencesKey("refusal_reoffer_dismissed")
        private val KEY_OPTED_IN_VIA_PROMPT = booleanPreferencesKey("opted_in_via_prompt")
        private val KEY_OFFERED_DEVICES = stringSetPreferencesKey("offered_devices_v1")
        private val KEY_LAST_VIEW = stringPreferencesKey("external_control_last_view")
        private val KEY_LAST_PICKED_TARGET = stringPreferencesKey("external_control_last_picked_target")
    }
}

/** Versioned JSON form of the grants; a member it cannot read becomes "not granted", never a wider grant. */
internal object RemoteControllerGrantCodec {
    private const val VERSION = 1
    private const val VERSION_V2 = 2
    private const val VERSION_V3 = 3
    private const val KEY_VERSION = "v"
    private const val KEY_GRANTS = "grants"
    private const val KEY_DEVICE_ID = "deviceId"
    private const val KEY_DEVICE_NAME = "deviceName"
    private const val KEY_TRANSPORT = "transport"
    private const val KEY_CLASSES = "classes"
    private const val KEY_VERBS = "verbs"

    fun encode(grants: List<RemoteControllerGrant>): String {
        val list = JsonArray()
        grants.forEach { grant ->
            val classes = JsonObject()
            grant.classes.forEach { (cls, mode) -> classes.addProperty(cls.wire, mode.wire) }
            list.add(
                JsonObject().apply {
                    addProperty(KEY_DEVICE_ID, grant.deviceId)
                    addProperty(KEY_DEVICE_NAME, grant.deviceName)
                    add(KEY_CLASSES, classes)
                },
            )
        }
        return JsonObject().apply {
            addProperty(KEY_VERSION, VERSION)
            add(KEY_GRANTS, list)
        }.toString()
    }

    fun decode(raw: String?): List<RemoteControllerGrant> {
        val root = parse(raw)
        val version = root?.get(KEY_VERSION)?.stringOrNull()?.toIntOrNull()
        val list = (root?.get(KEY_GRANTS) as? JsonArray)?.takeIf { version == VERSION }
        return list?.mapNotNull { (it as? JsonObject)?.let(::decodeGrant) }.orEmpty()
    }

    fun encodeV2(grants: List<RemoteControllerGrant>): String {
        val list = JsonArray()
        grants.forEach { grant ->
            val verbs = JsonObject()
            grant.verbs.forEach { (verb, level) -> verbs.addProperty(verb, level.wire) }
            val classes = JsonObject()
            grant.classes.forEach { (cls, mode) -> classes.addProperty(cls.wire, mode.wire) }
            list.add(
                JsonObject().apply {
                    addProperty(KEY_DEVICE_ID, grant.deviceId)
                    addProperty(KEY_DEVICE_NAME, grant.deviceName)
                    add(KEY_VERBS, verbs)
                    add(KEY_CLASSES, classes)
                },
            )
        }
        return JsonObject().apply {
            addProperty(KEY_VERSION, VERSION_V2)
            add(KEY_GRANTS, list)
        }.toString()
    }

    fun decodeV2(raw: String?): List<RemoteControllerGrant> {
        val root = parse(raw)
        val version = root?.get(KEY_VERSION)?.stringOrNull()?.toIntOrNull()
        val list = (root?.get(KEY_GRANTS) as? JsonArray)?.takeIf { version == VERSION_V2 }
        return list?.mapNotNull { (it as? JsonObject)?.let(::decodeGrantV2) }.orEmpty()
    }

    fun encodeV3(grants: List<RemoteControllerGrant>): String {
        val list = JsonArray()
        grants.forEach { grant ->
            val verbs = JsonObject()
            grant.verbs.forEach { (verb, level) -> verbs.addProperty(verb, level.wire) }
            val classes = JsonObject()
            grant.classes.forEach { (cls, mode) -> classes.addProperty(cls.wire, mode.wire) }
            list.add(
                JsonObject().apply {
                    addProperty(KEY_DEVICE_ID, grant.deviceId)
                    addProperty(KEY_DEVICE_NAME, grant.deviceName)
                    addProperty(KEY_TRANSPORT, grant.transport.wire)
                    add(KEY_VERBS, verbs)
                    add(KEY_CLASSES, classes)
                },
            )
        }
        return JsonObject().apply {
            addProperty(KEY_VERSION, VERSION_V3)
            add(KEY_GRANTS, list)
        }.toString()
    }

    fun decodeV3(raw: String?): List<RemoteControllerGrant> {
        val root = parse(raw)
        val version = root?.get(KEY_VERSION)?.stringOrNull()?.toIntOrNull()
        val list = (root?.get(KEY_GRANTS) as? JsonArray)?.takeIf { version == VERSION_V3 }
        return list?.mapNotNull { (it as? JsonObject)?.let(::decodeGrantV3) }
            ?.associateBy(RemoteControllerGrant::key)?.values?.toList()
            .orEmpty()
    }

    private fun parse(raw: String?): JsonObject? {
        if (raw.isNullOrBlank()) return null
        return try {
            JsonParser.parseString(raw) as? JsonObject
        } catch (e: JsonParseException) {
            Timber.w(e, "Remote-control grants unreadable; treating as none")
            null
        }
    }

    private fun decodeGrant(item: JsonObject): RemoteControllerGrant? {
        val deviceId = item.get(KEY_DEVICE_ID)?.stringOrNull() ?: return null
        val name = item.get(KEY_DEVICE_NAME)?.stringOrNull() ?: deviceId
        val classes = (item.get(KEY_CLASSES) as? JsonObject)?.entrySet().orEmpty().mapNotNull { (key, value) ->
            RemoteRiskClass.fromWire(key)?.let { it to RemoteConsentMode.fromWire(value.stringOrNull()) }
        }.toMap()
        return RemoteControllerGrant(deviceId, name, classes)
    }

    private fun decodeGrantV2(item: JsonObject): RemoteControllerGrant? {
        val deviceId = item.get(KEY_DEVICE_ID)?.stringOrNull() ?: return null
        val name = item.get(KEY_DEVICE_NAME)?.stringOrNull() ?: deviceId
        val verbs = (item.get(KEY_VERBS) as? JsonObject)?.entrySet().orEmpty().associate { (key, value) ->
            key to RemoteAccessLevel.fromWire(value.stringOrNull())
        }
        val classes = (item.get(KEY_CLASSES) as? JsonObject)?.entrySet().orEmpty().mapNotNull { (key, value) ->
            RemoteRiskClass.fromWire(key)?.let { it to RemoteConsentMode.fromWire(value.stringOrNull()) }
        }.toMap()
        return RemoteControllerGrant(deviceId, name, classes, verbs)
    }

    private fun decodeGrantV3(item: JsonObject): RemoteControllerGrant? {
        val deviceId = item.get(KEY_DEVICE_ID)?.stringOrNull()
        val transport = RemoteTransport.fromWire(item.get(KEY_TRANSPORT)?.stringOrNull())
        if (deviceId == null || transport == null) return null
        val name = item.get(KEY_DEVICE_NAME)?.stringOrNull() ?: deviceId
        val verbs = (item.get(KEY_VERBS) as? JsonObject)?.entrySet().orEmpty().associate { (key, value) ->
            key to RemoteAccessLevel.fromWire(value.stringOrNull())
        }
        val classes = (item.get(KEY_CLASSES) as? JsonObject)?.entrySet().orEmpty().mapNotNull { (key, value) ->
            RemoteRiskClass.fromWire(key)?.let { it to RemoteConsentMode.fromWire(value.stringOrNull()) }
        }.toMap()
        return RemoteControllerGrant(deviceId, name, classes, verbs, transport)
    }

    private fun JsonElement.stringOrNull(): String? =
        if (isJsonPrimitive && !asJsonPrimitive.isBoolean) asString else null
}

/** Local per-carrier template and first-seen trust codecs; unreadable entries fail closed (rule 9). */
internal object RemoteNewDeviceTemplateCodec {
    private const val VERSION = 1
    private const val KEY_VERSION = "v"
    private const val KEY_TEMPLATES = "templates"
    private const val KEY_SEEN = "seen"
    private const val SEP = ":"

    fun encodeTemplates(templates: Map<RemoteTransport, Map<String, RemoteAccessLevel>>): String {
        val map = JsonObject()
        templates.forEach { (transport, verbs) ->
            if (verbs.isEmpty()) return@forEach
            val verbObj = JsonObject()
            verbs.forEach { (verb, level) -> verbObj.addProperty(verb, level.wire) }
            map.add(transport.wire, verbObj)
        }
        return JsonObject().apply {
            addProperty(KEY_VERSION, VERSION)
            add(KEY_TEMPLATES, map)
        }.toString()
    }

    fun decodeTemplates(raw: String?): Map<RemoteTransport, Map<String, RemoteAccessLevel>> {
        val root = parseObject(raw)
        val version = root?.get(KEY_VERSION)?.stringOrNull()?.toIntOrNull()
        val obj = (root?.get(KEY_TEMPLATES) as? JsonObject)?.takeIf { version == VERSION } ?: return emptyMap()
        val result = LinkedHashMap<RemoteTransport, Map<String, RemoteAccessLevel>>()
        obj.entrySet().forEach { (transportWire, value) ->
            val transport = RemoteTransport.fromWire(transportWire) ?: return@forEach
            val verbObj = value as? JsonObject ?: return@forEach
            val verbs = verbObj.entrySet().associate { (verb, levelEl) ->
                verb to RemoteAccessLevel.fromWire(levelEl.stringOrNull())
            }
            if (verbs.values.any { it != RemoteAccessLevel.NO_ACCESS }) {
                result[transport] = verbs
            }
        }
        return result
    }

    fun encodeSeen(seen: Map<RemoteControllerKey, String>): String {
        val map = JsonObject()
        seen.forEach { (key, e2eKey) ->
            if (e2eKey.isNotBlank()) map.addProperty(encodeKey(key), e2eKey)
        }
        return JsonObject().apply {
            addProperty(KEY_VERSION, VERSION)
            add(KEY_SEEN, map)
        }.toString()
    }

    fun decodeSeen(raw: String?): Map<RemoteControllerKey, String> {
        val root = parseObject(raw)
        val version = root?.get(KEY_VERSION)?.stringOrNull()?.toIntOrNull()
        val obj = (root?.get(KEY_SEEN) as? JsonObject)?.takeIf { version == VERSION } ?: return emptyMap()
        val result = LinkedHashMap<RemoteControllerKey, String>()
        obj.entrySet().forEach { (token, value) ->
            val key = decodeKey(token) ?: return@forEach
            val e2eKey = value.stringOrNull()?.takeIf(String::isNotBlank) ?: return@forEach
            result[key] = e2eKey
        }
        return result
    }

    fun encodeKeySet(keys: Set<RemoteControllerKey>): Set<String> = keys.mapTo(LinkedHashSet(), ::encodeKey)

    fun decodeKeySet(raw: Set<String>?): Set<RemoteControllerKey> =
        raw.orEmpty().mapNotNullTo(LinkedHashSet(), ::decodeKey)

    private fun encodeKey(key: RemoteControllerKey): String = "${key.transport.wire}$SEP${key.deviceId}"

    private fun decodeKey(token: String): RemoteControllerKey? {
        val sepIndex = token.indexOf(SEP)
        if (sepIndex <= 0 || sepIndex >= token.lastIndex) return null
        val transport = RemoteTransport.fromWire(token.substring(0, sepIndex))
        val deviceId = token.substring(sepIndex + 1)
        return transport?.let { RemoteControllerKey(deviceId, it) }
    }

    private fun parseObject(raw: String?): JsonObject? {
        if (raw.isNullOrBlank()) return null
        return try {
            JsonParser.parseString(raw) as? JsonObject
        } catch (e: JsonParseException) {
            Timber.w(e, "Remote-control new-devices template unreadable; treating as no-access")
            null
        }
    }

    private fun JsonElement.stringOrNull(): String? =
        if (isJsonPrimitive && !asJsonPrimitive.isBoolean) asString else null
}
