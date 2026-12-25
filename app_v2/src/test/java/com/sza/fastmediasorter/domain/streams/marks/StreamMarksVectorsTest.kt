package com.sza.fastmediasorter.domain.streams.marks

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rung 1 of STREAM-MARKS-SYNC: the catalog's `vectors/sza-stream-marks-v1/`, copied byte for byte. `server.json` is
 * replayed by the exchange client that sends its frames.
 */
class StreamMarksVectorsTest {

    @Test
    fun `identity - every address has the identity, the id and the verdict of the vectors`() {
        cases("identity").forEach { case ->
            val address = case.get("address").asString
            val verdict = StreamMarkAddress.verdictOf(address)

            assertEquals(address, case.get("verdict").asString, verdict.name.lowercase())
            if (verdict == StreamMarkAddress.Verdict.OK) {
                val identity = StreamMarkAddress.identityOf(address)
                assertEquals(address, case.get("identity").asString, identity)
                assertEquals(address, case.get("id").asString, StreamMarkAddress.idOf(identity))
            }
        }
    }

    @Test
    fun `reading - every text gets its verdict and leaves the channels of the vectors`() {
        cases("reading").forEach { case ->
            val name = case.get("name").asString
            val read = StreamMarksReader.read(case.get("text").asString.toByteArray(Charsets.UTF_8))

            when (case.get("verdict").asString) {
                "accept" -> assertEquals(name, text(case.get("state")), text((read as StreamMarksRead.Accepted).state))
                "newer" -> assertEquals(name, StreamMarksRead.Newer, read)
                else -> assertEquals(name, StreamMarksRead.Skipped, read)
            }
        }
    }

    @Test
    fun `merge - any order of the documents, once or twice, gives the state of the vectors`() {
        cases("merge").forEach { case ->
            val name = case.get("name").asString
            val states = case.getAsJsonArray("files").map(::stateOf)

            permutations(states).forEach { order ->
                assertEquals(name, text(case.get("state")), text(StreamMarksMerge.merge(order)))
                assertEquals(name, text(case.get("state")), text(StreamMarksMerge.merge(order + order)))
            }
        }
    }

    @Test
    fun `changes - the person's changes and joining give the state of the vectors`() {
        cases("changes").forEach { case ->
            val shown = case.objectOrNull("shown")
            val screen = case.getAsJsonObject("screen")
            val result = StreamMarksChanges.apply(
                StreamMarksObservation(
                    state = stateOf(case.get("state")),
                    shown = shown?.let { ShownMarks(texts(it.get("pins")), texts(it.get("favorites"))) },
                    screen = StreamMarksScreen(details(screen.get("pins")), details(screen.get("favorites"))),
                    notShowable = texts(case.get("unavailable")).map(StreamMarkAddress::identityOf).toSet(),
                    joining = case.objectOrNull("joining")?.let(::stateOf),
                    now = case.get("now").asLong,
                    installId = case.get("installId").asString,
                ),
            )

            assertEquals(case.get("name").asString, text(case.get("result")), text(result))
        }
    }

    @Test
    fun `lists - the pins topmost first and the favourites`() {
        cases("lists").forEach { case ->
            val name = case.get("name").asString
            val state = stateOf(case.get("state"))
            val addresses = { identities: List<String> -> identities.map { state.channels.getValue(it).details.url } }

            assertEquals(name, texts(case.get("pins")), addresses(StreamMarksLists.pins(state)))
            assertEquals(name, texts(case.get("favorites")), addresses(StreamMarksLists.favorites(state)))
        }
    }

    @Test
    fun `upkeep - a writer over the bound drops the oldest removal first`() {
        val upkeep = suite("upkeep")
        upkeep.getAsJsonArray("bounds").map(JsonElement::getAsJsonObject).forEach { case ->
            val name = case.get("name").asString
            val fitted = StreamMarksUpkeep.fit(stateOf(case.get("state")), WRITER, case.get("maxChannels").asInt)

            if (case.get("written").isJsonNull) {
                assertNull(name, fitted)
            } else {
                assertEquals(name, text(case.get("written")), text(requireNotNull(fitted)))
            }
        }
    }

    @Test
    fun `upkeep - only an old file that says nothing new is dead`() {
        val upkeep = suite("upkeep")
        upkeep.getAsJsonArray("deadFiles").map(JsonElement::getAsJsonObject).forEach { case ->
            val foreign = StreamMarksReader.read(case.get("file").toString().toByteArray(Charsets.UTF_8))
            val age = case.get("ageDays").asLong * DAY_MILLIS

            assertEquals(
                case.get("name").asString,
                case.get("delete").asBoolean,
                StreamMarksUpkeep.isDead(age, foreign, stateOf(case.get("own"))),
            )
        }
    }

    @Test
    fun `a written document reads back to the same state and to the same bytes`() {
        cases("merge").forEach { case ->
            val state = stateOf(case.get("state"))
            val read = StreamMarksReader.read(WRITER.write(state)) as StreamMarksRead.Accepted

            assertEquals(state, read.state)
            assertTrue(WRITER.write(state).contentEquals(WRITER.write(read.state)))
        }
    }

    private fun suite(name: String): JsonObject {
        val resource = "stream-marks/sza-stream-marks-v1/$name.json"
        val text = requireNotNull(javaClass.classLoader?.getResource(resource)) { "missing $resource" }.readText()
        return JsonParser.parseString(text).asJsonObject
    }

    private fun cases(name: String): List<JsonObject> =
        suite(name).getAsJsonArray("cases").map(JsonElement::getAsJsonObject).also { assertTrue(it.isNotEmpty()) }

    // A state of the vectors is a document without its head, so the reader under test reads it.
    private fun stateOf(json: JsonElement): StreamMarksState {
        val document = json.asJsonObject.deepCopy().apply {
            addProperty("format", "sza-stream-marks")
            add("version", JsonParser.parseString("""{"major":1,"minor":0}"""))
            addProperty("installId", INSTALL_ID)
            addProperty("producer", "vectors")
        }
        val read = StreamMarksReader.read(document.toString().toByteArray(Charsets.UTF_8))
        return (read as StreamMarksRead.Accepted).state
    }

    private fun text(state: StreamMarksState): String = text(JsonParser.parseString(String(WRITER.write(state))))

    // Only the members of a state count, in the order the vectors write them.
    private fun text(json: JsonElement): String =
        listOf("channels", "order").joinToString("\n") { json.asJsonObject.get(it)?.toString().orEmpty() }

    private fun texts(json: JsonElement?): List<String> =
        json?.takeIf(JsonElement::isJsonArray)?.asJsonArray?.map(JsonElement::getAsString).orEmpty()

    private fun details(json: JsonElement): List<ChannelDetails> = json.asJsonArray.map { item ->
        val row = item.asJsonObject
        ChannelDetails(row.get("url").asString, row.get("title").asString, row.get("mediaKind")?.asString)
    }

    private fun JsonObject.objectOrNull(key: String): JsonObject? =
        get(key)?.takeIf(JsonElement::isJsonObject)?.asJsonObject

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) {
            listOf(items)
        } else {
            items.indices.flatMap { at ->
                permutations(items.filterIndexed { index, _ -> index != at }).map { listOf(items[at]) + it }
            }
        }

    private companion object {
        const val INSTALL_ID = "11111111-1111-4111-8111-111111111111"
        const val DAY_MILLIS = 86_400_000L
        val WRITER = StreamMarksWriter(INSTALL_ID, "vectors")
    }
}
