package app.tether.linux

import app.tether.audio.OpusCodec
import app.tether.audio.PcmuCodec
import app.tether.audio.Resample
import app.tether.audio.VoiceCodec
import app.tether.core.AudioFrame
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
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
    private val playout = ArrayBlockingQueue<ShortArray>(10)
    @Volatile private var uplink = false
    @Volatile private var decoder: VoiceCodec? = null
    @Volatile private var encoder: VoiceCodec? = null
    @Volatile private var input: TargetDataLine? = null
    @Volatile private var output: SourceDataLine? = null
    @Volatile private var codecRate = 16000
    @Volatile private var captureRate = 16000
    @Volatile private var playbackRate = 16000
    private var txSeq = 0

    @Synchronized
    fun start(settings: org.json.JSONObject) {
        stop()
        val codecName = settings.optString("codec", "opus")
        codecRate = settings.optInt("rate", if (codecName == "pcmu") 8000 else 16000)
        decoder = if (codecName == "pcmu") PcmuCodec() else OpusCodec(codecRate)
        encoder = if (codecName == "pcmu") PcmuCodec() else OpusCodec(codecRate)
        uplink = settings.optBoolean("up", true)
        try {
            val (mic, micRate) = openInput(codecRate)
            val (speaker, speakerRate) = openOutput(codecRate)
            input = mic; captureRate = micRate
            output = speaker; playbackRate = speakerRate
            playout.clear()
            running.set(true)
            Thread(::captureLoop, "tether-linux-mic").apply { isDaemon = true; start() }
            Thread(::playoutLoop, "tether-linux-speaker").apply { isDaemon = true; start() }
            notify("Call audio ready")
        } catch (e: Exception) {
            running.set(false)
            closeLines()
            notify("Call connected, but Linux audio could not start: ${e.message}")
        }
    }

    fun setUplink(on: Boolean) { uplink = on }

    /** Called by the protocol reader. Decoding and playback are queued away from the Bluetooth signal thread. */
    fun receive(frame: AudioFrame) {
        if (!running.get()) return
        val pcm = decoder?.decode(frame.payload) ?: return
        val playback = if (codecRate == playbackRate) pcm else Resample.linear(pcm, codecRate, playbackRate)
        if (!playout.offer(playback)) {
            playout.poll()
            playout.offer(playback)
        }
    }

    private fun playoutLoop() {
        while (running.get()) {
            val pcm = try { playout.poll(100, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null } ?: continue
            val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            pcm.forEach(bytes::putShort)
            runCatching { output?.write(bytes.array(), 0, bytes.position()) }
                .onFailure { notify("Linux speaker stopped: ${it.message}") }
        }
    }

    private fun captureLoop() {
        val frameSamples = captureRate / 50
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
            val source = ShortArray(frameSamples)
            val b = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in source.indices) source[i] = b.short
            val pcm = if (captureRate == codecRate) source else Resample.linear(source, captureRate, codecRate)
            encoder?.encode(pcm)?.forEach { bytes ->
                send(AudioFrame(encoder?.id ?: AudioFrame.OPUS, txSeq++ and 0xffff, bytes))
            }
        }
    }

    private fun openInput(preferredRate: Int): Pair<TargetDataLine, Int> {
        var failure: Exception? = null
        for (rate in listOf(preferredRate, 48000, 44100).distinct()) {
            try {
                val format = AudioFormat(rate.toFloat(), 16, 1, true, false)
                val line = AudioSystem.getLine(DataLine.Info(TargetDataLine::class.java, format)) as TargetDataLine
                line.open(format); line.start()
                return line to rate
            } catch (e: Exception) { failure = e }
        }
        throw failure ?: IllegalStateException("No microphone is available")
    }

    private fun openOutput(preferredRate: Int): Pair<SourceDataLine, Int> {
        var failure: Exception? = null
        for (rate in listOf(preferredRate, 48000, 44100).distinct()) {
            try {
                val format = AudioFormat(rate.toFloat(), 16, 1, true, false)
                val line = AudioSystem.getLine(DataLine.Info(SourceDataLine::class.java, format)) as SourceDataLine
                line.open(format); line.start()
                return line to rate
            } catch (e: Exception) { failure = e }
        }
        throw failure ?: IllegalStateException("No speaker is available")
    }

    @Synchronized
    fun stop() {
        running.set(false)
        playout.clear()
        closeLines()
        decoder?.release(); encoder?.release()
        decoder = null; encoder = null
        txSeq = 0
    }

    private fun closeLines() {
        runCatching { input?.stop(); input?.close() }; input = null
        runCatching { output?.flush(); output?.stop(); output?.close() }; output = null
    }

    override fun close() = stop()
}
