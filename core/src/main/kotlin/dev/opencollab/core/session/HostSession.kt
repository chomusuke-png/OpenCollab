package dev.opencollab.core.session

import dev.opencollab.core.files.FileAccessDenied
import dev.opencollab.core.files.Hashes
import dev.opencollab.core.files.ProjectFiles
import dev.opencollab.core.files.SafePath
import dev.opencollab.core.files.toConfig
import dev.opencollab.core.ot.ServerDocument
import dev.opencollab.core.presence.RateLimiter
import dev.opencollab.core.protocol.ChatEntry
import dev.opencollab.core.protocol.ConsoleKind
import dev.opencollab.core.protocol.ConsoleStream
import dev.opencollab.core.protocol.Features
import dev.opencollab.core.protocol.RunTarget
import dev.opencollab.core.protocol.TextRange
import dev.opencollab.core.protocol.DocHistoryEntry
import dev.opencollab.core.protocol.FileMutation
import dev.opencollab.core.protocol.FileOpKind
import dev.opencollab.core.protocol.Message
import dev.opencollab.core.protocol.MessageCodec
import dev.opencollab.core.protocol.PROTOCOL_VERSION
import dev.opencollab.core.protocol.ParticipantInfo
import dev.opencollab.core.protocol.Permission
import dev.opencollab.core.protocol.ProtocolException
import dev.opencollab.core.protocol.Role
import dev.opencollab.core.protocol.SharedPort
import dev.opencollab.core.protocol.TunnelRefusal
import dev.opencollab.core.transport.Connection
import dev.opencollab.core.transport.ConnectionListener
import dev.opencollab.core.util.Cancellable
import dev.opencollab.core.util.Scheduler
import dev.opencollab.core.util.SerialExecutor
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** How many changed paths a run request lists at most (the oldest are dropped). */
private const val MAX_GUEST_CHANGES = 500

/** Supplies the host's current text of a shared document (unsaved editor content wins over disk). */
fun interface DocumentSource {
    /** Returns null if the path cannot be shared as a text document. Called on the session thread. */
    fun loadForSharing(path: String): String?
}

interface HostSessionListener {
    fun onParticipantsChanged(participants: List<ParticipantInfo>) {}
    fun onLog(message: String) {}

    /**
     * An editor asks to run [RunRequestInfo.target] or [RunRequestInfo.command] on this machine
     * (session thread). Answer with [HostSession.answerRun]; nothing runs without that.
     */
    fun onRunRequest(request: RunRequestInfo) {}

    /** An editor adds or removes a line breakpoint in a shared file (session thread). */
    fun onBreakpointRequest(participantId: String, path: String, line: Int, add: Boolean) {}

    /**
     * Someone with a valid invitation wants to join and [HostConfig.approveJoins] is on (session
     * thread). Answer with [HostSession.answerJoin]; they wait until then (or the timeout).
     */
    fun onJoinRequest(request: JoinRequestInfo) {}

    /** A join request was answered, expired or withdrawn (the person left): hide its prompt. */
    fun onJoinRequestClosed(requestId: String) {}
}

/** A shared [path] that guests changed, and the names of those who did ([by]). */
data class GuestChange(val path: String, val by: List<String>)

/** A person waiting to be let in. [address] is where they connect from (for the host to judge). */
data class JoinRequestInfo(val requestId: String, val displayName: String, val role: Role, val address: String)

/**
 * Either a run [target] or a shell [command] (exactly one is set). [guestChanges] are the shared
 * paths guests changed since the host last allowed a run: what would run that the host may not
 * have looked at.
 */
data class RunRequestInfo(
    val requestId: String,
    val participantId: String,
    val displayName: String,
    val target: RunTarget?,
    val command: String? = null,
    val guestChanges: List<GuestChange> = emptyList(),
) {
    /** What to show the host's user. */
    val label: String get() = target?.name ?: command.orEmpty()
}

/** Reason codes in [Message.RunResponse]; guests show them in their own language. */
object RunRefusal {
    const val REFUSED = "refused"
    const val VIEWER = "viewer"
    const val UNKNOWN_TARGET = "unknown-target"
    const val TOO_MANY = "too-many"
    const val NO_ANSWER = "no-answer"
    const val HOST = "host"
    /** The host has not given this participant the permission for it. */
    const val NOT_ALLOWED = "not-allowed"
}

data class HostConfig(
    val projectName: String,
    val editorToken: String = randomToken(),
    val viewerToken: String = randomToken(),
    /** Secret used only by the host's own in-process IDE bridge; never leaves the process. */
    val hostToken: String = randomToken(),
    val sessionId: String = randomToken(12),
    val maxParticipants: Int = 16,
    val resumeWindowMillis: Long = 30 * 60 * 1000L,
    val handshakeTimeoutMillis: Long = 15_000,
    val maxHistoryPerDocument: Int = 2_000,
    val fileEventLogSize: Int = 5_000,
    /** Presence relayed per participant per second; beyond it only the latest position is kept and relayed shortly after. */
    val presencePerSecond: Int = 120,
    val messagesPerSecond: Int = 2_000,
    /** How often the host pings participants and broadcasts their round-trip times; 0 disables. */
    val pingIntervalMillis: Long = 2_000,
    val chatPerSecond: Int = 5,
    /** Recent chat messages kept for participants who join or reconnect later. */
    val chatHistorySize: Int = 200,
    /** Run requests per participant per second (bursts beyond are refused). */
    val runRequestsPerSecond: Int = 1,
    /** A run request the host has not answered by then is refused. */
    val runRequestTimeoutMillis: Long = 120_000,
    /** Most recent consoles, and characters of each, replayed to participants who join later. */
    val consoleReplayCount: Int = 5,
    val consoleReplayChars: Int = 256 * 1024,
    /** File requests streamed to one participant at the same time; later ones wait in a queue. */
    val maxTransfersPerParticipant: Int = 4,
    /** File requests of one participant waiting for a transfer slot; beyond that they fail. */
    val maxQueuedTransfersPerParticipant: Int = 256,
    /** Newcomers wait until the host's user accepts them ([HostSessionListener.onJoinRequest]). */
    val approveJoins: Boolean = false,
    /** A join request the host has not answered by then is refused. */
    val joinApprovalTimeoutMillis: Long = 120_000,
    /** People waiting for approval at once; more are refused (a leaked invitation cannot flood the host). */
    val maxPendingJoins: Int = 5,
    /** Lifetime of the session's initial [editorToken] and [viewerToken]; 0 = until the session ends. */
    val inviteTtlMillis: Long = 0,
    /** Optional [Features] this host offers (announced in Welcome, used only with guests announcing them too). */
    val features: Set<String> = Features.ALL.toSet(),
    /** Connections one participant may have open through shared ports at the same time. */
    val maxTunnelsPerParticipant: Int = 64,
    /** Connects to a shared port of this computer; tests replace it. */
    val tunnelConnector: (port: Int) -> java.net.Socket = { connectLoopback(it) },
)

/** "Is typing" updates relayed per participant per second (clients send far fewer). */
private const val TYPING_PER_SECOND = 5

private const val SESSION_THREAD = "opencollab-host"
private val SESSION_THREAD_NAME = Regex("""$SESSION_THREAD-\d+""")

fun randomToken(bytes: Int = 24): String {
    val b = ByteArray(bytes)
    SecureRandom().nextBytes(b)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
}

/**
 * The authoritative session running in the host's IDE. All state lives on one serial
 * thread; transports post inbound messages to it. Every message from a participant is
 * authenticated, validated, and checked against that participant's role HERE, regardless
 * of what the participant's UI allows.
 */
