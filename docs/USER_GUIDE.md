# OpenCollab user guide

## Requirements

* IntelliJ IDEA **2026.2** or newer (build 262+). The free features are enough; the plugin only
  uses the IntelliJ Platform core.
* Every participant installs the plugin in their own IDE. Nothing else of the guest's IDE is
  changed: settings, themes, keymaps and other plugins stay local. (While joined, the guest's
  copy of the project uses the host's code style.)
* Network: guests must reach the host's TCP port (LAN, VPN, or port forwarding with TLS), **or**
  everybody must reach a self-hosted OpenCollab relay (see [RELAY_SERVER.md](RELAY_SERVER.md)).

## Install

1. Build the ZIP (`./gradlew :plugin:buildPlugin`) or obtain `OpenCollab-<version>.zip`.
2. *Settings | Plugins | ⚙ (gear) | Install Plugin from Disk…* and pick the ZIP.
3. Restart the IDE if asked. An **OpenCollab** tool window appears on the right side bar and an
   *OpenCollab* submenu appears under *Tools*.
4. A welcome notice explains how to share a project and how to join one, with buttons that open
   this guide and the tool window. It appears once, after the first installation, and stays in
   the Notifications list until you dismiss it. This guide also opens from *Tools | OpenCollab |
   User Guide* and from the *User guide* link in the tool window.

New versions arrive like any other plugin update, with their changes on the plugin's page in
*Settings | Plugins*. After an update, a message on the OpenCollab tool window names the new
version and links to what changed in it. *Tools | OpenCollab | What's New* opens the [full list](../CHANGELOG.md) at any time.

## Language / Idioma

The plugin UI is available in **English** and **Spanish**. It follows the IDE language: install
JetBrains' Spanish language pack (or pick *Español* in *Settings | Appearance & Behavior |
System Settings | Language and Region*) and restart the IDE. Any other language falls back to
English. Participants can use different languages in the same session.

La interfaz del plugin está en **inglés** y **español** y sigue el idioma del IDE.

Only people asking to join, and guests asking to run something on the host, show up in the
IDE's **Notifications**. Everything else (chat, disconnections, answers to your requests, the
debugger stopping) stays in the OpenCollab tool window, as a short message on it.

## Configure (Settings | Tools | OpenCollab)

| Setting | Meaning |
|---|---|
| Display name | Shown to the other participants next to your cursor |
| Email for commit credit | Optional. As a guest, the host's commits can name you as co-author with it (see *Git* below). Only the host receives it; empty, you are not credited |
| Accept direct connections | The host listens for TLS WebSocket connections |
| Listen address / Port | Default `0.0.0.0:47800`. Use `127.0.0.1` to test on one machine. Port `0` picks a free port |
| Advertised hosts | Addresses written into invitations (e.g. a VPN IP or DNS name). Default: all local IPv4 addresses |
| Automatically configure my router (UPnP / NAT-PMP) | Default off. While you host, ask the router to forward the listen port, see below |
| Relay URL / fingerprint / host secret | See [RELAY_SERVER.md](RELAY_SERVER.md). The secret is stored in the IDE password safe |
| Guests can only read build files | Default on: build scripts and tool configuration (`build.gradle`, `pom.xml`, `package.json`, `Makefile`, `Dockerfile`…) decide what runs on your computer, so editors cannot change them |
| Hide passwords, tokens and keys from guests | Default on: what looks like a secret is replaced by dots in shared output and debugger values (a best effort) |
| Show guests the values of debugger variables | Default on; off, guests see only names and types |
| Additional excludes / Explicit includes / Read-only for guests | Sharing rules, see below |
| Max file size | Files above this are never shared (default 10 MB, up to 2048 MB). Files larger than 8 MB are streamed to guests in chunks with flow control; guests can create/upload files up to 8 MB; text files up to 8 MB are edited live |
| Cursor update interval | Minimum gap between cursor updates (default 0 ms: every change is sent at once) |
| Share run, test and build output with guests | While hosting: guests see your runs, test trees and builds, and editors can ask to run a configuration or a build (default on) |
| Show guests the debugger, breakpoints, Git branch and changes, and code style | While hosting (default on) |
| Let editors ask to run terminal commands here | While hosting; each command needs your approval (default on) |
| Credit guests as co-authors in my commits | While hosting, the commit dialog offers to add the guests who edited the committed files as co-authors (default on) |
| Ask me before anyone joins | While hosting, each person with an invitation waits until you click *Let in* (default on) |
| Invitations expire after (minutes) | Default 1440 (24 h); 0 = when the session ends. People already in the session stay |
| Each invitation lets only one person join | Copy a new invitation per person; a leaked one stops working after its first use (default off) |
| Show IP addresses, host names and ports | Off by default: addresses appear partly hidden and ports hidden (`•••.•••.•••.54:•••`, `my•••.duckdns.org:•••`) in the tool window, join requests and notifications, and the address and port fields on the settings page show dots until you click in them, so a stream or shared screen does not reveal them. The IDE log file always keeps them in full |

