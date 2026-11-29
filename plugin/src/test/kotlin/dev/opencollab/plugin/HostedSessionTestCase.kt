package dev.opencollab.plugin

import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import dev.opencollab.core.files.MirrorWorkspace
import dev.opencollab.core.session.ClientState
import dev.opencollab.core.session.CollabClient
import dev.opencollab.core.session.ReconnectPolicy
import dev.opencollab.core.util.SystemScheduler
import dev.opencollab.plugin.session.CollabSessionService
import dev.opencollab.plugin.settings.OpenCollabSettings
import dev.opencollab.transport.Invite
import java.nio.file.Files
import java.nio.file.Path

/** This IDE hosts a session over loopback TLS; headless [RemoteIde]s join it as guests. */
abstract class HostedSessionTestCase : HeavyPlatformTestCase() {
    private val scheduler = SystemScheduler()
    protected val cleanups = mutableListOf<() -> Unit>()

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

    protected fun pumpUntil(timeoutMs: Long = 15_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            if (condition()) return true
            Thread.sleep(10)
        }
        return false
    }

    protected fun waitFor(message: String, condition: () -> Boolean) = assertTrue("Timed out: $message", pumpUntil(condition = condition))

    /** Writes [files] into the project and starts hosting. */
    protected fun startHosting(files: Map<String, String>): CollabSessionService.Mode.Hosting {
        val root = Path.of(project.basePath!!)
        files.forEach { (path, text) ->
            Files.createDirectories(root.resolve(path).parent)
            Files.writeString(root.resolve(path), text)
        }
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)!!.refresh(false, true)
        OpenCollabSettings.getInstance().state.apply {
            enableDirect = true; approveJoins = false; enableRelay = false; bindAddress = "127.0.0.1"; port = 0; advertisedHosts = ""; displayName = "Host"
        }
        val service = CollabSessionService.getInstance(project)
        service.startHosting()
        waitFor("hosting") { service.mode is CollabSessionService.Mode.Hosting }
        return service.mode as CollabSessionService.Mode.Hosting
    }

    protected fun joinAsGuest(hosting: CollabSessionService.Mode.Hosting, name: String): RemoteIde {
        val guest = RemoteIde(name)
        val invite = Invite.decode(hosting.editorInvite)
        guest.client = CollabClient(invite.connector(), name, invite.token, guest, guest.edt, scheduler, MirrorWorkspace(tempDir("oc-$name")), ReconnectPolicy(maxAttempts = 2))
        cleanups += { guest.client.close(); guest.client.awaitClosed() }
        guest.client.start()
        waitFor("$name connected") { guest.client.state == ClientState.CONNECTED }
        return guest
    }

    protected fun document(path: String): Document =
        FileDocumentManager.getInstance().getDocument(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(project.basePath!!, path))!!)!!
}
