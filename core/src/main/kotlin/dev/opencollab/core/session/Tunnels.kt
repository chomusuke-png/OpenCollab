package dev.opencollab.core.session

import dev.opencollab.core.protocol.Message
import dev.opencollab.core.protocol.MessageCodec
import dev.opencollab.core.protocol.SharedPort
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * One end of a tunnelled TCP connection: copies bytes between a local [socket] and tunnel
 * messages. At most [MessageCodec.TUNNEL_WINDOW_BYTES] sent bytes may be unacknowledged, so a
 * slow program on the other side never makes either end buffer more than that. Each end reads
 * and writes its socket on its own threads (they end with the socket).
 */
class TunnelPipe(
    val id: String,
    private val socket: Socket,
    /** Sends a tunnel message to the other end (thread-safe; may drop it once disconnected). */
    private val send: (Message) -> Unit,
    /** Called once, from any thread, when the tunnel is closed for whatever reason. */
    private val onClosed: (TunnelPipe) -> Unit = {},
) {
    private val lock = Object()
    private var sent = 0L // guarded by lock
    private var acked = 0L // guarded by lock
    private var localDone = false // guarded by lock: our program sent everything
    private var remoteDone = false // guarded by lock: the other end sent everything
    private val outbox = LinkedBlockingQueue<ByteArray>()
    private val queuedBytes = AtomicLong()
    private val closed = AtomicBoolean()

    val isClosed: Boolean get() = closed.get()

    fun start() {
        thread(isDaemon = true, name = "opencollab-tunnel-in-$id", block = ::readLoop)
        thread(isDaemon = true, name = "opencollab-tunnel-out-$id", block = ::writeLoop)
    }

    /** Bytes from the other end, written to our socket in order. */
    fun receive(data: ByteArray) {
        if (closed.get() || data.isEmpty()) return
        // The other end must wait for acknowledgements: more than a window is a broken peer.
        if (queuedBytes.addAndGet(data.size.toLong()) > MessageCodec.TUNNEL_WINDOW_BYTES) {
            close(tellPeer = true)
            return
        }
        outbox.put(data)
    }

    /** The other end has nothing more to send: after what is queued, our socket's output ends. */
    fun remoteEof() {
        if (!closed.get()) outbox.put(EOF)
    }

    /** The other end has written [bytes] of ours in total. */
    fun ack(bytes: Long) = synchronized(lock) {
        if (bytes > acked) {
            acked = minOf(bytes, sent)
            lock.notifyAll()
        }
    }

    /** Closes the tunnel at once; tells the other end unless it is the one closing it. */
    fun close(tellPeer: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        if (tellPeer) runCatching { send(Message.TunnelClose(id, eof = false)) }
        finish()
    }

    private fun finish() {
        runCatching { socket.close() }
        outbox.offer(EOF) // wakes the writer
        synchronized(lock) { lock.notifyAll() } // wakes the reader
        onClosed(this)
    }

    private fun readLoop() {
        val buffer = ByteArray(MessageCodec.TUNNEL_CHUNK_BYTES)
        try {
            val input = socket.getInputStream()
            while (true) {
                synchronized(lock) {
                    while (sent - acked >= MessageCodec.TUNNEL_WINDOW_BYTES && !closed.get()) lock.wait(1_000)
                }
                if (closed.get()) return
                val n = input.read(buffer)
                if (n < 0) break
                if (n == 0) continue
                synchronized(lock) { sent += n }
                send(Message.TunnelData(id, Base64.getEncoder().encodeToString(buffer.copyOf(n))))
            }
            if (closed.get()) return
            send(Message.TunnelClose(id, eof = true))
            done(local = true)
        } catch (e: IOException) {
            close(tellPeer = true)
        } catch (e: InterruptedException) {
            close(tellPeer = true)
        }
    }

    private fun writeLoop() {
        var written = 0L
        var acknowledged = 0L
        try {
            val output = socket.getOutputStream()
            while (true) {
                val data = outbox.take()
                if (closed.get()) return
                if (data === EOF) {
                    socket.shutdownOutput()
                    done(local = false)
                    return
                }
                output.write(data)
                queuedBytes.addAndGet(-data.size.toLong())
                written += data.size
                // Acknowledge in batches: one message per chunk would count against the host's message limit.
                if (outbox.isEmpty() || written - acknowledged >= MessageCodec.TUNNEL_WINDOW_BYTES / 4) {
                    output.flush()
                    send(Message.TunnelAck(id, written))
                    acknowledged = written
                }
            }
        } catch (e: IOException) {
            close(tellPeer = true)
        } catch (e: InterruptedException) {
            close(tellPeer = true)
        }
    }

    /** Both directions ended normally: the tunnel is done. */
    private fun done(local: Boolean) {
        val both = synchronized(lock) {
            if (local) localDone = true else remoteDone = true
            localDone && remoteDone
        }
        if (both && closed.compareAndSet(false, true)) finish()
    }

    private companion object {
        val EOF = ByteArray(0)
    }
}

