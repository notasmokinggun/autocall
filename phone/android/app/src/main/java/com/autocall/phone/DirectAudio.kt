package com.autocall.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What a conversation needs from whatever carries its sound. */
interface CallAudio {
    val playing: Boolean
    val lastPlaybackEndedAt: Long
    fun startCapture(onFrame: (ShortArray) -> Unit)
    fun stopCapture()
    /**
     * Plays speech as it arrives and blocks until it has finished, stopPlayback() is
     * called, or [wanted] says no (asked all the way through, so that a stop which
     * arrived just before playing began still takes effect).
     */
    fun play(speech: PcmStream, wanted: () -> Boolean = { true })
    fun play(pcm: Pcm) = play(PcmStream.of(pcm))
    fun stopPlayback()
    fun maxVolume() {}
    fun audibleVolume() {}
    fun restoreVolume() {}

    /** Turns the assistant's voice down (or back up) while it is still talking. */
    fun duck(on: Boolean) {}

    /**
     * True when what is played is also picked up by what is listened to, as it is with
     * a loudspeaker and a microphone. Then the caller cannot be allowed to talk over the
     * assistant, because the assistant would only be interrupting itself.
     */
    val hearsItself: Boolean get() = true

    /**
     * True when the caller comes through quieter and in bursts while the assistant is
     * talking, which is what echo cancelling does. Then their usual loudness is no
     * guide to whether it is them.
     */
    val mufflesCaller: Boolean get() = false
}

/** Receives the secret from the helper program (see Bridge). Only the phone's shell user can send it. */
class BridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra("token").orEmpty()
        val port = intent.getIntExtra("port", 0)
        if (token.length < 16 || port <= 0) return
        context.getSharedPreferences("autocall", Context.MODE_PRIVATE).edit()
            .putString(DirectAudio.K_TOKEN, token).putInt(DirectAudio.K_PORT, port).apply()
        L.i("The direct call line is available")
    }
}

/**
 * Call audio carried straight to and from the call by the helper program, with no
 * loudspeaker and no microphone in between. Room noise cannot get in, and nothing
 * the assistant says is heard in the room.
 */
class DirectAudio private constructor(
    private val socket: Socket, private val input: InputStream, private val output: OutputStream
) : CallAudio {
    @Volatile override var playing = false
        private set
    @Volatile override var lastPlaybackEndedAt = 0L
        private set
    override val hearsItself: Boolean get() = false
    @Volatile private var open = true
    private var reader: Thread? = null

    /** Called once if the line drops while the call is still going. */
    var onLost: () -> Unit = {}
    @Volatile var lost = false
        private set

    private fun dropped() {
        if (!open || lost) return
        lost = true
        onLost()
    }

    override fun startCapture(onFrame: (ShortArray) -> Unit) {
        if (reader != null) return
        reader = Thread({
            val data = DataInputStream(input)
            val bytes = ByteArray(FRAME * 2)
            try {
                while (open) {
                    data.readFully(bytes)
                    val frame = ShortArray(FRAME)
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(frame)
                    onFrame(frame)
                }
            } catch (e: Exception) {
                dropped()
            }
        }, "autocall-direct-in").also { it.start() }
    }

    override fun stopCapture() {
        open = false
        runCatching { socket.close() }
    }

    override fun play(speech: PcmStream, wanted: () -> Boolean) {
        if (!open || lost) return
        playing = true
        try {
            val chunk = ByteArray(FRAME * 2)
            var start = System.nanoTime()
            var sent = 0L
            var lastSound = System.currentTimeMillis()
            while (playing && wanted()) {
                val waitedFrom = System.nanoTime()
                val got = speech.take(40) ?: break
                if (got.isEmpty()) {
                    // The rest never came: do not wait on it for ever.
                    if (System.currentTimeMillis() - lastSound > 8000) break
                    // Time spent with nothing to send does not count: otherwise what comes
                    // next would be sent in a rush, and a stop would take effect late.
                    if (sent * 1000L / RATE < (System.nanoTime() - start) / 1_000_000) start += System.nanoTime() - waitedFrom
                    continue
                }
                lastSound = System.currentTimeMillis()
                val samples = if (speech.rate == RATE) got else resample(got, speech.rate, RATE)
                var off = 0
                while (playing && off < samples.size && wanted()) {
                    val n = minOf(FRAME, samples.size - off)
                    ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples, off, n)
                    output.write(chunk, 0, n * 2)
                    off += n
                    sent += n
                    // Sent at the speed it is spoken, a little ahead, so stopping takes effect at once.
                    val dueMs = sent * 1000L / RATE - LEAD_MS
                    val waitMs = dueMs - (System.nanoTime() - start) / 1_000_000
                    if (waitMs > 0) Thread.sleep(waitMs)
                }
            }
            output.flush()
            if (playing) Thread.sleep(LEAD_MS) // let the last of it be spoken
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            dropped()
        } finally {
            playing = false
            lastPlaybackEndedAt = System.currentTimeMillis()
        }
    }

    override fun stopPlayback() {
        playing = false
    }

    companion object {
        const val RATE = 16000
        private const val FRAME = RATE / 50 // 20 ms
        private const val LEAD_MS = 120L
        const val K_TOKEN = "bridge.token"
        const val K_PORT = "bridge.port"

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("autocall", Context.MODE_PRIVATE)

        private fun connect(ctx: Context, timeoutMs: Int): Socket? {
            val port = prefs(ctx).getInt(K_PORT, Bridge.PORT)
            return try {
                Socket().apply {
                    connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), timeoutMs)
                    tcpNoDelay = true
                }
            } catch (e: Exception) {
                null
            }
        }

        private fun readLine(input: InputStream): String {
            val sb = StringBuilder()
            while (sb.length < 200) {
                val b = input.read()
                if (b < 0 || b == '\n'.code) break
                sb.append(b.toChar())
            }
            return sb.toString().trim()
        }

        /** One request to the helper. Returns its answer, or null if it is not running. */
        private fun ask(ctx: Context, command: String, timeoutMs: Int, keep: Boolean): Pair<String, Socket>? {
            val socket = connect(ctx, 500) ?: return null
            try {
                socket.soTimeout = timeoutMs
                val token = prefs(ctx).getString(K_TOKEN, "").orEmpty()
                socket.getOutputStream().write("HELLO $token\n$command\n".toByteArray())
                val answer = readLine(socket.getInputStream())
                if (!keep || !answer.startsWith("OK")) runCatching { socket.close() }
                return answer to socket
            } catch (e: Exception) {
                runCatching { socket.close() }
                return null
            }
        }

        /** If the helper does not accept our secret, ask it to send the secret again. */
        private fun refreshSecret(ctx: Context) {
            val socket = connect(ctx, 500) ?: return
            runCatching { socket.getOutputStream().write("WHO\n".toByteArray()) }
            runCatching { socket.close() }
            Thread.sleep(1200)
        }

        /** True if the helper is running and this phone lets it reach call audio. Not for the main thread. */
        fun available(ctx: Context): Boolean {
            var answer = ask(ctx, "PING", 1500, keep = false)?.first ?: return false
            if (answer == "BAD") {
                refreshSecret(ctx)
                answer = ask(ctx, "PING", 1500, keep = false)?.first ?: return false
            }
            return answer == "PONG true"
        }

        /** Opens the line for the call that is connected right now, or returns null. Not for the main thread. */
        fun open(ctx: Context): DirectAudio? {
            var result = ask(ctx, "OPEN $RATE", 6000, keep = true) ?: return null
            if (result.first == "BAD") {
                refreshSecret(ctx)
                result = ask(ctx, "OPEN $RATE", 6000, keep = true) ?: return null
            }
            if (result.first != "OK") {
                L.e("The direct call line would not open: ${result.first}")
                return null
            }
            val socket = result.second
            socket.soTimeout = 0
            return DirectAudio(socket, socket.getInputStream(), socket.getOutputStream())
        }

        private fun resample(src: ShortArray, from: Int, to: Int): ShortArray {
            if (src.isEmpty() || from <= 0) return ShortArray(0)
            val out = ShortArray((src.size.toLong() * to / from).toInt())
            for (i in out.indices) {
                val pos = i.toDouble() * from / to
                val a = pos.toInt().coerceAtMost(src.size - 1)
                val b = (a + 1).coerceAtMost(src.size - 1)
                val t = pos - a
                out[i] = (src[a] * (1 - t) + src[b] * t).toInt().toShort()
            }
            return out
        }
    }
}

