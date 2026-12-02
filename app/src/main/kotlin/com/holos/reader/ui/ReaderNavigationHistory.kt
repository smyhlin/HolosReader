package com.holos.reader.ui

/**
 * Navigation history changes only after the destination chapter has loaded.
 * A failed or superseded load therefore cannot consume Undo/Redo.
 */
internal class ReaderNavigationHistory(private val capacity: Int = 30) {
    private val back = ArrayDeque<Pair<Int, Int>>()
    private val forward = ArrayDeque<Pair<Int, Int>>()
    private var revision = 0L

    val canUndo: Boolean get() = back.isNotEmpty()
    val canRedo: Boolean get() = forward.isNotEmpty()

    fun peekUndo(): Pair<Int, Int>? = back.lastOrNull()

    fun snapshotBack(): List<Pair<Int, Int>> = back.toList()

    fun restoreBack(entries: List<Pair<Int, Int>>) {
        back.clear()
        forward.clear()
        for (entry in entries) {
            if (back.lastOrNull() != entry) back.addLast(entry)
        }
        trim(back)
        revision++
    }

    class Move internal constructor(
        val destination: Pair<Int, Int>,
        internal val origin: Pair<Int, Int>,
        internal val revision: Long,
        internal val undo: Boolean,
    )

    init { require(capacity > 0) }

    fun record(origin: Pair<Int, Int>) {
        if (back.lastOrNull() != origin) back.addLast(origin)
        trim(back)
        forward.clear()
        revision++
    }

    fun undo(origin: Pair<Int, Int>): Move? =
        back.lastOrNull()?.let { Move(it, origin, revision, true) }

    fun redo(origin: Pair<Int, Int>): Move? =
        forward.lastOrNull()?.let { Move(it, origin, revision, false) }

    fun commit(move: Move): Boolean {
        val source = if (move.undo) back else forward
        val destination = if (move.undo) forward else back
        if (move.revision != revision || source.lastOrNull() != move.destination) return false
        source.removeLast()
        if (destination.lastOrNull() != move.origin) destination.addLast(move.origin)
        trim(destination)
        revision++
        return true
    }

    private fun trim(stack: ArrayDeque<Pair<Int, Int>>) {
        while (stack.size > capacity) stack.removeFirst()
    }
}
