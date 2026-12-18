package com.autocall.phone

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CopyOnWriteArrayList

/** What the in-call screen shows. Updated by CallService, observed by InCallActivity. */
object CallUi {
    @Volatile var number: String = ""
    @Volatile var status: String = "No call"
    @Volatile var agentActive = false
    @Volatile var callActive = false
    @Volatile var speakerOn = false
    /** True for a test conversation on this phone, false for a phone call. */
    @Volatile var test = false
    /** What the assistant is doing: Speaking, Listening, Thinking, or "Ended: ...". */
    @Volatile var phase = ""
    /** Whether the caller can talk over the assistant in this conversation. */
    @Volatile var openMic = false
    /** Microphone level while the assistant is listening, 0 otherwise. */
    @Volatile var level = 0
    private val lines = ArrayList<Pair<String, String>>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Who said what so far: "Agent" or "Caller", and their words. */
    fun lines(): List<Pair<String, String>> = synchronized(lines) { lines.toList() }
    fun addLine(who: String, text: String) {
        synchronized(lines) { lines.add(who to text) }
        changed()
    }
    fun reset(number: String) {
        synchronized(lines) { lines.clear() }
        this.number = number
        status = "Ringing"
        agentActive = false
        test = false
        phase = ""
        openMic = false
        level = 0
        changed()
    }
    fun changed() = listeners.forEach { runCatching { it() } }
    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
}

/**
 * The phone app's call handler. Android only gives call control (answer, hang up,
 * speakerphone) to the default phone app, which is why this app has to be it.
 */
class CallService : InCallService() {
    private val main = Handler(Looper.getMainLooper())
    private var call: Call? = null
    private var incoming = false
    private var session: AgentSession? = null

