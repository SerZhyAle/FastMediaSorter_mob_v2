package com.sza.fastmediasorter.domain.streams.marks

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.nio.ByteBuffer

/** What a reader makes of one document (rule 22). A skipped or a newer one is never deleted. */
sealed interface StreamMarksRead {

    data class Accepted(val installId: String, val minor: Long, val state: StreamMarksState) : StreamMarksRead

    /** Written by a newer version of a program: this one must be updated to see that part of the list. */
    data object Newer : StreamMarksRead

    data object Skipped : StreamMarksRead
}

/** The names and bounds of one document (section 3 and rule 10). */
internal object StreamMarksWire {
    const val FORMAT = "sza-stream-marks"
    const val MAJOR = 1L
    const val MINOR = 0L
    const val MAX_DOCUMENT_BYTES = 1_048_576
    const val MAX_CHANNELS = 2_000
    const val MAX_TITLE_LENGTH = 1_024
    const val MAX_AT = 9_007_199_254_740_990L

    const val KEY_FORMAT = "format"
    const val KEY_VERSION = "version"
    const val KEY_MAJOR = "major"
    const val KEY_MINOR = "minor"
    const val KEY_INSTALL_ID = "installId"
    const val KEY_PRODUCER = "producer"
    const val KEY_WRITTEN_AT = "writtenAt"
    const val KEY_CHANNELS = "channels"
    const val KEY_ORDER = "order"
    const val KEY_IDS = "ids"
    const val KEY_URL = "url"
    const val KEY_TITLE = "title"
    const val KEY_MEDIA_KIND = "mediaKind"
    const val KEY_PIN = "pin"
    const val KEY_FAVORITE = "favorite"
    const val KEY_ON = "on"
    const val KEY_AT = "at"
    const val KEY_BY = "by"

    val MEDIA_KINDS = setOf("audio", "video", "rtsp")
    val INSTALL_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    val CHANNEL_ID = Regex("[A-Za-z0-9_-]{22}")
}

/** Reads one document by rules 5 to 10 and 22. */
object StreamMarksReader {

    /** [isPublished] is the answer [StreamMarkAddress.verdictOf] asks for. */
    fun read(bytes: ByteArray, isPublished: (String) -> Boolean = { false }): StreamMarksRead {
        val root = if (bytes.size > StreamMarksWire.MAX_DOCUMENT_BYTES) null else rootOf(bytes)
        val version = root?.objectAt(StreamMarksWire.KEY_VERSION)
        val major = version?.longAt(StreamMarksWire.KEY_MAJOR) ?: 0L
        val minor = version?.longAt(StreamMarksWire.KEY_MINOR)
        return when {
            root == null || root.stringAt(StreamMarksWire.KEY_FORMAT) != StreamMarksWire.FORMAT || major < 1L ->
                StreamMarksRead.Skipped
            major > StreamMarksWire.MAJOR -> StreamMarksRead.Newer
            minor == null -> StreamMarksRead.Skipped
            else -> acceptedOf(root, minor, isPublished) ?: StreamMarksRead.Skipped
        }
    }

    // A byte that is no UTF-8 and anything after the object make the whole text no document at all.
    private fun rootOf(bytes: ByteArray): JsonObject? = runCatching {
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix(BYTE_ORDER_MARK)
        JsonReader(StringReader(text)).use { reader ->
            reader.strictness = Strictness.STRICT
            val root = JsonParser.parseReader(reader)
            root.takeIf { it.isJsonObject && reader.peek() == JsonToken.END_DOCUMENT }?.asJsonObject
        }
    }.getOrNull()

