package com.sza.fastmediasorter.domain.model

import kotlin.random.Random

/** Where a viewer stands in the list it is paging through. */
data class PlaybackListPosition(
    val index: Int,
    val size: Int,
    val shuffleCycle: List<Int> = emptyList(),
) {
    internal val isLast: Boolean get() = index >= size - 1

    internal fun after(from: Int): Int = if (from >= size - 1) 0 else from + 1

    internal fun before(from: Int): Int = if (from <= 0) size - 1 else from - 1
}

/** What a viewer does when it leaves the current file. */
sealed interface PlaybackStep {

    /** [shuffleCycle] replaces the cycle the viewer holds; it changes only when a new one was drawn. */
    data class MoveTo(val index: Int, val shuffleCycle: List<Int>) : PlaybackStep

    /** Repeat One keeps the file when nobody asked for another one. */
    data object Hold : PlaybackStep

    /** Every other file is one the viewer passes over. */
    data object NothingEligible : PlaybackStep

    /** An unattended Play through has reached the end of the list. */
    data object Stop : PlaybackStep
}

/**
 * The order in which files follow each other, shared by the flat player and the immersive session so
 * that both do the same at the end of a file.
 *
 * `manual` is an explicit Next or Previous; everything else (end of a file, slideshow timer) is
 * unattended. The list must not be empty.
 */
object PlaybackOrderRules {

    fun next(
        mode: PlaybackOrderMode,
        position: PlaybackListPosition,
        manual: Boolean,
        random: Random = Random,
        isSkipped: (Int) -> Boolean = { false },
    ): PlaybackStep = when {
        !manual && mode == PlaybackOrderMode.REPEAT_ONE -> PlaybackStep.Hold
        !manual && mode == PlaybackOrderMode.PLAY_THROUGH && position.isLast -> PlaybackStep.Stop
        else -> {
            val cycle = if (mode == PlaybackOrderMode.SHUFFLE) cycleAhead(position, random) else position.shuffleCycle
            val wanted = if (mode == PlaybackOrderMode.SHUFFLE) {
                // A cycle drawn just now does not have to name the current file first, so its opening
                // entry is the next one; in a running cycle it is the entry behind the current file.
                if (cycle === position.shuffleCycle) cycle[cycle.indexOf(position.index) + 1] else cycle.first()
            } else {
                position.after(position.index)
            }
            val landed = firstEligible(wanted, position.size, isSkipped, position::after)
            // Skipping trailing files wraps the index, which must not restart an unattended Play through.
            val isOnePass = !manual && mode == PlaybackOrderMode.PLAY_THROUGH
            when {
                landed == null -> PlaybackStep.NothingEligible
                isOnePass && landed <= position.index -> PlaybackStep.Stop
                else -> PlaybackStep.MoveTo(landed, cycle)
            }
        }
    }

    fun previous(
        mode: PlaybackOrderMode,
        position: PlaybackListPosition,
        manual: Boolean,
        isSkipped: (Int) -> Boolean = { false },
    ): PlaybackStep = if (!manual && mode == PlaybackOrderMode.REPEAT_ONE) {
        PlaybackStep.Hold
    } else {
        val wanted = if (mode == PlaybackOrderMode.SHUFFLE) {
            val slot = position.shuffleCycle.indexOf(position.index)
            val behind = position.shuffleCycle.getOrNull(slot - 1) ?: position.shuffleCycle.lastOrNull()
            behind ?: (position.size - 1)
        } else {
            position.before(position.index)
        }
        firstEligible(wanted, position.size, isSkipped, position::before)
            ?.let { PlaybackStep.MoveTo(it, position.shuffleCycle) }
            ?: PlaybackStep.NothingEligible
    }

    /**
     * MEDIA-VIEWER rule 5: a new shuffle cycle never opens on the file just shown, otherwise the
     * seam step re-shows it for a whole slideshow interval. Swapping a leading [current] with a
     * uniformly chosen later slot keeps the draw uniform over the permutations that qualify.
     * A single file has nothing else to show, so it stays first.
     */
    fun drawShuffleCycle(size: Int, current: Int, random: Random = Random): List<Int> {
        val order = (0 until size).toMutableList().also { it.shuffle(random) }
        if (order.size > 1 && order[0] == current) {
            val swap = random.nextInt(1, order.size)
            order[0] = order[swap].also { order[swap] = order[0] }
        }
        return order
    }

    /** The running cycle while it has an entry behind the current file, otherwise a fresh one. */
    private fun cycleAhead(position: PlaybackListPosition, random: Random): List<Int> {
        val slot = position.shuffleCycle.indexOf(position.index)
        val hasNext = slot >= 0 && slot < position.shuffleCycle.size - 1
        return if (hasNext) position.shuffleCycle else drawShuffleCycle(position.size, position.index, random)
    }

    /** Walks [advance] from [start] past skipped files; null when a whole lap finds nothing. */
    private fun firstEligible(start: Int, size: Int, isSkipped: (Int) -> Boolean, advance: (Int) -> Int): Int? =
        generateSequence(start, advance).take(size).firstOrNull { !isSkipped(it) }
}
