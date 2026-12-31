package com.sza.fastmediasorter.data.remotecontrol

import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionOutcome
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRecord
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The `ask-lock-screen` toggle and the answered-questions history of REMOTE-CONTROL rule 30. A file of its own,
 * excluded from backup and device transfer and outside the settings DataStore, so neither an imported settings
 * file nor a restore can switch lock-screen answering on.
 */
@Singleton
class DeviceQuestionStore @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val io: CoroutineDispatcher,
) : DeviceQuestionRepository {
    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val mutex = Mutex()
    private val allow = MutableStateFlow<Boolean?>(null)
    private val records = MutableStateFlow<List<DeviceQuestionRecord>?>(null)

    override val allowLockScreen: Flow<Boolean> = allow.onStart { load() }.filterNotNull()
    override val history: Flow<List<DeviceQuestionRecord>> = records.onStart { load() }.filterNotNull()

    override suspend fun setAllowLockScreen(allowed: Boolean) {
        load()
        mutex.withLock {
            withContext(io) { prefs.edit().putBoolean(KEY_ALLOW, allowed).apply() }
            allow.value = allowed
        }
    }

    override suspend fun append(record: DeviceQuestionRecord) {
        load()
        mutex.withLock {
            val kept = (listOf(record) + records.value.orEmpty()).take(MAX_RECORDS)
            withContext(io) { prefs.edit().putString(KEY_HISTORY, encode(kept)).apply() }
            records.value = kept
        }
    }

    override suspend fun clear() {
        mutex.withLock {
            withContext(io) { prefs.edit().clear().apply() }
            allow.value = false
            records.value = emptyList()
        }
    }

    private suspend fun load() {
        if (records.value != null) return
        mutex.withLock {
            if (records.value == null) {
                val stored = withContext(io) {
                    prefs.getBoolean(KEY_ALLOW, false) to decode(prefs.getString(KEY_HISTORY, null))
                }
                allow.value = stored.first
                records.value = stored.second
            }
        }
    }

    private fun encode(list: List<DeviceQuestionRecord>): String = JSONArray().apply {
        list.forEach { record ->
            put(
                JSONObject()
                    .put(KEY_TIME, record.timeMillis)
                    .put(KEY_SENDER, record.senderName)
                    .put(KEY_PRODUCT, record.senderProduct ?: JSONObject.NULL)
                    .put(KEY_QUESTION, record.question)
                    .put(KEY_OUTCOME, record.outcome.wire)
                    .put(KEY_ANSWER, record.answer ?: JSONObject.NULL),
            )
        }
    }.toString()

    private fun decode(text: String?): List<DeviceQuestionRecord> {
        if (text.isNullOrEmpty()) return emptyList()
        return try {
            val array = JSONArray(text)
            (0 until array.length()).mapNotNull { index -> record(array.getJSONObject(index)) }
        } catch (error: JSONException) {
            Timber.w(error, "DeviceQuestionStore: unreadable history dropped")
            emptyList()
        }
    }

    private fun record(json: JSONObject): DeviceQuestionRecord? {
        val outcome = DeviceQuestionOutcome.entries.firstOrNull { it.wire == json.optString(KEY_OUTCOME) }
        return outcome?.let {
            DeviceQuestionRecord(
                timeMillis = json.optLong(KEY_TIME),
                senderName = json.optString(KEY_SENDER),
                senderProduct = json.optString(KEY_PRODUCT).takeUnless { json.isNull(KEY_PRODUCT) },
                question = json.optString(KEY_QUESTION),
                outcome = it,
                answer = json.optString(KEY_ANSWER).takeUnless { json.isNull(KEY_ANSWER) },
            )
        }
    }

    companion object {
        /** Named in `backup_rules.xml` and `data_extraction_rules.xml`; rename all three together. */
        const val PREFS_NAME = "device_questions_v1"
        const val MAX_RECORDS = 100
        private const val KEY_ALLOW = "ask_lock_screen"
        private const val KEY_HISTORY = "history"
        private const val KEY_TIME = "t"
        private const val KEY_SENDER = "from"
        private const val KEY_PRODUCT = "product"
        private const val KEY_QUESTION = "q"
        private const val KEY_OUTCOME = "outcome"
        private const val KEY_ANSWER = "answer"
    }
}
