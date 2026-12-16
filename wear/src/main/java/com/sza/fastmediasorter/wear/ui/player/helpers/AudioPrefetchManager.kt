package com.sza.fastmediasorter.wear.ui.player.helpers

import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopy
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia

/**
 * S4471: fetches the next network audio track while the current one plays, so the gap at a track change
 * holds no transfer.
 *
 * It holds at most one copy, keyed by source and stream uri - the pair `playFile` builds its selection
 * from, which is what lets the load that follows recognise the copy. [take] hands the copy over and
 * forgets it, so a later [cancel] can never stop a copy somebody is already playing.
 */
class AudioPrefetchManager(
    private val start: (SelectedMedia) -> NetworkAudioCopy,
    private val release: (NetworkAudioCopy) -> Unit
) {

    private var pending: Pending? = null

    /** Starts the copy of [selection] unless that very one is held; a copy of another file is dropped. */
    fun prefetch(selection: SelectedMedia) {
        val key = keyOf(selection)
        if (pending?.key == key) {
            return
        }
        cancel()
        pending = Pending(key, start(selection))
    }

    /** The copy started for [selection], or null when none was; the caller owns it from here. */
    fun take(selection: SelectedMedia): NetworkAudioCopy? {
        val held = pending?.takeIf { it.key == keyOf(selection) } ?: return null
        pending = null
        return held.copy
    }

    fun cancel() {
        pending?.let { release(it.copy) }
        pending = null
    }

    private fun keyOf(selection: SelectedMedia): String = "${selection.sourceId}|${selection.streamUri}"

    private class Pending(val key: String, val copy: NetworkAudioCopy)
}
