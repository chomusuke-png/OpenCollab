package dev.opencollab.plugin.ui

import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.ProjectViewNodeDecorator
import com.intellij.ui.SimpleTextAttributes
import dev.opencollab.core.protocol.ParticipantInfo
import dev.opencollab.plugin.bridge.PresenceRenderer
import dev.opencollab.plugin.session.CollabSessionService

/**
 * Shows in the project tree who is where during a session: the names of the others, in their
 * caret color, next to the file each one has in front of them, and a dot per person next to the
 * folders that hold those files (so a collapsed folder still tells).
 */
class ParticipantsTreeDecorator : ProjectViewNodeDecorator {
    override fun decorate(node: ProjectViewNode<*>, data: PresentationData) {
        val project = node.project ?: return
        if (project.isDisposed) return
        val bridge = when (val mode = CollabSessionService.getInstance(project).mode) {
            is CollabSessionService.Mode.Hosting -> mode.bridge
            is CollabSessionService.Mode.Joined -> mode.bridge
            else -> return
        }
        val file = node.virtualFile ?: return
        val path = if (file.isDirectory && file.toNioPathOrNull() == bridge.root) "" else bridge.pathOf(file) ?: return
        val inFile = if (file.isDirectory) emptyList() else bridge.participantsIn(path)
        val inFolder = if (file.isDirectory) bridge.participantsUnder(path) else emptyList()
        if (inFile.isEmpty() && inFolder.isEmpty()) return
        decorate(data, inFile, inFolder)
    }

    private fun com.intellij.openapi.vfs.VirtualFile.toNioPathOrNull() = try { toNioPath() } catch (e: UnsupportedOperationException) { null }

    companion object {
        /** Adds [inFile]'s names, or a dot for each of [inFolder], after the node's own text. */
        fun decorate(data: PresentationData, inFile: List<ParticipantInfo>, inFolder: List<ParticipantInfo>) {
            // Colored fragments replace the plain text: keep the node's name first.
            if (data.coloredText.isEmpty()) data.presentableText?.let { data.addText(it, SimpleTextAttributes.REGULAR_ATTRIBUTES) }
            if (inFile.isNotEmpty()) {
                data.addText("  ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                inFile.forEachIndexed { i, p ->
                    if (i > 0) data.addText(", ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    data.addText("● " + p.displayName, attributes(p))
                }
            } else {
                data.addText(" ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                inFolder.forEach { data.addText("●", attributes(it)) }
                data.tooltip = inFolder.joinToString { it.displayName }
            }
        }

        private fun attributes(p: ParticipantInfo) =
            SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, PresenceRenderer.colorFor(p.colorIndex))

        /** Visible for tests: the text [decorate] would show. */
        fun text(data: PresentationData): String = data.coloredText.joinToString("") { it.text }
    }
}
