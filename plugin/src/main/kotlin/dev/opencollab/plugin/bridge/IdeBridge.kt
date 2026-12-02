package dev.opencollab.plugin.bridge

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.DocumentReferenceManager
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.command.undo.UndoUtil
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import dev.opencollab.core.files.SafePath
import dev.opencollab.core.ot.TextOperation
import dev.opencollab.core.ot.UndoHistory
import dev.opencollab.core.protocol.ChatEntry
import dev.opencollab.core.protocol.FileMutation
import dev.opencollab.core.protocol.FileOpKind
import dev.opencollab.core.protocol.Message
import dev.opencollab.core.protocol.MessageCodec
import dev.opencollab.core.protocol.ParticipantInfo
import dev.opencollab.core.protocol.Role
import dev.opencollab.core.protocol.RunTarget
import dev.opencollab.core.protocol.TextRange
import dev.opencollab.core.session.ClientHandler
import dev.opencollab.core.session.ClientState
import dev.opencollab.core.session.CollabClient
import dev.opencollab.plugin.OpenCollabBundle
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** Events the bridge reports to the session service / UI. */
interface BridgeListener {
    fun onStateChanged(state: ClientState, detail: String) {}
    fun onParticipantsChanged(participants: List<ParticipantInfo>) {}
    fun onRoleChanged(role: Role) {}
    /** Waiting for the host to let us in. */
    fun onJoinPending(timeoutMillis: Long) {}
    /** What the host allows us changed. */
    fun onPermissionsChanged(permissions: Set<String>) {}
    fun onLog(message: String) {}
    /** The session has been running for [sessionAgeMillis] (sent by the host on every (re)connect). */
    fun onSessionAge(sessionAgeMillis: Long) {}
    fun onLatencies(millis: Map<String, Int>) {}
    fun onChat(entry: ChatEntry) {}
    fun onChatHistory(entries: List<ChatEntry>) {}
    fun onChatTyping(participantId: String, typing: Boolean) {}
    /** Started following [participantId], or stopped (null). EDT. */
    fun onFollowingChanged(participantId: String?) {}
    fun onConsoleStarted(started: Message.ConsoleStarted) {}
    fun onConsoleOutput(output: Message.ConsoleOutput) {}
    fun onConsoleEnded(ended: Message.ConsoleEnded) {}
    fun onRunTargets(targets: List<RunTarget>) {}
    fun onRunResponse(response: Message.RunResponse) {}
    /** The host IDE's test events, debugger state, breakpoints, VCS status or code style (I/O thread). */
    fun onHostIdeState(message: Message) {}
    /** The host's shared ports as opened on this computer (any thread). */
    fun onForwardedPorts(ports: List<dev.opencollab.core.session.ForwardedPort>) {}
    /** The host refused a connection to its shared [port] ([dev.opencollab.core.protocol.TunnelRefusal]). */
    fun onTunnelRefused(port: Int, reason: String) {}
}

/**
 * Connects one project's editors and virtual file system to a [CollabClient].
 *
 * The same bridge runs on the host (connected in-process to the authoritative session)
 * and on guests. All document work happens on the EDT inside write actions; network I/O
 * is never performed on the EDT (the client only enqueues messages).
 */
