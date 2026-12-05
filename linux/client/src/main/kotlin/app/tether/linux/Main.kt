package app.tether.linux

import app.tether.core.AudioFrame
import app.tether.core.Message
import org.json.JSONObject
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridLayout
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.text.DateFormat
import java.util.Date
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.table.AbstractTableModel

fun main() {
    SwingUtilities.invokeLater {
        val identity = IdentityStore()
        val model = ClientModel(LinuxLink(identity, object : LinuxLinkEvents {
            override fun onStatus(text: String) { AppWindow.instance?.setStatus(text) }
            override fun onConnected() { AppWindow.instance?.clientConnected() }
            override fun onDisconnected(reason: String) { AppWindow.instance?.setStatus(reason) }
            override fun onMessage(message: Message) { AppWindow.instance?.receive(message) }
            override fun onAudio(frame: AudioFrame) { AppWindow.instance?.receiveAudio(frame) }
        }))
        val link = model.link
        AppWindow(model, identity, link).show()
    }
}


class AppWindow(
    private val model: ClientModel,
    private val identity: IdentityStore,
    private val link: ClientLink
) {
    private val frame = JFrame("Tether Linux")
    private val status = JLabel("Not connected")
    private val pairInput = JTextField(35)
    private val callsTableModel = CallsTableModel()
    private val messagesTableModel = MessagesTableModel()
    private val callsTable = JTable(callsTableModel)
    private val messagesTable = JTable(messagesTableModel)
    private val numberInput = JTextField(18)
    private val callSim = JComboBox<SimChoice>()
    private val smsSim = JComboBox<SimChoice>()
    private val smsTo = JTextField(18)
    private val smsBody = JTextArea(4, 28)
    private val callAudio = CallAudio(link::sendAudio) { text -> setStatus(text) }

    init {
        instance = this
        model.listeners += { SwingUtilities.invokeLater { refresh() } }
        model.onIncomingCall = { call ->
            notifyDesktop("Incoming call", "${call.name ?: call.number}")
            SwingUtilities.invokeLater { frame.isVisible = true; frame.toFront(); setStatus("Incoming call from ${call.name ?: call.number}") }
        }
        model.onIncomingSms = { sms -> notifyDesktop("New message", "${sms.address}: ${sms.body.take(120)}") }
        model.onAudioStart = { callAudio.start(it) }
        model.onAudioStop = { callAudio.stop() }
        model.onAudioUplink = { callAudio.setUplink(it) }
        model.status.let(::setStatus)

        frame.defaultCloseOperation = JFrame.DO_NOTHING_ON_CLOSE
        frame.minimumSize = Dimension(850, 600)
        frame.preferredSize = Dimension(1040, 720)
        frame.layout = BorderLayout(8, 8)
        frame.add(connectionPanel(), BorderLayout.NORTH)
        frame.add(tabs(), BorderLayout.CENTER)
        frame.add(status, BorderLayout.SOUTH)
        frame.rootPane.border = BorderFactory.createEmptyBorder(10, 10, 10, 10)
        frame.addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) {
                callAudio.close()
                link.close()
                frame.dispose()
            }
        })
        Timer(700) { refresh() }.start()
        model.onIncomingCall?.let { /* keep notification handlers alive */ }
        if (identity.peerKey != null || identity.pairCode != null) link.connect()
    }

    fun show() { frame.pack(); frame.setLocationRelativeTo(null); frame.isVisible = true }

    fun setStatus(text: String) { SwingUtilities.invokeLater { status.text = "  $text" } }
    fun clientConnected() {
        (link as? LinuxLink)?.startAudioPing()
        model.connected()
        setStatus(model.status)
    }

    fun receive(message: Message) {
        model.receive(message)
        if (message.t == "sms.result" && message.b.optBoolean("ok", false)) setStatus("SMS sent")
        else if (message.t == "sms.result" && message.b.has("err")) setStatus("SMS was not sent: ${message.b.optString("err")}")
    }

    fun receiveAudio(frame: AudioFrame) = callAudio.receive(frame)

    private fun connectionPanel(): JPanel {
        val p = JPanel(BorderLayout(8, 4))
        val row = JPanel(FlowLayout(FlowLayout.LEADING))
        row.add(JLabel("Pairing code:"))
        row.add(pairInput)
        val pair = JButton("Pair")
        pair.addActionListener {
            link.pair(pairInput.text.trim())
            pairInput.text = ""
        }
        val connect = JButton("Connect")
        connect.addActionListener { link.connect() }
        row.add(pair); row.add(connect)
        p.add(row, BorderLayout.CENTER)
        return p
    }

    private fun tabs(): JTabbedPane {
        val tabs = JTabbedPane()
        tabs.addTab("Calls", callsPanel())
        tabs.addTab("Recent calls", recentCallsPanel())
        tabs.addTab("Messages", messagesPanel())
        tabs.addTab("Contacts", contactsPanel())
        return tabs
    }

    private fun callsPanel(): JPanel {
        val p = JPanel(BorderLayout(8, 8))
        callsTable.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        p.add(JScrollPane(callsTable), BorderLayout.CENTER)
        val actions = JPanel(FlowLayout(FlowLayout.LEADING))
        actions.add(JLabel("Number:"))
        actions.add(numberInput)
        actions.add(JLabel("SIM:")); actions.add(callSim)
        val dial = JButton("Call")
        dial.addActionListener { model.dial(numberInput.text, selectedSub(callSim)) }
        actions.add(dial)
        actions.add(actionButton("Answer") { selectedCall()?.let(model::answer) })
        actions.add(actionButton("Reject") { selectedCall()?.let(model::reject) })
        actions.add(actionButton("Hang up") { selectedCall()?.let(model::end) })
        actions.add(actionButton("Hold / resume") {
            selectedCall()?.let { model.setHeld(it, !it.held) }
        })
        p.add(actions, BorderLayout.SOUTH)
        return p
    }

    private fun recentCallsPanel(): JPanel {
        val tableModel = RecentCallsTableModel()
        val table = JTable(tableModel)
        table.setAutoCreateRowSorter(true)
        table.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        val p = JPanel(BorderLayout(8, 8))
        p.add(JScrollPane(table), BorderLayout.CENTER)
        p.add(actionButton("Call selected") {
            tableModel.numberAt(table.convertRowIndexToModel(table.selectedRow)).takeIf(String::isNotBlank)?.let(model::dial)
        }, BorderLayout.SOUTH)
        model.listeners += { SwingUtilities.invokeLater { tableModel.refresh(model.callHistory.values.toList()) } }
        return p
    }

    private fun messagesPanel(): JPanel {
        val p = JPanel(BorderLayout(8, 8))
        messagesTable.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        messagesTable.setAutoCreateRowSorter(true)
        p.add(JScrollPane(messagesTable), BorderLayout.CENTER)
        val compose = JPanel(BorderLayout(6, 6))
        val fields = JPanel(FlowLayout(FlowLayout.LEADING))
        fields.add(JLabel("To:"))
        fields.add(smsTo)
        fields.add(JLabel("SIM:")); fields.add(smsSim)
        fields.add(actionButton("Reply to selected") {
            selectedSms()?.let { smsTo.text = it.address }
        })
        compose.add(fields, BorderLayout.NORTH)
        smsBody.lineWrap = true
        smsBody.wrapStyleWord = true
        compose.add(JScrollPane(smsBody), BorderLayout.CENTER)
        val send = JButton("Send SMS")
        send.addActionListener {
            val to = smsTo.text.trim()
            val body = smsBody.text.trim()
            if (to.isBlank() || body.isBlank()) {
                JOptionPane.showMessageDialog(frame, "Enter a recipient and message first.")
            } else {
                model.sendSms(to, body, selectedSub(smsSim))
                smsBody.text = ""
                setStatus("Sending SMS through the Android phone…")
            }
        }
        compose.add(send, BorderLayout.EAST)
        p.add(compose, BorderLayout.SOUTH)
        messagesTable.selectionModel.addListSelectionListener {
            if (!it.valueIsAdjusting) selectedSms()?.let { sms -> model.markRead(sms.thread, sms.id) }
        }
        messagesTable.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (e.clickCount == 2) selectedSms()?.let { sms ->
                    smsTo.text = sms.address
                    val conversation = model.sms.values.filter { it.thread == sms.thread }.sortedBy { it.date }
                    JOptionPane.showMessageDialog(frame,
                        conversation.joinToString("\n\n") { "${DateFormat.getDateTimeInstance().format(Date(it.date))} — ${it.address}\n${it.body}" },
                        "Conversation with ${sms.address}", JOptionPane.INFORMATION_MESSAGE)
                }
            }
        })
        return p
    }

    private fun contactsPanel(): JPanel {
        val tableModel = object : AbstractTableModel() {
            private val columns = arrayOf("Name", "Numbers")
            private var rows = emptyList<ContactRow>()
            fun refreshRows() { rows = model.contacts.values.sortedBy { it.name.lowercase() }; fireTableDataChanged() }
            override fun getRowCount() = rows.size
            override fun getColumnCount() = columns.size
            override fun getColumnName(column: Int) = columns[column]
            override fun getValueAt(rowIndex: Int, columnIndex: Int): Any =
                if (columnIndex == 0) rows[rowIndex].name else rows[rowIndex].numbers.joinToString(", ")
            fun contact(row: Int) = rows.getOrNull(row)
        }
        val table = JTable(tableModel)
        val p = JPanel(BorderLayout(8, 8))
        p.add(JScrollPane(table), BorderLayout.CENTER)
        p.add(actionButton("Call selected") {
            tableModel.contact(table.selectedRow)?.numbers?.firstOrNull()?.let { model.dial(it, selectedSub(callSim)) }
        }, BorderLayout.SOUTH)
        model.listeners += { SwingUtilities.invokeLater { tableModel.refreshRows() } }
        return p
    }

    private fun actionButton(label: String, action: () -> Unit) = JButton(label).apply {
        addActionListener { runCatching(action).onFailure { setStatus(it.message ?: "Action failed") } }
    }

    private fun selectedCall(): CallRow? = callsTable.selectedRow.takeIf { it >= 0 }?.let { row ->
        val id = callsTableModel.idAt(callsTable.convertRowIndexToModel(row))
        model.calls[id]
    }

    private fun selectedSms(): SmsRow? = messagesTable.selectedRow.takeIf { it >= 0 }?.let { row ->
        val id = messagesTableModel.idAt(messagesTable.convertRowIndexToModel(row))
        model.sms[id]
    }

    private fun selectedSub(combo: JComboBox<SimChoice>): Int? = (combo.selectedItem as? SimChoice)?.sub

    private fun refreshSimChoices() {
        val options = model.sims.toList().ifEmpty { listOf(SimChoice(null, "Default SIM")) }
        listOf(callSim, smsSim).forEach { combo ->
            val current = combo.selectedItem as? SimChoice
            if (combo.itemCount != options.size || (0 until combo.itemCount).map { combo.getItemAt(it) } != options) {
                combo.removeAllItems()
                options.forEach(combo::addItem)
                combo.selectedItem = options.firstOrNull { it.sub == current?.sub } ?: options.first()
            }
        }
    }

    private fun refresh() {
        refreshSimChoices()
        callsTableModel.refresh(model.calls.values.toList())
        messagesTableModel.refresh(model.sms.values.toList())
        if (model.status.isNotBlank()) status.text = "  ${model.status}"
    }

    private fun notifyDesktop(title: String, body: String) {
        runCatching {
            ProcessBuilder("notify-send", "--app-name=Tether", title, body).start()
        }
    }

    companion object { @Volatile var instance: AppWindow? = null }
}

