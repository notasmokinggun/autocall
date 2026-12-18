package com.autocall.phone

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** 16-bit mono PCM. */
class Pcm(val samples: ShortArray, val rate: Int) {
    val durationMs: Long get() = samples.size * 1000L / rate
    companion object { const val RATE = 16000 }
}

/**
 * Speech that may still be arriving. The voice service sends a sentence a little at a
 * time, and the first of it can be played while the rest is on its way, so the caller
 * hears the reply start about a third of a second after it is asked for.
 */
class PcmStream(val rate: Int = Pcm.RATE) {
    private val lock = ReentrantLock()
    private val more = lock.newCondition()
    private val chunks = ArrayList<ShortArray>()
    private var next = 0
    private var ended = false
    private var samples = 0L

    /** True if the voice service failed before or while sending this. */
    @Volatile var failed = false
        private set

    fun add(chunk: ShortArray) {
        if (chunk.isEmpty()) return
        lock.withLock { chunks.add(chunk); samples += chunk.size; more.signalAll() }
    }

    /** No more will arrive. */
    fun end() = lock.withLock { ended = true; more.signalAll() }

    fun fail() { failed = true; end() }

    /**
     * The next stretch of sound, waiting up to [waitMs] for it. An empty array means
     * none has arrived yet; null means it has all been taken.
     */
    fun take(waitMs: Long): ShortArray? = lock.withLock {
        if (next >= chunks.size && !ended) more.await(waitMs, TimeUnit.MILLISECONDS)
        when {
            next < chunks.size -> chunks[next++]
            ended -> null
            else -> NOTHING_YET
        }
    }

    /** Start again from the beginning, to say the same thing another way. */
    fun rewind() = lock.withLock { next = 0 }

    /** Length of what has arrived so far. */
    val durationMs: Long get() = lock.withLock { samples * 1000 / rate }
    val silent: Boolean get() = lock.withLock { ended && samples == 0L }

    companion object {
        private val NOTHING_YET = ShortArray(0)
        fun of(pcm: Pcm) = PcmStream(pcm.rate).apply { add(pcm.samples); end() }
    }
}

/**
 * Tells a voice from other sound.
 *
 * A voice has pitch: its sound wave repeats 70 to 420 times a second, and from one
 * moment to the next it repeats at nearly the same rate. A knock, a chair scraping, a
 * hiss on the line, a fan do not. The speech service cannot be relied on for this:
 * given a scrape it answers "हाँ", which at the wrong moment would confirm an order
 * nobody placed.
 *
 * It has to work on a phone line too, which carries nothing below 300 Hz, so the pitch
 * itself is missing and only its overtones arrive. They still repeat at the pitch's
 * rate, as long as the sound is filtered properly before it is thinned out.
 */
object Voicing {
    class Result(val voiced: Int, val loud: Int) {
        /** Share of the louder part of the sound that has the pitch of a voice. */
        val share: Double get() = if (loud == 0) 0.0 else minOf(1.0, voiced.toDouble() / loud)
        /** Clearly a voice. */
        val isVoice: Boolean get() = voiced >= MIN_VOICED && share >= MIN_SHARE
        /** Clearly not: no moment of it had a pitch at all. */
        val isNoise: Boolean get() = voiced == 0
    }

    private const val MIN_VOICED = 3
    private const val MIN_SHARE = 0.18
    private const val PITCHED = 0.5

    /** Low-pass at 900 Hz, where the steady overtones of a voice are. */
    private fun lowPass(rate: Int): DoubleArray {
        val n = (rate / 250) or 1
        val mid = n / 2
        val taps = DoubleArray(n) { i ->
            val k = i - mid
            val sinc = if (k == 0) 2 * 900.0 / rate else sin(2 * PI * 900.0 * k / rate) / (PI * k)
            sinc * (0.54 - 0.46 * kotlin.math.cos(2 * PI * i / (n - 1)))
        }
        val gain = taps.sum()
        return DoubleArray(n) { taps[it] / gain }
    }