    private val callback = object : Call.Callback() {
        override fun onStateChanged(c: Call, state: Int) = handleState(c, state)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun stateOf(c: Call): Int = if (Build.VERSION.SDK_INT >= 31) c.details.state else c.state

    override fun onCallAdded(c: Call) {
        val state = stateOf(c)
        // A real call always wins over a test conversation on the same microphone.
        TestCall.stop()
        if (call != null) {
            // One line, one conversation: a second caller gets the busy tone.
            if (state == Call.STATE_RINGING) c.reject(false, null) else c.disconnect()
            return
        }
        call = c
        incoming = state == Call.STATE_RINGING
        val number = c.details?.handle?.schemeSpecificPart.orEmpty()
        CallUi.reset(number)
        CallUi.callActive = true
        L.i(if (incoming) "Incoming call from ${number.ifBlank { "a hidden number" }}" else "Outgoing call to $number")
        c.registerCallback(callback)

        startActivity(Intent(this, InCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        handleState(c, state)
    }

    override fun onCallRemoved(c: Call) {
        if (c != call) return
        c.unregisterCallback(callback)
        endSession(hangUp = false)
        call = null
        CallUi.callActive = false
        CallUi.agentActive = false
        CallUi.level = 0
        CallUi.status = "Call ended"
        CallUi.changed()
        MicService.stop(this)
        L.i("Call ended")
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState?) {
        CallUi.speakerOn = audioState?.route == CallAudioState.ROUTE_SPEAKER
        CallUi.changed()
    }

    private fun handleState(c: Call, state: Int) {
        when (state) {
            Call.STATE_RINGING -> {
                val cfg = Config(this)
                val missing = cfg.missing()
                when {
                    System.currentTimeMillis() < echoArmedUntil -> {
                        echoArmedUntil = 0
                        echoCall = true
                        setStatus("Ringing, answering for the audio check")
                        main.postDelayed({
                            if (call == c && stateOf(c) == Call.STATE_RINGING) c.answer(VideoProfile.STATE_AUDIO_ONLY)
                        }, 1500)
                    }
                    !cfg.autoAnswer -> setStatus("Ringing (auto-answer is off)")
                    missing.isNotEmpty() -> {
                        setStatus("Ringing. Agent not set up: ${missing.joinToString()}")
                        L.e("Not answering automatically. Missing: ${missing.joinToString()}")
                    }
                    MenuStore.get(this).items.isEmpty() -> {
                        // With nothing on the menu the assistant could not take any order.
                        setStatus("Ringing. The menu is empty, so the assistant is not answering")
                        L.e("Not answering automatically: add items to the menu first (Menu screen)")
                    }
                    cfg.speechCreditOut -> {
                        // The speech service has stopped serving this account. The assistant
                        // would pick up and have nothing to say.
                        setStatus("Ringing. Speech credit has run out, so the assistant is not answering")
                        L.e("Not answering automatically: the speech service's credit has run out")
                    }
                    !Net.online(this) -> {
                        // Without internet the assistant can neither hear nor speak. Better that
                        // the phone simply rings and a person picks it up.
                        setStatus("Ringing. No internet, so the assistant is not answering")
                        L.e("Not answering automatically: this phone has no internet connection")
                    }
                    else -> {
                        setStatus("Ringing, answering shortly")
                        val rangAt = System.currentTimeMillis()
                        // And to find out whether the direct line is there. Without it the
                        // assistant can only speak through the loudspeaker, and on this phone
                        // the caller hears nothing of that: better the phone rings for a person
                        // than that somebody is answered by silence.
                        Thread({
                            val line = cfg.answerWithoutLine || runCatching { DirectAudio.available(this) }.getOrDefault(false)
                            main.post {
                                if (call != c || stateOf(c) != Call.STATE_RINGING) return@post
                                if (!line) {
                                    setStatus("Ringing. The direct call line is not running, so the assistant is not answering")
                                    L.e("Not answering automatically: the direct call line is not running. Start it from the computer (start-direct-audio.sh).")
                                    return@post
                                }
                                main.postDelayed({
                                    if (call == c && stateOf(c) == Call.STATE_RINGING) c.answer(VideoProfile.STATE_AUDIO_ONLY)
                                }, (cfg.answerDelayMs - (System.currentTimeMillis() - rangAt)).coerceAtLeast(0))
                            }
                        }, "autocall-ring").start()
                    }
                }
            }

            Call.STATE_ACTIVE -> {
                if (echoCall) {
                    if (echo == null && !handedOver) startEcho(c)
                } else if (incoming && session == null && !handedOver) {
                    val cfg = Config(this)
                    if (cfg.autoAnswer && cfg.missing().isEmpty() && MenuStore.get(this).items.isNotEmpty() &&
                        Net.online(this) && !cfg.speechCreditOut) startAgent(cfg)
                    else setStatus("On call (answered by hand)")
                } else if (!incoming) {
                    setStatus("On call")
                }
            }

            Call.STATE_DISCONNECTED -> endSession(hangUp = false)
        }
    }

    private var handedOver = false
    /** True while this call's microphone is muted because the assistant is on the direct line. */
    private var roomMuted = false
    private var echoCall = false
    private var echo: EchoCheck? = null

    private fun startEcho(c: Call) {
        MicService.start(this, onCall = true)
        @Suppress("DEPRECATION")
        setAudioRoute(CallAudioState.ROUTE_SPEAKER)
        setStatus("Audio check starting")
        L.i("Call audio check started")
        val check = EchoCheck(this, { s -> setStatus("Audio check: $s") }) {
            main.post { runCatching { c.disconnect() } }
        }
        echo = check
        main.postDelayed({ if (call == c && echo == check) check.start() }, 800)
    }

    private fun startAgent(cfg: Config) {
        val c = call ?: return
        MicService.start(this, onCall = true)
        setStatus("The assistant is on the call")
        CallUi.phase = "Speaking"
        CallUi.agentActive = true
        CallUi.changed()

        val host = object : SessionHost {
            // After a caller hangs up, the assistant may spend a few seconds finishing what
            // was in hand (their last words, an order on its way to the POS). By then the
            // screen may belong to the next call, and must not be touched from this one.
            private val mine: Boolean get() = call === c
            override fun hangUp() { main.post { runCatching { c.disconnect() } } }
            override fun onTranscript(who: String, text: String) { if (mine || call == null) CallUi.addLine(who, text) }
            override fun onState(state: String) {
                if (!mine) return
                CallUi.phase = state
                CallUi.changed()
            }
            override fun onLevel(level: Int) { if (mine) CallUi.level = level }
            override fun onOpenMic(open: Boolean) { if (mine) CallUi.openMic = open }
            override fun onEnded(outcome: String) {
                if (!mine) return
                CallUi.agentActive = false
                CallUi.level = 0
                CallUi.changed()
            }
        }
        // First choice: the direct line, where the call's sound goes straight to and from
        // the assistant. If the helper for it is not running, the loudspeaker and microphone.
        Thread({
            val direct = runCatching { DirectAudio.open(this) }.getOrNull()
            main.post {
                if (call != c || stateOf(c) != Call.STATE_ACTIVE || session != null || handedOver) {
                    direct?.stopCapture()
                    return@post
                }
                val path: CallAudio
                if (direct != null) {
                    val both = cfg.directSpeak
                    L.i(if (both) "Call audio: direct line, both ways" else "Call audio: caller heard on the direct line, assistant on the loudspeaker")
                    setStatus(if (both) "The assistant is on the call, on the direct line" else "The assistant is on the call, hearing the caller directly")
                    path = LineAudio(direct, AudioIo(this), both) {
                        // The line dropped mid-call: back to the loudspeaker, and the room's microphone is needed again.
                        main.post { useLoudspeaker(); if (roomMuted) { roomMuted = false; setMuted(false) } }
                    }
                    // On the line both ways, nothing in the room has any business in the call.
                    if (both && cfg.muteRoom) { roomMuted = true; setMuted(true) }
                } else {
                    L.i("Call audio: loudspeaker and microphone (the direct-line helper is not running)")
                    setStatus("The assistant is on the call, on the loudspeaker")
                    useLoudspeaker()
                    path = AudioIo(this)
                }
                // On the loudspeaker, give the route a moment to switch before the greeting plays.
                main.postDelayed({
                    if (call == c && stateOf(c) == Call.STATE_ACTIVE && session == null && !handedOver) {
                        session = AgentSession(this, cfg, CallUi.number, host, onCall = true, audioPath = path).also { it.start() }
                    } else {
                        path.stopCapture()
                    }
                }, if (direct != null && cfg.directSpeak) 100 else 700)
            }
        }, "autocall-line").start()
    }

    private fun useLoudspeaker() {
        @Suppress("DEPRECATION")
        setAudioRoute(CallAudioState.ROUTE_SPEAKER)
    }

    private fun endSession(hangUp: Boolean) {
        session?.stop(hangUp)
        session = null
        if (roomMuted) { roomMuted = false; runCatching { setMuted(false) } }
        echo?.stop()
        echo = null
        echoCall = false
        handedOver = false
    }

    private fun setStatus(s: String) {
        CallUi.status = s
        CallUi.changed()
    }

    // ------------------------------------------------- actions from the screen

    fun hangUp() {
        call?.let { c -> if (stateOf(c) == Call.STATE_RINGING) c.reject(false, null) else c.disconnect() }
    }

    fun answerByHand() {
        val c = call ?: return
        handedOver = true
        if (stateOf(c) == Call.STATE_RINGING) c.answer(VideoProfile.STATE_AUDIO_ONLY)
        setStatus("On call (answered by hand)")
    }

    /** A person takes the call: the agent stops and audio moves to the earpiece. */
    fun takeOver() {
        handedOver = true
        session?.stop(hangUp = false, takenOver = true)
        session = null
        echo?.stop()
        echo = null
        // The person needs the microphone the assistant did without.
        if (roomMuted) { roomMuted = false; setMuted(false) }
        @Suppress("DEPRECATION")
        setAudioRoute(CallAudioState.ROUTE_EARPIECE)
        CallUi.agentActive = false
        setStatus("On call (staff took over)")
        L.i("Staff took over the call")
    }

    fun toggleSpeaker() {
        @Suppress("DEPRECATION")
        setAudioRoute(if (CallUi.speakerOn) CallAudioState.ROUTE_EARPIECE else CallAudioState.ROUTE_SPEAKER)
    }

    companion object {
        @Volatile var instance: CallService? = null

        /** While this is in the future, the next incoming call is answered with the audio check. */
        @Volatile var echoArmedUntil = 0L
    }
}

/**
 * Foreground service that keeps the app alive, with microphone access, for the length
 * of a call or a test conversation.
 */
class MicService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val onCall = intent?.getBooleanExtra(EXTRA_ON_CALL, false) ?: false
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Calls", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, if (onCall) InCallActivity::class.java else MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name) + if (onCall) " is on a call" else " test conversation")
            .setContentText("The order assistant is listening.")
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (onCall) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                startForeground(NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            L.e("Could not start the foreground service", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "autocall_calls"
        private const val NOTIFICATION_ID = 41
        private const val EXTRA_ON_CALL = "on_call"

        fun start(ctx: Context, onCall: Boolean) {
            try {
                ctx.startForegroundService(Intent(ctx, MicService::class.java).putExtra(EXTRA_ON_CALL, onCall))
            } catch (e: Exception) {
                L.e("Could not start the foreground service", e)
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, MicService::class.java)) }
        }
    }
}

/**
 * Does nothing by itself. Android silences the microphone for ordinary apps during a
 * phone call, and lifts that only for apps with an accessibility service switched on.
 */
class A11yService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