/**
 * A call with the direct line available.
 *
 * The caller is always heard on the direct line: clean, and free of anything the
 * assistant says, which is what lets them talk over it. The assistant speaks on the
 * direct line too if [speakOnLine] is set; otherwise through the loudspeaker, as
 * without the line. If the line drops in the middle of the call, everything carries on
 * through the loudspeaker and microphone so the caller is not cut off.
 */
class LineAudio(
    private val direct: DirectAudio,
    private val speaker: AudioIo,
    private val speakOnLine: Boolean,
    private val useLoudspeaker: () -> Unit
) : CallAudio {
    @Volatile private var lineLost = false
    @Volatile private var sink: ((ShortArray) -> Unit)? = null
    @Volatile private var stopped = false

    init {
        direct.onLost = { switchOver() }
        if (!speakOnLine) useLoudspeaker()
    }

    private val onLine: Boolean get() = speakOnLine && !lineLost

    @Synchronized
    private fun switchOver() {
        if (stopped || lineLost) return
        L.e("The direct call line dropped. Carrying on with the loudspeaker and microphone.")
        lineLost = true
        runCatching { useLoudspeaker() }
        speaker.maxVolume()
        sink?.let { runCatching { speaker.startCapture(it) }.onFailure { e -> L.e("Could not open the microphone", e) } }
    }

    override val playing: Boolean get() = if (onLine) direct.playing else speaker.playing
    override val lastPlaybackEndedAt: Long get() = maxOf(direct.lastPlaybackEndedAt, speaker.lastPlaybackEndedAt)
    override val hearsItself: Boolean get() = lineLost

    override fun startCapture(onFrame: (ShortArray) -> Unit) {
        sink = onFrame
        direct.startCapture(onFrame)
    }

    override fun stopCapture() {
        stopped = true
        direct.stopCapture()
        speaker.stopCapture()
    }

    override fun play(speech: PcmStream, wanted: () -> Boolean) {
        if (onLine) {
            direct.play(speech, wanted)
            // The line dropped while this was being said: say it again on the loudspeaker.
            if (direct.lost && !stopped) { speech.rewind(); speaker.play(speech, wanted) }
        } else {
            speaker.play(speech, wanted)
        }
    }

    override fun duck(on: Boolean) { if (!onLine) speaker.duck(on) }

    override fun stopPlayback() {
        direct.stopPlayback()
        speaker.stopPlayback()
    }

    override fun maxVolume() { if (!onLine) speaker.maxVolume() }
    override fun restoreVolume() = speaker.restoreVolume()
}