    fun check(pcm: Pcm): Result {
        val x = pcm.samples
        val step = max(1, pcm.rate / 4000)
        val taps = lowPass(pcm.rate)
        val usable = x.size - taps.size
        if (usable <= 0) return Result(0, 0)
        val n = usable / step
        val y = DoubleArray(n)
        for (i in 0 until n) {
            var acc = 0.0
            val at = i * step
            for (j in taps.indices) acc += taps[j] * x[at + j]
            y[i] = acc
        }
        val rate = pcm.rate / step
        val win = rate * 30 / 1000
        val hop = win / 2
        val lo = rate / 420
        val hi = rate / 70
        val count = if (n < win + hi + 2) 0 else (n - win - hi - 2) / hop + 1
        if (count <= 0) return Result(0, 0)

        val energy = DoubleArray(count)
        for (w in 0 until count) {
            var e = 0.0
            val a = w * hop
            for (i in a until a + win) e += y[i] * y[i]
            energy[w] = e / win
        }
        // "Loud" is measured against the loudest moment. But a voice is looked for in
        // everything that is not silence, so that words spoken next to one loud bang are
        // not thrown out with it.
        val audible = 40.0 * 40.0
        val loudFloor = max((energy.maxOrNull() ?: 0.0) * 0.03, audible)

        // For each window that is not silence: how strongly it repeats, and at what spacing.
        val strength = DoubleArray(count)
        val spacing = IntArray(count)
        var loud = 0
        for (w in 0 until count) {
            if (energy[w] >= loudFloor) loud++
            if (energy[w] < audible) continue
            val a = w * hop
            val e0 = energy[w] * win
            var best = 0.0
            var bestLag = 0
            for (lag in lo - 1..hi + 1) {
                var num = 0.0
                var e1 = 0.0
                for (i in a until a + win) { val v = y[i + lag]; num += y[i] * v; e1 += v * v }
                if (e1 > 0) {
                    val c = num / sqrt(e0 * e1)
                    if (c > best) { best = c; bestLag = lag }
                }
            }
            // Strongest at the very edge of the range is a slope, not a pitch: a rumble
            // below it, mains hum beyond it.
            if (bestLag in lo..hi) { strength[w] = best; spacing[w] = bestLag }
        }

        fun agree(p: Int, q: Int): Boolean {
            if (p == 0 || q == 0) return false
            val r = p.toDouble() / q
            return kotlin.math.abs(r - 1.0) <= 0.12 || kotlin.math.abs(r - 2.0) <= 0.24 || kotlin.math.abs(r - 0.5) <= 0.06
        }
        var voiced = 0
        for (w in 0 until count) {
            if (strength[w] <= PITCHED) continue
            // A voice keeps its pitch from one moment to the next. Noise that happens to
            // repeat for an instant does not.
            val before = w > 0 && strength[w - 1] > PITCHED - 0.1 && agree(spacing[w], spacing[w - 1])
            val after = w < count - 1 && strength[w + 1] > PITCHED - 0.1 && agree(spacing[w], spacing[w + 1])
            if (before || after) voiced++
        }
        return Result(voiced, max(loud, 1))
    }
}

