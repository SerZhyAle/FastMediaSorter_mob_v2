package com.sza.fastmediasorter.wear.data.repository

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import com.sza.fastmediasorter.wear.data.exchange.WearBroadcastPassStore
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S1708: JSON file-backed implementation of [WearStreamChannelRepository].
 * Stores channels atomically in `filesDir/streams/channels.json`.
 */
@Singleton
class WearStreamChannelRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
    private val passStore: WearBroadcastPassStore
) : WearStreamChannelRepository {

    private val dir: File get() = File(context.filesDir, "streams")
    private val channelsFile: File get() = File(dir, "channels.json")

    // S4942: nothing is read in the constructor - the file runs to megabytes and Hilt builds this class
    // on the main thread while injecting MainActivity. Null until the first collector or write fills it.
    private val _channelsFlow = MutableStateFlow<List<WearStreamChannel>?>(null)
    private val firstLoad = Mutex()

    override suspend fun getAllChannels(): List<WearStreamChannel> = withContext(Dispatchers.IO) {
        val channels = readChannelsFromFile()
        _channelsFlow.value = channels
        channels
    }

    // S4942: the unloaded null is filtered out, so a collector's first value is the stored list - the
    // streams screen reads an empty first value as "no catalog yet" and downloads one.
    override fun observeChannels(): Flow<List<WearStreamChannel>> = _channelsFlow
        .onStart { loadStoredChannels() }
        .filterNotNull()

    override suspend fun saveChannels(channels: List<WearStreamChannel>) = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val type = object : TypeToken<List<WearStreamChannel>>() {}.type
        val json = gson.toJson(channels, type)
        writeAtomically(channelsFile, json.toByteArray(Charsets.UTF_8))
        _channelsFlow.value = channels
        Timber.d("WearStreamChannelRepository: Saved ${channels.size} channels")
        // S4261: a removed or replaced broadcast channel must not leave its pass on the watch.
        passStore.retainOnly(channels.filter { it.hasBroadcast == true }.mapTo(HashSet()) { it.url })
    }

    override suspend fun upsertChannel(channel: WearStreamChannel): Boolean {
        val current = withContext(Dispatchers.IO) { readChannelsFromFile() }
        val existingIndex = current.indexOfFirst { it.url == channel.url }
        val added = existingIndex < 0
        val updated = if (added) {
            current + channel
        } else {
            current.toMutableList().also { it[existingIndex] = channel }
        }
        saveChannels(updated)
        return added
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        if (channelsFile.exists()) {
            channelsFile.delete()
        }
        _channelsFlow.value = emptyList()
        passStore.retainOnly(emptySet())
    }

    /** One read however many collectors arrive first; a write landing meanwhile keeps its newer value. */
    private suspend fun loadStoredChannels() {
        firstLoad.withLock {
            if (_channelsFlow.value == null) {
                val stored = withContext(Dispatchers.IO) { readChannelsFromFile() }
                Timber.d("S4942: ${stored.size} stored channels loaded for the first collector")
                _channelsFlow.compareAndSet(null, stored)
            }
        }
    }

    // S4942: parsed straight from the reader - holding the whole file as a string first cost more than
    // the parse itself on the watch.
    private fun readChannelsFromFile(): List<WearStreamChannel> {
        val file = channelsFile
        if (!file.isFile) return emptyList()
        return try {
            val type = object : TypeToken<List<WearStreamChannel>>() {}.type
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                gson.fromJson<List<WearStreamChannel>>(reader, type)
            } ?: emptyList()
        } catch (e: IOException) {
            Timber.w(e, "WearStreamChannelRepository: Failed to read channels from file")
            emptyList()
        } catch (e: JsonParseException) {
            Timber.w(e, "WearStreamChannelRepository: Failed to read channels from file")
            emptyList()
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }
}
