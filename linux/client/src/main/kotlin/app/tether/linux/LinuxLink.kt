package app.tether.linux

import app.tether.core.AudioFrame
import app.tether.core.Message
import app.tether.core.PairingCode
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

interface LinuxLinkEvents {
    fun onStatus(text: String)
    fun onConnected()
    fun onDisconnected(reason: String)
    fun onMessage(message: Message)
    fun onAudio(frame: AudioFrame)
}

/** Reconnects to the paired SIM phone and owns the BlueZ transport and protocol session. */
class LinuxLink(
    private val identity: IdentityStore,
    private val events: LinuxLinkEvents
) : ClientLink {
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "tether-reconnect").apply { isDaemon = true } }
    private val starting = AtomicBoolean(false)
    private val keepaliveStarted = AtomicBoolean(false)
    @Volatile private var stopped = false
    @Volatile private var pipe: BluezGattClient? = null
    @Volatile private var session: TetherSession? = null
    @Volatile private var pendingPair: PairingCode? = null

    override val connected get() = session?.isUp == true

    override fun pair(code: String) {
        val parsed = PairingCode.parse(code) ?: run {
            events.onStatus("Pairing code is not valid. Paste the complete tether1: code or tether://pair link.")
            return
        }
        pendingPair = parsed
        identity.pair(parsed)
        events.onStatus("Pairing with ${parsed.deviceName}; keep the pairing screen open on the Android phone.")
        connect()
    }

    override fun connect() {
        stopped = false
        if (identity.peerKey == null && identity.pairCode == null && pendingPair == null) {
            events.onStatus("Pair with the Android phone first.")
            return
        }
        scheduleConnect(0)
    }

    private fun scheduleConnect(delay: Long) {
        if (stopped || !starting.compareAndSet(false, true)) return
        timer.schedule({
            try { connectOnce() } finally { starting.set(false) }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun connectOnce() {
        if (stopped || connected || pipe != null) return
        events.onStatus("Looking for the Android phone over Bluetooth…")
        val transport = BluezGattClient(
            log = events::onStatus,
            bytesReceived = { session?.received(it) },
            onDisconnected = { reason ->
                session = null
                pipe = null
                events.onDisconnected(reason)
                scheduleConnect(3500)
            },
            onReady = { activePipe ->
                pipe = activePipe
                val code = pendingPair ?: identity.pairCode
                val peer = code?.peripheralKey ?: identity.peerKey
                if (peer == null) {
                    events.onStatus("Pairing information is missing.")
                    activePipe.close()
                    pipe = null
                    return@BluezGattClient
                }
                val linkSession = TetherSession(
                    identity.keyPair,
                    peer,
                    code?.token,
                    activePipe,
                    object : TetherSessionListener {
                        override fun onUp() {
                            if (code != null) {
                                identity.paired(code.peripheralKey, code.deviceName)
                                pendingPair = null
                            }
                            events.onConnected()
                        }
                        override fun onMessage(message: Message) = events.onMessage(message)
                        override fun onAudio(frame: AudioFrame) = events.onAudio(frame)
                        override fun onRejected(reason: Int) {
                            val text = when (reason) {
                                1 -> "The phone does not support this protocol version."
                                2 -> "The phone does not recognize this Linux client; unpair and pair again."
                                3 -> "Pairing code expired or was already used. Show a new code and retry."
                                4 -> "The phone is busy with another connection."
                                else -> "The phone rejected the connection ($reason)."
                            }
                            events.onDisconnected(text)
                        }
                        override fun onDown(reason: String) {
                            session = null
                            pipe = null
                            events.onDisconnected(reason)
                            scheduleConnect(3500)
                        }
                    }
                )
                session = linkSession
                linkSession.start()
            }
        )
        pipe = transport
        transport.connect()
    }

    override fun send(type: String, body: JSONObject, expectReply: Boolean): Int =
        session?.send(type, body, expectReply = expectReply) ?: 0

    override fun sendAudio(frame: AudioFrame): Boolean = session?.sendAudio(frame) ?: false

    fun startAudioPing() {
        if (keepaliveStarted.compareAndSet(false, true)) {
            timer.scheduleAtFixedRate({ session?.takeIf { it.isUp }?.ping() }, 25, 25, TimeUnit.SECONDS)
        }
    }

    override fun close() {
        stopped = true
        session?.close("Client closed")
        session = null
        pipe?.close()
        pipe = null
        timer.shutdownNow()
    }
}