private class CallsTableModel : AbstractTableModel() {
    private val columns = arrayOf("Name / Number", "State", "Direction", "SIM", "Since")
    private var rows = emptyList<CallRow>()
    fun refresh(all: List<CallRow>) {
        val next = all.sortedByDescending { it.since ?: 0 }
        if (rows != next) { rows = next; fireTableDataChanged() }
    }
    fun idAt(index: Int) = rows.getOrNull(index)?.id.orEmpty()
    override fun getRowCount() = rows.size
    override fun getColumnCount() = columns.size
    override fun getColumnName(column: Int) = columns[column]
    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val c = rows[rowIndex]
        return when (columnIndex) {
            0 -> c.name?.takeIf(String::isNotBlank)?.let { "$it  ·  ${c.number}" } ?: c.number
            1 -> if (c.held) "On hold" else c.state.replaceFirstChar(Char::uppercase)
            2 -> if (c.direction == "in") "Incoming" else "Outgoing"
            3 -> ""
            else -> c.since?.let { DateFormat.getDateTimeInstance().format(Date(it)) }.orEmpty()
        }
    }
}

private class RecentCallsTableModel : AbstractTableModel() {
    private val columns = arrayOf("Date", "Name / Number", "Type", "Duration")
    private var rows = emptyList<RecentCallRow>()
    fun refresh(all: List<RecentCallRow>) {
        val next = all.sortedByDescending { it.date }
        if (rows != next) { rows = next; fireTableDataChanged() }
    }
    fun numberAt(index: Int) = rows.getOrNull(index)?.number.orEmpty()
    override fun getRowCount() = rows.size
    override fun getColumnCount() = columns.size
    override fun getColumnName(column: Int) = columns[column]
    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val c = rows[rowIndex]
        return when (columnIndex) {
            0 -> DateFormat.getDateTimeInstance().format(Date(c.date))
            1 -> c.name?.takeIf(String::isNotBlank)?.let { "$it  ·  ${c.number}" } ?: c.number
            2 -> when (c.type) { 1 -> "Incoming"; 2 -> "Outgoing"; 3 -> "Missed"; 5 -> "Rejected"; else -> "Call" }
            else -> "${c.duration}s"
        }
    }
}

private class MessagesTableModel : AbstractTableModel() {
    private val columns = arrayOf("Date", "Contact / Number", "Message", "Status")
    private var rows = emptyList<SmsRow>()
    fun refresh(all: List<SmsRow>) {
        val next = all.sortedByDescending { it.date }
        if (rows != next) { rows = next; fireTableDataChanged() }
    }
    fun idAt(index: Int) = rows.getOrNull(index)?.id ?: -1
    override fun getRowCount() = rows.size
    override fun getColumnCount() = columns.size
    override fun getColumnName(column: Int) = columns[column]
    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val m = rows[rowIndex]
        return when (columnIndex) {
            0 -> DateFormat.getDateTimeInstance().format(Date(m.date))
            1 -> m.address
            2 -> m.body
            else -> if (m.read) "Read" else "Unread"
        }
    }
}
