package dev.opencollab.plugin

import dev.opencollab.plugin.session.CollabSessionService
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** A port the host shares answers on a guest's computer, over the real (TLS) session. */
class SharedPortsTest : HostedSessionTestCase() {
    fun testAGuestReachesTheHostsWebServerUntilTheHostStopsSharingIt() {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        cleanups += { server.close() }
        kotlin.concurrent.thread(isDaemon = true, name = "test-web-server") {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: Exception) { return@thread }
                socket.use { s ->
                    s.getInputStream().readAllBytes()
                    s.getOutputStream().write("HTTP/1.0 200 OK\r\n\r\nhello from the host".toByteArray())
                }
            }
        }
        val hosting = startHosting(mapOf("README.md" to "# Demo\n"))
        val service = CollabSessionService.getInstance(project)
        assertTrue(service.sharePort(server.localPort, "web"))
        assertEquals(listOf(server.localPort), service.sharedPorts.map { it.port })

        val guest = joinAsGuest(hosting, "Ana")
        waitFor("the guest opened the port") { guest.client.forwardedPorts().singleOrNull()?.localPort != null }
        val opened = guest.client.forwardedPorts().single()
        assertEquals("web", opened.name)
        Socket("127.0.0.1", opened.localPort!!).use { s ->
            s.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".toByteArray())
            s.shutdownOutput()
            assertTrue(String(s.getInputStream().readAllBytes()).endsWith("hello from the host"))
        }

        service.stopSharingPort(server.localPort)
        waitFor("the guest closed the port") { guest.client.forwardedPorts().isEmpty() }
    }
}