object Wav {
    fun encode(pcm: Pcm): ByteArray {
        val dataLen = pcm.samples.size * 2
        val buf = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray()).putInt(36 + dataLen).put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(pcm.rate).putInt(pcm.rate * 2).putShort(2).putShort(16)
        buf.put("data".toByteArray()).putInt(dataLen)
        for (s in pcm.samples) buf.putShort(s)
        return buf.array()
    }

    /** Reads a PCM16 WAV. Stereo is mixed down to mono. */
    fun decode(bytes: ByteArray): Pcm {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size > 12 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "Not a WAV file" }
        var pos = 12
        var channels = 1
        var rate = Pcm.RATE
        var bits = 16
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val len = buf.getInt(pos + 4)
            val start = pos + 8
            if (id == "fmt ") {
                channels = buf.getShort(start + 2).toInt()
                rate = buf.getInt(start + 4)
                bits = buf.getShort(start + 14).toInt()
            } else if (id == "data") {
                require(bits == 16) { "Only 16-bit WAV is supported" }
                // Streaming encoders sometimes write a placeholder length; trust the file size then.
                val avail = if (len <= 0 || start + len > bytes.size) bytes.size - start else len
                val frames = avail / (2 * channels)
                val out = ShortArray(frames)
                for (i in 0 until frames) {
                    var acc = 0
                    for (c in 0 until channels) acc += buf.getShort(start + (i * channels + c) * 2)
                    out[i] = (acc / channels).toShort()
                }
                return Pcm(out, rate)
            }
            pos = start + len + (len and 1)
        }
        throw IllegalArgumentException("WAV has no data chunk")
    }
}

/**
 * Splits a microphone stream into utterances by loudness.
 * Feed it 20 ms frames; it returns a finished utterance when the speaker pauses.
 *
 * The phone sits in a shop, so there is always sound behind the caller: music, a TV,
 * people at the counter. The caller, coming out of the loudspeaker next to the
 * microphone, is far louder than any of it. So once someone is talking, only sound
 * near their own loudness counts as them. Quieter sound reads as a pause, which lets
 * their sentence end when they stop, and it cannot start a sentence of its own.
 */
class Vad(private val rate: Int = Pcm.RATE, private val frameMs: Int = 20) {
    /** A pause this long ends the caller's turn. If they go on after it, what they add is joined on. */
    var endSilenceMs = 560
    var minSpeechMs = 240
    var maxUtteranceMs = 15000
    private val preRollFrames = 12 // 240 ms kept before speech starts

    private var noiseFloor = 250.0
    /** Typical level of the voiced frames in the utterance being recorded. */
    private var loud = 0.0
    /** How loud the caller has been on this call. Fades while they are quiet. */
    private var callerLoud = 0.0
    private val preRoll = ArrayDeque<ShortArray>()
    private val utterance = ArrayList<ShortArray>()
    private var inSpeech = false
    private var consecutiveVoiced = 0
    private var voicedFrames = 0
    private var silenceFrames = 0

    val speaking: Boolean get() = inSpeech
    /** Level of the latest frame, for the on-screen meter. */
    @Volatile var level = 0
        private set
    /** Background level in the room. */
    val roomLevel: Int get() = noiseFloor.toInt()
    /** Loudness of the utterance returned last. */
    var lastLoudness = 0
        private set

    /** Drops a half-heard utterance. What has been learned about the room and the caller is kept. */
    fun reset() {
        preRoll.clear(); utterance.clear()
        inSpeech = false; consecutiveVoiced = 0; voicedFrames = 0; silenceFrames = 0
        voiced = false
    }

    private fun rms(frame: ShortArray): Double {
        var sum = 0.0
        for (s in frame) sum += s.toDouble() * s
        return sqrt(sum / max(1, frame.size))
    }

    /** Whether the latest frame counted as the talker's voice. */
    var voiced = false
        private set

    /**
     * The caller is known to be talking, because they have just cut in on the assistant:
     * start their utterance now, with what was heard in the moments before.
     */
    fun begin(heardFrames: Int) {
        if (inSpeech) return
        inSpeech = true
        loud = level.toDouble()
        utterance.addAll(preRoll)
        preRoll.clear()
        // Even one word from someone who cut in is worth hearing.
        voicedFrames = max(heardFrames, minSpeechMs / frameMs)
        silenceFrames = 0
    }

