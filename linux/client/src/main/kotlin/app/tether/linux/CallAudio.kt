package app.tether.linux

import app.tether.audio.OpusCodec
import app.tether.audio.PcmuCodec
import app.tether.audio.Resample
import app.tether.audio.VoiceCodec
import app.tether.core.AudioFrame
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine

/**
 * Audio bridge for a remote carrier call. Uses Java Sound's ALSA/PulseAudio-compatible mixer and the shared Tether
 * codecs. Audio is opened only after the Master sends audio.start and is released on audio.stop or link loss.
 */
class CallAudio(private val send: (AudioFrame) -> Boolean, private val notify: (String) -> Unit) : Closeable {
    private val running = AtomicBoolean(false)
    @Volatile private var uplink = false
    @Volatile private var decoder: VoiceCodec? = null
    @Volatile private var encoder: VoiceCodec? = null
    @Volatile private var input: TargetDataLine? = null
    @Volatile private var output: SourceDataLine? = null
    private var txSeq = 0

    @Synchronized
    fun start(settings: org.json.JSONObject) {
        stop()
        val codecName = settings.optString("codec", "opus")
        val rate = settings.optInt("rate", if (codecName == "pcmu") 8000 else 16000)
        decoder = if (codecName == "pcmu") PcmuCodec() else OpusCodec(rate)
        encoder = if (codecName == "pcmu") PcmuCodec() else OpusCodec(rate)
        uplink = settings.optBoolean("up", true)
        val format = AudioFormat(rate.toFloat(), 16, 1, true, false)
        try {
            val inInfo = DataLine.Info(TargetDataLine::class.java, format)
            val outInfo = DataLine.Info(SourceDataLine::class.java, format)
            input = (AudioSystem.getLine(inInfo) as TargetDataLine).apply { open(format); start() }
            output = (AudioSystem.getLine(outInfo) as SourceDataLine).apply { open(format); start() }
            running.set(true)
            Thread(::captureLoop, "tether-linux-mic").apply { isDaemon = true; start() }
            notify("Call audio ready")
        } catch (e: Exception) {
            running.set(false)
            closeLines()
            notify("Call connected, but Linux audio could not start: ${e.message}")
        }
    }

    fun setUplink(on: Boolean) { uplink = on }

    fun receive(frame: AudioFrame) {
        if (!running.get()) return
        val pcm = decoder?.decode(frame.payload) ?: return
        val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.forEach(bytes::putShort)
        output?.write(bytes.array(), 0, bytes.position())
    }

    private fun captureLoop() {
        val rate = encoder?.rate ?: 16000
        val frameSamples = rate / 50
        val pcmBytes = ByteArray(frameSamples * 2)
        while (running.get()) {
            val line = input ?: break
            var n = 0
            while (n < pcmBytes.size && running.get()) {
                val read = line.read(pcmBytes, n, pcmBytes.size - n)
                if (read < 0) break
                n += read
            }
            if (n != pcmBytes.size || !uplink) continue
            val pcm = ShortArray(frameSamples)
            val b = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in pcm.indices) pcm[i] = b.short
            encoder?.encode(pcm)?.forEach { bytes ->
                send(AudioFrame(encoder?.id ?: AudioFrame.OPUS, txSeq++ and 0xffff, bytes))
            }
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        closeLines()
        decoder?.release(); encoder?.release()
        decoder = null; encoder = null
        txSeq = 0
    }

    private fun closeLines() {
        runCatching { input?.stop(); input?.close() }; input = null
        runCatching { output?.drain(); output?.stop(); output?.close() }; output = null
    }

    override fun close() = stop()
}
