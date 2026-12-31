package com.sza.fastmediasorter.wear.data.repository

import com.sza.fastmediasorter.wear.domain.model.WearStreamCollection
import com.sza.streams.catalog.StreamCollectionsJsonParser
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S2669: reads the `collections.json` entry of the stream-catalog archive on the watch.
 *
 * The rules are those of the shared parser the phone uses too: an unknown `schemaVersion` or a malformed
 * payload yields a REFUSED result, and a single collection missing its members or its `en` name is dropped
 * rather than fatal, so a malformed payload never costs the bank imported in the same run. Refused is not
 * empty (STREAM-BANK 2.4 SB-A7): an empty `collections` array clears the stored set, a refusal must keep
 * it, so the caller reads [ParsedCollections.refused] first.
 */
@Singleton
class WearStreamCollectionsJsonParser @Inject constructor() {

    private val parser = StreamCollectionsJsonParser()

    /** Outcome of one parse; [refused] means the whole entry was not understood. */
    data class ParsedCollections(
        val collections: List<WearStreamCollection>,
        val refused: Boolean = false
    )

    fun parse(json: String): ParsedCollections {
        val parsed = parser.parse(json)
        if (parsed.droppedCollections > 0) {
            Timber.w("Wear stream collections: dropped %d incomplete collection(s)", parsed.droppedCollections)
        }
        // Delivery order, ties by id: the repository stores what it is handed and the picker reads
        // top to bottom, so the curator's `order` reaches the wearer without a second sort anywhere.
        val collections = parsed.collections.map { collection ->
            WearStreamCollection(
                id = collection.id,
                sortOrder = collection.sortOrder,
                names = collection.names,
                memberUrls = collection.memberUrls
            )
        }
        return ParsedCollections(collections, parsed.refused)
    }
}
