package dev.opencollab.plugin.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.opencollab.core.protocol.SharedPort
import dev.opencollab.core.session.ForwardedPort
import dev.opencollab.plugin.OpenCollabBundle.message
import dev.opencollab.plugin.session.CollabSessionService
import dev.opencollab.plugin.session.CollabSessionService.Mode
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel

/**
 * Shared ports. The host picks ports of its computer (a web server, an API) that editors can open
 * on theirs; a guest sees where each one is on its own computer and opens it in the browser. EDT only.
 */
internal class PortsPanel(private val project: Project, private val service: CollabSessionService) : JPanel(CardLayout()) {
    private val shared = DefaultListModel<SharedPort>()
    private val sharedList = JBList(shared)
    private val stopButton = JButton(message("ports.stop"), AllIcons.Actions.Cancel)
    private val forwarded = DefaultListModel<ForwardedPort>()
    private val forwardedList = JBList(forwarded)
    private val openButton = JButton(message("ports.open.browser"), AllIcons.General.Web)
    private val copyButton = JButton(message("ports.copy"), AllIcons.Actions.Copy)
    private val guestHint = hint("")

    init {
        add(hint(message("ports.idle")), IDLE)

        sharedList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        sharedList.emptyText.text = message("ports.host.empty")
        sharedList.cellRenderer = object : ColoredListCellRenderer<SharedPort>() {
            override fun customizeCellRenderer(list: JList<out SharedPort>, value: SharedPort, index: Int, selected: Boolean, hasFocus: Boolean) {
                icon = AllIcons.General.Web
                append("localhost:${value.port}")
                if (value.name.isNotEmpty()) append("  " + value.name, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        sharedList.addListSelectionListener { stopButton.isEnabled = sharedList.selectedValue != null }
        stopButton.isEnabled = false
        stopButton.addActionListener { sharedList.selectedValue?.let { service.stopSharingPort(it.port); refresh() } }
        val shareButton = JButton(message("ports.share"), AllIcons.General.Add).apply { addActionListener { askForPort() } }
        add(view(message("ports.host.hint"), sharedList, shareButton, stopButton), HOST)

        forwardedList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        forwardedList.emptyText.text = message("ports.guest.empty")
        forwardedList.cellRenderer = object : ColoredListCellRenderer<ForwardedPort>() {
            override fun customizeCellRenderer(list: JList<out ForwardedPort>, value: ForwardedPort, index: Int, selected: Boolean, hasFocus: Boolean) {
                icon = AllIcons.General.Web
                val address = value.address
                if (address == null) {
                    append(message("ports.guest.failed", value.port.toString()), SimpleTextAttributes.ERROR_ATTRIBUTES)
                } else {
                    append(address)
                    if (value.localPort != value.port) append("  " + message("ports.guest.host.port", value.port.toString()), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                if (value.name.isNotEmpty()) append("  " + value.name, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        forwardedList.addListSelectionListener { updateGuestButtons() }
        forwardedList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) forwardedList.selectedValue?.let(service::openInBrowser)
            }
        })
        openButton.addActionListener { forwardedList.selectedValue?.let(service::openInBrowser) }
        copyButton.addActionListener {
            val address = forwardedList.selectedValue?.address ?: return@addActionListener
            CopyPasteManager.getInstance().setContents(StringSelection("http://$address/"))
            CollabUi.toast(copyButton, message("ports.copied", address))
        }
        add(view(guestHint, forwardedList, openButton, copyButton), GUEST)
        updateGuestButtons()
    }

    fun refresh() {
        val card = when (service.mode) {
            is Mode.Hosting -> HOST
            is Mode.Joined -> GUEST
            else -> IDLE
        }
        (layout as CardLayout).show(this, card)
        replace(shared, if (card == HOST) service.sharedPorts else emptyList())
        replace(forwarded, if (card == GUEST) service.forwardedPorts else emptyList())
        guestHint.text = message(if (service.canOpenPorts) "ports.guest.hint" else "ports.guest.off")
        updateGuestButtons()
    }

    private fun updateGuestButtons() {
        val ready = forwardedList.selectedValue?.localPort != null
        openButton.isEnabled = ready
        copyButton.isEnabled = ready
    }

    private fun askForPort() {
        val dialog = SharePortDialog(project)
        if (!dialog.showAndGet()) return
        val port = dialog.port ?: return
        if (service.sharePort(port, dialog.name)) refresh()
    }

    private fun <T> replace(model: DefaultListModel<T>, items: List<T>) {
        if ((0 until model.size()).map(model::get) == items) return
        model.clear()
        model.addAll(items)
    }

    private fun view(text: String, list: JComponent, vararg buttons: JButton) = view(hint(text), list, *buttons)

    private fun view(hint: JBLabel, list: JComponent, vararg buttons: JButton) = JPanel(BorderLayout()).apply {
        add(JPanel(BorderLayout()).apply {
            add(hint, BorderLayout.CENTER)
            add(JPanel(WrapLayout(FlowLayout.LEFT, 4, 2)).apply { buttons.forEach(::add) }, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(JBScrollPane(list), BorderLayout.CENTER)
    }

    private fun hint(text: String) = JBLabel(text).apply {
        foreground = UIUtil.getContextHelpForeground()
        verticalAlignment = JBLabel.TOP
        border = JBUI.Borders.empty(6, 2)
        setAllowAutoWrapping(true)
        setCopyable(false)
    }

    /** A port of this computer and an optional name for it. */
    private class SharePortDialog(project: Project) : DialogWrapper(project) {
        private val portField = JBTextField(8)
        private val nameField = JBTextField(20)

        val port: Int? get() = portField.text.trim().toIntOrNull()?.takeIf { it in 1..65535 }
        val name: String get() = nameField.text.trim()

        init {
            title = message("ports.dialog.title")
            init()
        }

        override fun createCenterPanel(): JComponent = panel {
            row { text(message("ports.dialog.message")) }
            row(message("ports.dialog.port")) { cell(portField) }
            row(message("ports.dialog.name")) { cell(nameField).align(AlignX.FILL).comment(message("ports.dialog.name.comment")) }
            row { comment(message("ports.dialog.warning")) }
        }

        override fun getPreferredFocusedComponent(): JComponent = portField

        override fun doValidate() =
            if (port == null) com.intellij.openapi.ui.ValidationInfo(message("ports.dialog.invalid"), portField) else null
    }

    private companion object {
        const val IDLE = "idle"
        const val HOST = "host"
        const val GUEST = "guest"
    }
}
