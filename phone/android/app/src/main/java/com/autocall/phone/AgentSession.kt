package com.autocall.phone

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What the session needs from whoever started it (a real call or the test button). */
interface SessionHost {
    fun hangUp()
    fun onTranscript(who: String, text: String)
    fun onState(state: String)
    fun onEnded(outcome: String)

    /** Microphone level while listening (0 while the microphone is being ignored), 50 times a second. */
    fun onLevel(level: Int) {}

    /** Whether the caller can talk over the assistant on this call. */
    fun onOpenMic(open: Boolean) {}
}

/**
 * One conversation: listen, transcribe, ask Claude, speak, repeat.
 *
 * The caller can talk over the assistant: it stops mid-sentence and listens. That needs
 * a listening side that does not hear the assistant itself, which is the direct call
 * line, or the microphone with the phone's echo cancelling. Where neither is to be had
 * (a call carried on the loudspeaker alone), the microphone is ignored while the
 * assistant speaks, and the caller has to wait for it to finish.
 *
 * Whatever goes wrong (no internet, the speech service or Claude or the POS failing,
 * a silent caller, a call that runs too long), the caller is told in a sentence and
 * the call is ended properly. Nobody is left listening to silence.
 */
class AgentSession(
    private val ctx: Context,
    private val cfg: Config,
    private val callerNumber: String?,
    private val host: SessionHost,
    private val onCall: Boolean,
    /** How the sound travels. Left out: this phone's loudspeaker and microphone. */
    audioPath: CallAudio? = null
) {
    private val callId = UUID.randomUUID().toString().take(13)
    /** A test conversation with "send to the POS" switched off. Nothing reaches the POS. */
    private val practice = !onCall && !cfg.testSendsToPos
    /** The fixed lines (hello, goodbye, call-back promise) in this business's style. */
    private val lines = cfg.lines()
    private val startedAt = System.currentTimeMillis()
    private val audio: CallAudio = audioPath ?: AudioIo(ctx)
    private val vad = Vad()
    private val sarvam = SarvamClient(ctx, cfg)
    /** Something the caller said: when they stopped, and whether the assistant was still talking then. */
    private class Heard(val pcm: Pcm, val endedAt: Long, val alongside: Boolean)
    private val utterances = LinkedBlockingQueue<Heard>()

    // Speech goes through two steps so that sentence two is being turned into audio
    // while sentence one is playing: text -> audio (synth thread) -> loudspeaker (play thread).
    // Each piece carries the number of the "breath" it belongs to. When the caller talks
    // over the assistant, the breath number moves on and everything from the old one is dropped.
    private class Piece(val breath: Int, val text: String) { val sound = PcmStream() }
    private val toSynth = LinkedBlockingQueue<Piece>()
    private val toPlay = LinkedBlockingQueue<Piece>()
    private val breath = AtomicInteger(0)
    /** Said, but not yet heard to the end. */
    private val unsaid = ArrayList<Piece>()
    /** What an interruption cut off, kept in case the interruption turns out to be nothing. */
    private var cut: List<String> = emptyList()
    private var cutLines: List<String> = emptyList()
    private val talkOver = TalkOver()
    /** Every piece queued and not yet finished with. speechBusy is its size. */
    private val live = HashSet<Piece>()
    /** Why the assistant is not saying what it had to say. */
    private enum class Stopped { NO, CALLER, HELD, VOICE }
    @Volatile private var stoppedBy = Stopped.NO
    @Volatile private var interruptedAt = 0L
    @Volatile private var interrupted = false
    @Volatile private var openMic = false
    /** Set for lines that must be heard to the end, whatever the caller does. */
    @Volatile private var closing = false
    /** True from when the assistant starts on something to say until it has said it or been cut off. */
    @Volatile private var floor = false
    @Volatile private var lastUtteranceAt = 0L
    /** When the caller stopped talking, until the reply to it starts to play. For timing. */
    @Volatile private var replyClock = 0L
    private var heardMs = 0L
    private var thoughtMs = 0L
    @Volatile private var voiceMs = 0L
    // what the listening side picks up while the assistant talks, for tuning
    private var ownFrames = 0
    private var ownSum = 0.0
    private var ownPeak = 0.0
    private var tenthPeak = 0.0
    private var tenthOver = 0
    private val ownTrace = StringBuilder()
    /** The part of its reply the caller did not hear, for Claude. */
    @Volatile private var unheard = ""
    private val speechBusy = AtomicInteger(0)
    private val speechFailures = AtomicInteger(0)
    private val playFailures = AtomicInteger(0)
    @Volatile private var agentNow: OrderAgent? = null
    /** The caller hung up (as opposed to staff taking over, or a test being ended). */
    @Volatile private var callerLeft = false
    private val transcript = StringBuilder()

    @Volatile private var running = false
    @Volatile private var hangUpOnEnd = true
    @Volatile private var takenOver = false
    private var worker: Thread? = null
    private var synth: Thread? = null
    private var player: Thread? = null

    fun start() {
        if (running) return
        running = true
        synth = Thread(::synthLoop, "autocall-synth").also { it.start() }
        player = Thread(::playLoop, "autocall-play").also { it.start() }
        worker = Thread(::run, "autocall-session").also { it.start() }
    }

    /**
     * Stops the agent. With hangUp = false the call is not ended from here: either it has
     * ended already, or (takenOver) a member of staff is carrying on with the caller.
     */
    fun stop(hangUp: Boolean, takenOver: Boolean = false) {
        hangUpOnEnd = hangUp
        this.takenOver = takenOver
        callerLeft = onCall && !hangUp && !takenOver
        running = false
        audio.stopPlayback()
        synth?.interrupt()
        player?.interrupt()
        val w = worker
        if (callerLeft || agentNow?.sending == true) {
            // People say "हाँ, कर दो" and hang up. What is in hand is finished quietly, so
            // that an order they agreed to still reaches the counter; and an order already
            // on its way to the POS is never cut off half sent.
            utterances.offer(GONE)
            Thread({
                w?.join(12_000)
                var waited = 0
                while (w?.isAlive == true && agentNow?.sending == true && waited++ < 100) Thread.sleep(100)
                if (w?.isAlive == true) w.interrupt()
            }, "autocall-finish").apply { isDaemon = true }.start()
        } else {
            w?.interrupt()
        }
    }

    // ------------------------------------------------------------------ audio

    private fun heardAll(utterance: Pcm) {
        val now = System.currentTimeMillis()
        lastUtteranceAt = now
        val assistantStillTalking = floor && (speechBusy.get() > 0 || audio.playing)
        utterances.offer(Heard(utterance, now - vad.endSilenceMs, assistantStillTalking))
    }

    private fun onFrame(frame: ShortArray) {
        val busy = speechBusy.get() > 0 || audio.playing
        // Once the caller has cut in, the assistant no longer has the floor, even while a
        // piece it had started on is still being made.
        val agentTalking = floor && busy
        val sinceSpoke = System.currentTimeMillis() - audio.lastPlaybackEndedAt
        if (audio.hearsItself) {
            // Loudspeaker and microphone with no echo cancelling: while the assistant talks
            // (and for a moment after), the microphone is only hearing the assistant.
            if (openMic) { openMic = false; host.onOpenMic(false) }
            if (busy || sinceSpoke < 400) {
                vad.reset()
                host.onLevel(0)
                return
            }
            vad.feed(frame)?.let(::heardAll)
            host.onLevel(vad.level)
            return
        }
        if (!openMic) { openMic = true; host.onOpenMic(true) }

        // The listening side stays open. While the assistant's voice is in the air, sound
        // has to clear the bar to count as the caller.
        val echoing = audio.playing || sinceSpoke < 240
        val bar = if (echoing) talkOver.bar else 0.0
        // Echo cancelling makes the caller quieter while the loudspeaker is going. The
        // direct line does not, so there their usual loudness still tells them from
        // whatever is going on behind them.
        val muffled = audio.mufflesCaller
        val utterance = vad.feed(frame, bar, muffled)
        val level = vad.level.toDouble()
        host.onLevel(vad.level)
        if (audio.playing) {
            talkOver.learn(level)
            trace(level, level > bar)
        }
        if (agentTalking && !closing) {
            when (talkOver.heard(if (echoing && muffled) level > bar else vad.voiced)) {
                // Probably the caller: turn the voice down, which also lets them be heard better.
                TalkOver.Step.SUSPECT -> audio.duck(true)
                TalkOver.Step.CLEAR -> audio.duck(false)
                TalkOver.Step.CUT_IN -> {
                    vad.begin(TalkOver.CUT_IN_FRAMES)
                    if (breakOff(Stopped.CALLER)) {
                        L.i("The caller spoke over the assistant, so it stopped talking")
                        host.onState("Listening")
                    }
                }
                TalkOver.Step.NOTHING -> {}
            }
        } else if (talkOver.suspecting || !agentTalking) {
            if (talkOver.suspecting) audio.duck(false)
            talkOver.quiet()
        }
        utterance?.let(::heardAll)
    }

    /** Each tenth of a second while the assistant talks: the loudest frame, and how many were over the bar. For tuning only. */
    private fun trace(level: Double, over: Boolean) {
        if (level > ownPeak) ownPeak = level
        ownSum += level
        if (level > tenthPeak) tenthPeak = level
        if (over) tenthOver++
        if (++ownFrames % 5 == 0) {
            if (ownTrace.length < 900) ownTrace.append(tenthPeak.toInt()).append(if (tenthOver > 0) "/$tenthOver " else " ")
            tenthPeak = 0.0
            tenthOver = 0
        }
    }

    /**
     * Says [text]. With [ifStill] given, only if the caller has not cut in since that
     * breath; if they have, the line is kept with what was cut off instead.
     *
     * Saying and being interrupted both go through the same lock, so a line can never
     * slip out just after the caller has cut in.
     */
    private fun say(text: String, ifStill: Int? = null) {
        if (!running) return               // the caller has gone: nothing more is said, or noted as said
        val pieces = Speech.split(text)
        if (pieces.isEmpty()) return
        synchronized(unsaid) {
            if (ifStill != null && breath.get() != ifStill) {
                cutLines = cutLines + text
                return
            }
            enqueue(pieces)
        }
        note("Agent", text)
    }

    private fun sayPieces(texts: List<String>) = synchronized(unsaid) { if (running) enqueue(texts) }

    /** Call with the lock on [unsaid] held. */
    private fun enqueue(texts: List<String>) {
        val now = breath.get()
        val pieces = texts.map { Piece(now, it) }
        unsaid.addAll(pieces)
        live.addAll(pieces)
        speechBusy.set(live.size)
        toSynth.addAll(pieces)
        floor = true
        host.onState("Speaking")
    }

    /** A piece is finished with, said or not. Counted once however often it is reported. */
    private fun done(piece: Piece) = synchronized(unsaid) {
        unsaid.remove(piece)
        live.remove(piece)
        speechBusy.set(live.size)
    }

    /**
     * Stops what is being said and keeps the rest of it as unsaid. [why] is the caller
     * cutting in, or the voice failing part of the way through a reply. With [ifStill],
     * only if nothing else has stopped it since that breath. [also] is a piece that has
     * to be counted as unsaid even though it has finished playing (it broke off early).
     */
    private fun breakOff(why: Stopped, ifStill: Int? = null, also: Piece? = null): Boolean {
        synchronized(unsaid) {
            if (!running || (ifStill != null && breath.get() != ifStill)) return false
            floor = false
            val old = breath.getAndIncrement()
            val rest = unsaid.filter { it.breath == old }
            cut = (if (also != null && also !in rest) listOf(also.text) else emptyList()) + rest.map { it.text }
            // Lines already being kept back (cutLines) stay: they come after these.
            unsaid.clear()
            val waiting = ArrayList<Piece>()
            toSynth.drainTo(waiting)
            toPlay.drainTo(waiting)
            live.removeAll(waiting.toSet())
            speechBusy.set(live.size)
            unheard = cut.joinToString(" ")
            stoppedBy = why
            interruptedAt = System.currentTimeMillis()
            interrupted = true
        }
        audio.stopPlayback()
        audio.duck(false)
        return true
    }

    /** Nothing is waiting to be said again, and the caller is not taken to have missed anything. */
    private fun forgetInterruption() {
        synchronized(unsaid) { cut = emptyList(); cutLines = emptyList() }
        unheard = ""
        interrupted = false
        stoppedBy = Stopped.NO
    }

    /**
     * Picks up again from the sentence that was cut. Either what stopped the assistant
     * was not the caller speaking (a cough, a door, a clatter); or it had kept its answer
     * back because the caller seemed to be saying more, and they were not; or the voice
     * broke off and the line is tried again.
     */
    private fun carryOn(onlyAgreeing: Boolean = false) {
        val why = stoppedBy
        interrupted = false
        stoppedBy = Stopped.NO
        if (why == Stopped.CALLER && !onlyAgreeing) talkOver.mistaken()
        val pieces: List<String>
        val lines: List<String>
        synchronized(unsaid) { pieces = cut; lines = cutLines; cut = emptyList(); cutLines = emptyList() }
        unheard = ""
        L.i(when {
            onlyAgreeing -> "The caller was only agreeing, so the assistant carries on"
            why == Stopped.HELD -> "The caller had nothing to add, so the assistant answers"
            why == Stopped.VOICE -> "The line that broke off is said again"
            else -> "That was not the caller speaking, so the assistant carries on" +
                if (talkOver.trusted) "" else ". It will not stop for sounds again on this call"
        })
        if (pieces.isNotEmpty()) sayPieces(pieces)
        lines.forEach { say(it) }
        awaitSpeech()
    }

    /** True if the caller has said more, or is saying more, since the words being answered. */
    private fun callerHasMore(): Boolean = utterances.isNotEmpty() || vad.speaking

    /**
     * The rest of what the caller is saying, if they went on after a pause. Waits while
     * they are still speaking, but not for a sound that never becomes words.
     */
    private fun moreFromCaller(until: Long): Pcm? {
        while (running && System.currentTimeMillis() < until) {
            utterances.poll(100, TimeUnit.MILLISECONDS)?.let { return it.pcm }
            if (!vad.speaking) return utterances.poll()?.pcm
        }
        return null
    }

    /**
     * Fetches the sound of each piece in turn. A piece goes to be played as soon as the
     * first of its sound has arrived; the rest follows while it plays, and the next
     * piece is fetched behind it.
     */
    private fun synthLoop() {
        while (running) {
            val piece = try {
                toSynth.poll(200, TimeUnit.MILLISECONDS) ?: continue
            } catch (e: InterruptedException) {
                continue
            }
            if (piece.breath != breath.get()) { done(piece); continue }
            val asked = System.currentTimeMillis()
            var offered = false
            var whole = false
            try {
                whole = sarvam.speak(piece.text, piece.sound) {
                    // Hand it over the moment there is something to hear.
                    if (!offered) {
                        offered = true
                        voiceMs = System.currentTimeMillis() - asked
                        toPlay.offer(piece)
                    }
                    running && piece.breath == breath.get()
                }
                if (whole) speechFailures.set(0)
            } catch (e: Exception) {
                // Being cut off because the conversation was stopped is not a failure.
                if (running) L.e("Could not turn a line into speech", e)
            }
            if (!whole && running && piece.breath == breath.get()) {
                // The caller did not hear this sentence, or only the start of it. The
                // sentences after it must not go out as if it had been said ("Confirm कर
                // दूँ?" with no total before it), so the reply stops here and is picked
                // up again from this sentence. Twice running, and the call is ended
                // properly with the stored apology.
                speechFailures.incrementAndGet()
                breakOff(Stopped.VOICE, ifStill = piece.breath, also = piece)
            }
            if (!offered) done(piece)
        }
    }

    private fun playLoop() {
        while (running) {
            val piece = try {
                toPlay.poll(200, TimeUnit.MILLISECONDS) ?: continue
            } catch (e: InterruptedException) {
                continue
            }
            try {
                if (running && piece.breath == breath.get() && !piece.sound.silent) {
                    ownFrames = 0; ownSum = 0.0; ownPeak = 0.0; tenthPeak = 0.0; tenthOver = 0; ownTrace.setLength(0)
                    val clock = replyClock
                    if (clock > 0) {
                        replyClock = 0
                        L.d("The reply started ${System.currentTimeMillis() - clock} ms after the caller stopped " +
                            "(pause to be sure ${vad.endSilenceMs}, words $heardMs, answer $thoughtMs, voice $voiceMs)")
                    }
                    try {
                        // Asked all the way through whether this is still wanted: a stop that
                        // lands while the sound is being set up is otherwise lost.
                        audio.play(piece.sound) { running && piece.breath == breath.get() }
                        playFailures.set(0)
                    } catch (e: Exception) {
                        // One piece that will not play must not silence the rest of the call.
                        if (running) { L.e("Could not play a line", e); playFailures.incrementAndGet() }
                    }
                    if (ownFrames > 0) {
                        L.d("While it spoke (${piece.sound.durationMs} ms) the listening side heard ${(ownSum / ownFrames).toInt()} on average, " +
                            "${ownPeak.toInt()} at most; own ${talkOver.ownLevel}, bar ${talkOver.bar.toInt()}. Each 0.1 s: $ownTrace")
                    }
                }
            } finally {
                done(piece)
            }
        }
    }

    /** Waits until everything queued has been spoken. */
    private fun awaitSpeech() {
        // If there is something to say and for twenty seconds nothing is being said or
        // getting any nearer to it, the voice has stuck, and the call must not hang on it.
        // Nor does any one reply take four minutes.
        val began = System.currentTimeMillis()
        var quietSince = began
        var left = speechBusy.get()
        while (running && speechBusy.get() > 0) {
            val now = System.currentTimeMillis()
            if (audio.playing || speechBusy.get() != left) { quietSince = now; left = speechBusy.get() }
            if (now - quietSince > 20_000 || now - began > 240_000) {
                L.e("The voice got stuck; carrying on without the rest of that line")
                synchronized(unsaid) {
                    breath.incrementAndGet()
                    unsaid.clear()
                    toSynth.clear(); toPlay.clear()
                    // Pieces still in a thread's hands are forgotten here, so that when
                    // they do come back they are not counted a second time.
                    live.clear()
                    speechBusy.set(0)
                    floor = false
                }
                audio.stopPlayback()
                speechFailures.incrementAndGet()
                return
            }
            Thread.sleep(30)
        }
    }

    /**
     * The caller has hung up. If an order had been read out and was waiting for their
     * yes, and they were speaking as they left, those last words are heard out: "हाँ,
     * कर दो" followed by a click is how a good many people end the call.
     */
    private fun lastWords(agent: OrderAgent, keyterms: List<String>) {
        if (agent.orderPlaced || !agent.waitingForYes) return
        audio.stopCapture()            // no more sound is coming
        val waiting = ArrayList<Heard>()
        utterances.drainTo(waiting)
        val pending = ArrayList(waiting.map { it.pcm })
        vad.flush()?.let { pending.add(it) }
        // Only what is clearly a voice. The click of a call ending must not be taken for a yes.
        val words = pending.filter { it.samples.isNotEmpty() && Voicing.check(it).isVoice }
            .mapNotNull { runCatching { sarvam.transcribe(Wav.encode(it), keyterms).replace(Regex("\\s+"), " ").trim() }.getOrNull() }
            .filter { it.isNotBlank() }.joinToString(" ")
        if (words.isBlank()) return
        note("Caller", words)
        L.i("The caller hung up straight after speaking; checking whether that was a yes to the order")
        if (interrupted) {
            val missed = synchronized(unsaid) { (listOf(unheard) + cutLines).joinToString(" ") }.trim()
            if (missed.isNotEmpty()) agent.callerMissed(missed)
        }
        agent.respond(
            "[The caller said this and then hung up, so nothing you say now will be heard. If it is a clear yes to the " +
                "order you just read out, place it now. If it is anything else, do nothing.] $words"
        ) { }
    }

    private fun note(who: String, text: String) {
        synchronized(transcript) { transcript.append(who).append(": ").append(text).append('\n') }
        L.i("$who: $text")
        host.onTranscript(who, text)
    }

    // ------------------------------------------------------------------- loop

    private fun run() {
        var outcome = "ended"
        var summary = ""
        var agent: OrderAgent? = null
        try {
            if (onCall) audio.maxVolume() else audio.audibleVolume()

            val hours = cfg.hours
            if (hours != null && !hours.isOpenNow()) {
                // Outside opening hours nobody is there to make the order: say so and hang up.
                sayLast(lines.closed(cfg.businessName, hours))
                outcome = "closed"
                summary = "Called outside opening hours."
                return
            }

            audio.startCapture(::onFrame)

            // Greet straight away, so the caller hears a voice the moment the call
            // connects. The menu loads while the greeting plays.
            say(cfg.greeting)

            // The menu is the one kept on this phone.
            val menu = MenuStore.get(ctx)
            // A practice run of the test conversation: the same call in every way, with the
            // order kept nowhere. Otherwise the order is saved on the phone, and copied to
            // the POS when one is set up.
            val pos = if (cfg.posOn) PosClient(cfg.posUrl, cfg.posKey) else null
            val sink: OrderSink = if (practice) PracticeSink()
                else LocalSink(OrderStore.book(ctx), pos, test = !onCall, changed = OrderStore::changed)
            agent = OrderAgent(cfg.agentSettings(), menu, sink, callId, callerNumber)
            agentNow = agent
            // While the greeting plays: get the slow first request to Claude out of the way.
            agent.let { a -> Thread({ a.warmUp() }, "autocall-warm").apply { isDaemon = true }.start() }
            val keyterms = menu.keyterms()
            agent.begin(cfg.greeting)
            awaitSpeech()

            var silences = 0
            var blanks = 0
            var failures = 0
            // The goodbye the caller talked over: outcome and summary, used if they turn out to have said nothing.
            var ending: Pair<String, String>? = null
            // True when a reply was kept back, unspoken, because the caller seemed to be saying more.
            var held = false
            // Times running that a bare "हाँ" came from sound that was not clearly a voice.
            var doubts = 0
            // True when the caller has just been asked "Hello? can you hear me?" after a silence.
            var askedIfThere = false
            while (running) {
                // The voice itself is failing: nothing useful can be said or heard.
                if (speechFailures.get() >= 2 || playFailures.get() >= 2) { outcome = "speech_failure"; sayTechnicalGoodbye(); break }

                if (System.currentTimeMillis() - startedAt > cfg.maxCallSeconds * 1000L) {
                    sayLast(lines.TIME_UP)
                    outcome = "time_limit"
                    break
                }

                host.onState("Listening")
                // After an interruption the caller is already talking, so their words are due at once.
                val waitMs = if (interrupted) 1500L else if (agent.orderPlaced) 7000L else 9000L
                val got = utterances.poll(waitMs, TimeUnit.MILLISECONDS)
                if (!running) break
                // The assistant does not wait for ever on sound that never becomes words: a
                // TV or traffic at the caller's end can go on and on. A reply it kept back
                // waits four seconds; after being cut off it waits ten.
                fun waitedEnough() = interrupted &&
                    System.currentTimeMillis() - interruptedAt > (if (stoppedBy == Stopped.HELD) 4000 else 10_000)
                if (got == null) {
                    if (speechBusy.get() > 0 || (vad.speaking && !waitedEnough())) continue
                    if (interrupted) {
                        carryOn()
                        held = false
                        if (ending != null && !interrupted) { outcome = ending.first; summary = ending.second; break }
                        continue
                    }
                    doubts = 0
                    if (agent.orderPlaced) {
                        // The order is in and the caller has nothing to add: close the call politely.
                        sayLast(lines.BYE)
                        break
                    }
                    silences++
                    if (silences >= 3) {
                        sayLast(lines.NO_VOICE)
                        outcome = "no_response"
                        break
                    }
                    say(lines.HELLO)
                    // Claude did not say this and does not know it was said. It has to: a "हाँ"
                    // that follows is "yes, I can hear you", not a yes to whatever it last asked.
                    askedIfThere = true
                    awaitSpeech()
                    continue
                }

                host.onState("Thinking")
                val utterance = got.pcm
                val voice = Voicing.check(utterance)
                L.i("Heard ${utterance.durationMs / 100 / 10.0} s of sound (caller level ${vad.lastLoudness}, room level ${vad.roomLevel}, " +
                    "voice in ${(voice.share * 100).toInt()}% of it)")
                var stoppedAt = got.endedAt
                val heardAt = System.currentTimeMillis()
                // Whether any of what was heard this turn was clearly a voice.
                var sure = voice.isVoice
                var heard = try {
                    // Sound with no pitch in it anywhere (a knock, a scrape, a hiss) is not
                    // sent to be transcribed: the speech service would make a word of it.
                    if (voice.isNoise) ""
                    // The speech service may return several lines; a caller's turn is one line.
                    else sarvam.transcribe(Wav.encode(utterance), keyterms).replace(Regex("\\s+"), " ").trim()
                } catch (e: Exception) {
                    // Stopped in the middle of it (a test ended, staff took over): not a failure.
                    if (!running) break
                    L.e("Could not transcribe", e)
                    failures++
                    if (failures >= 3) { outcome = "speech_failure"; sayTechnicalGoodbye(); break }
                    // The caller is being asked to speak again, so whatever was cut off or
                    // kept back is not also said on top of that.
                    forgetInterruption()
                    held = false
                    ending = null
                    // Do not leave the caller in silence wondering whether they were heard.
                    say(lines.NOT_CLEAR)
                    awaitSpeech()
                    continue
                }
                if (heard.isBlank()) {
                    // Sound with no words in it: a noisy line, a cough, a TV in the background.
                    // If the caller is talking right now, their words are on the way: wait for those.
                    if (interrupted && callerHasMore() && !waitedEnough()) continue
                    if (interrupted) {
                        carryOn()
                        held = false
                        if (ending != null && !interrupted) { outcome = ending.first; summary = ending.second; break }
                        continue
                    }
                    blanks++
                    doubts = 0
                    if (blanks >= 6) {
                        sayLast(lines.NO_VOICE)
                        outcome = "no_response"
                        break
                    }
                    if (blanks % 3 == 0) { say(lines.NOT_CLEAR); awaitSpeech() }
                    continue
                }
                // A pause in the middle of a sentence ends a turn early. If the caller went on
                // talking, what they added belongs to the same turn: wait for it and join it on.
                var joined = 0
                val joinUntil = System.currentTimeMillis() + 7000
                while (running && joined < 3 && callerHasMore()) {
                    val more = moreFromCaller(joinUntil) ?: break
                    stoppedAt = lastUtteranceAt - vad.endSilenceMs
                    val moreVoice = Voicing.check(more)
                    val text = runCatching {
                        if (moreVoice.isNoise) ""
                        else sarvam.transcribe(Wav.encode(more), keyterms).replace(Regex("\\s+"), " ").trim()
                    }.getOrDefault("")
                    if (text.isNotBlank()) { heard = "$heard $text"; sure = sure || moreVoice.isVoice }
                    joined++
                }
                heardMs = System.currentTimeMillis() - heardAt
                // Ended by hand while the words were being worked out. (A caller who hung up
                // is different: their last words are still answered, in silence, below.)
                if (!running && !callerLeft) break

                // "हाँ", "ok", "हम्म" and nothing more is the caller following along, not taking a
                // turn. Said well before the assistant had finished, it is let pass. (Said as
                // the assistant finishes, it is an answer, and is treated as one.)
                if (!interrupted && got.alongside && joined == 0 && Speech.onlyAgreement(heard) &&
                    audio.lastPlaybackEndedAt - got.endedAt > 2000
                ) {
                    L.i("The caller said \"$heard\" along with the assistant; it is not taken as an answer")
                    continue
                }
                // The same, when it went on long enough to stop the assistant: pick up again
                // from the sentence it was on, without making a turn of it.
                if (interrupted && stoppedBy == Stopped.CALLER && sure && Speech.onlyAgreement(heard)) {
                    carryOn(onlyAgreeing = true)
                    held = false
                    if (ending != null && !interrupted) { outcome = ending.first; summary = ending.second; break }
                    continue
                }

                // A reply was being kept back because the caller made a sound, and all it was
                // is "हाँ" or "ok". That adds nothing to what they had asked, and it cannot be a
                // yes to a reply they have not heard yet: the reply is said as it stands.
                // (Passed on as an answer, it once had the assistant start placing an order
                // whose total had not been read out, and then apologise its way back.)
                if (interrupted && stoppedBy == Stopped.HELD && Speech.onlyAgreement(heard)) {
                    L.i("The caller only said \"$heard\" before the reply was spoken; it is not taken as an answer")
                    carryOn()
                    held = false
                    if (ending != null && !interrupted) { outcome = ending.first; summary = ending.second; break }
                    continue
                }

                // "हाँ" and nothing else, from sound that was not clearly a voice. That is the
                // word the speech service makes out of a noise, and the word that confirms
                // an order, so it is not acted on the first time.
                if (!sure && Speech.onlyAgreement(heard)) {
                    if (interrupted) {
                        // It stopped the assistant mid-sentence: most likely a noise. Carry on.
                        carryOn()
                        held = false
                        if (ending != null && !interrupted) { outcome = ending.first; summary = ending.second; break }
                        continue
                    }
                    if (++doubts == 1) {
                        L.i("Heard \"$heard\", but it did not clearly sound like a voice, so the assistant asks again")
                        say(lines.NOT_CLEAR)
                        awaitSpeech()
                        continue
                    }
                    // The same again straight after being asked: that is the caller.
                }
                doubts = 0
                silences = 0
                blanks = 0
                note("Caller", heard)

                // Claude is told when the caller cut in, and which part of its reply they missed.
                val missed = if (!interrupted) "" else
                    synchronized(unsaid) { (listOf(unheard) + cutLines).joinToString(" ") }.trim()
                val said = when {
                    missed.isEmpty() -> heard
                    stoppedBy == Stopped.HELD -> {
                        // The caller had not finished: "drinks ... और sides भी". The answer to
                        // the first half was never said, and what is wanted now is an answer to all of it.
                        agent.callerMissed(missed)
                        "[The caller went on speaking before your reply was said, so they heard none of it. Your unsaid reply was: " +
                            "\"${missed.take(700)}\". What they say now continues what they said just before. Answer everything they " +
                            "have asked for, in one reply.] $heard"
                    }
                    else -> {
                        // An order is not placed on a yes to a total the caller never heard. The
                        // check is given all of what they missed, however long it was.
                        agent.callerMissed(missed)
                        "[The caller cut in while you were speaking. They did not hear this part of your reply: \"${missed.take(700)}\". " +
                            "Answer what they say now. If it is only a word of agreement, say the part they did not hear and go on from there.] $heard"
                    }
                }
                val toClaude = if (!askedIfThere) said else
                    "[There was a silence after your last reply, so the caller was asked \"${lines.HELLO}\". If what they say now is " +
                        "only \"हाँ\", \"hello\" or the like, it answers that and nothing else: it is not a yes to your last question. " +
                        "Ask your last question again in a few words.] $said"
                askedIfThere = false
                if (interrupted && stoppedBy == Stopped.CALLER) talkOver.confirmed()
                forgetInterruption()
                held = false
                ending = null
                var spoke = false
                val mine = breath.get()
                val askedAt = System.currentTimeMillis()
                var first = true
                val turn = agent.respond(toClaude) { line ->
                    spoke = true
                    if (first) { first = false; thoughtMs = System.currentTimeMillis() - askedAt; replyClock = stoppedAt }
                    when {
                        held -> synchronized(unsaid) { cutLines = cutLines + line }
                        // The caller has said more since. Answering what they said before would be talking past them.
                        running && breath.get() == mine && callerHasMore() -> {
                            held = true
                            stoppedBy = Stopped.HELD
                            interruptedAt = System.currentTimeMillis()
                            interrupted = true
                            replyClock = 0
                            synchronized(unsaid) { cutLines = cutLines + line }
                            L.i("The caller is saying more, so the assistant waits with its answer")
                        }
                        // If the caller cut in while the reply was still being written, the rest of it waits.
                        else -> say(line, ifStill = mine)
                    }
                }
                // The caller has gone. Their last words have been answered (an order they
                // agreed to has gone to the counter); there is nobody left to say anything to.
                if (!running) break
                if (turn.failed) {
                    failures++
                    if (failures >= 3) { outcome = "agent_failure"; sayTechnicalGoodbye(); break }
                    // The caller is asked to say it again, so the start of the reply that
                    // failed is not also said after that.
                    forgetInterruption()
                    held = false
                    say(lines.SAY_AGAIN)
                } else {
                    failures = 0
                }

                if (turn.endCall) {
                    if (!spoke) say(lines.BYE)
                    awaitSpeech()
                    val result = (turn.outcome ?: agent.trueOutcome(null)) to turn.summary.orEmpty()
                    if (!interrupted) { outcome = result.first; summary = result.second; break }
                    // The caller cut into the goodbye. Hear them out before hanging up.
                    ending = result
                    continue
                }
                awaitSpeech()
            }
            if (callerLeft) runCatching { lastWords(agent, keyterms) }.onFailure { L.e("Could not hear out the caller's last words", it) }
        } catch (e: InterruptedException) {
            // stop() was called: the caller hung up or a person took over
        } catch (e: Exception) {
            L.e("The call session stopped", e)
            outcome = "error"
            runCatching { sayTechnicalGoodbye() }
        } finally {
            val wasStopped = !running
            // Let the last word travel down the line before the call is cut.
            if (!wasStopped && hangUpOnEnd && onCall) runCatching { Thread.sleep(600) }
            running = false
            audio.stopPlayback()
            audio.stopCapture()
            audio.restoreVolume()

            // The record says what happened, not what was intended.
            if (agent?.orderPlaced == true) outcome = "order_placed"
            else if (agent?.orderFailed == true) outcome = "order_failed"
            else if (takenOver) outcome = "handoff"
            // The caller was promised a call back: that stands however the call ended.
            else if (agent?.callbackReason?.isNotBlank() == true) outcome = "callback"
            // Stopped from outside: on a call the caller hung up, a test was ended by hand.
            else if (wasStopped && outcome == "ended") outcome = if (onCall) "caller_hung_up" else "stopped"
            else if (outcome == "ended" || outcome == "order_placed") outcome = agent?.trueOutcome(null) ?: "no_order"

            host.onState("Ended: $outcome")
            if (hangUpOnEnd) runCatching { host.hangUp() }
            host.onEnded(outcome)
            record(outcome, summary, agent)
        }
    }

    private fun sayTechnicalGoodbye() = sayLast(lines.TECHNICAL)

    /** A last line before the call ends. It is said to the end, whatever the caller does. */
    private fun sayLast(text: String) {
        closing = true
        say(text)
        awaitSpeech()
    }

    /** Keeps the call on the phone, then, if a POS is set up, sends it to the POS call log (three tries). */
    private fun record(outcome: String, summary: String, agent: OrderAgent?) {
        val text = synchronized(transcript) { transcript.toString() }
        if (text.isBlank()) return
        val duration = (System.currentTimeMillis() - startedAt) / 1000
        val label = if (onCall) outcome else "test:$outcome"
        // For an order that never reached the POS, keep what the caller wanted.
        val failed = agent?.orderPlaced == false && agent.orderFailed
        val lines = if (failed) agent!!.failedLines else agent?.placedLines.orEmpty()
        runCatching {
            CallStore.add(
                ctx,
                CallRecord(
                    id = callId, startedAt = startedAt, number = callerNumber.orEmpty(), durationSec = duration,
                    outcome = outcome, summary = summary, customer = agent?.customerName.orEmpty(),
                    orderText = lines.joinToString(", ") { "${it.name} x${it.qty}" } +
                        (agent?.placedHandover?.takeIf { it.isNotEmpty() && !failed }?.let { " · $it" } ?: ""),
                    total = (if (failed) agent?.failedTotal else agent?.placedTotal) ?: 0,
                    test = !onCall, transcript = text.take(6000), callback = agent?.callbackReason.orEmpty()
                )
            )
        }
        if (practice || !cfg.posOn) return     // a practice run leaves nothing on the POS, not even a log line
        Thread({
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(startedAt))
            for (attempt in 1..3) {
                try {
                    // The call log says who is owed a call, for a POS that has no list of call-back requests.
                    val owed = agent?.callbackReason.orEmpty()
                    val forLog = if (owed.isBlank()) summary else "CALL BACK WANTED: $owed. $summary".trim()
                    PosClient(cfg.posUrl, cfg.posKey).logCall(callId, iso, callerNumber, duration, label, forLog, text)
                    return@Thread
                } catch (e: Exception) {
                    if (attempt == 3) L.e("Could not save the call log to the POS", e)
                    else runCatching { Thread.sleep(attempt * 8000L) }
                }
            }
        }, "autocall-log").start()
    }

    private companion object {
        /** Put in the queue of things heard to wake the session when the caller has gone. */
        val GONE = Heard(Pcm(ShortArray(0), Pcm.RATE), 0, false)
        /** 20 ms frames: this many in a row of the caller's voice counts as an interruption. */
        const val TALK_OVER_FRAMES = 12
    }
}

