package com.sza.fastmediasorter.domain.streams.marks

/** What a writer keeps its documents within: rules 10, 23 and 34 of STREAM-MARKS-SYNC. */
object StreamMarksUpkeep {

    /** The largest document one sealed box carries (rule 33). */
    const val MAX_PART_BYTES = 131_072
    const val MAX_PARTS = 16

    private const val DEAD_AFTER_MILLIS = 180L * 24 * 60 * 60 * 1_000

    /**
     * The state that fits one document. Channels with no mark on go first, the longest untouched before the others;
     * null when the marks that are on do not fit, and then nothing may be written at all (rule 10).
     */
    fun fit(
        state: StreamMarksState,
        writer: StreamMarksWriter,
        maxChannels: Int = StreamMarksWire.MAX_CHANNELS,
        maxBytes: Int = StreamMarksWire.MAX_DOCUMENT_BYTES,
    ): StreamMarksState? {
        val removable = state.channels.toSortedMap().filterValues { !it.hasMarkOn }.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, MarkedChannel>, MarkStamp>(MarkStamp.ORDER) { it.value.newest }
            )
            .map { it.key }
            .asReversed()
        val sizes = state.channels.mapValues { writer.sizeOf(it.value) }
        var channelsOver = state.channels.size - maxChannels
        var bytesOver = writer.write(state.copy(channels = emptyMap())).size + sizes.values.sum() - maxBytes
        val dropped = removable.takeWhile { identity ->
            val over = channelsOver > 0 || bytesOver > 0
            if (over) {
                channelsOver--
                bytesOver -= sizes.getValue(identity)
            }
            over
        }
        return if (channelsOver > 0 || bytesOver > 0) null else state.copy(channels = state.channels - dropped.toSet())
    }

    /**
     * Whether a foreign file of [ageMillis], by Drive's clock, may be deleted: nobody wrote it for half a year, this
     * program understood all of it, and [own], just written, already says everything it says (rule 23).
     */
    fun isDead(ageMillis: Long, foreign: StreamMarksRead, own: StreamMarksState): Boolean =
        ageMillis > DEAD_AFTER_MILLIS &&
            foreign is StreamMarksRead.Accepted &&
            foreign.minor == StreamMarksWire.MINOR &&
            StreamMarksMerge.merge(own, foreign.state) == own

    /**
     * The state cut between channels into documents that are each complete, `order` in the first only (rule 34); null
     * when it needs more than [MAX_PARTS].
     */
    fun parts(
        state: StreamMarksState,
        writer: StreamMarksWriter,
        maxBytes: Int = MAX_PART_BYTES,
    ): List<StreamMarksState>? {
        val emptyBytes = writer.write(StreamMarksState.EMPTY).size
        val parts = mutableListOf<StreamMarksState>()
        var channels = sortedMapOf<String, MarkedChannel>()
        var bytes = writer.write(StreamMarksState(emptyMap(), state.order)).size
        state.channels.toSortedMap().forEach { (identity, channel) ->
            val size = writer.sizeOf(channel)
            if (bytes + size > maxBytes) {
                parts += StreamMarksState(channels, state.order.takeIf { parts.isEmpty() })
                channels = sortedMapOf()
                bytes = emptyBytes
            }
            channels[identity] = channel
            bytes += size
        }
        parts += StreamMarksState(channels, state.order.takeIf { parts.isEmpty() })
        return parts.takeIf { it.size <= MAX_PARTS }
    }
}