class IdeBridge(
    val project: Project,
    val root: Path,
    val isHost: Boolean,
    private val listener: BridgeListener,
) : ClientHandler, RemoteChangeSuppression, Disposable {
    lateinit var client: CollabClient

    val writer = VfsTreeWriter(root, this)
    private val log = logger<IdeBridge>()
    private val applyingRemote = ThreadLocal.withInitial { 0 }
    private val suppressedPaths = ConcurrentHashMap<String, Long>()
    private val participants = ConcurrentHashMap<String, ParticipantInfo>()
    private val renderer = PresenceRenderer(project)
    /** The shared file each other participant has in front of them, by participant id (for the project tree). */
    private val fileOfParticipant = ConcurrentHashMap<String, String>()
    @Volatile private var treeRefreshPending = false
    /** Each shared document's undo and redo of this participant's own edits (EDT). */
    private val undoHistories = HashMap<String, UndoHistory>()
    /** Set while [undoOwn] changes a document: that change is not a new edit to record. */
    private var applyingOwnUndo = false
    /** The latest recorded edit, to merge typing into one undo step. */
    private var lastEdit: RecordedEdit? = null
    private class RecordedEdit(val path: String, val command: Any?, val typing: Boolean, val end: Int, val atMillis: Long)
    @Volatile private var installed = false
    @Volatile private var disposed = false

    /** Executor running tasks on the EDT in submission order (the client's document thread). */
    val edtExecutor = Executor { task ->
        ApplicationManager.getApplication().invokeLater({ if (!disposed && !project.isDisposed) task.run() }, ModalityState.nonModal())
    }

    // ---- Installation -----------------------------------------------------------------

    /** Registers listeners. EDT. */
    fun install() {
        if (installed) return
        installed = true
        val multicaster = EditorFactory.getInstance().eventMulticaster
        multicaster.addDocumentListener(documentListener, this)
        multicaster.addCaretListener(caretListener, this)
        multicaster.addSelectionListener(selectionListener, this)
        multicaster.addEditorMouseListener(followMouseListener, this)
        EditorFactory.getInstance().addEditorFactoryListener(editorFactoryListener, this)
        val projectBus = project.messageBus.connect(this)
        projectBus.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, fileEditorListener)
        val appBus = ApplicationManager.getApplication().messageBus.connect(this)
        appBus.subscribe(VirtualFileManager.VFS_CHANGES, vfsListener)
        appBus.subscribe(FileDocumentManagerListener.TOPIC, saveListener)
    }

    override fun dispose() {
        disposed = true
        fileOfParticipant.clear()
        ApplicationManager.getApplication().invokeLater({
            renderer.clearAll()
            setAllReadOnly(false)
            if (!project.isDisposed) com.intellij.ide.projectView.ProjectView.getInstance(project).refresh()
        }, ModalityState.any())
    }

    // ---- Paths ------------------------------------------------------------------------

    fun pathOf(file: VirtualFile?): String? {
        if (file == null || !file.isInLocalFileSystem) return null
        return try { SafePath.relativize(root, file.toNioPath()) } catch (e: UnsupportedOperationException) { null }
    }

    private fun pathOf(document: Document): String? = pathOf(FileDocumentManager.getInstance().getFile(document))

    private fun fileOf(path: String): VirtualFile? {
        val target = try { SafePath.resolveInside(root, path) } catch (e: SecurityException) { return null }
        return LocalFileSystem.getInstance().findFileByNioFile(target)
    }

    private fun documentOf(path: String): Document? = fileOf(path)?.let { FileDocumentManager.getInstance().getDocument(it) }

    private fun isTextShareable(file: VirtualFile, path: String): Boolean =
        !file.isDirectory && !file.fileType.isBinary && client.sharingRules.isShared(path) &&
            client.sharingRules.isSizeAllowed(file.length) && file.length <= MessageCodec.MAX_DOCUMENT_CHARS

    // ---- Suppression ------------------------------------------------------------------

    override fun <T> whileApplyingRemote(block: () -> T): T {
        applyingRemote.set(applyingRemote.get() + 1)
        try {
            return block()
        } finally {
            applyingRemote.set(applyingRemote.get() - 1)
        }
    }

    override fun suppressPath(path: String) {
        suppressedPaths[path] = System.currentTimeMillis() + 60_000
    }

    private fun isSuppressed(path: String): Boolean {
        if (applyingRemote.get() > 0) return true
        val now = System.currentTimeMillis()
        suppressedPaths.entries.removeIf { it.value < now }
        return suppressedPaths.remove(path) != null
    }

    // ---- ClientHandler: state ---------------------------------------------------------

    override fun onStateChanged(state: ClientState, detail: String) {
        if (state == ClientState.SYNCING) writer.bulk = true
        if (state == ClientState.CONNECTED || state == ClientState.DISCONNECTED) writer.bulk = false
        if (state == ClientState.CONNECTED && !isHost) edtExecutor.execute { openEditorsDocuments() }
        listener.onStateChanged(state, detail)
    }

    override fun onWelcome(welcome: Message.Welcome) {
        listener.onSessionAge(welcome.sessionAgeMillis)
        if (!isHost) edtExecutor.execute { setAllReadOnly(welcome.role == Role.VIEWER) }
    }

    override fun onLatencies(millis: Map<String, Int>) = listener.onLatencies(millis)
    override fun onChat(entry: ChatEntry) = listener.onChat(entry)
    override fun onChatTyping(participantId: String, typing: Boolean) = listener.onChatTyping(participantId, typing)
    override fun onChatHistory(entries: List<ChatEntry>) = listener.onChatHistory(entries)
    override fun onConsoleStarted(started: Message.ConsoleStarted) = listener.onConsoleStarted(started)
    override fun onConsoleOutput(output: Message.ConsoleOutput) = listener.onConsoleOutput(output)
    override fun onConsoleEnded(ended: Message.ConsoleEnded) = listener.onConsoleEnded(ended)
    override fun onRunTargets(targets: List<RunTarget>) = listener.onRunTargets(targets)
    override fun onRunResponse(response: Message.RunResponse) = listener.onRunResponse(response)
    override fun onHostIdeState(message: Message) = listener.onHostIdeState(message)
    override fun onForwardedPorts(ports: List<dev.opencollab.core.session.ForwardedPort>) = listener.onForwardedPorts(ports)
    override fun onTunnelRefused(port: Int, reason: String) = listener.onTunnelRefused(port, reason)

    override fun onParticipantsChanged(participants: List<ParticipantInfo>) {
        this.participants.clear()
        participants.forEach { this.participants[it.id] = it }
        fileOfParticipant.keys.retainAll(this.participants.keys)
        refreshProjectTree() // names and colors may have changed
        listener.onParticipantsChanged(participants)
    }

    override fun onRoleChanged(role: Role) {
        if (!isHost) edtExecutor.execute { setAllReadOnly(role == Role.VIEWER) }
        listener.onRoleChanged(role)
    }

    override fun onJoinPending(timeoutMillis: Long) = listener.onJoinPending(timeoutMillis)

    override fun onPermissionsChanged(permissions: Set<String>) = listener.onPermissionsChanged(permissions)

    override fun onLog(message: String) = listener.onLog(message)

    // ---- ClientHandler: documents (EDT) -----------------------------------------------

    override fun applyRemoteEdit(path: String, op: TextOperation) {
        val document = documentOf(path)
        if (document == null) {
            listener.onLog(OpenCollabBundle.message("bridge.remote.edit.missing", path))
            return
        }
        if (document.textLength != op.baseLength) {
            // Local document diverged from what the OT client believes (should not happen):
            // re-register it and let the server state win via the rebase path.
            log.warn("OpenCollab: document $path length ${document.textLength} != ${op.baseLength}; resynchronising")
            undoHistories.remove(path)
            client.closeDocument(path)
            client.openDocument(path, document.text)
            return
        }
        whileApplyingRemote {
            CommandProcessor.getInstance().runUndoTransparentAction {
                ApplicationManager.getApplication().runWriteAction {
                    val wasReadOnly = !document.isWritable
                    if (wasReadOnly) document.setReadOnly(false)
                    try {
                        // Not in the IDE's undo history: Ctrl+Z must never revert someone else's edit.
                        UndoUtil.disableUndoIn(document) { applyOperation(document, op) }
                    } finally {
                        if (wasReadOnly) document.setReadOnly(true)
                    }
                }
            }
        }
        blockIdeUndo(document)
        undoHistories[path]?.remote(op)
    }

    /**
     * The IDE's own undo history no longer matches [document] (it changed without being recorded):
     * a barrier stops the IDE from undoing older steps at the wrong place. [undoOwn] undoes instead.
     */
    private fun blockIdeUndo(document: Document) {
        if (project.isDisposed) return
        UndoManager.getInstance(project).nonundoableActionPerformed(DocumentReferenceManager.getInstance().create(document), false)
    }

    // ---- Undo and redo of one's own edits (EDT) -----------------------------------------

    /** Whether [undoOwn] handles undo in [document]: a document shared in this session. */
    fun handlesUndo(document: Document): Boolean {
        val path = pathOf(document) ?: return false
        return client.isDocumentOpen(path)
    }

    fun canUndoOwn(document: Document, redo: Boolean): Boolean {
        val history = pathOf(document)?.let { undoHistories[it] } ?: return false
        return if (redo) history.canRedo else history.canUndo
    }

    /**
     * Undoes (or redoes) this participant's latest step in [document], leaving everybody else's
     * edits as they are, and sends that change like any edit. Returns the offset where the text
     * changed, or null when there was nothing to undo.
     */
    fun undoOwn(document: Document, redo: Boolean): Int? {
        val path = pathOf(document) ?: return null
        if (!client.isDocumentOpen(path) || !document.isWritable) return null
        val history = undoHistories[path] ?: return null
        val op = (if (redo) history.redo(document.text) else history.undo(document.text)) ?: return null
        val name = OpenCollabBundle.message(if (redo) "undo.command.redo" else "undo.command.undo")
        applyingOwnUndo = true
        try {
            WriteCommandAction.runWriteCommandAction(project, name, null, {
                UndoUtil.disableUndoIn(document) { applyOperation(document, op) }
            })
        } finally {
            applyingOwnUndo = false
        }
        lastEdit = null
        blockIdeUndo(document)
        return firstChange(op)
    }

    private fun recordOwnEdit(path: String, event: DocumentEvent, newLength: Int) {
        val oldLength = newLength - event.newLength + event.oldLength
        val inverse = TextOperation.replace(newLength, event.offset, event.newLength, event.oldFragment.toString())
        if (inverse.baseLength != newLength || oldLength < 0) return
        val now = System.currentTimeMillis()
        val command = CommandProcessor.getInstance().currentCommand
        val inserted = event.newFragment
        val typing = (event.oldLength == 0 && inserted.length == 1 && !inserted[0].isWhitespace()) ||
            (event.newLength == 0 && event.oldLength == 1)
        val end = if (event.newLength > 0) event.offset + event.newLength else event.offset
        val last = lastEdit
        val merge = last != null && last.path == path && (
            (command != null && command === last.command) ||
                (typing && last.typing && now - last.atMillis < TYPING_MERGE_MILLIS && (event.offset == last.end || end == last.end - 1))
            )
        undoHistories.getOrPut(path) { UndoHistory() }.recordLocal(inverse, merge, now)
        lastEdit = RecordedEdit(path, command, typing, end, now)
    }

    override fun onDocumentSaved(path: String) {
        if (isHost) return
        val document = documentOf(path) ?: return
        whileApplyingRemote { FileDocumentManager.getInstance().saveDocument(document) }
    }

    override fun onDocumentUnavailable(path: String, reason: String) {
        undoHistories.remove(path)
        listener.onLog(OpenCollabBundle.message("bridge.doc.unavailable", path, reason))
    }

    override fun onPresence(presence: Message.PresenceBroadcast) {
        val who = participants[presence.participantId]
        renderer.update(presence, who?.displayName ?: "?", who?.colorIndex ?: 0, ::documentOf)
        if (presence.participantId == followingId) jumpTo(presence.participantId)
        val path = presence.path?.takeIf { presence.participantId != client.participantId }
        val before = if (path == null) fileOfParticipant.remove(presence.participantId) else fileOfParticipant.put(presence.participantId, path)
        if (before != path) refreshProjectTree()
    }

    override fun onParticipantLeft(participantId: String) {
        renderer.remove(participantId)
        if (fileOfParticipant.remove(participantId) != null) refreshProjectTree()
        if (participantId == followingId) stopFollowing()
    }

    fun presenceOf(participantId: String) = renderer.presenceOf(participantId)

    // ---- Who is where, for the project tree (any thread) ------------------------------

    /** The other participants who have the shared file [path] in front of them. */
    fun participantsIn(path: String): List<ParticipantInfo> =
        fileOfParticipant.entries.filter { it.value == path }.mapNotNull { participants[it.key] }.sortedBy { it.displayName.lowercase() }

    /** The other participants who are in a file inside the folder [path] ("" is the project folder). */
    fun participantsUnder(path: String): List<ParticipantInfo> {
        val prefix = if (path.isEmpty()) "" else "$path/"
        return fileOfParticipant.entries.filter { it.value.startsWith(prefix) }.mapNotNull { participants[it.key] }
            .distinctBy { it.id }.sortedBy { it.displayName.lowercase() }
    }

    /** Redraws the project tree's names once, shortly after a burst of changes. */
    private fun refreshProjectTree() {
        if (treeRefreshPending || project.isDisposed) return
        treeRefreshPending = true
        com.intellij.util.concurrency.AppExecutorUtil.getAppScheduledExecutorService().schedule({
            ApplicationManager.getApplication().invokeLater({
                treeRefreshPending = false
                if (!project.isDisposed) com.intellij.ide.projectView.ProjectView.getInstance(project).refresh()
            }, ModalityState.any())
        }, TREE_REFRESH_DELAY_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    // ---- Following (EDT) ---------------------------------------------------------------

    /** The participant whose file and caret this IDE keeps showing, if any. */
    var followingId: String? = null
        private set
    /** Caret moves until then come from our own navigation, not from the user. */
    private var ignoreCaretUntil = 0L

    /**
     * Keeps showing [participantId]'s file and caret until the user clicks or types in an
     * editor, or stops. Returns false if they have no shared file open right now (following
     * still starts and catches up once they open one).
     */
    fun startFollowing(participantId: String): Boolean {
        if (followingId != participantId) {
            followingId = participantId
            listener.onFollowingChanged(participantId)
        }
        return jumpTo(participantId)
    }

    fun stopFollowing() {
        if (followingId == null) return
        followingId = null
        listener.onFollowingChanged(null)
    }

    /** Opens the file a participant is looking at, at their caret, without taking focus. */
    private fun jumpTo(participantId: String): Boolean {
        val p = renderer.presenceOf(participantId) ?: return false
        val path = p.path ?: return false
        val file = fileOf(path) ?: return false
        ignoreCaretUntil = System.currentTimeMillis() + 300
        OpenFileDescriptor(project, file, p.caret).navigate(false)
        return true
    }

    /** A click in one of this project's editors means the user took over. */
    private val followMouseListener = object : EditorMouseListener {
        override fun mousePressed(event: EditorMouseEvent) {
            if (event.editor.project == project) stopFollowing()
        }
    }

    // ---- ClientHandler: files (client I/O thread) -------------------------------------

    override fun onFilesChanged(paths: Collection<String>, initial: Boolean) {
        if (initial) {
            val rootDir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root) ?: return
            VfsUtil.markDirtyAndRefresh(true, true, true, rootDir)
            listener.onLog(OpenCollabBundle.message("bridge.snapshot", paths.size))
        }
    }

    private val lastRestore = ConcurrentHashMap<String, Long>()

    override fun onFileRequestFailed(mutation: FileMutation, error: String) {
        listener.onLog(OpenCollabBundle.message("bridge.refused", OpenCollabBundle.message("file.op.${mutation.kind.name}"), mutation.path, error))
        // Bring host-owned files back to the host's version (at most once a minute per path,
        // so a tool that keeps rewriting a file cannot cause a restore loop).
        val now = System.currentTimeMillis()
        val paths = listOfNotNull(mutation.path, mutation.newPath).filter { path ->
            client.mirror?.isTracked(path) == true && (lastRestore.put(path, now)?.let { now - it > 60_000 } ?: true)
        }
        client.restoreFromHost(paths)
    }

    // ---- Editor listeners (EDT) ---------------------------------------------------------

    private fun openEditorsDocuments() {
        for (file in FileEditorManager.getInstance(project).openFiles) openDocumentFor(file)
    }

    private fun openDocumentFor(file: VirtualFile) {
        if (isHost || client.state != ClientState.CONNECTED) return
        val path = pathOf(file) ?: return
        if (!isTextShareable(file, path) || client.isDocumentOpen(path)) return
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return
        client.openDocument(path, document.text)
        updateReadOnly(document)
    }

    private fun updateReadOnly(document: Document) {
        if (isHost) return
        val path = pathOf(document) ?: return
        val readOnly = client.role == Role.VIEWER || client.sharingRules.isGuestReadOnly(path)
        if (readOnly == !document.isWritable) return
        document.setReadOnly(readOnly)
    }

    private fun setAllReadOnly(readOnly: Boolean) {
        if (isHost) return
        for (file in FileEditorManager.getInstance(project).openFiles) {
            val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: continue
            if (pathOf(file) == null) continue
            if (!readOnly) document.setReadOnly(false) else updateReadOnly(document)
        }
    }

    private val documentListener = object : DocumentListener {
        override fun beforeDocumentChange(event: DocumentEvent) {
            if (applyingRemote.get() > 0 || isHost) return
            if (client.state != ClientState.CONNECTED || !client.role.canEdit) return
            val path = pathOf(event.document) ?: return
            if (client.isDocumentOpen(path)) return
            val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
            if (!isTextShareable(file, path)) return
            // Edited without an editor (refactoring, code generation): register with the pre-change text.
            client.openDocument(path, event.document.text)
        }

        override fun documentChanged(event: DocumentEvent) {
            if (applyingRemote.get() > 0) return
            val path = pathOf(event.document) ?: return
            if (!client.isDocumentOpen(path)) return
            val newLength = event.document.textLength
            val oldLength = newLength - event.newLength + event.oldLength
            val op = TextOperation.replace(oldLength, event.offset, event.oldLength, event.newFragment.toString())
            client.localEdit(path, op)
            if (!applyingOwnUndo && client.role.canEdit) recordOwnEdit(path, event, newLength)
        }
    }

    private fun sendPresence(editor: Editor) {
        if (editor.project != null && editor.project != project) return
        val path = pathOf(editor.document) ?: return
        if (!client.sharingRules.isShared(path)) return
        val caretModel = editor.caretModel
        val selections = caretModel.allCarets.filter { it.hasSelection() }.map { TextRange(it.selectionStart, it.selectionEnd) }
        client.updatePresence(path, caretModel.offset, selections)
    }

    private val caretListener = object : CaretListener {
        override fun caretPositionChanged(event: CaretEvent) {
            // Moving the caret yourself (typing, arrow keys) in a focused editor ends following.
            if (followingId != null && applyingRemote.get() == 0 && System.currentTimeMillis() > ignoreCaretUntil &&
                event.editor.contentComponent.hasFocus()
            ) stopFollowing()
            sendPresence(event.editor)
        }
    }

    private val selectionListener = object : SelectionListener {
        override fun selectionChanged(e: SelectionEvent) = sendPresence(e.editor)
    }

    private val editorFactoryListener = object : EditorFactoryListener {
        override fun editorCreated(event: EditorFactoryEvent) {
            val editor = event.editor
            if (editor.project != null && editor.project != project) return
            val path = pathOf(editor.document) ?: return
            renderer.editorOpened(editor, path) { id -> participants[id]?.let { it.displayName to it.colorIndex } ?: ("?" to 0) }
            if (!isHost) updateReadOnly(editor.document)
        }
    }

    private val fileEditorListener = object : FileEditorManagerListener {
        override fun fileOpened(source: FileEditorManager, file: VirtualFile) = openDocumentFor(file)

        override fun selectionChanged(event: FileEditorManagerEvent) {
            val editor = FileEditorManager.getInstance(project).selectedTextEditor
            if (editor != null) sendPresence(editor) else client.updatePresence(null, 0, emptyList())
        }
    }

    private val saveListener = object : FileDocumentManagerListener {
        override fun beforeDocumentSaving(document: Document) {
            if (!isHost || applyingRemote.get() > 0) return
            val path = pathOf(document) ?: return
            if (client.isDocumentOpen(path)) client.documentSaved(path)
        }
    }

    // ---- VFS listener ---------------------------------------------------------------

    private val vfsListener = object : BulkFileListener {
        override fun after(events: List<VFileEvent>) {
            if (disposed || client.state != ClientState.CONNECTED) return
            for (event in events) {
                try {
                    handleVfsEvent(event)
                } catch (e: Exception) {
                    log.warn("OpenCollab: failed to handle $event", e)
                }
            }
        }
    }

    private fun relative(absolute: String): String? =
        try { SafePath.relativize(root, Path.of(absolute)) } catch (e: Exception) { null }

    private fun handleVfsEvent(event: VFileEvent) {
        if (!event.isFromRefresh && applyingRemote.get() > 0) return
        val mutation: FileMutation = when (event) {
            is VFileCreateEvent -> {
                val path = relative(event.path) ?: return
                if (isSuppressed(path)) return
                if (event.isDirectory) {
                    scanCreatedDirectory(path)
                    FileMutation(FileOpKind.CREATE_DIRECTORY, path)
                } else {
                    val content = readContent(event.file ?: return) ?: return
                    FileMutation(FileOpKind.CREATE_FILE, path, contentBase64 = content.base64)
                }
            }
            is VFileCopyEvent -> {
                val created = event.newParent.findChild(event.newChildName) ?: return
                val path = pathOf(created) ?: return
                if (isSuppressed(path)) return
                val content = readContent(created) ?: return
                FileMutation(FileOpKind.CREATE_FILE, path, contentBase64 = content.base64)
            }
            is VFileContentChangeEvent -> {
                val path = relative(event.path) ?: return
                if (isSuppressed(path)) return
                // Shared documents travel through OT; guests never upload their saves of them.
                if (!isHost && client.isDocumentOpen(path)) return
                val content = readContent(event.file) ?: return
                FileMutation(FileOpKind.WRITE, path, contentBase64 = content.base64)
            }
            is VFileDeleteEvent -> {
                val path = relative(event.path) ?: return
                if (isSuppressed(path)) return
                FileMutation(FileOpKind.DELETE, path)
            }
            is VFileMoveEvent -> {
                val from = relative(event.oldPath) ?: return
                val to = relative(event.newPath) ?: return
                if (isSuppressed(from) || isSuppressed(to)) return
                FileMutation(FileOpKind.RENAME, from, newPath = to)
            }
            is VFilePropertyChangeEvent -> {
                if (event.propertyName != VirtualFile.PROP_NAME) return
                val from = relative(event.oldPath) ?: return
                val to = relative(event.newPath) ?: return
                if (isSuppressed(from) || isSuppressed(to)) return
                FileMutation(FileOpKind.RENAME, from, newPath = to)
            }
            else -> return
        }
        val rules = client.sharingRules
        val involved = listOfNotNull(mutation.path, mutation.newPath)
        if (involved.none { rules.isShared(it) }) return
        if (!isHost) {
            if (!client.role.canEdit || involved.any { rules.isGuestReadOnly(it) }) {
                // Typically the guest IDE writing its own project files (.idea, *.iml): keep it local.
                log.debug("OpenCollab: local change to ${mutation.path} is not shared (read-only for this participant)")
                return
            }
            if (mutation.kind == FileOpKind.RENAME && involved.any { !rules.isShared(it) }) {
                log.debug("OpenCollab: rename of ${mutation.path} involves an unshared path; not sent")
                return
            }
        }
        client.requestFileChange(mutation)
    }

    /** Content of a changed file: inline when small, [base64] = null when guests must stream it. */
    private class Content(val base64: String?)

    /** Returns null when the change must not be sent at all. */
    private fun readContent(file: VirtualFile): Content? {
        if (file.isDirectory || !file.isValid) return null
        if (!client.sharingRules.isSizeAllowed(file.length)) return null
        if (file.length > MessageCodec.MAX_INLINE_FILE_BYTES) {
            if (isHost) return Content(null) // announced without content; guests download it in chunks
            listener.onLog(OpenCollabBundle.message("bridge.too.large.upload", pathOf(file) ?: file.name, MessageCodec.MAX_INLINE_FILE_BYTES / (1024 * 1024)))
            return null
        }
        return Content(MessageCodec.encodeBase64(file.contentsToByteArray()))
    }

    /** A directory that appears with content (unzip, paste) only produces one VFS event. */
    private fun scanCreatedDirectory(dirPath: String) {
        val dir = try { SafePath.resolveInside(root, dirPath) } catch (e: SecurityException) { return }
        ApplicationManager.getApplication().executeOnPooledThread {
            val rules = client.sharingRules
            try {
                Files.walk(dir).use { stream ->
                    stream.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.forEach { file ->
                        val rel = SafePath.relativize(root, file) ?: return@forEach
                        val size = Files.size(file)
                        if (!rules.isShared(rel) || !rules.isSizeAllowed(size)) return@forEach
                        val inline = size <= MessageCodec.MAX_INLINE_FILE_BYTES
                        if (!inline && !isHost) return@forEach // guests cannot upload large files
                        client.requestFileChange(
                            FileMutation(
                                FileOpKind.CREATE_FILE, rel,
                                contentBase64 = if (inline) MessageCodec.encodeBase64(Files.readAllBytes(file)) else null,
                            ),
                        )
                    }
                }
            } catch (e: Exception) {
                log.warn("OpenCollab: could not scan $dirPath", e)
            }
        }
    }

    companion object {
        private const val TREE_REFRESH_DELAY_MS = 200L

        /** Edits typed this close together undo as one step. */
        private const val TYPING_MERGE_MILLIS = 1_500L

        /** Where [op] first changes the text. */
        fun firstChange(op: TextOperation): Int {
            val first = op.toWire().firstOrNull()
            return if (first is Int && first > 0) first else 0
        }

        /** Applies [op] to [document]; caller holds the write lock. */
        fun applyOperation(document: Document, op: TextOperation) {
            var position = 0
            for (component in op.toWire()) {
                when {
                    component is String -> {
                        document.insertString(position, component)
                        position += component.length
                    }
                    (component as Int) > 0 -> position += component
                    else -> document.deleteString(position, position - component)
                }
            }
        }

    }

    init {
        Disposer.register(project, this)
    }
}