    private fun acceptedOf(
        root: JsonObject,
        minor: Long,
        isPublished: (String) -> Boolean,
    ): StreamMarksRead.Accepted? {
        val installId = root.stringAt(StreamMarksWire.KEY_INSTALL_ID)?.takeIf(StreamMarksWire.INSTALL_ID::matches)
        val channels = root.arrayAt(StreamMarksWire.KEY_CHANNELS)?.takeIf { it.size() <= StreamMarksWire.MAX_CHANNELS }
        return if (installId == null || channels == null || root.stringAt(StreamMarksWire.KEY_PRODUCER) == null) {
            null
        } else {
            StreamMarksRead.Accepted(installId, minor, stateOf(root, isPublished))
        }
    }

    internal fun stateOf(json: JsonObject, isPublished: (String) -> Boolean): StreamMarksState = StreamMarksState(
        channels = channelsOf(json.arrayAt(StreamMarksWire.KEY_CHANNELS) ?: JsonArray(), isPublished),
        order = orderOf(json.objectAt(StreamMarksWire.KEY_ORDER)),
    )

    // Two channel objects of one identity are merged as if they came from two documents (rule 7).
    private fun channelsOf(items: JsonArray, isPublished: (String) -> Boolean): Map<String, MarkedChannel> {
        val channels = sortedMapOf<String, MarkedChannel>()
        items.mapNotNull { channelOf(it, isPublished) }.forEach { channel ->
            val identity = StreamMarkAddress.identityOf(channel.details.url)
            val known = channels[identity]
            channels[identity] = if (known == null) channel else StreamMarksMerge.merge(known, channel)
        }
        return channels
    }

    private fun channelOf(item: JsonElement, isPublished: (String) -> Boolean): MarkedChannel? {
        val json = if (item.isJsonObject) item.asJsonObject else JsonObject()
        val url = json.stringAt(StreamMarksWire.KEY_URL).orEmpty()
        val pin = registerOf(json.objectAt(StreamMarksWire.KEY_PIN))
        val favorite = registerOf(json.objectAt(StreamMarksWire.KEY_FAVORITE))
        val travels = StreamMarkAddress.verdictOf(url, isPublished) == StreamMarkAddress.Verdict.OK
        return if (travels && (pin != null || favorite != null)) {
            MarkedChannel(detailsOf(json, url), pin, favorite)
        } else {
            null
        }
    }

    private fun detailsOf(json: JsonObject, url: String): ChannelDetails {
        val title = json.stringAt(StreamMarksWire.KEY_TITLE)?.takeUnless(String::isBlank)
        return ChannelDetails(
            url = url,
            title = title?.take(StreamMarksWire.MAX_TITLE_LENGTH) ?: StreamMarkAddress.hostOf(url),
            mediaKind = json.stringAt(StreamMarksWire.KEY_MEDIA_KIND)?.takeIf(StreamMarksWire.MEDIA_KINDS::contains),
        )
    }

    private fun registerOf(json: JsonObject?): MarkRegister? {
        val at = json?.stampTime()
        val by = json?.stampWriter()
        val on = json?.booleanAt(StreamMarksWire.KEY_ON)
        return if (at == null || by == null || on == null) null else MarkRegister(on, at, by)
    }

    // One id that is no text voids the order; one of another shape or repeated is only left out.
    private fun orderOf(json: JsonObject?): PinOrder? {
        val at = json?.stampTime()
        val by = json?.stampWriter()
        val ids = json?.arrayAt(StreamMarksWire.KEY_IDS)
            ?.takeIf { ids -> ids.size() <= StreamMarksWire.MAX_CHANNELS && ids.all { it.isText() } }
            ?.map { it.asString }
        return if (at == null || by == null || ids == null) {
            null
        } else {
            PinOrder(at, by, ids.filter(StreamMarksWire.CHANNEL_ID::matches).distinct())
        }
    }

    private fun JsonObject.stampTime(): Long? =
        longAt(StreamMarksWire.KEY_AT)?.takeIf { it in 0L..StreamMarksWire.MAX_AT }

    private fun JsonObject.stampWriter(): String? =
        stringAt(StreamMarksWire.KEY_BY)?.takeIf(StreamMarksWire.INSTALL_ID::matches)