    /**
     * [bar] is set while the assistant's voice is in the air and the listening side is
     * open. Sound then has to be louder than the bar to count, so that what is left of
     * the assistant's own voice does not. With [muffled] (echo cancelling at work) the
     * bar alone decides, because the caller comes through quieter than usual and their
     * usual loudness is no guide.
     */
    fun feed(frame: ShortArray, bar: Double = 0.0, muffled: Boolean = false): Pcm? {
        val now = rms(frame)
        level = now.toInt()
        val echoing = bar > 0.0
        val barOnly = echoing && muffled
        val base = if (barOnly) bar else max(max(noiseFloor * 3.0, 420.0), bar)

        if (!inSpeech) {
            // Track background noise: fall quickly, rise slowly. The assistant's own voice is not the room.
            if (now < noiseFloor) noiseFloor = noiseFloor * 0.9 + now * 0.1
            else if (!echoing) noiseFloor = noiseFloor * 0.995 + now * 0.005
            // The memory of the caller's loudness fades over a few seconds, so that someone
            // who starts speaking more softly is still heard.
            callerLoud *= 0.997
            voiced = now > if (barOnly) base else max(base, callerLoud * FOREGROUND_SHARE)
            preRoll.addLast(frame)
            // A caller who cuts in has been talking for a moment before it is noticed: keep more.
            val keep = if (echoing) OVERLAP_FRAMES else preRollFrames
            while (preRoll.size > keep) preRoll.removeFirst()
            consecutiveVoiced = if (voiced) consecutiveVoiced + 1 else 0
            if (consecutiveVoiced >= 3) {
                inSpeech = true
                loud = now
                utterance.addAll(preRoll)
                preRoll.clear()
                voicedFrames = consecutiveVoiced
                silenceFrames = 0
            }
            return null
        }

        voiced = now > if (barOnly) base else max(base, loud * FOREGROUND_SHARE)
        utterance.add(frame)
        if (voiced) {
            voicedFrames++
            silenceFrames = 0
            loud = loud * 0.9 + now * 0.1
        } else {
            silenceFrames++
        }

        val ended = silenceFrames * frameMs >= endSilenceMs
        val tooLong = utterance.size * frameMs >= maxUtteranceMs
        if (!ended && !tooLong) return null
        return finish()
    }

    private fun finish(): Pcm? {
        val result = if (voicedFrames * frameMs >= minSpeechMs) {
            val total = utterance.sumOf { it.size }
            val out = ShortArray(total)
            var p = 0
            for (f in utterance) { f.copyInto(out, p); p += f.size }
            lastLoudness = loud.toInt()
            callerLoud = max(callerLoud, loud)
            Pcm(out, rate)
        } else null
        reset()
        return result
    }

    /**
     * What the caller was in the middle of saying when the sound stopped coming, because
     * they hung up. Nothing if it was too short to be words.
     */
    fun flush(): Pcm? = if (inSpeech) finish() else null

    private companion object {
        /** Sound below this share of the talker's own level is treated as background. */
        const val FOREGROUND_SHARE = 0.3
        /** Frames kept from before a caller is noticed cutting in (0.8 s). */
        const val OVERLAP_FRAMES = 40
    }
}

/**
 * Tells a caller cutting in apart from the assistant's own voice.
 *
 * While the assistant talks, a little of its voice can still reach the listening side:
 * what echo cancelling leaves over on the loudspeaker, or an echo from the far end of
 * the line. This keeps a slow measure of that leftover and sets a bar well above it.
 *
 * Echo cancelling does not pass a second voice cleanly while the loudspeaker is going:
 * it comes through in bursts. So this counts frames over the bar in the last six
 * tenths of a second, not an unbroken run of them.
 *
 * It works in two steps. A few such frames and it only suspects the caller: the
 * assistant's voice is turned down, and it keeps talking. If the caller is still
 * talking nine tenths of a second later, they have cut in, and it stops. If they have
 * gone quiet by then, the voice goes back up and nothing was lost. That is the
 * difference between "हाँ, ok", said along with the assistant, and "रुको रुको, एक
 * minute": people who are only following along stop after a word or two. A knock is
 * too short to get even that far.
 *
 * If it does stop the assistant for something that turns out not to be speech, it
 * becomes more careful, and after three such mistakes in a row it stops trying, so the
 * assistant can never keep cutting itself off.
 */