## Start a session (host)

1. Open the project you want to share.
2. In the **OpenCollab** tool window click **Share this project** (or *Tools | OpenCollab | Start
   Hosting Session*). *Connection details* under the buttons shows the endpoints and the TLS
   certificate fingerprint of this session.
3. Click **Invite ▾**, choose the editor (can edit) or viewer (read only) invitation, and send
   the copied text (`oc1:…`) to the
   participant over a private channel (direct message, password manager share…). **An invitation
   is a secret**: anybody holding it can ask to join with that role.

   **Who can use it:** when every address in the invitation is private (your home or office
   network, `192.168.x.x`, `10.x.x.x`…) or only this computer (`127.0.0.1`), the tool window says
   so under the session time, with a link to the connection settings, and copying the invitation
   says it again. Then only people on your network or VPN can join; for anyone else, set up the
   relay or port forwarding first (see [below](#inviting-a-remote-participant-different-network)).
4. When someone uses it, a notification shows their name, role and (partly hidden) address: click
   **Let in** or **Reject**. The same requests are listed at the top of the tool window under
   *Waiting to join*, in case you miss the notification. Unanswered requests are refused after 2 minutes, and at most 5 people can wait at
   once.

Each copied invitation is new: it expires after the time set in the settings (24 h by default) and
can be limited to one use. **Invite ▾ > Revoke all invitations** makes every invitation handed out
so far stop working, without disconnecting anybody. All invitations stop working when the
session ends; each session also uses a new random certificate.

**Streaming or sharing an invitation publicly?** Keep *Ask me before anyone joins* on, prefer
viewer invitations, turn on single-use invitations, and revoke them when you are done.

## Join a session (guest)

1. In any project window, open the **OpenCollab** tool window and click **Join with an invitation**.
2. Paste the invitation and choose where the shared project goes:
   * **This project folder** — only offered if it is empty (IDE files like `.idea` are fine) or a
     folder used for an earlier OpenCollab session;
   * **A new folder** (default when the current folder is not empty) — suggested as
     `~/OpenCollab/<project>`. It is created, opened in a new window, and the join completes there
     automatically.
3. The shared project files are downloaded, and the IDE indexes them normally. You can navigate,
   search, and open files in your own IDE.

Re-using a folder from an earlier session only downloads what changed, and files you created
yourself are never deleted. The plugin never downloads into a non-empty folder that is not an
OpenCollab mirror, so it can never overwrite your own data.

### Inviting a remote participant (different network)

* **Automatic port forwarding (optional, off by default):** in *Settings | Tools | OpenCollab |
  Port Forwarding* enable *Automatically configure my router (UPnP / NAT-PMP)*. The plugin
  explains what it does and asks you to confirm the first time.
  * **What it does:** when you start hosting, OpenCollab asks your router to forward **one TCP
    port**, the listen port, from the internet to this computer. It first tries **UPnP IGD**
    (UPnP *Internet Gateway Device*, the most common), then **NAT-PMP** (Apple and some other
    routers). PCP is not supported. The mapping is renewed while you host and **removed when the
    session ends**, or right away when you turn the setting off.
  * **What it means:** that port can be reached from the whole internet while you host. Only
    people with an invitation can join (TLS with the certificate pinned by the invitation, plus
    the invitation token and, by default, your approval), and nothing else on your computer is
    exposed.
  * **Checking it:** the OpenCollab tool window shows a *Router* line while you host, for example
    *Router (UPnP): forwards internet port 47800 to this computer (port 47800)*. Only then do new
    invitations contain `wss://<public address>:<port>`. The router accepting the mapping does not
    prove the port is reachable: a firewall on this computer can still block it (Windows: allow
    the IDE on *Private* networks).
  * **When it does not work:** the *Router* line and a notice say why (no router answered, UPnP
    turned off on the router, the port is used by another device, or carrier-grade NAT). Hosting
    still starts: people on your network can join, and you can forward the port by hand (below)
    or use the relay. If both automatic and manual forwarding are on, the manual settings are
    used when the router cannot be configured.
  * Many routers have UPnP / NAT-PMP turned off, or support it badly. It never works behind
    carrier-grade NAT (CGNAT), where your router has no public address of its own: use the relay.
  * *Public address* (for example a dynamic DNS name) and *External port* apply to automatic
    forwarding too. Empty, the router's own internet address and the listen port are used: the
    public IP service is not contacted.
* **Port forwarding (router, by hand):**
  1. Pick a fixed *Port* in *Direct Connections* (e.g. `47800`; port forwarding cannot use `0`) and
     keep the listen address `0.0.0.0`.
  2. On your router, forward **TCP** of that port (or another external port) to this computer's
     LAN IP, and allow the IDE through the firewall (Windows: *Private* networks).
  3. In *Settings | Tools | OpenCollab | Port Forwarding* enable *The listen port is forwarded on
     my router*. Leave *Public address* empty to detect it automatically when the session starts
     (the plugin asks the *Public IP service*, `https://api.ipify.org` by default — only then), or
     enter a dynamic DNS name. Set *External port* if the router uses a different port.
  4. Start hosting and send a **new** invitation: it now also contains `wss://<public address>:<port>`.
     Guests try their own network first, then the public address, so the same invitation works
     for LAN and internet guests. The connection is TLS with the certificate pinned by the
     invitation, so a public endpoint is as safe as a LAN one.

  Port forwarding does not work behind carrier-grade NAT (CGNAT; your router's WAN address is
  `100.64.x.x`–`100.127.x.x` or another private address). Use the relay or a VPN then.
* **VPN:** connect both computers with a VPN (Tailscale, ZeroTier, WireGuard…) and set *Advertised
  hosts* to the host's VPN address.
* **Relay (recommended for the internet):** deploy the relay ([RELAY_SERVER.md](RELAY_SERVER.md)),
  then on the host enable *Offer the session through a self-hosted relay*, enter the relay URL,
  its certificate fingerprint if self-signed, and the relay host secret. Invitations then contain
  both direct endpoints and the relay room; guests try direct first and fall back to the relay.
  Guests need no relay secret.

## Working together

* **Editing:** open any shared file and type. Concurrent edits are merged by the host; everybody
  converges to the same text. Unsaved changes are shared live; saving on the host saves the
  document for all participants.
* **Undo and redo:** in a shared file, *Undo* (Ctrl+Z / ⌘Z) and *Redo* revert only **your own**
  edits, step by step, and leave what the others wrote where it is, even when they typed after
  you or around your text. The undo is shared like any edit. Edits you made before the session
  started cannot be undone in that file while the session runs (a hint says so); outside
  shared files, and after the session, *Undo* works as usual.
* **Cursors and selections:** other participants' carets appear in their color, their
  selections as a translucent highlight. The name tag above a caret shows for three seconds after
  that person moves or types, then fades so it does not cover your code. A caret is only sent
  once the text it follows has been sent, so it never jumps ahead (e.g. to the next line). Every
  keystroke is sent the moment it is typed (without waiting for the host to confirm the previous
  one), so the others see your text appear letter by letter.
* **Who is where:** the *Project* tree shows the others' names, in their caret color, next to
  the file each one has open in front of them (`Main.kt  ● Ana, ● Luis`), and a dot per person
  next to the folders that hold those files, so a collapsed folder still tells; hover the dots
  for the names. Your own name is not shown.
* **Follow:** hover a participant and click the eye icon (or double-click them, or right-click >
  *Follow*). Your editor then keeps showing their file and caret; "Following …" appears above the
  list. Clicking or typing in an editor, *Stop following*, or that person leaving ends it.
* **Participant list:** each guest's connection to the host shows as signal bars (hover for the
  ping in ms). The host's ⋯ icon on a guest has *Make Editor*, *Make Viewer* and *Remove from
  Session*.
* **Shared console:** while hosting, everything the host runs from the IDE (run configurations,
  tests, Gradle tasks) and every build (compiler and Gradle output, errors with their location)
  is shown live to guests in their own IntelliJ windows: runs as tabs in the **Run** tool
  window, builds in the **Build** tool window with errors as entries. Paths in the project become
  links that open the
  file in the guest's copy, and the host's own folder is never shown (it appears as
  `$PROJECT_DIR$` before being mapped). The host can turn this off in *Settings | Tools |
  OpenCollab | Session*.
* **Tests:** the host's test runs (JUnit, TestNG, Gradle, …) appear on guests as IntelliJ's test
  tree, with passed, failed and ignored tests, failure messages and stack traces;
  double-clicking a test opens it in the guest's copy.
* **Run on host:** an editor clicks **Run on host ▾** in the OpenCollab panel and picks one of the
  host's run configurations or *Build project*. Besides the saved configurations, the list has
  the temporary ones the host's IDE makes when they run a file or a test from the editor, marked
  *(temporary)*; the IDE keeps only the last few. The host gets a notification — *Allow*, *Allow
  for this session*, or *Deny* — and nothing runs without that answer; unanswered requests expire
  after two minutes. Everything runs on the host's machine, so the project stays in one place
  and in sync. Viewers can watch but not ask.
* **Command on host:** in the same menu, *Command on host…* asks the host to run a terminal
  command (for example `./gradlew test` or `git status`) in its project folder. The host sees
  the exact command and must allow each one (there is no "allow for this session" for
  commands); it then runs in a Run tab on the host, which the host can stop, and its output is
  shared like any run. The host can turn this off in *Settings | Tools | OpenCollab | Session*.
* **Shared ports:** when the host runs a program that listens on a port of its computer — a web
  server on `localhost:8080`, an API, a database console — editors can use it as if it ran on
  their own computer. In the **Ports** tab at the bottom of the tool window the host clicks
  *Share a port…*, enters the port and an optional name (`web`), and can *Stop sharing* it at
  any time. Each editor gets a message with a link to open it, and the **Ports** tab lists where
  it is on their computer: the same `localhost:8080` when that port is free there, otherwise
  another one, which the tab shows (`localhost:52144 (host: 8080)`). Double-click opens it in
  the browser; *Copy address* copies `http://localhost:…/`. Everything goes through the
  session's encrypted connection (also through the relay); nothing else of the host's computer
  is reachable, only the ports it shares, and only on the guest's own computer (`localhost`),
  never from other computers on the guest's network. Viewers do not get the ports. If nothing
  answers (the host's program is not running), the editor is told so. A guest can turn this off
  in *Settings | Tools | OpenCollab | Session* (*Open the ports the host shares on this
  computer*). Shared ports need OpenCollab 3.13.0 or newer on both sides.
* **Debugger:** when the host's debugger stops, guests get a message on the OpenCollab tool window and the line is
  highlighted in their editor. The **Host** tab at the bottom of the tool window shows the
  frames (double-click to open) and the variables of the selected frame. Breakpoints are shared:
  editors can add and remove line breakpoints in shared files and they appear on the host (and
  the host's appear on everyone). Guests never step or resume: the host keeps control.
* **Git:** the **Host** tab also shows the host's branch and changed files (double-click to open).
  Commits, branches and pushes stay with the host. Guests get the project's files but never its
  `.git` folder, so their copy is not a repository.
* **Co-authors:** guests' edits land in the host's files, so the host commits them. A guest who
  enters an *Email for commit credit* in the settings is credited: when the host commits files
  that guest edited, the commit dialog has the option *Add OpenCollab co-authors: Ana, Luis*,
  which adds a line like `Co-authored-by: Ana <ana@example.com>` to the message for each of them.
  The host sees the lines, can edit or remove them, and can untick the option (the IDE remembers
  that). Once a file is committed, only later edits to it credit anyone. The credits are kept
  after the session ends, until the files are committed or the project is closed. For commits
  made in a terminal, *Tools | OpenCollab | Copy Co-Author Lines* copies the lines to paste.
  GitHub links the commit to a guest's account when the email is one of theirs; to keep an
  address private, use the GitHub *noreply* email (`12345+name@users.noreply.github.com`, in
  *Settings | Emails* on GitHub). Both need OpenCollab 3.13.0 or newer; older guests are simply
  not credited.
* **Code style:** guests format with the host's code style (also when the host uses an IDE-level
  scheme), so *Reformat Code* gives the same result for everyone. `.editorconfig` and
  `.idea/codeStyles` are shared as project files too.
* The host can stop sharing the debugger, breakpoints, Git status and code style in *Settings |
  Tools | OpenCollab | Session*. Tests, debugger, breakpoints, Git, code style and commands need
  OpenCollab 3.1.0 or newer on both sides; with an older participant the rest of the session
  works as before.
* **Status bar:** while in a session the IDE status bar shows the status (green connected, amber
  connecting, red disconnected), the number of people, the session time and unread chat
  messages; click it to open the tool window.
* **Chat:** the **Chat** tab at the bottom of the tool window talks to everyone in the session,
  viewers included; press Enter to send. The host stamps who sent each message, keeps the last
  200 and shows them to anyone who joins later. While someone writes, the others see
  “Name is typing…” above the input. Unread messages are counted on the tab and in the
  status bar; chat never goes to the IDE's Notifications. The **Activity** tab next to it has the
  session log. Participants' round-trip time to the host (ms) is shown next to their role, and
  the session time under the status.
* **Files:** creating, renaming, moving and deleting shared files in the Project view is
  propagated. Guests' changes are validated by the host first.
* **Roles** (host only, ⋯ icon or right-click on a participant): *Make Editor*, *Make Viewer*, *Remove from
  Session*. Viewers' editors are read-only, and the host rejects any edit or file change from a
  viewer even if a modified client sends one.
* **Permissions** (host only, same menu): besides editing, each guest can be allowed or denied to
  *run configurations and builds*, *terminal commands*, *breakpoints* and the *chat* (a muted guest
  still reads it). Editors start with all of them, viewers only with the chat, and viewers can
  never get more than the chat. Changing a role resets permissions to that role's defaults.
  If a guest leaves and joins again during the session (even with a new invitation or another
  name from the same IDE), they keep the role and permissions you gave them; an invitation never
  gives them more than it grants. The
  host checks them on every request, and a request still waiting is refused when its permission
  is taken away.
* **Leaving:** guests click **Leave**; the host clicks **End Session**, which disconnects
  everybody. Closing the project also ends its session.
* **Network interruptions:** guests reconnect automatically (with backoff) and recover their
  documents from the host's operation history; edits typed while offline are kept and merged.
  If the host ends the session, removes the guest, or stays unreachable for about two minutes,
  the guest leaves on its own; the status line says why.

## Sharing rules

By default the host shares every file of the project **except**:

* VCS internals: `.git`, `.hg`, `.svn` (never shareable), and OpenCollab's `.opencollab` folder.
* Local IDE state: `.idea/workspace.xml`, `.idea/shelf`, data sources, HTTP client files, …
* Build outputs and caches: `build`, `out`, `target`, `.gradle`, `node_modules`, `.venv`, …
* Secrets: `.env`, `.env.*`, `local.properties`, `*.pem`, `*.key`, `*.p12`, `*.jks`, `id_rsa*`,
  `.npmrc`, `.netrc`, `.aws`, `.ssh`, `credentials*`, `secrets*`, `*.tfstate`, `*.tfvars`,
  `google-services.json`, …

Guests can read but never modify files that would make the host run code without review:
`.idea` (run configurations), `*.iml`, `.run`, `*.run.xml`, `gradlew`, `gradle/wrapper`, `mvnw`,
`.github/workflows`, `.gitlab-ci.yml`, `.gitattributes`, `.envrc`, …

Change the rules in *Settings | Tools | OpenCollab* (one glob per line):

* `*` matches inside one path segment, a double star matches any number of segments, a pattern
  without `/` matches a name at any depth (`*.log`), and `dir/sub` matches that folder and all
  of its content.
* **Explicit includes** override default excludes (for example `.env.example`), except the VCS
  folders.

Rules are applied when the session starts.

## Limitations

* Code intelligence on guests depends on their local SDK/JDK configuration: the project files
  (including shared `.idea` files) arrive, but SDKs, Gradle/Maven sync and build output are
  local to each IDE.
* Binary files are synchronised as files only (no live editing); files above the size limit are
  not shared.
* Guests see the host's debugger but cannot step, resume or evaluate expressions; only line
  breakpoints are shared (not conditions or other breakpoint kinds); variables are shown one
  level deep.
* The host's own Terminal tool window is not shared; guests ask for single commands instead.
  Servers and ports on the host are not forwarded.
* Guests see the host's branch and changed files but not diffs or history, and cannot commit.
* A guest's own local-only files (created outside shared paths) stay local.
* The relay forwards end-to-end encrypted traffic but learns metadata (IP addresses, room ids,
  traffic volume and timing).
