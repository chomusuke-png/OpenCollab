package dev.opencollab.core.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * v2: streamed file transfer with chunk acknowledgements and content-less large file events.
 * v3: the host pings participants and broadcasts their round-trip times; Welcome carries the session age.
 * v4: session chat relayed and stamped by the host, with recent history for newcomers.
 * v5: shared consoles (the host's run and build output) and guest requests to run on the host.
 * v6: every edit is sent at once (several operations in flight per author); resuming lists them all.
 *     Later additions travel as optional [Features] (join approval, permissions).
 */
const val PROTOCOL_VERSION = 6

/**
 * Optional abilities a side announces ([Message.Hello.features], [Message.Welcome.features]).
 * Messages of a feature are only sent to a peer that announced it, so peers of the same protocol
 * version without it (e.g. 3.0.0) keep working.
 */
object Features {
    /** Test results as IntelliJ test events ([Message.ConsoleTests]). */
    const val TESTS = "tests"
    /** The host's debugger state and breakpoints ([Message.DebugState], [Message.Breakpoints], [Message.BreakpointRequest]). */
    const val DEBUG = "debug"
    /** The host's version control branch and changed files ([Message.VcsStatus]). */
    const val VCS = "vcs"
    /** Terminal commands requested by editors and run on the host after approval ([Message.CommandRequest]). */
    const val COMMANDS = "commands"
    /** The host's code style ([Message.CodeStyle]). */
    const val CODE_STYLE = "codeStyle"
    /** The host may hold a newcomer until its user accepts them ([Message.JoinPending]). */
    const val JOIN_APPROVAL = "joinApproval"
    /** Per-participant permissions ([ParticipantInfo.permissions], [Message.PermissionsChanged]). */
    const val PERMISSIONS = "permissions"
    /**
     * TCP ports of the host's computer that editors open on their own computer ([Message.SharedPorts],
     * [Message.TunnelOpen] and the other tunnel messages), e.g. a web server the host runs.
     */
    const val PORTS = "ports"

    val ALL = listOf(TESTS, DEBUG, VCS, COMMANDS, CODE_STYLE, JOIN_APPROVAL, PERMISSIONS, PORTS)
}

/**
 * What a participant may do besides editing (which its [Role] decides). The host grants a role's
 * defaults on joining and may change them per participant; it checks them on every request.
 */
object Permission {
    /** Ask the host to run one of its run configurations or build the project. */
    const val RUN = "run"
    /** Ask the host to run a shell command (each one still needs the host's approval). */
    const val COMMANDS = "commands"
    /** Add and remove breakpoints in the host's debugger. */
    const val DEBUG = "debug"
    /** Write in the session chat. */
    const val CHAT = "chat"

    val ALL = listOf(RUN, COMMANDS, DEBUG, CHAT)

    fun defaultsFor(role: Role): Set<String> = if (role.canEdit) ALL.toSet() else setOf(CHAT)
}

/** Stands for the host's project folder in shared console text; each guest puts its own folder back. */
const val PROJECT_DIR_MACRO = "\$PROJECT_DIR\$"

@Serializable
enum class Role {
    HOST, EDITOR, VIEWER;

    val canEdit: Boolean get() = this == HOST || this == EDITOR
}

@Serializable
data class ParticipantInfo(
    val id: String,
    val displayName: String,
    val role: Role,
    val colorIndex: Int,
    /** [Permission]s; null means the defaults of [role] (and hosts before permissions existed). */
    val permissions: List<String>? = null,
) {
    val effectivePermissions: Set<String> get() = permissions?.toSet() ?: Permission.defaultsFor(role)

    fun may(permission: String): Boolean = permission in effectivePermissions
}

/** The host's sharing rules, sent to guests so they filter local changes the same way. */
@Serializable
data class SharingConfig(
    val excludes: List<String>,
    val includes: List<String>,
    val guestReadOnly: List<String>,
    val maxFileBytes: Long,
)

@Serializable
data class TextRange(val start: Int, val end: Int)

@Serializable
data class FileEntry(
    val path: String,
    val size: Long,
    val sha256: String,
    val directory: Boolean = false,
)

@Serializable
enum class FileOpKind { CREATE_FILE, CREATE_DIRECTORY, WRITE, DELETE, RENAME }

/**
 * A filesystem change. For RENAME, [newPath] is the destination (moves are renames to
 * another directory). [contentBase64] carries the content of CREATE_FILE and WRITE when it is
 * small enough to travel inline; for larger files it is null and receivers fetch the file with
 * [Message.RequestFiles] (streamed in acknowledged chunks).
 */
@Serializable
data class FileMutation(
    val kind: FileOpKind,
    val path: String,
    val newPath: String? = null,
    val contentBase64: String? = null,
)

/** A chat message as relayed by the host, which assigns [id], the sender fields and [sentAtMillis]. */
@Serializable
data class ChatEntry(
    val id: Long,
    val participantId: String,
    val displayName: String,
    val colorIndex: Int,
    val text: String,
    /** Host wall-clock time (epoch milliseconds). */
    val sentAtMillis: Long,
)

@Serializable
enum class ConsoleStream { STDOUT, STDERR, SYSTEM }

/** Where guests show a console: IntelliJ's Run window (a process) or its Build window (a build). */
@Serializable
enum class ConsoleKind { RUN, BUILD }

/** Something guests may ask the host to run: a run configuration, or building the project. */
@Serializable
data class RunTarget(val id: String, val name: String, val kind: RunTargetKind)

@Serializable
enum class RunTargetKind { CONFIGURATION, BUILD }

/** A stack frame of the host's debugger; [path] is null outside the shared project (e.g. a library). */
@Serializable
data class DebugFrame(val name: String, val path: String? = null, val line: Int = -1)

/** A variable of the selected stack frame, as the host's debugger shows it. */
@Serializable
data class DebugVariable(val name: String, val value: String, val type: String? = null)

/** A line breakpoint in a shared file (0-based line). */
@Serializable
data class BreakpointLine(val path: String, val line: Int)

/** A changed file in the host's working copy; [status] is one of [VcsChange.ADDED] etc. */
@Serializable
data class VcsChange(val path: String, val status: String) {
    companion object {
        const val ADDED = "added"
        const val MODIFIED = "modified"
        const val DELETED = "deleted"
        const val MOVED = "moved"
        const val UNVERSIONED = "unversioned"
        val ALL = setOf(ADDED, MODIFIED, DELETED, MOVED, UNVERSIONED)
    }
}

/** A TCP port of the host's computer (on its loopback interface) that editors may connect to; [name] may be empty. */
@Serializable
data class SharedPort(val port: Int, val name: String = "")

/** Reasons in [Message.TunnelOpened]; guests show them in their own language. */
object TunnelRefusal {
    /** The port is not (or no longer) shared. */
    const val NOT_SHARED = "not-shared"
    /** Only editors may use shared ports. */
    const val NOT_ALLOWED = "not-allowed"
    const val TOO_MANY = "too-many"
    /** Nothing answers on the host's port (the program is not running). */
    const val UNREACHABLE = "unreachable"
}

@Serializable
data class DocHistoryEntry(val opId: String, val author: String, val revision: Int, val op: JsonElement)

/** All messages exchanged between a participant and the host. */
@Serializable
sealed class Message {
    // ---- Handshake & membership -------------------------------------------------------
    @Serializable @SerialName("hello")
    data class Hello(
        val protocolVersion: Int,
        val displayName: String,
        val token: String,
        val resumeKey: String? = null,
        val pluginVersion: String = "",
        /** [Features] this participant supports. */
        val features: List<String> = emptyList(),
        /**
         * A random id kept by this IDE installation, so a host recognises someone who leaves and
         * joins again (it keeps the role and permissions it gave them). Not a secret, not proof of
         * identity: it is only ever used to restrict, never to grant more than the invitation.
         */
        val clientId: String? = null,
        /**
         * The email this participant wants in `Co-authored-by` trailers of the host's commits, if
         * any. Only the host keeps it; it is never sent to other participants.
         */
        val commitEmail: String? = null,
    ) : Message()

    @Serializable @SerialName("welcome")
    data class Welcome(
        val sessionId: String,
        val participantId: String,
        val role: Role,
        val resumeKey: String,
        val resumed: Boolean,
        val projectName: String,
        val participants: List<ParticipantInfo>,
        val fileEventSeq: Long,
        val sharing: SharingConfig,
        /** How long the session has been running, so every participant shows the same timer. */
        val sessionAgeMillis: Long = 0,
        /** [Features] the host supports and has enabled. */
        val features: List<String> = emptyList(),
    ) : Message()

    @Serializable @SerialName("rejected")
    data class HandshakeRejected(val reason: String) : Message()

    /** The invitation is valid; the host's user still has to accept this participant ([Features.JOIN_APPROVAL]). */
    @Serializable @SerialName("joinPending")
    data class JoinPending(val timeoutMillis: Long) : Message()

    /** Host only: replaces a participant's [Permission]s. */
    @Serializable @SerialName("setPermissions")
    data class SetPermissions(val participantId: String, val permissions: List<String>) : Message()

    /** A participant's [Permission]s changed ([Features.PERMISSIONS]). */
    @Serializable @SerialName("permissionsChanged")
    data class PermissionsChanged(val participantId: String, val permissions: List<String>) : Message()

    @Serializable @SerialName("participantJoined")
    data class ParticipantJoined(val participant: ParticipantInfo) : Message()

    @Serializable @SerialName("participantLeft")
    data class ParticipantLeft(val participantId: String) : Message()

    @Serializable @SerialName("roleChanged")
    data class RoleChanged(val participantId: String, val role: Role) : Message()

    @Serializable @SerialName("setRole")
    data class SetRole(val participantId: String, val role: Role) : Message()

    @Serializable @SerialName("error")
    data class Error(val code: String, val message: String, val requestId: String? = null) : Message()

    @Serializable @SerialName("sessionEnded")
    data class SessionEnded(val reason: String) : Message()

    // ---- Project snapshot & files -----------------------------------------------------
    /** Asks for the manifest of all shared files. */
    @Serializable @SerialName("requestManifest")
    data class RequestManifest(val requestId: String) : Message()

    @Serializable @SerialName("manifest")
    data class Manifest(val requestId: String, val files: List<FileEntry>, val fileEventSeq: Long) : Message()

    /** Asks for the content of specific files (after comparing the manifest with local hashes). */
    @Serializable @SerialName("requestFiles")
    data class RequestFiles(val requestId: String, val paths: List<String>) : Message()

    @Serializable @SerialName("fileChunk")
    data class FileChunk(
        val requestId: String,
        val path: String,
        val offset: Long,
        val dataBase64: String,
        val last: Boolean,
        val sha256: String,
    ) : Message()

    @Serializable @SerialName("filesDone")
    data class FilesDone(
        val requestId: String,
        /** Paths that do not exist (or are not shared) on the host. */
        val missing: List<String>,
        /** Paths that exist but could not be sent now (read error, too many transfers): try again later. */
        val failed: List<String> = emptyList(),
    ) : Message()

    /** Flow control: total bytes of request [requestId] written by the receiver so far. */
    @Serializable @SerialName("chunkAck")
    data class FileChunkAck(val requestId: String, val receivedBytes: Long) : Message()

    /** Guest → host: request to change the shared project tree. */
    @Serializable @SerialName("fileRequest")
    data class FileRequest(val requestId: String, val mutation: FileMutation) : Message()

    /** Host → participants: an applied change to the shared tree. */
    @Serializable @SerialName("fileEvent")
    data class FileEvent(val seq: Long, val origin: String, val mutation: FileMutation) : Message()

    /** Participant → host after reconnecting: replay file events after [lastSeq]. */
    @Serializable @SerialName("resumeFiles")
    data class ResumeFiles(val requestId: String, val lastSeq: Long) : Message()

    /** Host → participant: replay is impossible, fetch a fresh manifest instead. */
    @Serializable @SerialName("filesResyncRequired")
    data class FilesResyncRequired(val requestId: String) : Message()

    @Serializable @SerialName("result")
    data class RequestResult(val requestId: String, val ok: Boolean, val error: String? = null) : Message()

    // ---- Documents (OT) ---------------------------------------------------------------
    @Serializable @SerialName("openDoc")
    data class OpenDocument(val path: String) : Message()

    @Serializable @SerialName("closeDoc")
    data class CloseDocument(val path: String) : Message()

    /**
     * Full document state. [appliedCount] says how many of the requester's operations in flight
     * ([ResumeDocument.inFlightOpIds], oldest first) the host had already applied.
     */
    @Serializable @SerialName("docState")
    data class DocumentState(
        val path: String,
        val revision: Int,
        val text: String,
        val appliedCount: Int = 0,
    ) : Message()

    @Serializable @SerialName("resumeDoc")
    data class ResumeDocument(
        val path: String,
        val revision: Int,
        /** The requester's operations not acknowledged yet, oldest first. */
        val inFlightOpIds: List<String> = emptyList(),
        /** Skip history replay and send the full state (used after protocol errors). */
        val forceSnapshot: Boolean = false,
    ) : Message()

    @Serializable @SerialName("docCatchUp")
    data class DocumentCatchUp(val path: String, val fromRevision: Int, val entries: List<DocHistoryEntry>) : Message()

    @Serializable @SerialName("op")
    data class DocOp(val path: String, val opId: String, val baseRevision: Int, val op: JsonElement) : Message()

    @Serializable @SerialName("remoteOp")
    data class RemoteOp(val path: String, val opId: String, val author: String, val revision: Int, val op: JsonElement) : Message()

    @Serializable @SerialName("ack")
    data class OpAck(val path: String, val opId: String, val revision: Int) : Message()

    @Serializable @SerialName("opRejected")
    data class OpRejected(val path: String, val opId: String, val reason: String) : Message()

    @Serializable @SerialName("docUnavailable")
    data class DocumentUnavailable(val path: String, val reason: String) : Message()

    @Serializable @SerialName("docSaved")
    data class DocumentSaved(val path: String, val revision: Int) : Message()

    // ---- Presence ---------------------------------------------------------------------
    /** Sent by a participant; the host stamps the sender and relays it as [PresenceBroadcast]. */
    @Serializable @SerialName("presence")
    data class Presence(
        val path: String?,
        val caret: Int,
        val selections: List<TextRange>,
        /** Server revision of the document these offsets refer to (plus the sender's own edits sent); -1 if unknown. */
        val revision: Int = -1,
    ) : Message()

    @Serializable @SerialName("presenceBroadcast")
    data class PresenceBroadcast(
        val participantId: String,
        val path: String?,
        val caret: Int,
        val selections: List<TextRange>,
        /** Host revision the offsets were mapped to; -1 if they could not be mapped (sender's own coordinates). */
        val revision: Int = -1,
    ) : Message()

    /** Either side may ping; the other answers with a [Pong] carrying the same nonce. */
    @Serializable @SerialName("ping")
    data class Ping(val nonce: Long) : Message()

    @Serializable @SerialName("pong")
    data class Pong(val nonce: Long) : Message()

    /** Host → participants: each participant's round-trip time to the host, in milliseconds. */
    @Serializable @SerialName("latencies")
    data class Latencies(val millis: Map<String, Int>) : Message()

    // ---- Chat -------------------------------------------------------------------------
    /** Participant → host: a chat message; the host stamps the sender and relays it as [Chat]. */
    @Serializable @SerialName("chatSend")
    data class ChatSend(val text: String) : Message()

    /** Host → everyone, sender included: a chat message in session order. */
    @Serializable @SerialName("chat")
    data class Chat(val entry: ChatEntry) : Message()

    /** Participant → host: started or stopped typing a chat message (refreshed every few seconds while typing). */
    @Serializable @SerialName("chatTyping")
    data class ChatTyping(val typing: Boolean) : Message()

    /** Host → everyone else: [participantId] is (or is no longer) typing. Receivers let it expire on their own. */
    @Serializable @SerialName("chatTypingBroadcast")
    data class ChatTypingBroadcast(val participantId: String, val typing: Boolean) : Message()

    /** Host → a participant after (re)joining: the most recent messages, oldest first. Replaces any local copy. */
    @Serializable @SerialName("chatHistory")
    data class ChatHistory(val entries: List<ChatEntry>) : Message()

    // ---- Shared consoles and running on the host ----------------------------------------
    /**
     * Host → guests: a process or build started on the host. [requestedBy] is the participant
     * whose request started it, if any. Paths inside the project appear as [PROJECT_DIR_MACRO].
     */
    @Serializable @SerialName("consoleStarted")
    data class ConsoleStarted(
        val consoleId: String,
        val title: String,
        val requestedBy: String? = null,
        /** 2.0.0 hosts omit it (a run). */
        val kind: ConsoleKind = ConsoleKind.RUN,
    ) : Message()

    @Serializable @SerialName("consoleOutput")
    data class ConsoleOutput(val consoleId: String, val stream: ConsoleStream, val text: String) : Message()

    /** [exitCode] is null when unknown (e.g. a build that only reports success or failure). */
    @Serializable @SerialName("consoleEnded")
    data class ConsoleEnded(val consoleId: String, val exitCode: Int?) : Message()

    /** Host → guests: what may be requested with [RunRequest]; replaces the previous list. */
    @Serializable @SerialName("runTargets")
    data class RunTargets(val targets: List<RunTarget>) : Message()

    /** Editor → host: please run [targetId]. The host's user approves or refuses. */
    @Serializable @SerialName("runRequest")
    data class RunRequest(val requestId: String, val targetId: String) : Message()

    /** Host → the requester only (also answers [CommandRequest]). */
    @Serializable @SerialName("runResponse")
    data class RunResponse(val requestId: String, val accepted: Boolean, val reason: String? = null) : Message()

    // ---- Host IDE state (optional [Features]) -------------------------------------------------
    /**
     * Host → guests ([Features.TESTS]): test progress of console [consoleId], as IntelliJ test
     * service messages (one `##teamcity[...]` per line). Locations are `opencollab://path:line`.
     */
    @Serializable @SerialName("consoleTests")
    data class ConsoleTests(val consoleId: String, val text: String) : Message()

    /** Host → guests ([Features.DEBUG]): the host's debugger; [active] false when nothing is being debugged. */
    @Serializable @SerialName("debugState")
    data class DebugState(
        val active: Boolean,
        val paused: Boolean = false,
        val sessionName: String = "",
        /** The selected frame's file and 0-based line, when it is in the shared project. */
        val path: String? = null,
        val line: Int = -1,
        val frames: List<DebugFrame> = emptyList(),
        val variables: List<DebugVariable> = emptyList(),
    ) : Message()

    /** Host → guests ([Features.DEBUG]): all line breakpoints in shared files; replaces the previous list. */
    @Serializable @SerialName("breakpoints")
    data class Breakpoints(val breakpoints: List<BreakpointLine>) : Message()

    /** Editor → host ([Features.DEBUG]): add or remove a line breakpoint. */
    @Serializable @SerialName("breakpointRequest")
    data class BreakpointRequest(val path: String, val line: Int, val add: Boolean) : Message()

    /** Host → guests ([Features.VCS]): current branch (null if unknown) and changed files. */
    @Serializable @SerialName("vcsStatus")
    data class VcsStatus(val branch: String?, val changes: List<VcsChange>) : Message()

    /** Editor → host ([Features.COMMANDS]): run [command] in a shell in the project folder; the host's user decides. */
    @Serializable @SerialName("commandRequest")
    data class CommandRequest(val requestId: String, val command: String) : Message()

    /** Host → guests ([Features.CODE_STYLE]): the host's code style settings (IntelliJ XML). */
    @Serializable @SerialName("codeStyle")
    data class CodeStyle(val xml: String) : Message()

    // ---- Shared ports ([Features.PORTS]) ----------------------------------------------------
    /** Host → guests: the ports guests may open; replaces the previous list. */
    @Serializable @SerialName("sharedPorts")
    data class SharedPorts(val ports: List<SharedPort>) : Message()

    /**
     * Editor → host: a program on the editor's computer connected to its end of shared [port]; the
     * host connects to that port on its own loopback interface. [tunnelId] is chosen by the editor.
     */
    @Serializable @SerialName("tunnelOpen")
    data class TunnelOpen(val tunnelId: String, val port: Int) : Message()

    /** Host → editor: the answer to [TunnelOpen]; data may flow only after [ok]. [reason] is a [TunnelRefusal]. */
    @Serializable @SerialName("tunnelOpened")
    data class TunnelOpened(val tunnelId: String, val ok: Boolean, val reason: String? = null) : Message()

    /** Either way: bytes of a tunnel, in order. The receiver acknowledges them with [TunnelAck]. */
    @Serializable @SerialName("tunnelData")
    data class TunnelData(val tunnelId: String, val dataBase64: String) : Message()

    /** Flow control: total bytes of the tunnel the receiver has written to its socket so far. */
    @Serializable @SerialName("tunnelAck")
    data class TunnelAck(val tunnelId: String, val bytes: Long) : Message()

    /**
     * Either way: [eof] true means the sender has nothing more to send (its program closed its
     * side) but still reads; false closes the whole tunnel at once (an error or a reset).
     */
    @Serializable @SerialName("tunnelClose")
    data class TunnelClose(val tunnelId: String, val eof: Boolean = false) : Message()
}