class TalkOver {
    private var own = 0.0
    private var learned = 0
    private val recent = BooleanArray(WINDOW)
    private var at = 0
    private var count = 0
    private var dense = 0
    private var care = 1.0
    private var mistakes = 0

    /** True while it thinks the caller may be starting to speak. */
    var suspecting = false
        private set

    /** False once it has stopped the assistant for nothing three times running. */
    var trusted = true
        private set

    /** The leftover of the assistant's own voice, as last measured. */
    val ownLevel: Int get() = own.toInt()

    /**
     * How loud a sound has to be, while the assistant's voice is in the air, to count as
     * the caller. Out of reach for the assistant's first moments on a call, while its
     * own level is still being measured.
     */
    val bar: Double
        get() = if (!trusted || learned < WARM_UP) Double.MAX_VALUE else max(FLOOR, own * 5.0) * care

    /** One 20 ms frame heard while the assistant's voice is playing. */
    fun learn(level: Double) {
        if (learned < WARM_UP) {
            own += (level - own) * 0.2   // getting to know the line
        } else {
            // Anything over the bar is counted as no louder than the bar, and the measure
            // rises slowly, so a caller cutting in is not taken for echo.
            val heard = min(level, bar)
            own += (heard - own) * (if (heard < own) 0.05 else 0.003)
        }
        learned++
    }

    /** One frame while the assistant has the floor. [over] is whether it was loud enough to be the caller. */
    fun heard(over: Boolean): Step {
        if (recent[at]) count--
        recent[at] = over
        if (over) count++
        at = (at + 1) % WINDOW
        // Someone talking fills the window; stray bursts (a clatter, a bit of the assistant's
        // own voice that echo cancelling let through) dot it. Only the first keeps the clock running.
        dense = if (count >= DENSE_FRAMES) dense + 1 else 0
        if (suspecting && count == 0) {
            // The sound that raised the suspicion is six tenths of a second old.
            suspecting = false
            return Step.CLEAR
        }
        // Still at it after all this time, and talking right now: not a word of agreement, an interruption.
        if (dense >= KEEPS_ON_FRAMES && count >= CUT_IN_FRAMES && lately() >= STILL_FRAMES) {
            quiet()
            return Step.CUT_IN
        }
        if (!suspecting && count >= SUSPECT_FRAMES) {
            suspecting = true
            return Step.SUSPECT
        }
        return Step.NOTHING
    }

    /** How many of the last tenth of a second's frames were loud enough to be the caller. */
    private fun lately(): Int {
        var n = 0
        for (k in 1..LATELY) if (recent[(at - k + WINDOW) % WINDOW]) n++
        return n
    }

    /** How many of the recent frames were loud enough to be the caller. */
    val overCount: Int get() = count

    fun quiet() {
        if (count > 0) recent.fill(false)
        count = 0; dense = 0; suspecting = false
    }

    /** The assistant was stopped, and what stopped it was not speech. */
    fun mistaken() {
        care *= 2.0
        if (++mistakes >= 3) trusted = false
    }

    /** The assistant was stopped, and the caller did have something to say. */
    fun confirmed() {
        mistakes = 0
        care = max(1.0, care / 2.0)
    }

    enum class Step { NOTHING, SUSPECT, CUT_IN, CLEAR }

    companion object {
        /** Frames looked back over: six tenths of a second. */
        const val WINDOW = 30
        /** A fifth of the window loud enough to be the caller: someone may be talking. */
        const val DENSE_FRAMES = 6
        /** Two fifths of it: someone is talking. */
        const val CUT_IN_FRAMES = 12
        /** How long it has to stay that full before the assistant stops. "हाँ, ok" is over by then. */
        const val KEEPS_ON_FRAMES = 38
        /** "Still talking" means some of the last tenth of a second was them. */
        const val LATELY = 5
        const val STILL_FRAMES = 2
        /** Frames after which the assistant's voice is turned down, to hear better. */
        const val SUSPECT_FRAMES = 4
        /** Frames of the assistant's voice heard before anyone may cut in. */
        const val WARM_UP = 40
        /** With echo cancelling working, the assistant's leftover stays far below this. */
        const val FLOOR = 200.0
    }
}

