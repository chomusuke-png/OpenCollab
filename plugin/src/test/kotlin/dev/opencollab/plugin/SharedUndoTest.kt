package dev.opencollab.plugin

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.testFramework.TestActionEvent
import dev.opencollab.plugin.actions.SharedUndoPromoter
import dev.opencollab.plugin.session.CollabSessionService

/** Ctrl+Z in a shared file reverts only your own edits, never a guest's (and the other way round). */
class SharedUndoTest : HostedSessionTestCase() {
    private fun host(path: String, text: String): Pair<CollabSessionService.Mode.Hosting, RemoteIde> {
        val hosting = startHosting(mapOf(path to text))
        val guest = joinAsGuest(hosting, "Guest")
        guest.open(path, text)
        waitFor("guest synced") { guest.onEdt { guest.client.isDocumentSynced(path) } }
        return hosting to guest
    }

    private fun hostTypes(document: Document, offset: Int, text: String) =
        WriteCommandAction.runWriteCommandAction(project, "Typing", null, { document.insertString(offset, text) })

    private fun press(actionId: String, document: Document) {
        val editor = EditorFactory.getInstance().createEditor(document, project)
        try {
            val action: AnAction = ActionManager.getInstance().getAction(actionId)
            val context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).add(CommonDataKeys.EDITOR, editor).build()
            val event = TestActionEvent.createTestEvent(action, context)
            action.update(event)
            assertTrue("$actionId is enabled in a shared file", event.presentation.isEnabled)
            action.actionPerformed(event)
        } finally {
            EditorFactory.getInstance().releaseEditor(editor)
        }
    }

    fun testUndoRevertsOnlyTheHostsOwnEdits() {
        val (hosting, guest) = host("src/A.kt", "hello\n")
        val document = document("src/A.kt")
        // The host types a word (three keystrokes, one undo step); then the guest types.
        "abc".forEachIndexed { i, c -> hostTypes(document, 5 + i, c.toString()) }
        waitFor("guest got the host's word") { guest.texts["src/A.kt"] == "helloabc\n" }
        guest.type("src/A.kt", 0, "R")
        waitFor("host got the guest's edit") { document.text == "Rhelloabc\n" }

        // The IDE's own Undo cannot revert the guest's edit any more (it refuses instead).
        runCatching { UndoManager.getInstance(project).undo(TextEditorProvider.getInstance().getTextEditor(EditorFactory.getInstance().createEditor(document, project).also { e -> cleanups += { EditorFactory.getInstance().releaseEditor(e) } })) }
        assertTrue(document.text, document.text.startsWith("R"))

        press("OpenCollab.Undo", document)
        assertEquals("Rhello\n", document.text)
        waitFor("guest sees the undo") { guest.texts["src/A.kt"] == "Rhello\n" }

        guest.type("src/A.kt", 0, ">")
        waitFor("host got more") { document.text == ">Rhello\n" }
        press("OpenCollab.Redo", document)
        assertEquals(">Rhelloabc\n", document.text)
        waitFor("converged") { guest.texts["src/A.kt"] == document.text && hosting.session.documentText("src/A.kt") == document.text }

        // Only the guest's edits are left to undo... and the host has none.
        press("OpenCollab.Undo", document)
        assertEquals(">Rhello\n", document.text)
        press("OpenCollab.Undo", document)
        assertEquals("nothing of the host's left: the guest's text stays", ">Rhello\n", document.text)
    }

    fun testOurUndoComesFirstOnlyInSharedFiles() {
        val undo = ActionManager.getInstance().getAction("OpenCollab.Undo")
        val ideUndo = ActionManager.getInstance().getAction("\$Undo")
        val promoted = SharedUndoPromoter().promote(listOf(ideUndo, undo), SimpleDataContext.getProjectContext(project))
        assertEquals(listOf(undo, ideUndo), promoted)

        // Not in a session: disabled, so the IDE's Undo runs.
        val document = EditorFactory.getInstance().createDocument("x")
        val editor = EditorFactory.getInstance().createEditor(document, project)
        try {
            val event = TestActionEvent.createTestEvent(undo, SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).add(CommonDataKeys.EDITOR, editor).build())
            undo.update(event)
            assertFalse(event.presentation.isEnabled)
        } finally {
            EditorFactory.getInstance().releaseEditor(editor)
        }
    }
}