/** Connects to [port] on this computer's loopback interface, IPv4 first, then IPv6 (dev servers listen on either). */
fun connectLoopback(port: Int, timeoutMillis: Int = 3_000): Socket {
    var failure: IOException? = null
    for (address in listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1"))) {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(address, port), timeoutMillis)
            socket.tcpNoDelay = true
            return socket
        } catch (e: IOException) {
            runCatching { socket.close() }
            failure = e
        }
    }
    throw failure ?: IOException("Cannot connect to port $port")
}

/**
 * A port the host shares, as this guest opened it: programs here connect to [localPort] on this
 * computer (the host's port number when it was free here). [localPort] is null if it could not
 * be opened ([error]).
 */
data class ForwardedPort(val port: Int, val name: String, val localPort: Int?, val error: String? = null) {
    /** "localhost:8080", or null. */
    val address: String? get() = localPort?.let { "localhost:$it" }
}

/**
 * Guest side of shared ports ([dev.opencollab.core.protocol.Features.PORTS]): listens on this
 * computer's loopback interface for each port the host shares, and carries every connection to
 * the host through the session. Only programs on this computer can connect.
 */
internal class PortForwarder(
    /** Sends a message to the host; false if not connected (the message was not sent). */
    private val send: (Message) -> Boolean,
    /** Whether we may use shared ports now (an editor, and the host supports them). */
    private val allowed: () -> Boolean,
    private val onChanged: (List<ForwardedPort>) -> Unit,
    private val onRefused: (port: Int, reason: String) -> Unit,
    /** Opens the local end of [port]; tests replace it. */
    private val listen: (port: Int) -> List<ServerSocket> = ::listenLoopback,
) : AutoCloseable {
    private class Listener(val shared: SharedPort, val servers: List<ServerSocket>, val error: String?) {
        val localPort: Int? get() = servers.firstOrNull()?.localPort
    }
    private class Pending(val port: Int, val socket: Socket)

    private val lock = Any()
    private var latest: List<SharedPort> = emptyList() // guarded by lock
    private val listeners = LinkedHashMap<Int, Listener>() // guarded by lock
    private val pending = ConcurrentHashMap<String, Pending>()
    private val pipes = ConcurrentHashMap<String, Pair<Int, TunnelPipe>>()
    private val counter = AtomicLong()
    @Volatile private var closed = false

    fun ports(): List<ForwardedPort> = synchronized(lock) {
        listeners.values.map { ForwardedPort(it.shared.port, it.shared.name, it.localPort, it.error) }
    }

    /** The host's list of shared ports. */
    fun update(ports: List<SharedPort>) {
        synchronized(lock) { latest = ports }
        reconcile()
    }

    /** Opens and closes local ports to match the host's list and whether we may use them (after a role change). */
    fun reconcile() {
        val changed = synchronized(lock) {
            if (closed) return
            val wanted = if (allowed()) latest.associateBy { it.port } else emptyMap()
            var changed = false
            for (port in listeners.keys.toList()) {
                if (port in wanted) continue
                stop(listeners.remove(port)!!)
                changed = true
            }
            for ((port, shared) in wanted) {
                val existing = listeners[port]
                if (existing != null) {
                    if (existing.shared != shared) {
                        listeners[port] = Listener(shared, existing.servers, existing.error)
                        changed = true
                    }
                    continue
                }
                val servers = try { listen(port) } catch (e: IOException) { emptyList() }
                val listener = Listener(shared, servers, if (servers.isEmpty()) "cannot listen" else null)
                listeners[port] = listener
                servers.forEach { server -> thread(isDaemon = true, name = "opencollab-port-$port") { acceptLoop(port, server) } }
                changed = true
            }
            changed
        }
        if (changed) onChanged(ports())
    }

    private fun stop(listener: Listener) {
        listener.servers.forEach { runCatching { it.close() } }
        val port = listener.shared.port
        pending.entries.removeIf { (_, p) -> (p.port == port).also { if (it) runCatching { p.socket.close() } } }
        pipes.values.filter { it.first == port }.forEach { it.second.close(tellPeer = true) }
    }

    private fun acceptLoop(port: Int, server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (e: IOException) { return }
            opened(port, socket)
        }
    }

    /** A program here connected to our end of [port]: ask the host to connect to its port. */
    private fun opened(port: Int, socket: Socket) {
        if (closed || !allowed()) { runCatching { socket.close() }; return }
        runCatching { socket.tcpNoDelay = true }
        val id = "t${counter.incrementAndGet()}"
        pending[id] = Pending(port, socket)
        if (!send(Message.TunnelOpen(id, port))) {
            pending.remove(id)
            runCatching { socket.close() }
        }
    }

    /** Tunnel messages from the host (client inbound thread). */
    fun receive(m: Message) {
        when (m) {
            is Message.TunnelOpened -> {
                val p = pending.remove(m.tunnelId)
                if (p == null) {
                    if (m.ok) send(Message.TunnelClose(m.tunnelId)) // we gave up on it meanwhile
                    return
                }
                if (!m.ok) {
                    runCatching { p.socket.close() }
                    onRefused(p.port, m.reason ?: "refused")
                    return
                }
                val pipe = TunnelPipe(m.tunnelId, p.socket, { send(it) }) { pipes.remove(it.id) }
                pipes[m.tunnelId] = p.port to pipe
                pipe.start()
            }
            is Message.TunnelData -> {
                val pipe = pipes[m.tunnelId]?.second ?: return
                val data = try { MessageCodec.decodeBase64(m.dataBase64) } catch (e: Exception) { pipe.close(tellPeer = true); return }
                pipe.receive(data)
            }
            is Message.TunnelAck -> pipes[m.tunnelId]?.second?.ack(m.bytes)
            is Message.TunnelClose -> {
                pending.remove(m.tunnelId)?.let { runCatching { it.socket.close() } }
                val pipe = pipes[m.tunnelId]?.second ?: return
                if (m.eof) pipe.remoteEof() else pipe.close(tellPeer = false)
            }
            else -> Unit
        }
    }

    /** The connection to the host was lost: its connections end; our local ports stay open for the reconnect. */
    fun disconnected() {
        pending.values.forEach { runCatching { it.socket.close() } }
        pending.clear()
        pipes.values.forEach { it.second.close(tellPeer = false) }
        pipes.clear()
    }

    override fun close() {
        val had = synchronized(lock) {
            closed = true
            listeners.values.forEach(::stop)
            listeners.isNotEmpty().also { listeners.clear() }
        }
        disconnected()
        if (had) onChanged(emptyList())
    }

    companion object {
        /**
         * Listens on [port] of this computer's loopback interface (IPv4, and IPv6 too when it is
         * free there), or on a free port when [port] is taken. Never on other interfaces: other
         * computers must not reach the host's programs through us.
         */
        fun listenLoopback(port: Int): List<ServerSocket> {
            val v4 = InetAddress.getByName("127.0.0.1")
            val first = try {
                ServerSocket(port, 50, v4)
            } catch (e: BindException) {
                ServerSocket(0, 50, v4)
            }
            val v6 = try {
                ServerSocket(first.localPort, 50, InetAddress.getByName("::1"))
            } catch (e: IOException) {
                null // no IPv6 loopback, or the port is taken there
            }
            return listOfNotNull(first, v6)
        }
    }
}
