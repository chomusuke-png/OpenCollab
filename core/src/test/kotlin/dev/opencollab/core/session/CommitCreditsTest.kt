package dev.opencollab.core.session

import dev.opencollab.core.protocol.FileMutation
import dev.opencollab.core.protocol.FileOpKind
import dev.opencollab.core.protocol.Message
import dev.opencollab.core.protocol.MessageCodec
import dev.opencollab.core.protocol.PROTOCOL_VERSION
import dev.opencollab.core.protocol.ProtocolException
import dev.opencollab.core.session.Harness.Companion.awaitState
import dev.opencollab.core.session.Harness.Companion.eventually
import dev.opencollab.core.session.Harness.Companion.write
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CommitCreditsTest {
    @TempDir lateinit var tmp: Path
    private val host get() = tmp.resolve("host")
    private fun guestDir(name: String) = tmp.resolve(name).also { Files.createDirectories(it) }

    private val ana = CoAuthor("Ana", "ana@example.com")
    private val luis = CoAuthor("Luis", "123+luis@users.noreply.github.com")

    @Test
    fun `the host records who edited which file, only for guests who gave an email`() {
        write(host, "README.md", "# Demo\n")
        write(host, "src/Main.kt", "fun main() {}\n")
        val credits = CommitCredits()
        Harness(host, credits = credits).use { h ->
            val a = h.guest("Ana", guestDir("ana"), commitEmail = ana.email)
            val b = h.guest("Bob", guestDir("bob")) // no email: never credited
            awaitState(a, ClientState.CONNECTED)
            awaitState(b, ClientState.CONNECTED)

            a.open("README.md", "# Demo\n")
            a.type("README.md", 0, "x")
            b.open("src/Main.kt", "fun main() {}\n")
            b.type("src/Main.kt", 0, "y")
            a.client.requestFileChange(FileMutation(FileOpKind.CREATE_FILE, "src/Extra.kt", contentBase64 = MessageCodec.encodeBase64("val x = 1".toByteArray())))
            eventually { Files.exists(host.resolve("src/Extra.kt")) && h.session.documentText("src/Main.kt") == "yfun main() {}\n" }

            eventually { credits.forPaths(listOf("README.md")) == listOf(ana) }
            assertEquals(listOf(ana), credits.forPaths(listOf("src/Extra.kt")))
            assertTrue(credits.forPaths(listOf("src/Main.kt")).isEmpty(), "a guest without an email is not credited")
            assertEquals(listOf(ana), credits.all())

            // Nobody else learns the email: it is not part of what participants are told.
            assertFalse(b.welcome.toString().contains(ana.email))
            assertFalse(MessageCodec.encode(Message.ParticipantJoined(h.session.participants().first { it.displayName == "Ana" })).contains(ana.email))

            a.client.requestFileChange(FileMutation(FileOpKind.RENAME, "src/Extra.kt", newPath = "src/More.kt"))
            eventually { Files.exists(host.resolve("src/More.kt")) }
            eventually { credits.forPaths(listOf("src/More.kt")) == listOf(ana) }
        }
        // Kept after the session: the host may commit later.
        assertEquals(listOf(ana), credits.all())
    }

    @Test
    fun `committed files are credited again only after new edits`() {
        val credits = CommitCredits()
        credits.record("a.txt", ana)
        credits.record("b.txt", luis)
        credits.record("b.txt", ana.copy(name = "Ana María")) // same email: one person, latest name
        assertEquals(listOf(luis, ana.copy(name = "Ana María")), credits.forPaths(listOf("a.txt", "b.txt")).sortedBy { it.email })
        credits.committed(listOf("a.txt", "b.txt"))
        assertTrue(credits.all().isEmpty())
        credits.record("dir/c.txt", luis)
        credits.renamed("dir", "other")
        assertEquals(listOf(luis), credits.forPaths(listOf("other/c.txt")))
    }

    @Test
    fun `trailers are added once, after a blank line or to an existing trailer block`() {
        assertEquals("fix: typo\n\nCo-authored-by: Ana <ana@example.com>", CommitCredits.withTrailers("fix: typo\n", listOf(ana)))
        assertEquals("Co-authored-by: Ana <ana@example.com>", CommitCredits.withTrailers("", listOf(ana)))
        val withBody = "feat: x\n\nBody text.\n\nSigned-off-by: Host <host@example.com>"
        assertEquals("$withBody\n${luis.trailer}", CommitCredits.withTrailers(withBody, listOf(luis)))
        val credited = CommitCredits.withTrailers("feat: x", listOf(ana))
        assertEquals(credited, CommitCredits.withTrailers(credited, listOf(ana.copy(email = "ANA@example.com"))), "already credited")
        assertEquals("feat: x\n\n${ana.trailer}\n${luis.trailer}", CommitCredits.withTrailers(credited, listOf(ana, luis)))
        assertEquals("feat: x", CommitCredits.withoutTrailers("feat: x\n\n${ana.trailer}\n${luis.trailer}", listOf(ana, luis)))
        assertEquals("feat: x\n\n${luis.trailer}", CommitCredits.withoutTrailers("feat: x\n\n${ana.trailer}\n${luis.trailer}", listOf(ana)))
        assertEquals("Co-authored-by: Bad Name <x@y.z>", CoAuthor("Bad <Name>\n", "x@y.z").trailer)
    }

    @Test
    fun `the host refuses an invalid commit email`() {
        assertTrue(CoAuthor.isValidEmail(luis.email))
        listOf("", "nobody", "a@b", "a b@c.d", "x@y.z>\nEvil: 1", "a".repeat(250) + "@b.cd").forEach {
            assertFalse(CoAuthor.isValidEmail(it), it)
            val hello = MessageCodec.encode(Message.Hello(PROTOCOL_VERSION, "Ana", "token", commitEmail = it))
            assertThrows<ProtocolException>(it) { MessageCodec.decode(hello) }
        }
    }
}
