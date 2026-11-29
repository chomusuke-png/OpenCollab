package dev.opencollab.core.ot

/**
 * One participant's undo and redo for one shared document: only their own edits, kept valid while
 * the others edit. Each entry is the operation that reverts one of this participant's edits, and
 * other people's edits are transformed into every entry, so undoing never touches their text.
 *
 * Both stacks are chains: the top entry applies to the document as it is now, the one below it to
 * the document after the top one was applied, and so on. Not thread-safe (the IDE uses it on the EDT).
 */
class UndoHistory(private val maxGroups: Int = 200) {
    /** A step of undo or redo: inverse operations in the order they were recorded (applied last first). */
    private class Group(val ops: MutableList<TextOperation>, var lastAtMillis: Long)

    private val undo = ArrayDeque<Group>()
    private val redo = ArrayDeque<Group>()

    val canUndo: Boolean get() = undo.isNotEmpty()
    val canRedo: Boolean get() = redo.isNotEmpty()

    /**
     * This participant changed the document; [inverse] reverts that change. With [merge] it joins the
     * latest step (as typing a word is one undo step). A new edit makes redo impossible.
     */
    fun recordLocal(inverse: TextOperation, merge: Boolean, nowMillis: Long = System.currentTimeMillis()) {
        redo.clear()
        val last = undo.lastOrNull()
        if (merge && last != null) {
            last.ops += inverse
            last.lastAtMillis = nowMillis
        } else {
            undo.addLast(Group(mutableListOf(inverse), nowMillis))
            while (undo.size > maxGroups) undo.removeFirst()
        }
    }

    /** When this participant's latest step was recorded, to decide whether the next edit merges with it. */
    val lastLocalAtMillis: Long? get() = undo.lastOrNull()?.lastAtMillis

    /** Someone else's [op] was applied to the document: every entry now has to apply after it. */
    fun remote(op: TextOperation) {
        transformChain(undo, op)
        transformChain(redo, op)
    }

    /**
     * The operation that undoes this participant's latest step, on the document [text] as it is now,
     * or null when there is nothing to undo. The caller applies it (without recording it with
     * [recordLocal]); the step moves to redo.
     */
    fun undo(text: String): TextOperation? = move(undo, redo, text)

    /** Like [undo], for the latest undone step. */
    fun redo(text: String): TextOperation? = move(redo, undo, text)

    fun clear() {
        undo.clear()
        redo.clear()
    }

    private fun move(from: ArrayDeque<Group>, to: ArrayDeque<Group>, text: String): TextOperation? {
        val group = from.removeLastOrNull() ?: return null
        // The latest operation applies first: compose them from the last recorded to the first.
        val op = try {
            group.ops.asReversed().reduce { acc, next -> acc.compose(next) }
        } catch (e: IllegalArgumentException) {
            null
        }
        if (op == null || op.baseLength != text.length) {
            // The history no longer matches the document (it should not happen): start over
            // rather than change the wrong text.
            clear()
            return null
        }
        to.addLast(Group(mutableListOf(invert(op, text)), 0))
        return op
    }

    private fun transformChain(stack: ArrayDeque<Group>, op: TextOperation) {
        var concurrent = op
        // From the top (applies to the current text) down, carrying the remote operation along.
        for (group in stack.asReversed()) {
            for (i in group.ops.indices.reversed()) {
                val entry = group.ops[i]
                if (entry.baseLength != concurrent.baseLength) {
                    stack.clear()
                    return
                }
                val (entryAfter, concurrentAfter) = TextOperation.transform(entry, concurrent)
                group.ops[i] = entryAfter
                concurrent = concurrentAfter
            }
        }
    }

    companion object {
        /** The operation that reverts [op] after it was applied to [text]. */
        fun invert(op: TextOperation, text: String): TextOperation {
            val inverse = TextOperation.Builder()
            var position = 0
            for (component in op.toWire()) {
                when {
                    component is String -> inverse.delete(component.length)
                    (component as Int) > 0 -> { inverse.retain(component); position += component }
                    else -> { inverse.insert(text.substring(position, position - component)); position -= component }
                }
            }
            return inverse.build()
        }
    }
}