    private const val BYTE_ORDER_MARK = "\uFEFF"
}

/** Writes the documents of one installation; one state always gives the same bytes, [writtenAt] aside. */
class StreamMarksWriter(
    private val installId: String,
    private val producer: String,
    private val writtenAt: String? = null,
) {

    fun write(state: StreamMarksState): ByteArray = JsonObject().apply {
        addProperty(StreamMarksWire.KEY_FORMAT, StreamMarksWire.FORMAT)
        add(
            StreamMarksWire.KEY_VERSION,
            JsonObject().apply {
                addProperty(StreamMarksWire.KEY_MAJOR, StreamMarksWire.MAJOR)
                addProperty(StreamMarksWire.KEY_MINOR, StreamMarksWire.MINOR)
            },
        )
        addProperty(StreamMarksWire.KEY_INSTALL_ID, installId)
        addProperty(StreamMarksWire.KEY_PRODUCER, producer)
        writtenAt?.let { addProperty(StreamMarksWire.KEY_WRITTEN_AT, it) }
        StreamMarksStateJson.write(state).entrySet().forEach { (name, value) -> add(name, value) }
    }.toString().toByteArray(Charsets.UTF_8)

    /** What one channel adds to a document, the comma before it included. */
    fun sizeOf(channel: MarkedChannel): Int =
        StreamMarksStateJson.write(channel).toString().toByteArray(Charsets.UTF_8).size + 1
}

/** The state without the head of a document: what the private record of an installation keeps. */
internal object StreamMarksStateJson {

    fun write(state: StreamMarksState): JsonObject = JsonObject().apply {
        val channels = JsonArray()
        state.channels.toSortedMap().values.forEach { channels.add(write(it)) }
        add(StreamMarksWire.KEY_CHANNELS, channels)
        state.order?.let { add(StreamMarksWire.KEY_ORDER, write(it)) }
    }

    fun write(channel: MarkedChannel): JsonObject = JsonObject().apply {
        addProperty(StreamMarksWire.KEY_URL, channel.details.url)
        addProperty(StreamMarksWire.KEY_TITLE, channel.details.title.take(StreamMarksWire.MAX_TITLE_LENGTH))
        channel.details.mediaKind?.let { addProperty(StreamMarksWire.KEY_MEDIA_KIND, it) }
        channel.pin?.let { add(StreamMarksWire.KEY_PIN, write(it)) }
        channel.favorite?.let { add(StreamMarksWire.KEY_FAVORITE, write(it)) }
    }

    /** Everything in the record was judged when it got there, so no address is private here. */
    fun read(json: JsonObject): StreamMarksState = StreamMarksReader.stateOf(json) { true }

    private fun write(register: MarkRegister): JsonObject = JsonObject().apply {
        addProperty(StreamMarksWire.KEY_ON, register.on)
        addProperty(StreamMarksWire.KEY_AT, register.at)
        addProperty(StreamMarksWire.KEY_BY, register.by)
    }

    private fun write(order: PinOrder): JsonObject = JsonObject().apply {
        val ids = JsonArray()
        order.ids.forEach { ids.add(it) }
        addProperty(StreamMarksWire.KEY_AT, order.at)
        addProperty(StreamMarksWire.KEY_BY, order.by)
        add(StreamMarksWire.KEY_IDS, ids)
    }
}

internal fun JsonElement.isText(): Boolean = isJsonPrimitive && asJsonPrimitive.isString

internal fun JsonObject.stringAt(key: String): String? = get(key)?.takeIf { it.isText() }?.asString

internal fun JsonObject.objectAt(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject

internal fun JsonObject.arrayAt(key: String): JsonArray? = get(key)?.takeIf { it.isJsonArray }?.asJsonArray

internal fun JsonObject.booleanAt(key: String): Boolean? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

// `100.0` and `1e2` are numbers of JSON and no integers of the contract, so the text decides.
internal fun JsonObject.longAt(key: String): Long? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toLongOrNull()
