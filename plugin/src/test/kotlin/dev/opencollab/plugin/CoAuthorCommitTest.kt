package dev.opencollab.plugin

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.CommitContext
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vcs.checkin.CheckinHandler
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.vcsUtil.VcsUtil
import dev.opencollab.core.session.CoAuthor
import dev.opencollab.plugin.session.CollabSessionService
import dev.opencollab.plugin.vcs.CoAuthorCheckinHandlerFactory
import java.lang.reflect.Proxy
import javax.swing.JCheckBox

/** The commit dialog's option that adds the guests who edited the committed files as co-authors. */
class CoAuthorCommitTest : BasePlatformTestCase() {
    private val ana = CoAuthor("Ana", "ana@example.com")
    private val luis = CoAuthor("Luis", "luis@example.com")
    private val credits get() = CollabSessionService.getInstance(project).commitCredits

    /** A commit dialog with [paths] included and its message. */
    private inner class Panel(var message: String, vararg paths: String) {
        var changes: List<Change> = paths.map { change(it) }
        val panel = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CheckinProjectPanel::class.java)) { proxy, method, args ->
            when (method.name) {
                "getProject" -> project
                "getCommitMessage" -> message
                "setCommitMessage" -> { message = args[0] as String; null }
                "getSelectedChanges" -> changes
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args[0]
                "toString" -> "commit panel"
                else -> null
            }
        } as CheckinProjectPanel
    }

    private fun change(path: String) = Change(null, CurrentContentRevision(VcsUtil.getFilePath("${project.basePath}/$path", false)))

    private fun handler(panel: Panel): CheckinHandler {
        val handler = CoAuthorCheckinHandlerFactory().createHandler(panel.panel, CommitContext())
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        return handler
    }

    override fun tearDown() {
        try {
            credits.clear()
            PropertiesComponent.getInstance(project).unsetValue("dev.opencollab.commitCoAuthors")
        } finally {
            super.tearDown()
        }
    }

    fun testNoOptionWithoutGuestEditsOutsideASession() {
        assertSame(CheckinHandler.DUMMY, CoAuthorCheckinHandlerFactory().createHandler(Panel("x", "a.txt").panel, CommitContext()))
    }

    fun testTheMessageCreditsTheGuestsWhoEditedTheIncludedFiles() {
        credits.record("src/A.kt", ana)
        credits.record("src/B.kt", luis)
        val dialog = Panel("feat: a", "src/A.kt")
        val handler = handler(dialog)
        assertEquals("feat: a\n\n${ana.trailer}", dialog.message)

        // Including another file adds its author; leaving it out again takes them out.
        dialog.changes = listOf(change("src/A.kt"), change("src/B.kt"))
        handler.includedChangesChanged()
        assertEquals("feat: a\n\n${ana.trailer}\n${luis.trailer}", dialog.message)
        dialog.changes = listOf(change("src/A.kt"))
        handler.includedChangesChanged()
        assertEquals("feat: a\n\n${ana.trailer}", dialog.message)

        // Turning the option off takes the lines out.
        val box = handler.beforeCheckinConfigurationPanel!!.component as JCheckBox
        assertTrue(box.text, box.text.contains("Ana"))
        box.doClick()
        assertEquals("feat: a", dialog.message)
        box.doClick()
        assertEquals("feat: a\n\n${ana.trailer}", dialog.message)

        // Committed: only later edits are credited.
        handler.checkinSuccessful()
        assertEquals(listOf(luis), credits.all())
    }

    fun testTheOptionStaysOffOnceTurnedOff() {
        credits.record("a.txt", ana)
        val first = handler(Panel("x", "a.txt"))
        (first.beforeCheckinConfigurationPanel!!.component as JCheckBox).doClick()
        val dialog = Panel("x", "a.txt")
        handler(dialog)
        assertEquals("x", dialog.message)
    }
}