/**
 * Microphone in, loudspeaker out.
 *
 * On a phone call this works acoustically: the call is on speakerphone, the microphone
 * hears the caller through the loudspeaker, and the caller hears whatever this plays.
 */
class AudioIo(
    private val ctx: Context,
    /**
     * Keep the microphone open while the assistant talks, with the phone's echo
     * cancelling taking the assistant's voice back out of it. For conversations held
     * on the phone itself. On a phone call the phone does not offer this.
     */
    private val openMic: Boolean = false
) : CallAudio {
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    @Volatile private var talkMode = false
    @Volatile private var cancelling = false
    private var canceller: AcousticEchoCanceler? = null
    private var denoiser: NoiseSuppressor? = null
    private val stream: Int get() = if (talkMode) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC

    override val hearsItself: Boolean get() = !cancelling
    override val mufflesCaller: Boolean get() = cancelling

    /** Puts the phone in the state internet calls use: the only one in which it cancels echo. */
    private fun enterTalkMode() {
        if (!openMic || talkMode) return
        runCatching {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
            talkMode = true
        }.onFailure { L.e("Could not switch on echo cancelling", it) }
    }

    private fun leaveTalkMode() {
        if (!talkMode) return
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else @Suppress("DEPRECATION") { am.isSpeakerphoneOn = false }
            am.mode = AudioManager.MODE_NORMAL
        }
        talkMode = false
        cancelling = false
    }
    private var recorder: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile private var capturing = false
    @Volatile private var track: AudioTrack? = null
    @Volatile override var playing = false
        private set
    @Volatile override var lastPlaybackEndedAt = 0L
        private set
    @Volatile private var ducked = false
    private var savedMusicVolume = -1
    private var savedStream = AudioManager.STREAM_MUSIC

    @SuppressLint("MissingPermission")
    override fun startCapture(onFrame: (ShortArray) -> Unit) {
        if (capturing) return
        val frame = Pcm.RATE / 50 // 20 ms
        val minBuf = AudioRecord.getMinBufferSize(Pcm.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        enterTalkMode()
        var rec: AudioRecord? = null
        var chosen = -1
        val plain = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        val sources = if (talkMode) intArrayOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION) + plain else plain
        for (source in sources) {
            val candidate = AudioRecord(
                source, Pcm.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, frame * 2 * 10)
            )
            if (candidate.state == AudioRecord.STATE_INITIALIZED) { rec = candidate; chosen = source; break }
            candidate.release()
        }
        if (rec == null) throw IllegalStateException("Could not open the microphone")
        if (chosen == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            // This kind of microphone stream has the phone's own voice taken out of it.
            val session = rec.audioSessionId
            canceller = runCatching {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session)?.also { it.enabled = true } else null
            }.getOrNull()
            denoiser = runCatching {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session)?.also { it.enabled = true } else null
            }.getOrNull()
            cancelling = true
        } else if (talkMode) {
            leaveTalkMode()
        }
        recorder = rec
        capturing = true
        rec.startRecording()
        captureThread = Thread({
            val buf = ShortArray(frame)
            var zeroFrames = 0
            var warned = false
            while (capturing) {
                val n = rec.read(buf, 0, frame)
                if (n <= 0) { if (n < 0) break else continue }
                // All-zero audio means Android is silencing this app's microphone.
                if (buf.all { it.toInt() == 0 }) zeroFrames++ else zeroFrames = 0
                if (zeroFrames > 150 && !warned) {
                    warned = true
                    L.e("The microphone is returning silence. On a call this means the accessibility service is off.")
                }
                onFrame(if (n == frame) buf.copyOf() else buf.copyOf(n))
            }
        }, "autocall-capture").also { it.start() }
    }

    override fun stopCapture() {
        capturing = false
        runCatching { captureThread?.join(500) }
        runCatching { recorder?.stop() }
        runCatching { canceller?.release() }
        runCatching { denoiser?.release() }
        canceller = null
        denoiser = null
        runCatching { recorder?.release() }
        recorder = null
        captureThread = null
        leaveTalkMode()
    }

    /** Raises media volume so the caller can hear the loudspeaker; restoreVolume() puts it back. */
    override fun maxVolume() {
        runCatching {
            if (savedMusicVolume < 0) { savedMusicVolume = am.getStreamVolume(stream); savedStream = stream }
            am.setStreamVolume(stream, am.getStreamMaxVolume(stream), 0)
        }
    }

    /** For the test conversation: makes sure the loudspeaker is not turned down to nothing. */
    override fun audibleVolume() {
        enterTalkMode()
        runCatching {
            val max = am.getStreamMaxVolume(stream)
            val now = am.getStreamVolume(stream)
            if (now < max * 6 / 10) {
                if (savedMusicVolume < 0) { savedMusicVolume = now; savedStream = stream }
                am.setStreamVolume(stream, max * 7 / 10, 0)
            }
        }
    }

    override fun restoreVolume() {
        runCatching {
            if (savedMusicVolume >= 0) am.setStreamVolume(savedStream, savedMusicVolume, 0)
            savedMusicVolume = -1
        }
    }

    /**
     * Plays speech as it arrives and blocks until it has all been heard, or
     * stopPlayback() is called.
     */
    override fun play(speech: PcmStream, wanted: () -> Boolean) {
        enterTalkMode()
        val rate = speech.rate
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // Echo cancelling only removes what is played as call audio.
                    .setUsage(if (talkMode) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            // A fifth of a second in hand: enough to ride out a hiccup, little enough to stop at once.
            .setBufferSizeInBytes(max(minBuf, rate / 5 * 2))
            .build()
        track = t
        playing = true
        var written = 0
        try {
            if (ducked) t.setVolume(DUCKED)
            // Start on the first sliver of sound, not once the buffer is full.
            if (Build.VERSION.SDK_INT >= 31) runCatching { t.setStartThresholdInFrames(rate / 25) }
            t.play()
            val slice = rate / 50
            var lastSound = System.currentTimeMillis()
            // [wanted] is asked all the way through: a stop that arrived while the track was
            // still being set up must not be lost.
            while (playing && wanted()) {
                val chunk = speech.take(40) ?: break
                // The rest never came: do not wait on it for ever.
                if (chunk.isEmpty()) { if (System.currentTimeMillis() - lastSound > STALL_MS) break else continue }
                lastSound = System.currentTimeMillis()
                var off = 0
                while (playing && off < chunk.size && wanted()) {
                    val n = t.write(chunk, off, minOf(slice, chunk.size - off))
                    if (n <= 0) break
                    off += n
                    written += n
                }
            }
            // Let what is still in the buffer be heard. A streamed track plays out when it
            // is stopped, but from then on it reports its position as zero, so how long
            // that takes is worked out first.
            if (playing && wanted()) {
                val leftMs = (written - t.playbackHeadPosition).coerceAtLeast(0) * 1000L / rate
                runCatching { t.stop() }
                val until = System.currentTimeMillis() + leftMs + 60
                while (playing && wanted() && System.currentTimeMillis() < until) Thread.sleep(10)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            runCatching { t.pause(); t.flush() }
            runCatching { t.stop() }
            runCatching { t.release() }
            track = null
            playing = false
            lastPlaybackEndedAt = System.currentTimeMillis()
        }
    }

    override fun stopPlayback() {
        playing = false
        runCatching { track?.let { it.pause(); it.flush() } }
    }

    override fun duck(on: Boolean) {
        ducked = on
        runCatching { track?.setVolume(if (on) DUCKED else 1f) }
    }

    private companion object {
        /** How far the voice is turned down while the caller may be cutting in. */
        const val DUCKED = 0.4f
        /** How long to wait for the next of a line's sound before giving the line up. */
        const val STALL_MS = 8000L
    }
}

/**
 * Call audio check, no keys needed. On an answered call it beeps, records the caller
 * for four seconds through the microphone, reports the levels, and plays the recording
 * back. If the caller hears beeps and then their own voice, both directions work.
 */
class EchoCheck(ctx: Context, private val status: (String) -> Unit, private val done: () -> Unit) {
    private val audio = AudioIo(ctx)
    private val serviceName = ctx.getString(R.string.a11y_label)
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        running = true
        thread = Thread(::run, "autocall-echo").also { it.start() }
    }

    fun stop() {
        running = false
        audio.stopPlayback()
        thread?.interrupt()
    }

    companion object {
        /** What the last call audio check found, for the home screen. */
        @Volatile var lastSummary: String? = null
    }

    private fun beeps(count: Int): Pcm {
        val beep = Pcm.RATE / 5
        val gap = Pcm.RATE / 8
        val out = ShortArray(count * (beep + gap))
        for (b in 0 until count) for (i in 0 until beep) {
            val fade = minOf(1.0, i / 400.0, (beep - i) / 400.0)
            out[b * (beep + gap) + i] = (9000 * fade * sin(2 * PI * 880 * i / Pcm.RATE)).toInt().toShort()
        }
        return Pcm(out, Pcm.RATE)
    }

    private fun run() {
        val frames = ArrayList<ShortArray>()
        val recording = AtomicBoolean(false)
        try {
            audio.maxVolume()
            audio.startCapture { f -> if (recording.get()) synchronized(frames) { frames.add(f) } }
            for (round in 1..2) {
                if (!running) break
                status("beeps, then speak for 4 seconds (round $round of 2)")
                audio.play(beeps(2))
                Thread.sleep(350)
                synchronized(frames) { frames.clear() }
                recording.set(true)
                Thread.sleep(4000)
                recording.set(false)

                val copy = synchronized(frames) { ArrayList(frames) }
                val pcm = ShortArray(copy.sumOf { it.size })
                var pos = 0
                var silent = 0
                var loud = 0
                var sumLevel = 0.0
                var peak = 0.0
                for (f in copy) {
                    f.copyInto(pcm, pos); pos += f.size
                    var acc = 0.0
                    for (v in f) acc += v.toDouble() * v
                    val level = sqrt(acc / max(1, f.size))
                    if (level == 0.0) silent++
                    if (level > 420.0) loud++
                    sumLevel += level
                    peak = max(peak, level)
                }
                val n = max(1, copy.size)
                L.i(
                    "Audio check round $round: mic level average ${(sumLevel / n).toInt()}, peak ${peak.toInt()}, " +
                        "silent frames ${silent * 100 / n}%, speech-level frames ${loud * 100 / n}%"
                )
                lastSummary = when {
                    silent * 100 / n > 90 ->
                        "Last check: the microphone was muted during the call. Switch on \"$serviceName\" in accessibility settings."
                    loud * 100 / n < 4 ->
                        "Last check: the phone barely heard the caller (${loud * 100 / n}% of the recording). Was the caller speaking?"
                    else -> "Last check: the phone heard the caller, and played the recording back to them."
                }
                if (silent * 100 / n > 90) {
                    L.e("The microphone was silenced during the call. Check that the accessibility service is on.")
                }
                status("playing your voice back")
                Thread.sleep(300)
                audio.play(Pcm(pcm, Pcm.RATE))
                Thread.sleep(500)
            }
            if (running) audio.play(beeps(3))
        } catch (e: InterruptedException) {
            // the call ended
        } catch (e: Exception) {
            L.e("Call audio check failed", e)
        } finally {
            audio.stopCapture()
            audio.restoreVolume()
            L.i("Call audio check finished")
            if (running) done()
            running = false
        }
    }
}

