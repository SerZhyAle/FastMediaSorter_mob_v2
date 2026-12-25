package com.sza.fastmediasorter.domain.streams.marks

/** The marks of this device as they stand in its library at one moment. */
class DeviceMarks(
    val screen: StreamMarksScreen,
    /**
     * Whether the library still holds a mark for an address although [screen] leaves it out: the channel is hidden, its
     * row is missing, or it may not leave the device. The person did not take such a mark off (rule 18).
     */
    val holds: (StreamMark, String) -> Boolean,
    /** Whether the published bank lists the address of an identity; such an address is public (rule 8). */
    val isPublished: (String) -> Boolean,
    /** How many marked channels stay on this device by rule 8. */
    val staying: Int,
    /** No channel and no pin at all: a library nobody filled yet, or one that got lost. */
    val isEmpty: Boolean,
) {
    /** The identities [StreamMarksObservation.notShowable] asks for, out of what was shown last time. */
    fun heldOf(shown: ShownMarks): Set<String> = StreamMark.entries.flatMapTo(HashSet()) { mark ->
        shown.of(mark).filter { holds(mark, it) }.map { StreamMarkAddress.identityOf(it) }
    }
}

/** What [StreamMarksLibrary.apply] did, and the marks that stand on the screen after it. */
data class MarksApplied(
    val shown: ShownMarks,
    val pinsAdded: Int,
    val pinsRemoved: Int,
    val favoritesAdded: Int,
    val favoritesRemoved: Int,
    /** Channels that got a mark here, each counted once however many marks it got. */
    val channelsAdded: Int,
)

/** The library of one device, the only side of a sync that knows where the product keeps its marks. */
interface StreamMarksLibrary {

    suspend fun read(): DeviceMarks

    /**
     * Brings the library to [state] in one commit (rule 20, step 5): a missing channel comes in, no channel is deleted
     * and a hidden one stays hidden. Null, with nothing written, when the marks are no longer the ones of [seen]: the
     * person tapped meanwhile, and the sync has to look again.
     */
    suspend fun apply(state: StreamMarksState, seen: DeviceMarks): MarksApplied?
}
