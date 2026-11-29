package dev.opencollab.plugin.vcs

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.CommitContext
import com.intellij.openapi.vcs.checkin.CheckinHandler
import com.intellij.openapi.vcs.checkin.CheckinHandlerFactory
import com.intellij.openapi.vcs.ui.RefreshableOnComponent
import com.intellij.ui.components.JBCheckBox
import dev.opencollab.core.session.CoAuthor
import dev.opencollab.core.session.CommitCredits
import dev.opencollab.plugin.OpenCollabBundle.message
import dev.opencollab.plugin.session.CollabSessionService
import dev.opencollab.plugin.settings.OpenCollabSettings
import java.nio.file.Path
import javax.swing.JComponent

/**
 * Credits OpenCollab guests in the host's commits: while the host commits files that guests edited
 * (and those guests gave an email), a commit option adds a `Co-authored-by` line for each of them to
 * the commit message, where the host sees and can edit them. Turning the option off takes them out.
 */
class CoAuthorCheckinHandlerFactory : CheckinHandlerFactory() {
    override fun createHandler(panel: CheckinProjectPanel, commitContext: CommitContext): CheckinHandler {
        if (!OpenCollabSettings.getInstance().state.creditCoAuthors) return CheckinHandler.DUMMY
        val service = CollabSessionService.getInstance(panel.project)
        if (service.commitCredits.all().isEmpty() && service.mode !is CollabSessionService.Mode.Hosting) return CheckinHandler.DUMMY
        return CoAuthorCheckinHandler(panel, service)
    }
}

internal class CoAuthorCheckinHandler(private val panel: CheckinProjectPanel, private val service: CollabSessionService) : CheckinHandler() {
    private val properties = PropertiesComponent.getInstance(panel.project)
    private var enabled: Boolean
        get() = properties.getBoolean(ENABLED_KEY, true)
        set(value) = properties.setValue(ENABLED_KEY, value, true)
    /** The co-authors whose lines this handler put in the message, to take out exactly those. */
    private var added: List<CoAuthor> = emptyList()
    private val box = JBCheckBox(message("commit.coauthors.option"), enabled).apply {
        toolTipText = message("commit.coauthors.tooltip")
        addActionListener { enabled = isSelected; update() }
    }

    init {
        // The message field gets its text (a draft, a template) after the handlers are created.
        ApplicationManager.getApplication().invokeLater({ update() }, ModalityState.any())
    }

    override fun getBeforeCheckinConfigurationPanel(): RefreshableOnComponent = object : RefreshableOnComponent {
        override fun getComponent(): JComponent = box
        override fun saveState() {}
        override fun restoreState() { box.isSelected = enabled }
    }

    override fun includedChangesChanged() = update()

    override fun checkinSuccessful() {
        service.commitCredits.committed(committedPaths())
    }

    private fun committedPaths(): List<String> = panel.selectedChanges.flatMap(::pathsOf).distinct()

    private fun pathsOf(change: Change): List<String> =
        listOfNotNull(change.beforeRevision?.file, change.afterRevision?.file)
            .mapNotNull { service.projectRelative(Path.of(it.path)) }

    /** Brings the message's co-author lines in line with the option and the included files. EDT. */
    private fun update() {
        if (panel.project.isDisposed) return
        val wanted = if (box.isSelected) service.commitCredits.forPaths(committedPaths()) else emptyList()
        box.text = if (wanted.isEmpty()) message("commit.coauthors.option") else message("commit.coauthors.option.names", wanted.joinToString { it.name })
        if (wanted == added) return
        val current = panel.commitMessage
        val updated = CommitCredits.withTrailers(CommitCredits.withoutTrailers(current, added - wanted.toSet()), wanted)
        added = wanted
        if (updated != current) panel.setCommitMessage(updated)
    }

    private companion object {
        const val ENABLED_KEY = "dev.opencollab.commitCoAuthors"
    }
}
