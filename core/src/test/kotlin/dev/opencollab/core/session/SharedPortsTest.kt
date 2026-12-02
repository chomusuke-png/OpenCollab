package dev.opencollab.core.session

import dev.opencollab.core.protocol.Features
import dev.opencollab.core.protocol.Message
import dev.opencollab.core.protocol.MessageCodec
import dev.opencollab.core.protocol.PROTOCOL_VERSION
import dev.opencollab.core.protocol.Role
import dev.opencollab.core.protocol.SharedPort
import dev.opencollab.core.protocol.TunnelRefusal
import dev.opencollab.core.session.Harness.Companion.awaitState
import dev.opencollab.core.session.Harness.Companion.eventually
import dev.opencollab.core.transport.ConnectionListener
import dev.opencollab.core.transport.InMemoryTransport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** Programs on a guest's computer reach programs the host shares, through the session only. */
class SharedPortsTest {
    @TempDir lateinit var tmp: Path
    private val host get() = tmp.resolve("host").also { Files.createDirectories(it) }
    private fun guestDir(name: String) = tmp.resolve(name).also { Files.createDirectories(it) }
    private val servers = CopyOnWriteArrayList<ServerSocket>()

    @AfterEach
    fun closeServers() = servers.forEach { it.close() }

    /** A program of the host on its loopback interface: answers each connection with [answer] of what it read. */
    private fun hostProgram(answer: (ByteArray) -> ByteArray): Int {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { servers += it }
        Thread.ofVirtual().start {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: Exception) { return@start }
                Thread.ofVirtual().start {
                    socket.use { s ->
                        val request = s.getInputStream().readAllBytes() // until the guest's program closes its side
                        s.getOutputStream().write(answer(request))
                    }
                }
            }
        }
        return server.localPort
    }

    /** An echo program that answers while it reads (both directions at once). */
    private fun echoProgram(): Int {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { servers += it }
        Thread.ofVirtual().start {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: Exception) { return@start }
                Thread.ofVirtual().start { socket.use { it.getInputStream().transferTo(it.getOutputStream()) } }
            }
        }
        return server.localPort
    }

    private fun localPortOf(guest: FakeIde, port: Int): Int {
        eventually { guest.forwardedPorts.any { it.port == port && it.localPort != null } }
        return guest.forwardedPorts.single { it.port == port }.localPort!!
    }

    @Test
    fun `a guest program gets the host program's answer, both ways ending cleanly`() {
        Harness(host).use { h ->
            val port = hostProgram { request -> "HTTP/1.0 200 OK\r\n\r\nyou said: ".toByteArray() + request }
            h.session.setSharedPorts(listOf(SharedPort(port, "web")))
            val g = h.guest("ana", guestDir("ana"))
            awaitState(g, ClientState.CONNECTED)
            val local = localPortOf(g, port)
            assertEquals("web", g.client.forwardedPorts().single().name)

            Socket("127.0.0.1", local).use { s ->
                s.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".toByteArray())
                s.shutdownOutput()
                assertEquals("HTTP/1.0 200 OK\r\n\r\nyou said: GET / HTTP/1.0\r\n\r\n", String(s.getInputStream().readAllBytes()))
            }
            eventually { h.session.openTunnels() == 0 }
        }
    }

    @Test
    fun `megabytes flow both ways at once through the flow-control window`() {
        Harness(host).use { h ->
            val port = echoProgram()
            h.session.setSharedPorts(listOf(SharedPort(port)))
            val g = h.guest("ana", guestDir("ana"))
            awaitState(g, ClientState.CONNECTED)
            val local = localPortOf(g, port)
            val data = Random(7).nextBytes(3 * 1024 * 1024 + 17)
            Socket("127.0.0.1", local).use { s ->
                // Write in the background: the echo comes back while we are still sending.
                val writer = Thread.ofVirtual().start { s.getOutputStream().write(data); s.shutdownOutput() }
                val echoed = s.getInputStream().readAllBytes()
                writer.join()
                assertArrayEquals(data, echoed)
            }
            // Several connections at once, like a browser.
            val answers = (1..6).map { i ->
                Thread.ofVirtual().start {
                    Socket("127.0.0.1", local).use { s ->
                        s.getOutputStream().write("hello $i".toByteArray())
                        s.shutdownOutput()
                        assertEquals("hello $i", String(s.getInputStream().readAllBytes()))
                    }
                }
            }
            answers.forEach { it.join(10_000) }
            eventually { h.session.openTunnels() == 0 }
        }
    }

    @Test
    fun `nothing listening on the host refuses the connection, and unsharing closes the guest's port`() {
        // Guest and host share this computer here: the guest may listen on the very port the host
        // would connect to, so the host's side is told that nothing listens there.
        val config = HostConfig("demo", tunnelConnector = { throw java.net.ConnectException("Connection refused") })
        Harness(host, config = config).use { h ->
            val unused = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            h.session.setSharedPorts(listOf(SharedPort(unused)))
            val g = h.guest("ana", guestDir("ana"))
            awaitState(g, ClientState.CONNECTED)
            val local = localPortOf(g, unused)
            Socket("127.0.0.1", local).use { s ->
                assertEquals(-1, s.getInputStream().read()) // closed without data
            }
            eventually { g.tunnelRefusals.contains(unused to TunnelRefusal.UNREACHABLE) }

            h.session.setSharedPorts(emptyList())
            eventually { g.forwardedPorts.isEmpty() }
            eventually { runCatching { Socket("127.0.0.1", local).close() }.isFailure }
        }
    }

    @Test
    fun `viewers and guests without the feature open no ports, and the host refuses viewers anyway`() {
        Harness(host).use { h ->
            val port = echoProgram()
            h.session.setSharedPorts(listOf(SharedPort(port)))
            val viewer = h.guest("vic", guestDir("vic"), token = h.session.config.viewerToken)
            val old = h.guest("old", guestDir("old"), features = Features.ALL - Features.PORTS)
            val editor = h.guest("ana", guestDir("ana"))
            listOf(viewer, old, editor).forEach { awaitState(it, ClientState.CONNECTED) }
            localPortOf(editor, port)
            assertTrue(viewer.client.forwardedPorts().isEmpty())
            assertTrue(old.client.forwardedPorts().isEmpty())

            // Made a viewer: the port closes on that guest's computer.
            h.session.setRole(editor.client.participantId, Role.VIEWER)
            eventually { editor.forwardedPorts.isEmpty() }

            // A viewer asking directly is refused, whatever its client does.
            val (client, server) = InMemoryTransport.pair("viewer", "host<-viewer")
            val received = CopyOnWriteArrayList<Message>()
            client.setListener(object : ConnectionListener {
                override fun onMessage(text: String) { received += MessageCodec.decode(text) }
                override fun onClosed(reason: String) {}
            })
            h.session.accept(server)
            client.send(MessageCodec.encode(Message.Hello(PROTOCOL_VERSION, "mallory", h.session.config.viewerToken, features = Features.ALL)))
            eventually { received.any { it is Message.Welcome } }
            client.send(MessageCodec.encode(Message.TunnelOpen("t1", port)))
            client.send(MessageCodec.encode(Message.TunnelOpen("t2", port + 1)))
            eventually { received.count { it is Message.TunnelOpened } == 2 }
            val answers = received.filterIsInstance<Message.TunnelOpened>().associateBy { it.tunnelId }
            assertEquals(TunnelRefusal.NOT_ALLOWED, answers.getValue("t1").reason)
            assertEquals(TunnelRefusal.NOT_SHARED, answers.getValue("t2").reason) // only shared ports, never others
            assertEquals(0, h.session.openTunnels())
        }
    }

    @Test
    fun `connections end with the guest's connection and work again after it reconnects`() {
        Harness(host).use { h ->
            val port = echoProgram()
            h.session.setSharedPorts(listOf(SharedPort(port)))
            val g = h.guest("ana", guestDir("ana"))
            awaitState(g, ClientState.CONNECTED)
            val local = localPortOf(g, port)
            val open = Socket("127.0.0.1", local)
            open.getOutputStream().write("x".toByteArray())
            assertEquals('x'.code, open.getInputStream().read())
            assertEquals(1, h.session.openTunnels())

            h.links.forEach { it.close("network drop") }
            eventually { h.session.openTunnels() == 0 }
            open.soTimeout = 10_000
            assertEquals(-1, runCatching { open.getInputStream().read() }.getOrDefault(-1))
            open.close()

            eventually { g.states.count { it == ClientState.CONNECTED } >= 2 } // connected again
            assertEquals(local, localPortOf(g, port)) // the same local port throughout
            Socket("127.0.0.1", local).use { s ->
                s.getOutputStream().write("again".toByteArray())
                s.shutdownOutput()
                assertEquals("again", String(s.getInputStream().readAllBytes()))
            }
        }
    }
}
