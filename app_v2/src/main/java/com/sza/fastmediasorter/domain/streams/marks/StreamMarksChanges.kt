package com.sza.fastmediasorter.domain.streams.marks

/** What a device knows when it looks for the person's changes (rules 16 to 19). */
class StreamMarksObservation(
    /** The own state, already merged with the documents of the account. */
    val state: StreamMarksState,
    /** Null when the device forgot what it had shown (rule 18); nothing can be a removal then. */
    val shown: ShownMarks?,
    val screen: StreamMarksScreen,
    /** Identities the device cannot show now: a missing bank row, a hidden channel. Their marks are kept (rule 18). */
    val notShowable: Set<String>,
    /** The merged documents of an account this device joins with this sync; null for one it already syncs with. */
    val joining: StreamMarksState?,
    /** The clock of the carrier in milliseconds (rule 17). */
    val now: Long,
    val installId: String,
)

/** Rules 16 to 19 of STREAM-MARKS-SYNC: the state with the person's changes in it. */
object StreamMarksChanges {

    fun apply(observation: StreamMarksObservation): StreamMarksState {
        val editor = Editor(observation)
        observation.shown?.let(editor::addPerson)
        observation.joining?.let(editor::join)
        return editor.result()
    }

    private class Editor(private val seen: StreamMarksObservation) {

        private val known = seen.joining?.let { StreamMarksMerge.merge(seen.state, it) } ?: seen.state
        private val channels = known.channels.toSortedMap()
        private var order = known.order
        private val screen = StreamMark.entries.associateWith { mark ->
            seen.screen.of(mark).associateBy { StreamMarkAddress.identityOf(it.url) }
        }

        fun result() = StreamMarksState(channels, order)

        fun addPerson(shown: ShownMarks) {
            StreamMark.entries.forEach { mark ->
                val now = screen.getValue(mark)
                val before = shown.of(mark).mapTo(LinkedHashSet(), StreamMarkAddress::identityOf)
                // Stamps fall from the topmost to the lowest, so the newly pinned stand elsewhere as they stand here.
                (now.keys - before).forEachIndexed { position, identity ->
                    turnOn(identity, now.getValue(identity), mark, seen.now - position)
                }
                before.filter { it !in now && it !in seen.notShowable }.forEach { turnOff(it, mark) }
                if (mark == StreamMark.PIN) arrange(now.keys, before)
            }
        }

        // Rule 19: whatever is on on the screen or in the account is on afterwards; joining never removes.
        fun join(account: StreamMarksState) {
            StreamMark.entries.forEach { mark ->
                val there = StreamMarksLists.of(mark, account).map { it to account.channels.getValue(it).details }
                val wanted = screen.getValue(mark).toList() + there
                var written = 0
                wanted.forEach { (identity, details) ->
                    if (channels[identity]?.isOn(mark) != true) {
                        turnOn(identity, details, mark, seen.now - written)
                        written++
                    }
                }
            }
        }

        private fun turnOn(identity: String, details: ChannelDetails, mark: StreamMark, at: Long) {
            val old = channels[identity]
            val register = old?.register(mark)
            if (register?.on != true) {
                val next = MarkRegister(on = true, at = stampAfter(register, at), by = seen.installId)
                channels[identity] = old?.with(mark, next, details) ?: MarkedChannel.of(mark, next, details)
            }
        }

        private fun turnOff(identity: String, mark: StreamMark) {
            val old = channels[identity]
            val register = old?.register(mark)
            if (old != null && register?.on != false) {
                val next = MarkRegister(on = false, at = stampAfter(register, seen.now), by = seen.installId)
                channels[identity] = old.with(mark, next)
            }
        }

        // Rule 17: a change is newer than what it changes, however far behind this clock is.
        // A stamp over the bound of rule 5 is skipped by every reader, so a register at the bound stays there.
        private fun stampAfter(old: MarkStamp?, at: Long): Long =
            maxOf(at, old?.let { it.at + 1 } ?: 0L).coerceAtMost(StreamMarksWire.MAX_AT)

        // The order is judged on the marks as they were shown: another device's pin is not this person's move.
        private fun arrange(now: Set<String>, before: Set<String>) {
            val untouched = now.filter { it !in before } + before.filter { it in now }
            if (untouched == now.toList()) return
            val byId = StreamMarksLists.identitiesById(channels.keys)
            val kept = order?.ids.orEmpty().filter { id ->
                val identity = byId[id]
                identity != null && identity !in now && channels[identity]?.isOn(StreamMark.PIN) == true
            }
            val ids = now.map(StreamMarkAddress::idOf) + kept
            val placed = ids.mapNotNull(byId::get).mapNotNull(channels::get)
            val newestPin = placed.mapNotNull { it.pin?.takeIf(MarkRegister::on)?.at }.maxOrNull() ?: 0L
            order = PinOrder(at = maxOf(stampAfter(order, seen.now), newestPin), by = seen.installId, ids = ids)
        }
    }
}
