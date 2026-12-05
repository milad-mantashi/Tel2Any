package app.tether.linux

import app.tether.core.AudioFrame
import app.tether.core.CentralHandshake
import app.tether.core.HandshakeException
import app.tether.core.Kind
import app.tether.core.Message
import app.tether.core.P256
import app.tether.core.Proto
import app.tether.core.Record
import app.tether.core.RecordReader
import app.tether.core.SecureSession
import app.tether.core.SessionException
import app.tether.core.T
import org.json.JSONObject
import java.security.KeyPair

interface BytePipe {
    val label: String
    val backlog: Int
    fun write(bytes: ByteArray)
    fun close()
}

interface TetherSessionListener {
    fun onUp()
    fun onMessage(message: Message)
    fun onAudio(frame: AudioFrame)
    fun onRejected(reason: Int)
    fun onDown(reason: String)
}

/** Protocol v1 client session, shared wire format and cryptographic implementation from android/core. */
class TetherSession(
    private val identity: KeyPair,
    private val peerKey: ByteArray,
    private val token: ByteArray?,
    private val pipe: BytePipe,
    private val listener: TetherSessionListener
) {
    private val handshake = CentralHandshake(identity, peerKey, token)
    private val reader = RecordReader()
    private var secure: SecureSession? = null
    private var finished = false
    @Volatile private var ended = false
    @Volatile var isUp = false
        private set
    private var nextMessageId = 1

    fun start() { pipe.write(handshake.hello().encoded()) }

    @Synchronized
    fun received(bytes: ByteArray) {
        if (ended) return
        try {
            reader.append(bytes)
            while (true) {
                val record = reader.next() ?: break
                handle(record)
                if (ended) return
            }
        } catch (e: Exception) {
            fail("Protocol error: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun handle(record: Record) {
        if (secure == null) {
            if (record.kind == Kind.REJECT) {
                ended = true
                listener.onRejected(record.body.firstOrNull()?.toInt()?.and(0xff) ?: 0)
                pipe.close()
                return
            }
            val (session, finish) = handshake.receive(record)
            secure = session
            pipe.write(finish.encoded())
            return
        }
        val active = secure ?: return
        if (!finished) {
            handshake.verifyFinish(active, record)
            finished = true
            isUp = true
            listener.onUp()
            return
        }
        val (channel, payload) = active.open(record)
        when (channel) {
            Proto.CH_CONTROL -> {
                val message = Message.parse(payload)
                if (message.t == T.PING) {
                    send(T.PONG, JSONObject().put("ts", message.b.optLong("ts")), re = message.id)
                }
                listener.onMessage(message)
            }
            Proto.CH_AUDIO -> AudioFrame.parse(payload)?.let(listener::onAudio)
        }
    }

    @Synchronized
    fun send(type: String, body: JSONObject = JSONObject(), re: Int? = null, expectReply: Boolean = false): Int {
        if (!isUp || ended) return 0
        val id = if (expectReply) ++nextMessageId else null
        val payload = Message(type, body, id = id, re = re).toJson()
        if (payload.size <= 65_000) secure?.seal(Proto.CH_CONTROL, payload)?.let { pipe.write(it.encoded()) }
        return id ?: 0
    }

    @Synchronized
    fun sendAudio(frame: AudioFrame): Boolean {
        if (!isUp || ended || pipe.backlog > 4096) return false
        val encoded = frame.encoded()
        secure?.seal(Proto.CH_AUDIO, encoded)?.let { pipe.write(it.encoded()); return true }
        return false
    }

    fun ping() = send(T.PING, JSONObject().put("ts", System.currentTimeMillis()))

    @Synchronized
    fun close(reason: String = "Disconnected") = fail(reason)

    private fun fail(reason: String) {
        if (ended) return
        ended = true
        isUp = false
        runCatching { pipe.close() }
        listener.onDown(reason)
    }
}
