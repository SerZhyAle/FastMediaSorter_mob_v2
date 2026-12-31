package com.sza.fastmediasorter.domain.streams.marks

/**
 * Rules 11 and 12 of STREAM-MARKS-SYNC: one state from two. The answer depends neither on the order of the arguments
 * nor on how often one of them is merged, so a sync may stop anywhere and start again.
 */
object StreamMarksMerge {

    // `on: true` wins between two registers with one stamp.
    private val REGISTERS: Comparator<MarkRegister> = compareBy({ it.at }, { it.by }, { it.on })

    private val ORDERS: Comparator<PinOrder> = compareBy({ it.at }, { it.by }, { it.ids.joinToString("\n") })

    private val DETAILS: Comparator<MarkedChannel> =
        compareBy<MarkedChannel, MarkStamp>(MarkStamp.ORDER) { it.newest }
            .thenBy { it.details.url }
            .thenBy { it.details.title }
            .thenBy { it.details.mediaKind.orEmpty() }

    fun merge(first: StreamMarksState, second: StreamMarksState): StreamMarksState {
        val channels = first.channels.toSortedMap()
        second.channels.forEach { (identity, channel) ->
            val known = channels[identity]
            channels[identity] = if (known == null) channel else merge(known, channel)
        }
        return StreamMarksState(channels, greater(first.order, second.order, ORDERS))
    }

    fun merge(states: Iterable<StreamMarksState>): StreamMarksState =
        states.fold(StreamMarksState.EMPTY) { merged, state -> merge(merged, state) }

    /** Two channels of one identity; the address, the title and the kind come together from one side. */
    fun merge(first: MarkedChannel, second: MarkedChannel): MarkedChannel = MarkedChannel(
        details = maxOf(first, second, DETAILS).details,
        pin = greater(first.pin, second.pin, REGISTERS),
        favorite = greater(first.favorite, second.favorite, REGISTERS),
    )

    private fun <T : Any> greater(first: T?, second: T?, order: Comparator<T>): T? = when {
        first == null -> second
        second == null -> first
        else -> maxOf(first, second, order)
    }
}
