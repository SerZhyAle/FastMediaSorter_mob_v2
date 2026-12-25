package com.sza.fastmediasorter.domain.streams.marks

/*
 * The values of STREAM-MARKS-SYNC 1.0. This directory is compiled by the phone and by the watch, so nothing in it may
 * depend on Android, on a product class or on a logger. No toString here prints an address or a title (rule 29).
 */

/** The two marks of a channel that travel: at the top of the list, and on the star list. */
enum class StreamMark { PIN, FAVORITE }

/** When a change was made and by which installation; rule 11 orders two of them. */
interface MarkStamp {
    val at: Long
    val by: String

    companion object {
        /** The greater time, then the greater installation id as ordinal text. */
        val ORDER: Comparator<MarkStamp> = compareBy({ it.at }, { it.by })
    }
}

/** One mark of one channel. Off is data: only it tells "removed" from "never heard of it" (rule 6). */
data class MarkRegister(val on: Boolean, override val at: Long, override val by: String) : MarkStamp

/** The order of the pins as channel ids of rule 7, the topmost first. */
data class PinOrder(override val at: Long, override val by: String, val ids: List<String>) : MarkStamp

/** What a document says of a channel besides its marks; [mediaKind] is null when the address has to decide it. */
data class ChannelDetails(val url: String, val title: String, val mediaKind: String?) {
    override fun toString(): String = "ChannelDetails(mediaKind=$mediaKind)"
}

/** A channel with one mark at least that was touched once. */
data class MarkedChannel(val details: ChannelDetails, val pin: MarkRegister?, val favorite: MarkRegister?) {

    init {
        require(pin != null || favorite != null) { "a channel without a mark is not kept" }
    }

    val newest: MarkStamp
        get() = listOfNotNull(pin, favorite).maxWith(MarkStamp.ORDER)

    val hasMarkOn: Boolean
        get() = StreamMark.entries.any(::isOn)

    fun register(mark: StreamMark): MarkRegister? = when (mark) {
        StreamMark.PIN -> pin
        StreamMark.FAVORITE -> favorite
    }

    fun isOn(mark: StreamMark): Boolean = register(mark)?.on == true

    fun with(mark: StreamMark, register: MarkRegister, details: ChannelDetails = this.details): MarkedChannel =
        when (mark) {
            StreamMark.PIN -> MarkedChannel(details, pin = register, favorite = favorite)
            StreamMark.FAVORITE -> MarkedChannel(details, pin = pin, favorite = register)
        }

    companion object {
        fun of(mark: StreamMark, register: MarkRegister, details: ChannelDetails): MarkedChannel = when (mark) {
            StreamMark.PIN -> MarkedChannel(details, pin = register, favorite = null)
            StreamMark.FAVORITE -> MarkedChannel(details, pin = null, favorite = register)
        }
    }
}

/** Everything one installation knows: its channels by the identity of rule 7, and the order when somebody made one. */
data class StreamMarksState(val channels: Map<String, MarkedChannel>, val order: PinOrder?) {

    override fun toString(): String = "StreamMarksState(channels=${channels.size}, ordered=${order != null})"

    companion object {
        val EMPTY = StreamMarksState(channels = emptyMap(), order = null)
    }
}

/** The marks a device has on its screen now, the pins as they stand there. */
data class StreamMarksScreen(val pins: List<ChannelDetails>, val favorites: List<ChannelDetails>) {

    fun of(mark: StreamMark): List<ChannelDetails> = if (mark == StreamMark.PIN) pins else favorites
}

/** The addresses a device had marked on its screen when its last sync ended (rule 16). */
data class ShownMarks(val pins: List<String>, val favorites: List<String>) {

    fun of(mark: StreamMark): List<String> = if (mark == StreamMark.PIN) pins else favorites

    override fun toString(): String = "ShownMarks(pins=${pins.size}, favorites=${favorites.size})"
}
