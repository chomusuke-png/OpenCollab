package dev.opencollab.plugin.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import dev.opencollab.core.files.SharingRules

/**
 * Application-level OpenCollab settings (stored in opencollab.xml in the IDE config
 * directory). The relay host secret is kept in the IDE's PasswordSafe, never in this file.
 */
@Service(Service.Level.APP)
@State(name = "OpenCollabSettings", storages = [Storage("opencollab.xml")])
class OpenCollabSettings : PersistentStateComponent<OpenCollabSettings.State> {
    class State {
        var displayName: String = System.getProperty("user.name") ?: "Developer"
        /** As a guest: email for the host's `Co-authored-by` trailers; empty = not credited. */
        var commitEmail: String = ""
        var enableDirect: Boolean = true
        var bindAddress: String = "0.0.0.0"
        var port: Int = 47800
        /** Overrides the advertised direct addresses (comma separated), e.g. a public DNS name. */
        var advertisedHosts: String = ""
        /** The listen port is forwarded on the router: also advertise the public endpoint. */
        var portForwarding: Boolean = false
        /** Public IP or DNS name of the router; empty = detect with [publicIpService] when hosting starts. */
        var publicAddress: String = ""
        /** Port opened on the router; 0 = same as the listen port. */
        var externalPort: Int = 0
        var publicIpService: String = dev.opencollab.transport.PortForwarding.DEFAULT_PUBLIC_IP_SERVICE
        /** While hosting, ask the router (UPnP / NAT-PMP) to forward the listen port. Off until the user turns it on. */
        var automaticPortForwarding: Boolean = false
        var enableRelay: Boolean = false
        var relayUrl: String = ""
        /** SHA-256 fingerprint for self-signed relays; empty = verify with system CAs. */
        var relayFingerprint: String = ""
        var extraExcludes: String = ""
        var includes: String = ""
        var extraGuestReadOnly: String = ""
        var maxFileSizeMb: Int = 10
        /** Guests may only read build scripts and tool configuration ([SharingRules.BUILD_FILES]). */
        var protectBuildFiles: Boolean = true
        /** Hide what looks like a password, token or key in consoles and debugger values guests see. */
        var hideSecrets: Boolean = true
        /** Show guests the values of the debugger's variables (off: only their names and types). */
        var shareDebugValues: Boolean = true
        /** Minimum gap between cursor updates during continuous movement; 0 = send every change at once. */
        var presenceIntervalMs: Int = 0
        /** While hosting, send the output of runs, tests and builds to guests. */
        var shareConsoles: Boolean = true
        /** While hosting, show guests the debugger (position, frames, variables), breakpoints, branch and changes, and code style. */
        var shareIdeState: Boolean = true
        /** While hosting, editors may ask to run terminal commands here (each one needs the host's approval). */
        var allowCommandRequests: Boolean = true
        /** As a guest (an editor), open the ports the host shares on this computer's localhost. */
        var openSharedPorts: Boolean = true
        /** While hosting, offer to add the guests who edited the committed files as co-authors. */
        var creditCoAuthors: Boolean = true
        /** While hosting, ask before anyone with an invitation joins. */
        var approveJoins: Boolean = true
        /** Invitations stop working after this many minutes; 0 = when the session ends. */
        var inviteExpiryMinutes: Int = 24 * 60
        /** Each copied invitation lets only one person join. */
        var singleUseInvites: Boolean = false
        /** Show IP addresses and host names in full; off, they appear partly hidden (safe for streaming). */
        var showAddresses: Boolean = false
        /** Random id of this IDE installation, so hosts recognise us when we join again ([clientId]). */
        var clientId: String = ""
    }

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state
    }

    fun sharingRules(): SharingRules = SharingRules(
        excludes = SharingRules.DEFAULT_EXCLUDES + lines(state.extraExcludes),
        includes = lines(state.includes),
        guestReadOnly = SharingRules.DEFAULT_GUEST_READ_ONLY +
            (if (state.protectBuildFiles) SharingRules.BUILD_FILES else emptyList()) + lines(state.extraGuestReadOnly),
        maxFileBytes = state.maxFileSizeMb.coerceIn(1, SharingRules.MAX_ALLOWED_FILE_MB).toLong() * 1024 * 1024,
    )

    /** This installation's id, created on first use. Not a secret: hosts only use it to keep restrictions. */
    fun clientId(): String {
        if (state.clientId.isBlank()) state.clientId = dev.opencollab.core.session.randomToken(12)
        return state.clientId
    }

    /** [text] as it may be shown on screen: addresses partly hidden unless the user chose to see them. */
    fun shown(text: String): String = if (state.showAddresses) text else dev.opencollab.core.util.AddressMask.mask(text)

    var relaySecret: String
        get() = PasswordSafe.instance.getPassword(secretAttributes()) ?: ""
        set(value) {
            PasswordSafe.instance.set(secretAttributes(), if (value.isEmpty()) null else Credentials("relay-host", value))
        }

    private fun secretAttributes() = CredentialAttributes(generateServiceName("OpenCollab", "relay-host-secret"))

    companion object {
        fun getInstance(): OpenCollabSettings = ApplicationManager.getApplication().getService(OpenCollabSettings::class.java)

        fun lines(text: String): List<String> = text.split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    }
}
