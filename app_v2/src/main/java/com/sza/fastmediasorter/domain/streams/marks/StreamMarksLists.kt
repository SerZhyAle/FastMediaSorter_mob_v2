package com.sza.fastmediasorter.domain.streams.marks

/** Rules 13 and 14 of STREAM-MARKS-SYNC: the two lists a state gives, as identities. */
object StreamMarksLists {

    /**
     * The pins, topmost first: the ones the order does not place, or that changed after it, the newest on top; then
     * the ones it places. A newly pinned channel is on top everywhere without a rewrite of the order.
     */
    fun pins(state: StreamMarksState): List<String> {
        val pinned = state.channels.toSortedMap().mapNotNull { (identity, channel) ->
            channel.pin?.takeIf(MarkRegister::on)?.let { identity to it }
        }
        val byId = identitiesById(state.channels.keys)
        val placed = state.order?.ids.orEmpty().mapNotNull(byId::get)
        val positions = placed.toSet()
        val arrangedAt = state.order?.at ?: 0L
        val onTop = pinned
            .filter { (identity, pin) -> identity !in positions || pin.at > arrangedAt }
            .sortedWith(compareByDescending<Pair<String, MarkRegister>, MarkStamp>(MarkStamp.ORDER) { it.second })
            .map { it.first }
        val rest = pinned.mapTo(HashSet()) { it.first } - onTop.toSet()
        return onTop + placed.filter { it in rest }
    }

    /** The favourites by identity; every program sorts them its own way. */
    fun favorites(state: StreamMarksState): List<String> =
        state.channels.filterValues { it.isOn(StreamMark.FAVORITE) }.keys.sorted()

    fun of(mark: StreamMark, state: StreamMarksState): List<String> =
        if (mark == StreamMark.PIN) pins(state) else favorites(state)

    /** The way back from the ids of an order to the channels they name. */
    fun identitiesById(identities: Iterable<String>): Map<String, String> =
        identities.associateBy(StreamMarkAddress::idOf)
}
