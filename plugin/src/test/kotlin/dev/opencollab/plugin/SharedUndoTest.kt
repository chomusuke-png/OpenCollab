package dev.opencollab.plugin

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import dev.opencollab.core.files.MirrorWorkspace
import dev.opencollab.core.session.ClientState
import dev.opencollab.core.session.CollabClient
import dev.opencollab.core.session.ReconnectPolicy
import dev.opencollab.core.util.SystemScheduler
import dev.opencollab.plugin.actions.SharedUndoPromoter
import dev.opencollab.plugin.session.CollabSessionService
import dev.opencollab.plugin.settings.OpenCollabSettings
import dev.opencollab.transport.Invite
import java.nio.file.Files
import java.nio.file.Path

/** Ctrl+Z in a shared file reverts only your own edits, never a guest's (and the other way round). */
class SharedUndoTest : HeavyPlatformTestCase() {
    private val scheduler = SystemScheduler()
    private val cleanups = mutableListOf<() -> Unit>()

    override fun tearDown() {
        try {
            cleanups.reversed().forEach { runCatching(it) }
            CollabSessionService.getInstance(project).leave()
            pumpUntil(2_000) { false }
            scheduler.close()
        } finally {
            super.tearDown()
        }
    }

    private fun pumpUntil(timeoutMs: Long = 15_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            if (condition()) return true
            Thread.sleep(10)
        }
        return false
    }

    private fun waitFor(message: String, condition: () -> Boolean) = assertTrue("Timed out: $message", pumpUntil(condition = condition))

    private fun host(path: String, text: String): Pair<CollabSessionService.Mode.Hosting, RemoteIde> {
        val root = Path.of(project.basePath!!)
        Files.createDirectories(root.resolve(path).parent)
        Files.writeString(root.resolve(path), text)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)!!.refresh(false, true)
        OpenCollabSettings.getInstance().state.apply {
            enableDirect = true; approveJoins = false; enableRelay = false; bindAddress = "127.0.0.1"; port = 0; advertisedHosts = ""; displayName = "Host"
        }
        val service = CollabSessionService.getInstance(project)
        service.startHosting()
        waitFor("hosting") { service.mode is CollabSessionService.Mode.Hosting }
        val hosting = service.mode as CollabSessionService.Mode.Hosting
        val guest = RemoteIde("Guest")
        val invite = Invite.decode(hosting.editorInvite)
        guest.client = CollabClient(invite.connector(), "Guest", invite.token, guest, guest.edt, scheduler, MirrorWorkspace(tempDir("oc-guest")), ReconnectPolicy(maxAttempts = 2))
        cleanups += { guest.client.close(); guest.client.awaitClosed() }
        guest.client.start()
        waitFor("guest connected") { guest.client.state == ClientState.CONNECTED }
        guest.open(path, text)
        waitFor("guest synced") { guest.onEdt { guest.client.isDocumentSynced(path) } }
        return hosting to guest
    }

    private fun document(path: String): Document =
        FileDocumentManager.getInstance().getDocument(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(project.basePath!!, path))!!)!!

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
