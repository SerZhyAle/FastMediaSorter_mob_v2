package com.sza.fastmediasorter.ui.player.helpers

/**
 * S5124: undo and redo history of one draw session, plus the verdict whether the session differs from
 * the last save (IMAGE-EDITOR rule 3). A crop is a single reversible step until the next annotation
 * (S0679 ADR-4); its two hooks let the host swap the displayed image both ways.
 */
class DrawHistory<T : Any> {

    private class CropStep<T>(
        val before: List<T>,
        val baseBefore: Int,
        val baseAfter: Int,
        val restoreBase: () -> Unit,
        val reapplyBase: () -> Unit,
    )

    private sealed interface Undone<T> {
        class Item<T>(val value: T) : Undone<T>
        class Crop<T>(val step: CropStep<T>) : Undone<T>
    }

    private val applied = mutableListOf<T>()
    private val undone = ArrayDeque<Undone<T>>()
    private var reversibleCrop: CropStep<T>? = null
    private var baseVersion = 0
    private var lastBaseVersion = 0
    private var savedBaseVersion = 0
    private var savedItems: List<T> = emptyList()

    val items: List<T> get() = applied

    val canUndo: Boolean get() = applied.isNotEmpty() || reversibleCrop != null

    val canRedo: Boolean get() = undone.isNotEmpty()

    // Entries are compared by identity, so undoing back to the saved entries is a clean session again.
    val isDirty: Boolean
        get() = baseVersion != savedBaseVersion ||
            applied.size != savedItems.size ||
            applied.indices.any { applied[it] !== savedItems[it] }

    fun add(item: T) {
        applied.add(item)
        undone.clear()
        reversibleCrop = null
    }

    fun undo(): Boolean {
        val crop = reversibleCrop
        return when {
            applied.isNotEmpty() -> {
                undone.addLast(Undone.Item(applied.removeAt(applied.lastIndex)))
                true
            }
            crop != null -> {
                revertCrop(crop)
                true
            }
            else -> false
        }
    }

    /** Takes every annotation back; each one stays redoable in its original order. */
    fun undoAll(): Boolean {
        if (applied.isEmpty()) return undo()
        while (applied.isNotEmpty()) undo()
        return true
    }

    fun redo(): Boolean {
        val step = undone.removeLastOrNull()
        when (step) {
            is Undone.Item -> applied.add(step.value)
            is Undone.Crop -> reapplyCrop(step.step)
            null -> Unit
        }
        return step != null
    }

    /** The host has already swapped in the cropped image; the annotations are now baked into it. */
    fun crop(restoreBase: () -> Unit, reapplyBase: () -> Unit) {
        undone.clear()
        lastBaseVersion += 1
        val step = CropStep(applied.toList(), baseVersion, lastBaseVersion, restoreBase, reapplyBase)
        applied.clear()
        baseVersion = step.baseAfter
        reversibleCrop = step
    }

    fun markSaved() {
        savedBaseVersion = baseVersion
        savedItems = applied.toList()
    }

    private fun revertCrop(step: CropStep<T>) {
        applied.addAll(step.before)
        baseVersion = step.baseBefore
        reversibleCrop = null
        undone.addLast(Undone.Crop(step))
        step.restoreBase()
    }

    private fun reapplyCrop(step: CropStep<T>) {
        applied.clear()
        baseVersion = step.baseAfter
        reversibleCrop = step
        step.reapplyBase()
    }
}
