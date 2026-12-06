package com.sza.fastmediasorter.data.remotecontrol

import android.content.Context
import android.util.AtomicFile
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSentCommand
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSentCommandRepository
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Under noBackupFilesDir, like the target's command log: the record never leaves the phone through a backup. */
@Singleton
class RemoteSentCommandStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : RemoteSentCommandRepository {
    private val file by lazy { AtomicFile(File(context.noBackupFilesDir, SENT_FILE)) }
    private val mutex = Mutex()
    private var loaded = false
    private val cache = MutableStateFlow<List<RemoteSentCommand>>(emptyList())
    override val entries: Flow<List<RemoteSentCommand>> = cache.asStateFlow()

    override suspend fun refresh() = locked { ensureLoaded() }

    override suspend fun add(command: RemoteSentCommand) = locked {
        ensureLoaded()
        publish((cache.value + command).takeLast(MAX_ENTRIES))
    }

    override suspend fun resolve(requestId: String, status: String, reason: String?) = locked {
        ensureLoaded()
        publish(cache.value.map { if (it.requestId == requestId) it.copy(status = status, reason = reason) else it })
    }

    private suspend fun <T> locked(block: () -> T): T = withContext(ioDispatcher) { mutex.withLock { block() } }

    private fun ensureLoaded() {
        if (loaded) return
        cache.value = load()
        loaded = true
    }

    private fun publish(next: List<RemoteSentCommand>) {
        cache.value = next
        save(next)
    }

    private fun load(): List<RemoteSentCommand> = try {
        val array = JSONArray(file.readFully().decodeToString())
        (0 until array.length()).map { fromJson(array.getJSONObject(it)) }
    } catch (_: FileNotFoundException) {
        emptyList()
    } catch (e: JSONException) {
        Timber.w(e, "Sent-command record unreadable; starting empty")
        emptyList()
    }

    private fun save(entries: List<RemoteSentCommand>) {
        val array = JSONArray()
        entries.forEach { array.put(toJson(it)) }
        var stream: FileOutputStream? = null
        try {
            stream = file.startWrite()
            stream.write(array.toString().encodeToByteArray())
            file.finishWrite(stream)
        } catch (e: IOException) {
            stream?.let(file::failWrite)
            Timber.w(e, "Sent-command record not written")
        }
    }

    private fun toJson(entry: RemoteSentCommand): JSONObject = JSONObject()
        .put(KEY_ID, entry.requestId)
        .put(KEY_TIME, entry.timeMillis)
        .put(KEY_DEVICE, entry.targetDeviceId)
        .put(KEY_NAME, entry.targetName)
        .put(KEY_VERB, entry.verb)
        .put(KEY_SUMMARY, entry.summary)
        .put(KEY_STATUS, entry.status)
        .put(KEY_REASON, entry.reason ?: JSONObject.NULL)
        .put(KEY_TRANSPORT, entry.transport.name)

    // A request still pending when the process ended has nobody left waiting for it, so it reads as unanswered.
    private fun fromJson(json: JSONObject): RemoteSentCommand {
        val status = json.optString(KEY_STATUS)
        val lost = status == RemoteSentCommand.STATUS_PENDING
        return RemoteSentCommand(
            requestId = json.optString(KEY_ID),
            timeMillis = json.optLong(KEY_TIME),
            targetDeviceId = json.optString(KEY_DEVICE),
            targetName = json.optString(KEY_NAME),
            verb = json.optString(KEY_VERB),
            summary = json.optString(KEY_SUMMARY),
            status = if (lost) RemoteCommandAnswer.STATUS_FAILED else status,
            reason = when {
                lost -> RemoteSentCommand.REASON_TIMEOUT
                json.isNull(KEY_REASON) -> null
                else -> json.optString(KEY_REASON)
            },
            // A line written before the Drive carrier existed went over the server.
            transport = RemoteTransport.entries.firstOrNull { it.name == json.optString(KEY_TRANSPORT) }
                ?: RemoteTransport.SERVER,
        )
    }

    private companion object {
        const val SENT_FILE = "remote_command_sent.json"
        const val MAX_ENTRIES = 100
        const val KEY_ID = "id"
        const val KEY_TIME = "t"
        const val KEY_DEVICE = "d"
        const val KEY_NAME = "n"
        const val KEY_VERB = "v"
        const val KEY_SUMMARY = "sum"
        const val KEY_STATUS = "s"
        const val KEY_REASON = "why"
        const val KEY_TRANSPORT = "tr"
    }
}
