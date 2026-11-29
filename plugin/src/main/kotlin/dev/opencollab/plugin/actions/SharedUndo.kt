package dev.opencollab.plugin.actions

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.ActionPromoter
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.project.DumbAware
import dev.opencollab.plugin.OpenCollabBundle
import dev.opencollab.plugin.bridge.IdeBridge
import dev.opencollab.plugin.session.CollabSessionService

/**
 * Undo and Redo (with the IDE's own shortcuts) in documents shared in a session: they revert only
 * your own edits, never what the others wrote. Elsewhere they are disabled and the IDE's Undo and
 * Redo run as usual.
 */
abstract class SharedUndoAction(private val redo: Boolean) : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    private fun bridgeFor(e: AnActionEvent): IdeBridge? {
        val project = e.project ?: return null
        return when (val mode = CollabSessionService.getInstance(project).mode) {
            is CollabSessionService.Mode.Hosting -> mode.bridge
            is CollabSessionService.Mode.Joined -> mode.bridge
            else -> null
        }
    }

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val bridge = bridgeFor(e)
        // Enabled in every shared document, even with nothing to undo: the IDE's own Undo would
        // otherwise run and could revert someone else's edit.
        e.presentation.isEnabledAndVisible = editor != null && bridge != null && bridge.handlesUndo(editor.document)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val bridge = bridgeFor(e) ?: return
        val offset = bridge.undoOwn(editor.document, redo)
        if (offset == null) {
            HintManager.getInstance().showInformationHint(editor, OpenCollabBundle.message(if (redo) "undo.nothing.redo" else "undo.nothing.undo"))
            return
        }
        editor.caretModel.moveToOffset(offset.coerceIn(0, editor.document.textLength))
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
    }
}

class SharedUndo : SharedUndoAction(redo = false)

class SharedRedo : SharedUndoAction(redo = true)

/** Puts [SharedUndoAction]s before the IDE's Undo and Redo, which share their shortcuts. */
class SharedUndoPromoter : ActionPromoter {
    override fun promote(actions: List<AnAction>, context: DataContext): List<AnAction> {
        val shared = actions.filterIsInstance<SharedUndoAction>()
        return if (shared.isEmpty()) emptyList() else shared + (actions - shared.toSet())
    }
}
