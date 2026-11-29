package dev.opencollab.core.ot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

/** Undo and redo of one's own edits while others edit the same text. */
class UndoHistoryTest {
    /** A document edited by "me" (recorded) and by others (transformed in). */
    private class Doc(var text: String) {
        val history = UndoHistory()

        fun mine(offset: Int, delete: Int, insert: String, merge: Boolean = false) {
            val op = TextOperation.replace(text.length, offset, delete, insert)
            val before = text
            text = op.apply(text)
            history.recordLocal(UndoHistory.invert(op, before), merge)
        }

        fun theirs(offset: Int, delete: Int, insert: String) {
            val op = TextOperation.replace(text.length, offset, delete, insert)
            text = op.apply(text)
            history.remote(op)
        }

        fun undo(): Boolean = history.undo(text)?.let { text = it.apply(text); true } ?: false
        fun redo(): Boolean = history.redo(text)?.let { text = it.apply(text); true } ?: false
    }

    @Test
    fun `undo never reverts someone else's edit`() {
        val doc = Doc("hello")
        doc.theirs(0, 0, "R")
        assertFalse(doc.undo(), "nothing of mine to undo")
        assertEquals("Rhello", doc.text)
    }

    @Test
    fun `undo reverts only my edit, before or after theirs`() {
        val a = Doc("hello")
        a.mine(5, 0, "X")
        a.theirs(0, 0, "R")
        assertTrue(a.undo())
        assertEquals("Rhello", a.text)

        val b = Doc("hello")
        b.theirs(0, 0, "R")
        b.mine(6, 0, "X")
        assertTrue(b.undo())
        assertEquals("Rhello", b.text)
    }

    @Test
    fun `redo brings my edit back where it belongs and a new edit clears redo`() {
        val doc = Doc("one two")
        doc.mine(3, 0, " and")
        assertTrue(doc.undo())
        doc.theirs(0, 0, ">")
        assertTrue(doc.redo())
        assertEquals(">one and two", doc.text)
        assertTrue(doc.undo())
        doc.mine(0, 0, "#")
        assertFalse(doc.redo())
    }

    @Test
    fun `merged edits undo in one step`() {
        val doc = Doc("")
        "word".forEachIndexed { i, c -> doc.mine(i, 0, c.toString(), merge = i > 0) }
        doc.theirs(0, 0, "!")
        assertTrue(doc.undo())
        assertEquals("!", doc.text)
        assertFalse(doc.history.canUndo)
    }

    @Test
    fun `undoing a deletion brings the text back next to what others wrote since`() {
        val doc = Doc("keep DROP keep")
        doc.mine(5, 5, "")
        doc.theirs(0, 0, "new ")
        doc.theirs(doc.text.length, 0, " end")
        assertTrue(doc.undo())
        assertEquals("new keep DROP keep end", doc.text)
    }

    @Test
    fun `text others deleted stays deleted when I undo around it`() {
        val doc = Doc("abc")
        doc.mine(3, 0, "XYZ")
        doc.theirs(3, 3, "") // they delete what I typed
        assertTrue(doc.undo())
        assertEquals("abc", doc.text)
    }

    @Test
    fun `random edits by both sides never undo theirs`() {
        val random = Random(7)
        repeat(200) {
            val doc = Doc("0123456789")
            val theirs = StringBuilder()
            var mine = 0
            repeat(random.nextInt(1, 12)) {
                val at = random.nextInt(doc.text.length + 1)
                if (random.nextBoolean()) {
                    doc.mine(at, 0, "m")
                    mine++
                } else {
                    doc.theirs(at, 0, "T")
                    theirs.append('T')
                }
            }
            while (doc.undo()) Unit
            assertEquals(theirs.length, doc.text.count { it == 'T' }, doc.text)
            assertEquals(0, doc.text.count { it == 'm' }, doc.text)
            while (doc.redo()) Unit
            assertEquals(mine, doc.text.count { it == 'm' }, doc.text)
            assertEquals(theirs.length, doc.text.count { it == 'T' }, doc.text)
        }
    }
}