class HostSession(
    val config: HostConfig,
    val files: ProjectFiles,
    private val documentSource: DocumentSource,
    private val scheduler: Scheduler,
    private val listener: HostSessionListener = object : HostSessionListener {},
    /** Wall clock for chat timestamps ([Scheduler.nowMillis] is monotonic, not a date). */
    private val wallClock: () -> Long = System::currentTimeMillis,
    /** Records which guest edited which file, for `Co-authored-by` trailers; null records nothing. */
    private val credits: CommitCredits? = null,
) : AutoCloseable {
    private val exec = SerialExecutor(SESSION_THREAD)
    private val io = SerialExecutor("opencollab-host-io")
    private val transferPool = java.util.concurrent.Executors.newCachedThreadPool(dev.opencollab.core.util.daemonThreadFactory("opencollab-transfer"))

    private inner class Peer(val connection: Connection) {
        var info: ParticipantInfo? = null
        var resumeKey: String = ""
        val subscriptions = HashSet<String>()
        val transfers = java.util.concurrent.ConcurrentHashMap<String, Transfer>()
        /** File requests waiting for a free transfer slot (session thread). */
        val queuedTransfers = ArrayDeque<Message.RequestFiles>()
        var presence: Message.PresenceBroadcast? = null
        val presenceLimiter = RateLimiter(config.presencePerSecond, scheduler)
        val messageLimiter = RateLimiter(config.messagesPerSecond, scheduler)
        val chatLimiter = RateLimiter(config.chatPerSecond, scheduler)
        val typingLimiter = RateLimiter(TYPING_PER_SECOND, scheduler)
        val runLimiter = RateLimiter(config.runRequestsPerSecond, scheduler)
        var handshakeTimer: Cancellable? = null
        /** Set while this newcomer waits for the host's user to accept them. */
        var pendingJoin: PendingJoin? = null
        /** How this person is recognised if they leave and join again ([remembered]). */
        var identity: List<String> = emptyList()
        /** [Message.Hello.commitEmail]: never sent to anyone. */
        var commitEmail: String? = null
        var open = true
        /** Latest position held back by the presence limit, and the timer that relays it. */
        var pendingPresence: Message.Presence? = null
        var presenceFlush: Cancellable? = null
        /** Nonce of the unanswered ping, if any, and when it was sent. */
        var pingNonce: Long? = null
        var pingSentAt = 0L
        var rttMillis: Int? = null
        /** Features both this participant and the host support. */
        var features: Set<String> = emptySet()
        /** Connections through shared ports, by the participant's tunnel id (session thread). */
        val tunnels = HashMap<String, HostTunnel>()
        val role: Role get() = info?.role ?: Role.VIEWER
        val id: String get() = info?.id ?: "?"

        fun send(m: Message) {
            if (open) connection.send(MessageCodec.encode(m))
        }
    }

    /** A connection to a shared [port]; [pipe] is set once the host's program accepted it. */
    private class HostTunnel(val port: Int) {
        var pipe: TunnelPipe? = null
    }

    /** The role and permissions the host gave someone, kept for the session by [identityOf] keys. */
    private data class Remembered(val role: Role, val permissions: Set<String>)
    private val remembered = HashMap<String, Remembered>()

    /**
     * Keys a returning person is recognised by: the id of their IDE installation and their name.
     * Either can be changed by a determined person, which is why remembered settings only ever
     * restrict (and why the host can still refuse or remove them).
     */
    private fun identityOf(hello: Message.Hello): List<String> =
        listOfNotNull(hello.clientId?.let { "client:$it" }, "name:" + hello.displayName.trim().lowercase())

    private fun remember(peer: Peer) {
        val info = peer.info ?: return
        val entry = Remembered(info.role, info.effectivePermissions)
        peer.identity.forEach { remembered[it] = entry }
    }

    private class PendingJoin(val requestId: String, val hello: Message.Hello, val role: Role, val expiry: Cancellable)

    /** What an invitation token grants; [usesLeft] null = unlimited. Mutated on the session thread only. */
    private class InviteGrant(val role: Role, val expiresAt: Long?, var usesLeft: Int?)

    /** Valid invitation tokens. Thread-safe so invitations can be created from any thread. */
    private val grants = java.util.concurrent.ConcurrentHashMap<String, InviteGrant>()

    private data class Detached(val info: ParticipantInfo, val resumeKey: String, val subscriptions: Set<String>, val expiry: Cancellable)

    private val peers = LinkedHashMap<Connection, Peer>()
    private val detached = HashMap<String, Detached>() // by resumeKey
    private val docs = HashMap<String, ServerDocument>()
    private val fileLog = ArrayDeque<Message.FileEvent>()
    private var fileSeq = 0L
    private var nextColor = 0
    private var nextPingNonce = 1L
    private val chatLog = ArrayDeque<ChatEntry>()
    private var nextChatId = 1L
    private var runTargets: List<RunTarget> = emptyList()
    private inner class PendingRun(val peer: Peer, val expiry: Cancellable, val permission: String)
    /** Unanswered run requests by "participantId/requestId". */
    private val pendingRuns = HashMap<String, PendingRun>()
    /** Shared paths guests changed since the host last allowed a run, oldest first, with who changed them. */
    private val guestChanges = LinkedHashMap<String, LinkedHashSet<String>>()
    private class ConsoleLog(val started: Message.ConsoleStarted) {
        /** [Message.ConsoleOutput] and [Message.ConsoleTests], in order. */
        val chunks = ArrayDeque<Message>()
        var chars = 0
        var truncated = false
        var ended: Message.ConsoleEnded? = null
    }
    /** The latest consoles, oldest first, for participants who join later. */
    private val consoles = LinkedHashMap<String, ConsoleLog>()
    /** Latest host IDE state per message type (debugger, breakpoints, VCS, code style), for newcomers. */
    private val ideState = LinkedHashMap<Class<out Message>, Message>()
    /** Ports of this computer editors may connect to ([Features.PORTS]). */
    private var sharedPorts: List<SharedPort> = emptyList()
    @Volatile private var closed = false
    private val startedAt = scheduler.nowMillis()

    val endpointsInfo = mutableListOf<String>()

    init {
        val expiresAt = config.inviteTtlMillis.takeIf { it > 0 }?.let { scheduler.nowMillis() + it }
        grants[config.editorToken] = InviteGrant(Role.EDITOR, expiresAt, null)
        grants[config.viewerToken] = InviteGrant(Role.VIEWER, expiresAt, null)
        schedulePingRound()
    }

    // ---- Invitations ---------------------------------------------------------------------

    /**
     * A new invitation token for [role] (never HOST): valid for [ttlMillis] (0 = until the session
     * ends) and [maxUses] joins (0 = unlimited). Thread-safe.
     */
    fun createInvite(role: Role, ttlMillis: Long = 0, maxUses: Int = 0): String {
        require(role != Role.HOST) { "Invitations cannot grant the host role" }
        val token = randomToken()
        grants[token] = InviteGrant(role, ttlMillis.takeIf { it > 0 }?.let { scheduler.nowMillis() + it }, maxUses.takeIf { it > 0 })
        return token
    }

    /** Every invitation handed out so far stops working; people already in the session stay. Thread-safe. */
    fun revokeInvites() = grants.clear()

    /** The role [token] grants, using it up if limited; null if unknown, expired or used up (session thread). */
    private fun redeem(token: String): Role? {
        val now = scheduler.nowMillis()
        grants.entries.removeIf { (_, grant) -> grant.expiresAt != null && now >= grant.expiresAt }
        // Compare against every token in constant time each, so timing does not reveal a prefix.
        var match: Map.Entry<String, InviteGrant>? = null
        for (entry in grants.entries) if (constantTimeEquals(token, entry.key)) match = entry
        val (key, grant) = match ?: return null
        grant.usesLeft?.let { left ->
            if (left <= 1) grants.remove(key) else grant.usesLeft = left - 1
        }
        return grant.role
    }

    // ---- Public API (thread-safe; work is posted to the session thread) --------------

    fun accept(connection: Connection) = exec.execute {
        if (closed) { connection.close("session closed"); return@execute }
        val peer = Peer(connection)
        peers[connection] = peer
        peer.handshakeTimer = scheduler.schedule(config.handshakeTimeoutMillis) {
            exec.execute { if (peer.info == null && peer.open) drop(peer, "handshake timeout") }
        }
        connection.setListener(object : ConnectionListener {
            override fun onMessage(text: String) = exec.execute { onMessage(peer, text) }
            override fun onClosed(reason: String) = exec.execute { onDisconnected(peer, reason) }
        })
    }

    fun setRole(participantId: String, role: Role) = exec.execute { applyRole(participantId, role) }

    /** Replaces a guest's [Permission]s (unknown ones are ignored). Thread-safe. */
    fun setPermissions(participantId: String, permissions: Set<String>) = exec.execute { applyPermissions(participantId, permissions) }

    /** The host's answer to a join request ([HostSessionListener.onJoinRequest]). Thread-safe. */
    fun answerJoin(requestId: String, accepted: Boolean) = exec.execute {
        val peer = peers.values.firstOrNull { it.pendingJoin?.requestId == requestId } ?: return@execute
        val pending = peer.pendingJoin ?: return@execute
        peer.pendingJoin = null
        pending.expiry.cancel()
        listener.onJoinRequestClosed(requestId)
        if (accepted) {
            admit(peer, pending.hello, pending.role, resumed = null)
        } else {
            listener.onLog("Did not let ${pending.hello.displayName} join")
            reject(peer, "The host did not let you join")
        }
    }

    fun kick(participantId: String) = exec.execute {
        peers.values.firstOrNull { it.info?.id == participantId && it.role != Role.HOST }?.let {
            it.send(Message.SessionEnded("Removed by host"))
            drop(it, "kicked", allowResume = false)
        }
    }

    fun participants(): List<ParticipantInfo> = peers.values.mapNotNull { it.info }

    /** Runs [block] on the session thread (tests, diagnostics). */
    fun <T> query(block: HostSession.() -> T): T {
        val future = java.util.concurrent.CompletableFuture<T>()
        exec.execute { future.complete(block()) }
        return future.get(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    fun documentText(path: String): String? = docs[path]?.text
    fun documentRevision(path: String): Int? = docs[path]?.revision

    /**
     * Ends the session: every participant is told ([Message.SessionEnded], so guests stop instead
     * of reconnecting) and disconnected. Waits up to [awaitMillis] until that is handed to the
     * connections, so the caller can close the transports afterwards without cutting it off.
     */
    override fun close() = close(awaitMillis = 3_000)

    fun close(awaitMillis: Long) {
        if (closed) return // already ended (the session thread may be gone: nothing would count down)
        val told = java.util.concurrent.CountDownLatch(1)
        exec.execute {
            try {
                if (closed) return@execute
                closed = true
                for (peer in peers.values.toList()) {
                    closeTunnels(peer, tellPeer = false)
                    peer.send(Message.SessionEnded("Host ended the session"))
                    peer.open = false
                    peer.connection.close("session ended")
                }
                peers.clear()
                detached.values.forEach { it.expiry.cancel() }
                detached.clear()
                listener.onParticipantsChanged(emptyList())
            } finally {
                told.countDown()
            }
        }
        // Never wait on the session thread itself: the task above runs after this one.
        if (!Thread.currentThread().name.matches(SESSION_THREAD_NAME)) told.await(awaitMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
        exec.close()
        io.close()
        transferPool.shutdownNow()
    }

    // ---- Message handling (session thread) -----------------------------------------

    private fun onMessage(peer: Peer, text: String) {
        if (!peer.open || closed) return
        if (!peer.messageLimiter.tryAcquire()) {
            drop(peer, "message rate limit exceeded")
            return
        }
        val message = try {
            MessageCodec.decode(text)
        } catch (e: ProtocolException) {
            listener.onLog("Protocol error from ${peer.connection.description}: ${e.message}")
            if (peer.info == null) {
                drop(peer, "protocol error")
            } else {
                peer.send(Message.Error("protocol", e.message ?: "invalid message"))
            }
            return
        }
        if (peer.info == null) {
            when {
                peer.pendingJoin != null -> Unit // waiting for the host's answer: nothing to do yet
                message is Message.Hello -> handshake(peer, message)
                else -> drop(peer, "expected hello")
            }
            return
        }
        try {
            handle(peer, message)
        } catch (e: SecurityException) {
            peer.send(Message.Error("forbidden", e.message ?: "forbidden"))
        } catch (e: Exception) {
            listener.onLog("Error handling ${message::class.simpleName} from ${peer.id}: ${e.message}")
            peer.send(Message.Error("internal", "Host failed to process request"))
        }
    }

    private fun handshake(peer: Peer, hello: Message.Hello) {
        peer.handshakeTimer?.cancel()
        if (hello.protocolVersion != PROTOCOL_VERSION) {
            reject(peer, "Unsupported protocol version ${hello.protocolVersion} (host speaks $PROTOCOL_VERSION)")
            return
        }
        // A participant resuming within the window keeps its place (and was accepted before),
        // even if the invitation it came with has since been revoked or has expired.
        val resumable = hello.resumeKey?.let { detached[it] }?.takeIf { it.info.role != Role.HOST }
        val tokenRole = when {
            constantTimeEquals(hello.token, config.hostToken) -> Role.HOST
            resumable != null -> resumable.info.role
            else -> redeem(hello.token)
        }
        if (tokenRole == null) {
            listener.onLog("Rejected connection from ${peer.connection.description}: invalid invite token")
            reject(peer, "Invalid or expired invitation")
            return
        }
        if (tokenRole == Role.HOST && peers.values.any { it.info?.role == Role.HOST }) {
            reject(peer, "Host is already connected")
            return
        }
        if (!hasRoom()) {
            reject(peer, "Session is full")
            return
        }
        if (resumable == null && tokenRole != Role.HOST && config.approveJoins) {
            askToJoin(peer, hello, tokenRole)
            return
        }
        val resumed = resumable?.let { detached.remove(it.resumeKey)?.also { d -> d.expiry.cancel() } }
        admit(peer, hello, tokenRole, resumed)
    }

    private fun hasRoom() = peers.values.count { it.info != null } < config.maxParticipants

    /** Holds [peer] until the host's user answers (or the timeout refuses them). */
    private fun askToJoin(peer: Peer, hello: Message.Hello, role: Role) {
        if (peers.values.count { it.pendingJoin != null } >= config.maxPendingJoins) {
            reject(peer, "Too many people are waiting to join; try again later")
            return
        }
        val requestId = randomToken(9)
        val expiry = scheduler.schedule(config.joinApprovalTimeoutMillis) {
            exec.execute {
                if (peer.pendingJoin?.requestId != requestId) return@execute
                peer.pendingJoin = null
                listener.onJoinRequestClosed(requestId)
                reject(peer, "The host did not answer your request to join")
            }
        }
        peer.pendingJoin = PendingJoin(requestId, hello, role, expiry)
        if (Features.JOIN_APPROVAL in hello.features) peer.send(Message.JoinPending(config.joinApprovalTimeoutMillis))
        listener.onLog("${hello.displayName} wants to join as $role")
        listener.onJoinRequest(JoinRequestInfo(requestId, hello.displayName, role, peer.connection.description))
    }

    private fun admit(peer: Peer, hello: Message.Hello, tokenRole: Role, resumed: Detached?) {
        if (!peer.open || closed) return
        if (!hasRoom()) {
            reject(peer, "Session is full")
            return
        }
        val info: ParticipantInfo
        if (resumed != null && resumed.info.role != Role.HOST) {
            // Keep the role the host assigned; a token can never escalate a resumed participant.
            info = resumed.info.copy(displayName = hello.displayName)
            peer.resumeKey = resumed.resumeKey
            peer.subscriptions.addAll(resumed.subscriptions)
        } else {
            // Someone the host already restricted in this session keeps those restrictions, whatever
            // invitation they come back with; an invitation never gives them more than it grants.
            val known = identityOf(hello).mapNotNull { remembered[it] }
            val role = if (tokenRole.canEdit && known.any { !it.role.canEdit }) Role.VIEWER else tokenRole
            val permissions = known.fold(Permission.defaultsFor(role)) { acc, it -> acc intersect it.permissions }
            info = ParticipantInfo(randomToken(9), hello.displayName, role, nextColor++ % 8, permissions.sorted())
            peer.resumeKey = randomToken(24)
            if (known.isNotEmpty()) listener.onLog("${hello.displayName} is back: keeping the role and permissions given earlier")
        }
        peer.identity = identityOf(hello)
        peer.commitEmail = hello.commitEmail
        peer.info = info
        peer.features = hello.features.toSet() intersect config.features
        peer.send(
            Message.Welcome(
                sessionId = config.sessionId,
                participantId = info.id,
                role = info.role,
                resumeKey = peer.resumeKey,
                resumed = resumed != null,
                projectName = config.projectName,
                participants = participants(),
                fileEventSeq = fileSeq,
                sharing = files.rules.toConfig(),
                sessionAgeMillis = (scheduler.nowMillis() - startedAt).coerceAtLeast(0),
                features = config.features.toList(),
            ),
        )
        if (chatLog.isNotEmpty()) peer.send(Message.ChatHistory(chatLog.toList()))
        if (info.role != Role.HOST) {
            replayConsoles(peer)
            ideState.values.forEach { if (supports(peer, it)) peer.send(it) }
        }
        broadcast(Message.ParticipantJoined(info), except = peer)
        peers.values.forEach { other -> if (other !== peer) other.presence?.let(peer::send) }
        listener.onLog("${info.displayName} joined as ${info.role}${if (resumed != null) " (resumed)" else ""}")
        listener.onParticipantsChanged(participants())
    }

    private fun reject(peer: Peer, reason: String) {
        peer.send(Message.HandshakeRejected(reason))
        drop(peer, reason, allowResume = false)
    }

    private fun handle(peer: Peer, m: Message) {
        when (m) {
            is Message.Hello -> peer.send(Message.Error("protocol", "Already authenticated"))
            is Message.Ping -> peer.send(Message.Pong(m.nonce))
            is Message.Pong -> if (m.nonce == peer.pingNonce) {
                peer.pingNonce = null
                peer.rttMillis = (scheduler.nowMillis() - peer.pingSentAt).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            }
            is Message.SetRole -> {
                requireRole(peer, Role.HOST)
                applyRole(m.participantId, m.role)
            }
            is Message.SetPermissions -> {
                requireRole(peer, Role.HOST)
                applyPermissions(m.participantId, m.permissions.toSet())
            }
            is Message.RequestManifest -> {
                val seq = fileSeq
                io.execute {
                    val manifest = try { files.listShared() } catch (e: Exception) { emptyList() }
                    exec.execute { peer.send(Message.Manifest(m.requestId, manifest, seq)) }
                }
            }
            is Message.RequestFiles -> sendFiles(peer, m)
            is Message.FileChunkAck -> peer.transfers[m.requestId]?.ack(m.receivedBytes)
            is Message.ResumeFiles -> resumeFiles(peer, m)
            is Message.FileRequest -> fileRequest(peer, m)
            is Message.OpenDocument -> openDocument(peer, m.path)
            is Message.CloseDocument -> peer.subscriptions.remove(m.path)
            is Message.ResumeDocument -> resumeDocument(peer, m)
            is Message.DocOp -> docOp(peer, m)
            is Message.DocumentSaved -> {
                requireRole(peer, Role.HOST)
                val doc = docs[m.path] ?: return
                broadcastToSubscribers(m.path, Message.DocumentSaved(m.path, doc.revision), except = peer)
            }
            is Message.Presence -> presence(peer, m)
            is Message.ChatSend -> chat(peer, m)
            is Message.ChatTyping -> if (peer.may(Permission.CHAT) && peer.typingLimiter.tryAcquire()) broadcast(Message.ChatTypingBroadcast(peer.id, m.typing), except = peer)
            is Message.RunRequest -> runRequest(peer, m)
            is Message.CommandRequest -> commandRequest(peer, m)
            is Message.BreakpointRequest -> breakpointRequest(peer, m)
            is Message.TunnelOpen -> tunnelOpen(peer, m)
            is Message.TunnelData -> {
                val tunnel = peer.tunnels[m.tunnelId] ?: return
                // Data before the host's program accepted the connection: the guest broke the protocol.
                val pipe = tunnel.pipe ?: return closeTunnel(peer, m.tunnelId, tellPeer = true)
                pipe.receive(MessageCodec.decodeBase64(m.dataBase64))
            }
            is Message.TunnelAck -> peer.tunnels[m.tunnelId]?.pipe?.ack(m.bytes)
            is Message.TunnelClose -> {
                val pipe = peer.tunnels[m.tunnelId]?.pipe
                if (m.eof && pipe != null) pipe.remoteEof() else closeTunnel(peer, m.tunnelId, tellPeer = false)
            }
            else -> peer.send(Message.Error("protocol", "Unexpected message ${m::class.simpleName}"))
        }
    }

    // ---- Roles -------------------------------------------------------------------------

    private fun requireRole(peer: Peer, role: Role) {
        if (peer.role != role) throw SecurityException("Only the $role may do this")
    }

    private fun requireEditor(peer: Peer) {
        if (!peer.role.canEdit) throw SecurityException("Viewers cannot modify the project")
    }

    private fun applyRole(participantId: String, role: Role) {
        if (role == Role.HOST) return
        val peer = peers.values.firstOrNull { it.info?.id == participantId } ?: return
        val info = peer.info ?: return
        if (info.role == Role.HOST || info.role == role) return
        val updated = info.copy(role = role, permissions = Permission.defaultsFor(role).sorted())
        peer.info = updated
        remember(peer)
        if (!role.canEdit) {
            refusePendingRuns(peer, RunRefusal.VIEWER)
            closeTunnels(peer, tellPeer = true)
        }
        broadcast(Message.RoleChanged(participantId, role))
        broadcastPermissions(updated)
        listener.onLog("${info.displayName} is now $role")
        listener.onParticipantsChanged(participants())
    }

    private fun applyPermissions(participantId: String, permissions: Set<String>) {
        val peer = peers.values.firstOrNull { it.info?.id == participantId } ?: return
        val info = peer.info ?: return
        if (info.role == Role.HOST) return
        val granted = permissions.filter { it in Permission.ALL }.toSortedSet()
        // Viewers never get more than chat: running or debugging would let them change the project.
        if (!info.role.canEdit) granted.retainAll(setOf(Permission.CHAT))
        if (granted == info.effectivePermissions) return
        val updated = info.copy(permissions = granted.toList())
        peer.info = updated
        remember(peer)
        if (Permission.RUN !in granted || Permission.COMMANDS !in granted) refusePendingRuns(peer, RunRefusal.NOT_ALLOWED)
        broadcastPermissions(updated)
        listener.onLog("${info.displayName} may now: ${granted.joinToString().ifEmpty { "-" }}")
        listener.onParticipantsChanged(participants())
    }

    /** To participants that understand permissions (others still see them in the participant list). */
    private fun broadcastPermissions(info: ParticipantInfo) {
        val m = Message.PermissionsChanged(info.id, info.effectivePermissions.sorted())
        for (other in peers.values) {
            if (other.info == null || !other.open || Features.PERMISSIONS !in other.features) continue
            other.send(m)
        }
    }

    private fun Peer.may(permission: String): Boolean = info?.may(permission) == true

    // ---- Files -------------------------------------------------------------------------

    /**
     * Streams the requested files from disk in chunks. At most [MessageCodec.TRANSFER_WINDOW_BYTES]
     * may be unacknowledged, so a slow guest never makes the host buffer a whole large file.
     * Each request runs on its own transfer thread; the SHA-256 travels with the last chunk.
     */
    private fun sendFiles(peer: Peer, m: Message.RequestFiles) {
        peer.transfers.remove(m.requestId)?.cancel()
        peer.queuedTransfers.removeIf { it.requestId == m.requestId }
        // Each transfer holds a thread and an open file: a participant gets a few at a time.
        if (peer.transfers.size >= config.maxTransfersPerParticipant) {
            if (peer.queuedTransfers.size >= config.maxQueuedTransfersPerParticipant) {
                peer.send(Message.FilesDone(m.requestId, emptyList(), failed = m.paths.distinct()))
            } else {
                peer.queuedTransfers.addLast(m)
            }
            return
        }
        startTransfer(peer, m)
    }

    private fun startTransfer(peer: Peer, m: Message.RequestFiles) {
        val paths = m.paths.distinct()
        val transfer = Transfer()
        peer.transfers[m.requestId] = transfer
        transferPool.execute {
            val missing = ArrayList<String>()
            val failed = ArrayList<String>()
            var sent = 0L
            try {
                for ((index, path) in paths.withIndex()) {
                    val file = try { files.readableFile(path) } catch (e: Exception) { null }
                    if (file == null) { missing += path; continue }
                    try {
                        sent = streamFile(peer, m.requestId, path, file, transfer, sent)
                    } catch (e: TransferAborted) {
                        failed += paths.subList(index, paths.size)
                        break
                    } catch (e: java.io.IOException) {
                        failed += path // exists but could not be read now: not the same as missing
                    }
                }
            } finally {
                exec.execute {
                    peer.transfers.remove(m.requestId, transfer)
                    peer.send(Message.FilesDone(m.requestId, missing, failed))
                    if (peer.open && !closed) peer.queuedTransfers.removeFirstOrNull()?.let { startTransfer(peer, it) }
                }
            }
        }
    }

    private fun streamFile(peer: Peer, requestId: String, path: String, file: java.nio.file.Path, transfer: Transfer, alreadySent: Long): Long {
        var sent = alreadySent
        val digest = MessageDigest.getInstance("SHA-256")
        java.nio.file.Files.newInputStream(file).use { input ->
            val buffer = ByteArray(MessageCodec.CHUNK_BYTES)
            var offset = 0L
            while (true) {
                val n = input.readNBytes(buffer, 0, buffer.size)
                val last = n < buffer.size
                if (n > 0) digest.update(buffer, 0, n)
                if (offset + n > files.rules.maxFileBytes) throw java.io.IOException("$path grew beyond the size limit")
                transfer.awaitWindow(sent, MessageCodec.TRANSFER_WINDOW_BYTES) { peer.open && !closed }
                val sha = if (last) Hashes.run { digest.digest().toHex() } else ""
                val msg = Message.FileChunk(requestId, path, offset, MessageCodec.encodeBase64(buffer.copyOf(n)), last, sha)
                exec.execute { peer.send(msg) }
                offset += n
                sent += n
                if (last) return sent
            }
        }
    }

    /** Flow-control state of one file request (thread-safe). */
    private class Transfer {
        private val lock = Object()
        private var acked = 0L
        private var cancelled = false

        fun ack(bytes: Long) = synchronized(lock) {
            if (bytes > acked) acked = bytes
            lock.notifyAll()
        }

        fun cancel() = synchronized(lock) {
            cancelled = true
            lock.notifyAll()
        }

        /** Blocks until fewer than [window] sent bytes are unacknowledged. */
        fun awaitWindow(sent: Long, window: Long, alive: () -> Boolean) = synchronized(lock) {
            var idleSince = System.currentTimeMillis()
            var lastAcked = acked
            while (sent - acked >= window) {
                if (cancelled || !alive()) throw TransferAborted()
                if (acked != lastAcked) { lastAcked = acked; idleSince = System.currentTimeMillis() }
                if (System.currentTimeMillis() - idleSince > 60_000) throw TransferAborted()
                lock.wait(500)
            }
        }
    }

    private class TransferAborted : RuntimeException()

    private fun resumeFiles(peer: Peer, m: Message.ResumeFiles) {
        val oldest = fileLog.firstOrNull()?.seq ?: (fileSeq + 1)
        if (m.lastSeq > fileSeq || (m.lastSeq + 1 < oldest && m.lastSeq < fileSeq)) {
            peer.send(Message.FilesResyncRequired(m.requestId))
            return
        }
        fileLog.filter { it.seq > m.lastSeq && it.origin != peer.id }.forEach(peer::send)
        peer.send(Message.RequestResult(m.requestId, true))
    }

    private fun fileRequest(peer: Peer, m: Message.FileRequest) {
        val mutation = m.mutation
        try {
            if (peer.role == Role.HOST) {
                // The host reports a change that already happened in its own project.
                if (!files.rules.isShared(mutation.path) && mutation.newPath?.let(files.rules::isShared) != true) {
                    peer.send(Message.RequestResult(m.requestId, true))
                    return
                }
                SafePath.resolveInside(files.root, mutation.path)
                mutation.newPath?.let { SafePath.resolveInside(files.root, it) }
                val effective = hostVisibleMutation(mutation) ?: run {
                    peer.send(Message.RequestResult(m.requestId, true)); return
                }
                invalidateDocuments(effective)
                publishFileEvent(peer, effective)
                peer.send(Message.RequestResult(m.requestId, true))
                return
            }
            requireEditor(peer)
            files.validateGuestMutation(mutation)
            if (mutation.kind == FileOpKind.WRITE && docs.containsKey(mutation.path)) {
                throw FileAccessDenied("${mutation.path} is open as a shared document; edit it in the editor")
            }
            files.perform(mutation)
            if (mutation.kind == FileOpKind.RENAME && mutation.newPath != null) credits?.renamed(mutation.path, mutation.newPath)
            recordGuestChange(peer, mutation.path, mutation.newPath)
            invalidateDocuments(mutation)
            publishFileEvent(peer, mutation)
            peer.send(Message.RequestResult(m.requestId, true))
        } catch (e: SecurityException) {
            peer.send(Message.RequestResult(m.requestId, false, e.message))
        } catch (e: java.io.IOException) {
            peer.send(Message.RequestResult(m.requestId, false, "I/O error: ${e.message}"))
        }
    }

    /**
     * Translates a host change into what guests may see. A rename that moves a file out of
     * (or into) the shared set becomes a delete (or a create with content).
     */
    private fun hostVisibleMutation(m: FileMutation): FileMutation? {
        if (m.kind != FileOpKind.RENAME) return if (files.rules.isShared(m.path)) m else null
        val fromShared = files.rules.isShared(m.path)
        val toShared = files.rules.isShared(m.newPath!!)
        return when {
            fromShared && toShared -> m
            fromShared -> FileMutation(FileOpKind.DELETE, m.path)
            toShared -> files.readableFile(m.newPath)?.let {
                // Large files are announced without content; guests fetch them in chunks.
                FileMutation(FileOpKind.CREATE_FILE, m.newPath, contentBase64 = files.readInline(m.newPath)?.let(MessageCodec::encodeBase64))
            }
            else -> null
        }
    }

    private fun publishFileEvent(origin: Peer, mutation: FileMutation) {
        val event = Message.FileEvent(++fileSeq, origin.id, mutation)
        fileLog.addLast(event)
        while (fileLog.size > config.fileEventLogSize) fileLog.removeFirst()
        for (peer in peers.values) {
            if (peer === origin || peer.info == null || peer.role == Role.HOST) continue
            peer.send(event)
        }
    }

    /** Deleted or renamed files can no longer be edited under their old path. */
    private fun invalidateDocuments(m: FileMutation) {
        if (m.kind != FileOpKind.DELETE && m.kind != FileOpKind.RENAME) return
        val affected = docs.keys.filter { it == m.path || it.startsWith(m.path + "/") }
        for (path in affected) {
            docs.remove(path)
            broadcastToSubscribers(path, Message.DocumentUnavailable(path, if (m.kind == FileOpKind.DELETE) "deleted" else "renamed"))
            peers.values.forEach { it.subscriptions.remove(path) }
        }
    }

    // ---- Documents ---------------------------------------------------------------------

    private fun loadDocument(path: String): ServerDocument? {
        docs[path]?.let { return it }
        if (!files.rules.isShared(path)) return null
        val text = documentSource.loadForSharing(path) ?: return null
        if (text.length > maxDocumentChars()) return null
        val doc = ServerDocument(path, text, maxHistory = config.maxHistoryPerDocument, maxLength = maxDocumentChars())
        docs[path] = doc
        // The host's own editor bridge always follows shared documents.
        peers.values.filter { it.role == Role.HOST }.forEach { it.subscriptions += path }
        return doc
    }

    private fun maxDocumentChars(): Int = minOf(files.rules.maxFileBytes, MessageCodec.MAX_DOCUMENT_CHARS.toLong()).toInt()

    private fun openDocument(peer: Peer, path: String) {
        val doc = loadDocument(path)
        if (doc == null) {
            peer.send(Message.DocumentUnavailable(path, "not shared or not a text file"))
            return
        }
        peer.subscriptions += path
        // The host bridge pre-registered its copy when the document was loaded.
        if (peer.role == Role.HOST && doc.revision == 0) return
        peer.send(Message.DocumentState(path, doc.revision, doc.text))
    }

    private fun resumeDocument(peer: Peer, m: Message.ResumeDocument) {
        val doc = docs[m.path] ?: loadDocument(m.path)
        if (doc == null) {
            peer.send(Message.DocumentUnavailable(m.path, "not shared or not a text file"))
            return
        }
        peer.subscriptions += m.path
        val history = if (m.forceSnapshot) null else doc.historySince(m.revision)
        if (history != null) {
            peer.send(
                Message.DocumentCatchUp(
                    m.path, m.revision,
                    history.map { DocHistoryEntry(it.opId, it.author, it.revision, MessageCodec.opToJson(it.op)) },
                ),
            )
        } else {
            // The host applies an author's operations in order, so the applied ones are a prefix.
            val applied = m.inFlightOpIds.takeWhile { doc.appliedRevisionOf(peer.id, it) != null }.size
            peer.send(Message.DocumentState(m.path, doc.revision, doc.text, appliedCount = applied))
        }
    }

    private fun docOp(peer: Peer, m: Message.DocOp) {
        val doc = docs[m.path]
        if (doc == null || m.path !in peer.subscriptions) {
            peer.send(Message.OpRejected(m.path, m.opId, "not-open"))
            return
        }
        if (!peer.role.canEdit || (peer.role != Role.HOST && files.rules.isGuestReadOnly(m.path))) {
            peer.send(Message.OpRejected(m.path, m.opId, "forbidden"))
            return
        }
        val op = MessageCodec.opFromJson(m.op)
        when (val result = doc.receive(peer.id, m.opId, m.baseRevision, op)) {
            is ServerDocument.Result.Applied -> {
                recordGuestChange(peer, m.path)
                peer.send(Message.OpAck(m.path, m.opId, result.revision))
                val remote = Message.RemoteOp(m.path, m.opId, peer.id, result.revision, MessageCodec.opToJson(result.op))
                broadcastToSubscribers(m.path, remote, except = peer)
            }
            is ServerDocument.Result.Duplicate -> peer.send(Message.OpAck(m.path, m.opId, result.revision))
            is ServerDocument.Result.Rejected -> peer.send(
                Message.OpRejected(m.path, m.opId, when (result.reason) {
                    ServerDocument.RejectReason.STALE -> "stale"
                    ServerDocument.RejectReason.TOO_LARGE -> "too-large"
                    ServerDocument.RejectReason.INVALID -> "invalid"
                }),
            )
        }
    }

    // ---- Presence ----------------------------------------------------------------------

    private fun presence(peer: Peer, m: Message.Presence) {
        if (m.path != null && !files.rules.isShared(m.path)) return
        if (!peer.presenceLimiter.tryAcquire()) {
            // Over the limit: keep only the latest position and relay it as soon as the limit
            // allows, so a burst never leaves a stale caret behind.
            peer.pendingPresence = m
            if (peer.presenceFlush == null) {
                val delay = (1000L / config.presencePerSecond).coerceAtLeast(1)
                peer.presenceFlush = scheduler.schedule(delay) {
                    exec.execute {
                        peer.presenceFlush = null
                        val pending = peer.pendingPresence ?: return@execute
                        peer.pendingPresence = null
                        if (peer.open && !closed) presence(peer, pending)
                    }
                }
            }
            return
        }
        peer.pendingPresence = null // superseded by this newer position
        val broadcast = mappedPresence(peer, m)
        peer.presence = broadcast
        broadcast(broadcast, except = peer)
    }

    /**
     * The sender's caret and selections, mapped from the text it had (revision + its own edits) to
     * the current text, like its edits: concurrent typing by others does not shift them.
     */
    private fun mappedPresence(peer: Peer, m: Message.Presence): Message.PresenceBroadcast {
        val doc = m.path?.let { docs[it] }
        if (doc != null && m.revision >= 0) {
            val offsets = listOf(m.caret) + m.selections.flatMap { listOf(it.start, it.end) }
            val mapped = doc.mapPositions(peer.id, m.revision, offsets)
            if (mapped != null) {
                val selections = m.selections.indices.map { i ->
                    val a = mapped[1 + 2 * i]
                    val b = mapped[2 + 2 * i]
                    TextRange(minOf(a, b), maxOf(a, b))
                }
                return Message.PresenceBroadcast(peer.id, m.path, mapped[0], selections, doc.revision)
            }
        }
        return Message.PresenceBroadcast(peer.id, m.path, m.caret, m.selections)
    }

    // ---- Chat --------------------------------------------------------------------------

    /** Every participant may chat (viewers too). The host, not the sender, sets who and when. */
    private fun chat(peer: Peer, m: Message.ChatSend) {
        val info = peer.info ?: return
        if (!info.may(Permission.CHAT)) {
            peer.send(Message.Error("chat-muted", "The host has muted you in the chat"))
            return
        }
        if (!peer.chatLimiter.tryAcquire()) {
            peer.send(Message.Error("chat-rate", "Too many chat messages; slow down"))
            return
        }
        val entry = ChatEntry(nextChatId++, info.id, info.displayName, info.colorIndex, m.text.trimEnd(), wallClock())
        broadcast(Message.ChatTypingBroadcast(info.id, false), except = peer) // the message is out: no longer typing
        chatLog.addLast(entry)
        while (chatLog.size > config.chatHistorySize) chatLog.removeFirst()
        broadcast(Message.Chat(entry))
    }

    // ---- Shared consoles (host IDE → guests) --------------------------------------------

    /** What guests may ask to run; replaces the previous list. Thread-safe. */
    fun setRunTargets(targets: List<RunTarget>) = exec.execute {
        runTargets = targets.take(MessageCodec.MAX_RUN_TARGETS)
        broadcastToGuests(Message.RunTargets(runTargets))
    }

    /** A process or build started in the host IDE. Thread-safe. */
    fun consoleStarted(consoleId: String, title: String, requestedBy: String? = null, kind: ConsoleKind = ConsoleKind.RUN) = exec.execute {
        val started = Message.ConsoleStarted(consoleId, title.take(MessageCodec.MAX_TITLE).ifBlank { "?" }, requestedBy, kind)
        consoles[consoleId] = ConsoleLog(started)
        while (consoles.size > config.consoleReplayCount) consoles.remove(consoles.keys.first())
        broadcastToGuests(started)
    }

    /** Output of a console; long text is split into protocol-sized chunks. Thread-safe. */
    fun consoleOutput(consoleId: String, stream: ConsoleStream, text: String) = exec.execute {
        val log = consoles[consoleId] ?: return@execute
        for (part in text.chunked(MessageCodec.MAX_CONSOLE_CHUNK_CHARS)) record(log, Message.ConsoleOutput(consoleId, stream, part))
    }

    /**
     * Test progress of a console as IntelliJ test service messages (whole lines), for guests that
     * show test trees ([Features.TESTS]). Thread-safe.
     */
    fun consoleTests(consoleId: String, text: String) = exec.execute {
        val log = consoles[consoleId] ?: return@execute
        for (part in chunkLines(text, MessageCodec.MAX_CONSOLE_CHUNK_CHARS)) record(log, Message.ConsoleTests(consoleId, part))
    }

    private fun record(log: ConsoleLog, chunk: Message) {
        log.chunks.addLast(chunk)
        log.chars += chunkChars(chunk)
        while (log.chars > config.consoleReplayChars && log.chunks.size > 1) {
            log.chars -= chunkChars(log.chunks.removeFirst())
            log.truncated = true
        }
        broadcastToGuests(chunk)
    }

    private fun chunkChars(m: Message) = when (m) {
        is Message.ConsoleOutput -> m.text.length
        is Message.ConsoleTests -> m.text.length
        else -> 0
    }

    /** Splits at line breaks where possible, so each chunk holds whole service messages. */
    private fun chunkLines(text: String, max: Int): List<String> {
        val parts = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + max, text.length)
            if (end < text.length) {
                val nl = text.lastIndexOf('\n', end - 1)
                if (nl >= start) end = nl + 1
            }
            parts += text.substring(start, end)
            start = end
        }
        return parts
    }

    /**
     * The host IDE's current debugger state, breakpoints, VCS status or code style: replaces the
     * previous one of the same kind, goes to guests supporting its feature and to later joiners.
     * Thread-safe.
     */
    fun publishIdeState(m: Message) = exec.execute {
        require(featureOf(m) != null) { "Not host IDE state: ${m::class.simpleName}" }
        if (ideState[m::class.java] == m) return@execute
        ideState[m::class.java] = m
        broadcastToGuests(m)
    }

    fun consoleEnded(consoleId: String, exitCode: Int?) = exec.execute {
        val log = consoles[consoleId] ?: return@execute
        val ended = Message.ConsoleEnded(consoleId, exitCode)
        log.ended = ended
        broadcastToGuests(ended)
    }

    private fun replayConsoles(peer: Peer) {
        if (runTargets.isNotEmpty()) peer.send(Message.RunTargets(runTargets))
        for (log in consoles.values) {
            peer.send(log.started)
            if (log.truncated) peer.send(Message.ConsoleOutput(log.started.consoleId, ConsoleStream.SYSTEM, "[…]\n"))
            log.chunks.forEach { if (supports(peer, it)) peer.send(it) }
            log.ended?.let(peer::send)
        }
    }

    /** The host's own IDE shows its consoles natively; only guests get the copies (those supporting its feature). */
    private fun broadcastToGuests(m: Message) {
        val text = MessageCodec.encode(m)
        for (peer in peers.values) {
            if (peer.info == null || !peer.open || peer.role == Role.HOST || !supports(peer, m)) continue
            peer.connection.send(text)
        }
    }

    private fun supports(peer: Peer, m: Message): Boolean = featureOf(m)?.let { it in peer.features } ?: true

    private fun featureOf(m: Message): String? = when (m) {
        is Message.ConsoleTests -> Features.TESTS
        is Message.DebugState, is Message.Breakpoints -> Features.DEBUG
        is Message.VcsStatus -> Features.VCS
        is Message.CodeStyle -> Features.CODE_STYLE
        is Message.SharedPorts -> Features.PORTS
        else -> null
    }

    // ---- Shared ports (programs of editors → programs of the host) -----------------------

    /**
     * Ports of this computer editors may open on theirs ([Features.PORTS]); replaces the previous
     * list. Connections to ports no longer shared are closed. Thread-safe.
     */
    fun setSharedPorts(ports: List<SharedPort>) = exec.execute {
        if (closed) return@execute
        sharedPorts = ports.filter { it.port in 1..65535 }.distinctBy { it.port }.take(MessageCodec.MAX_SHARED_PORTS)
            .map { it.copy(name = it.name.filterNot(Char::isISOControl).trim().take(MessageCodec.MAX_TITLE)) }
        val open = sharedPorts.map { it.port }.toSet()
        for (peer in peers.values) {
            peer.tunnels.filterValues { it.port !in open }.keys.forEach { closeTunnel(peer, it, tellPeer = true) }
        }
        val m = Message.SharedPorts(sharedPorts)
        if (ideState[m::class.java] == m) return@execute
        ideState[m::class.java] = m
        broadcastToGuests(m)
    }

    /** Connections open through shared ports (tests, diagnostics). */
    fun openTunnels(): Int = query { peers.values.sumOf { it.tunnels.size } }

    /**
     * A program on an editor's computer connected to a shared port there: connect to the same port
     * here, on the loopback interface only. Viewers may not: a program may change what it serves.
     */
    private fun tunnelOpen(peer: Peer, m: Message.TunnelOpen) {
        fun refuse(reason: String) = peer.send(Message.TunnelOpened(m.tunnelId, false, reason))
        when {
            Features.PORTS !in peer.features || sharedPorts.none { it.port == m.port } -> return refuse(TunnelRefusal.NOT_SHARED)
            peer.role == Role.HOST || !peer.role.canEdit -> return refuse(TunnelRefusal.NOT_ALLOWED)
            m.tunnelId in peer.tunnels -> return closeTunnel(peer, m.tunnelId, tellPeer = true)
            peer.tunnels.size >= config.maxTunnelsPerParticipant -> return refuse(TunnelRefusal.TOO_MANY)
        }
        val tunnel = HostTunnel(m.port)
        peer.tunnels[m.tunnelId] = tunnel
        val connect = Runnable {
            val socket = try { config.tunnelConnector(m.port) } catch (e: Exception) { null }
            exec.execute {
                if (peer.tunnels[m.tunnelId] !== tunnel || !peer.open || closed) {
                    socket?.let { runCatching { it.close() } } // closed meanwhile
                    return@execute
                }
                if (socket == null) {
                    peer.tunnels.remove(m.tunnelId)
                    refuse(TunnelRefusal.UNREACHABLE)
                    return@execute
                }
                val pipe = TunnelPipe(
                    m.tunnelId, socket,
                    send = { msg -> if (peer.open && !closed) peer.connection.send(MessageCodec.encode(msg)) },
                    onClosed = { exec.execute { if (peer.tunnels[m.tunnelId] === tunnel) peer.tunnels.remove(m.tunnelId) } },
                )
                tunnel.pipe = pipe
                peer.send(Message.TunnelOpened(m.tunnelId, true))
                pipe.start()
            }
        }
        try {
            transferPool.execute(connect)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            peer.tunnels.remove(m.tunnelId) // the session is closing
        }
    }

    private fun closeTunnel(peer: Peer, tunnelId: String, tellPeer: Boolean) {
        val tunnel = peer.tunnels.remove(tunnelId) ?: return
        val pipe = tunnel.pipe
        if (pipe != null) pipe.close(tellPeer) else if (tellPeer) peer.send(Message.TunnelClose(tunnelId))
    }

    private fun closeTunnels(peer: Peer, tellPeer: Boolean) = peer.tunnels.keys.toList().forEach { closeTunnel(peer, it, tellPeer) }

    // ---- Run requests (guest → host) -------------------------------------------------

    private fun runRequest(peer: Peer, m: Message.RunRequest) {
        val refusal = runRefusal(peer, Permission.RUN)
        if (refusal != null) return peer.send(Message.RunResponse(m.requestId, false, refusal))
        val target = runTargets.firstOrNull { it.id == m.targetId }
            ?: return peer.send(Message.RunResponse(m.requestId, false, RunRefusal.UNKNOWN_TARGET))
        awaitAnswer(peer, m.requestId, target, null)
    }

    /** A shell command; like a run request, it runs only once the host's user allows this one. */
    private fun commandRequest(peer: Peer, m: Message.CommandRequest) {
        val refusal = if (Features.COMMANDS !in peer.features) RunRefusal.UNKNOWN_TARGET else runRefusal(peer, Permission.COMMANDS)
        if (refusal != null) return peer.send(Message.RunResponse(m.requestId, false, refusal))
        awaitAnswer(peer, m.requestId, null, m.command)
    }

    private fun runRefusal(peer: Peer, permission: String): String? {
        val info = peer.info ?: return RunRefusal.REFUSED
        return when {
            info.role == Role.HOST -> RunRefusal.HOST
            !info.role.canEdit -> RunRefusal.VIEWER
            !info.may(permission) -> RunRefusal.NOT_ALLOWED
            !peer.runLimiter.tryAcquire() -> RunRefusal.TOO_MANY
            else -> null
        }
    }

    private fun awaitAnswer(peer: Peer, requestId: String, target: RunTarget?, command: String?) {
        val info = peer.info ?: return
        val key = "${info.id}/$requestId"
        if (key in pendingRuns) return
        val expiry = scheduler.schedule(config.runRequestTimeoutMillis) {
            exec.execute { if (pendingRuns.remove(key) != null) peer.send(Message.RunResponse(requestId, false, RunRefusal.NO_ANSWER)) }
        }
        pendingRuns[key] = PendingRun(peer, expiry, if (command != null) Permission.COMMANDS else Permission.RUN)
        val changes = guestChanges.map { (path, by) -> GuestChange(path, by.toList()) }
        listener.onRunRequest(RunRequestInfo(requestId, info.id, info.displayName, target, command, changes))
    }

    private fun recordGuestChange(peer: Peer, vararg paths: String?) {
        if (peer.role == Role.HOST) return
        val name = peer.info?.displayName ?: return
        val coAuthor = peer.commitEmail?.let { CoAuthor(name, it) }
        for (path in paths) {
            if (path == null) continue
            coAuthor?.let { credits?.record(path, it) }
            val by = guestChanges.remove(path) ?: LinkedHashSet()
            by += name
            guestChanges[path] = by // most recent last
        }
        while (guestChanges.size > MAX_GUEST_CHANGES) guestChanges.remove(guestChanges.keys.first())
    }

    private fun breakpointRequest(peer: Peer, m: Message.BreakpointRequest) {
        requireEditor(peer)
        if (!peer.may(Permission.DEBUG)) throw SecurityException("The host has not allowed you to change breakpoints")
        if (Features.DEBUG !in peer.features) return
        if (!files.rules.isShared(m.path)) throw SecurityException("Not a shared file: ${m.path}")
        listener.onBreakpointRequest(peer.id, m.path, m.line, m.add)
    }

    /**
     * The host's answer to a run request. Completes with true if the answer was delivered: for an
     * acceptance, only if the request was still waiting (not expired, requester still connected
     * and still an editor): run the target only then. Never blocks the caller (the IDE calls it on the EDT, which the session thread may be
     * waiting for).
     */
    fun answerRun(participantId: String, requestId: String, accepted: Boolean): java.util.concurrent.CompletableFuture<Boolean> {
        val result = java.util.concurrent.CompletableFuture<Boolean>()
        exec.execute {
            val pending = pendingRuns.remove("$participantId/$requestId")
            if (pending == null) { result.complete(false); return@execute }
            pending.expiry.cancel()
            val peer = pending.peer
            if (!peer.open) { result.complete(false); return@execute }
            // The role or permissions may have changed since the request: check them again.
            val allowed = peer.role.canEdit && peer.role != Role.HOST && peer.may(pending.permission)
            val granted = accepted && allowed
            val reason = when {
                granted -> null
                !accepted -> RunRefusal.REFUSED
                !peer.role.canEdit -> RunRefusal.VIEWER
                else -> RunRefusal.NOT_ALLOWED
            }
            peer.send(Message.RunResponse(requestId, granted, reason))
            // The host allowed a run knowing about these changes: only later ones are news.
            if (granted) guestChanges.clear()
            result.complete(granted || !accepted) // a refusal always goes through
        }
        if (closed) result.complete(false)
        return result
    }

    private fun refusePendingRuns(peer: Peer, reason: String) {
        val keys = pendingRuns.filterValues { it.peer === peer }.keys
        for (key in keys) {
            pendingRuns.remove(key)?.expiry?.cancel()
            peer.send(Message.RunResponse(key.substringAfter('/'), false, reason))
        }
    }

    // ---- Latency -----------------------------------------------------------------------

    private fun schedulePingRound() {
        if (config.pingIntervalMillis <= 0) return
        scheduler.schedule(config.pingIntervalMillis) { exec.execute { pingRound() } }
    }

    /**
     * Pings every participant and broadcasts the round-trip times measured so far. A ping still
     * unanswered from the previous round counts as at least its age, so a stalled peer's
     * latency keeps rising instead of freezing at its last good value.
     */
    private fun pingRound() {
        if (closed) return
        val now = scheduler.nowMillis()
        for (peer in peers.values) {
            if (peer.info == null || !peer.open) continue
            if (peer.pingNonce != null) {
                val waited = (now - peer.pingSentAt).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                peer.rttMillis = maxOf(peer.rttMillis ?: 0, waited)
            }
            val nonce = nextPingNonce++
            peer.pingNonce = nonce
            peer.pingSentAt = now
            peer.send(Message.Ping(nonce))
        }
        val latencies = peers.values.mapNotNull { peer -> peer.info?.let { info -> peer.rttMillis?.let { info.id to it } } }.toMap()
        if (latencies.isNotEmpty()) broadcast(Message.Latencies(latencies))
        schedulePingRound()
    }

    // ---- Connection lifecycle ----------------------------------------------------------

    private fun onDisconnected(peer: Peer, reason: String) {
        if (peers.containsKey(peer.connection)) drop(peer, reason)
    }

    private fun drop(peer: Peer, reason: String, allowResume: Boolean = true) {
        if (!peer.open) return
        peer.open = false
        peer.handshakeTimer?.cancel()
        peer.pendingJoin?.let {
            peer.pendingJoin = null
            it.expiry.cancel()
            listener.onJoinRequestClosed(it.requestId) // they gave up waiting
        }
        peer.presenceFlush?.cancel()
        closeTunnels(peer, tellPeer = false)
        peer.transfers.values.forEach { it.cancel() }
        peer.queuedTransfers.clear()
        // Their unanswered run requests can no longer be granted.
        pendingRuns.values.removeIf { pending -> (pending.peer === peer).also { if (it) pending.expiry.cancel() } }
        peers.remove(peer.connection)
        peer.connection.close(reason)
        val info = peer.info ?: return
        if (allowResume && !closed && info.role != Role.HOST) {
            val key = peer.resumeKey
            val expiry = scheduler.schedule(config.resumeWindowMillis) { exec.execute { detached.remove(key) } }
            detached[key] = Detached(info, key, peer.subscriptions.toSet(), expiry)
        }
        broadcast(Message.ParticipantLeft(info.id))
        listener.onLog("${info.displayName} left ($reason)")
        listener.onParticipantsChanged(participants())
    }

    private fun broadcast(m: Message, except: Peer? = null) {
        val text = MessageCodec.encode(m)
        for (peer in peers.values) {
            if (peer === except || peer.info == null || !peer.open) continue
            peer.connection.send(text)
        }
    }

    private fun broadcastToSubscribers(path: String, m: Message, except: Peer? = null) {
        val text = MessageCodec.encode(m)
        for (peer in peers.values) {
            if (peer === except || peer.info == null || !peer.open || path !in peer.subscriptions) continue
            peer.connection.send(text)
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
