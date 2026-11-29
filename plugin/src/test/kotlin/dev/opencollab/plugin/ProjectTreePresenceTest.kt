package dev.opencollab.plugin

import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.projectView.impl.nodes.PsiDirectoryNode
import com.intellij.ide.projectView.impl.nodes.PsiFileNode
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import dev.opencollab.plugin.ui.ParticipantsTreeDecorator
import java.nio.file.Path

/** The project tree shows who is in which file, and folders show a dot per person inside. */
class ProjectTreePresenceTest : HostedSessionTestCase() {
    private fun vf(path: String) = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(project.basePath!!, path))!!

    private fun fileText(path: String): String {
        val data = PresentationData().apply { presentableText = vf(path).name }
        ParticipantsTreeDecorator().decorate(PsiFileNode(project, PsiManager.getInstance(project).findFile(vf(path))!!, ViewSettings.DEFAULT), data)
        return ParticipantsTreeDecorator.text(data)
    }

    private fun folderText(path: String): String {
        val data = PresentationData().apply { presentableText = vf(path).name }
        ParticipantsTreeDecorator().decorate(PsiDirectoryNode(project, PsiManager.getInstance(project).findDirectory(vf(path))!!, ViewSettings.DEFAULT), data)
        return ParticipantsTreeDecorator.text(data) + "|" + (data.tooltip ?: "")
    }

    fun testTheTreeShowsWhoIsInWhichFile() {
        val hosting = startHosting(mapOf("src/main/A.kt" to "class A\n", "src/B.kt" to "class B\n", "README.md" to "# x\n"))
        val ana = joinAsGuest(hosting, "Ana")
        val luis = joinAsGuest(hosting, "Luis")
        waitFor("everyone listed") { dev.opencollab.plugin.session.CollabSessionService.getInstance(project).participants.size == 3 }

        ana.client.updatePresence("src/main/A.kt", 0, emptyList())
        luis.client.updatePresence("src/main/A.kt", 3, emptyList())
        waitFor("both in A.kt") { hosting.bridge.participantsIn("src/main/A.kt").size == 2 }
        assertEquals("A.kt  ● Ana, ● Luis", fileText("src/main/A.kt"))
        assertEquals("nobody there: unchanged", "", fileText("src/B.kt"))
        assertEquals("src ●●|Ana, Luis", folderText("src"))
        assertEquals("main ●●|Ana, Luis", folderText("src/main"))

        luis.client.updatePresence("src/B.kt", 0, emptyList())
        waitFor("Luis moved") { hosting.bridge.participantsIn("src/B.kt").map { it.displayName } == listOf("Luis") }
        assertEquals("A.kt  ● Ana", fileText("src/main/A.kt"))
        assertEquals("main ●|Ana", folderText("src/main"))

        // No file in front of them (all editors closed), or gone: off the tree.
        ana.client.updatePresence(null, 0, emptyList())
        waitFor("Ana has no file") { hosting.bridge.participantsIn("src/main/A.kt").isEmpty() }
        luis.client.close()
        waitFor("Luis left") { hosting.bridge.participantsIn("src/B.kt").isEmpty() }
        assertEquals("|", folderText("src"))
    }
}
