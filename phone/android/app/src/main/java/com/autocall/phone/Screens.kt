package com.autocall.phone

import android.Manifest
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telecom.TelecomManager
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.animation.AnimatorInflater
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.TextViewCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.concurrent.atomic.AtomicBoolean

// ---------------------------------------------------------------- UI helpers

internal fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

internal fun Context.color(id: Int): Int = ContextCompat.getColor(this, id)

internal fun ImageView.show(drawable: Int, tint: Int) {
    setImageResource(drawable)
    ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(context.color(tint)))
}

internal fun AppCompatActivity.snack(message: String) =
    Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_LONG).show()

internal fun Context.isDefaultDialer(): Boolean =
    (getSystemService(Context.TELECOM_SERVICE) as TelecomManager).defaultDialerPackage == packageName

private fun Context.accessibilityOn(): Boolean {
    val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
    val mine = ComponentName(this, A11yService::class.java)
    return enabled.split(':').any { ComponentName.unflattenFromString(it) == mine }
}

private val NEEDED_PERMISSIONS: Array<String>
    get() = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

private fun Context.permissionsGranted(): Boolean =
    NEEDED_PERMISSIONS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

/**
 * Test builds only: "am start ... --es jc_theme light" (or dark) shows a screen in the
 * other theme, so both can be checked without changing the phone's own display setting.
 */
private var previewTheme: String? = null

internal fun AppCompatActivity.applyPreviewTheme() {
    if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
    intent?.getStringExtra("jc_theme")?.let { previewTheme = it }
    when (previewTheme) {
        "light" -> delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_NO
        "dark" -> delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
    }
}

/** One list row: icon, title, a line of detail, and optionally a button, a spinner or a chevron. */
internal class Row(parent: ViewGroup, activity: AppCompatActivity) {
    val view: View = activity.layoutInflater.inflate(R.layout.row_item, parent, false).also(parent::addView)
    val icon: ImageView = view.findViewById(R.id.icon)
    val title: TextView = view.findViewById(R.id.title)
    val detail: TextView = view.findViewById(R.id.detail)
    val action: MaterialButton = view.findViewById(R.id.action)
    val busy: View = view.findViewById(R.id.busy)
    val chevron: View = view.findViewById(R.id.chevron)
}

// ------------------------------------------------- the test conversation

/**
 * A conversation with the assistant on this phone's own microphone and loudspeaker,
 * with no call. It is shown on the same screen as a real call.
 */
object TestCall {
    @Volatile private var session: AgentSession? = null
    val running: Boolean get() = session != null

    fun start(ctx: Context, cfg: Config) {
        if (session != null) return
        val app = ctx.applicationContext
        CallUi.reset("")
        CallUi.test = true
        CallUi.callActive = true
        CallUi.agentActive = true
        CallUi.status = "Test conversation"
        CallUi.phase = "Speaking"
        CallUi.changed()
        MicService.start(app, onCall = false)
        val host = object : SessionHost {
            override fun hangUp() {}
            override fun onTranscript(who: String, text: String) = CallUi.addLine(who, text)
            override fun onState(state: String) { CallUi.phase = state; CallUi.changed() }
            override fun onLevel(level: Int) { CallUi.level = level }
            override fun onOpenMic(open: Boolean) { CallUi.openMic = open; CallUi.changed() }
            override fun onEnded(outcome: String) {
                session = null
                L.i("Test conversation ended: $outcome")
                // If a phone call arrived meanwhile, the screen belongs to that call now.
                if (!CallUi.test) return
                CallUi.level = 0
                CallUi.agentActive = false
                CallUi.callActive = false
                CallUi.phase = "Ended"
                CallUi.status = Fmt.outcome(outcome)
                CallUi.changed()
                MicService.stop(app)
            }
        }
        L.i("Test conversation started. Speak after the greeting.")
        // On the phone itself the microphone stays open, so the assistant can be talked over as on a call.
        session = AgentSession(app, cfg, "9999999999", host, onCall = false, audioPath = AudioIo(app, openMic = true))
            .also { it.start() }
    }

    fun stop() {
        session?.stop(hangUp = false)
    }
}

/**
 * How clearly does the assistant come out of this phone? On a call its voice reaches the
 * caller by way of the loudspeaker and the phone's own microphone. This plays a few of
 * the lines it says, through the loudspeaker at call volume, and records what the
 * microphone picks up of them, to files/speaker_check.wav. Whoever is setting the phone
 * up over USB fetches the recording and puts it through speech-to-text: if the words and
 * numbers come back right, they are reaching the caller's end of the line clearly.
 */
object SpeakerCheck {
    private val LINES = listOf(
        "तो आपका order है दो Cold Coffee और एक Sandwich, total 245 rupees होगा।",
        "Order 3 2 1 0 वाले number पर save होगा।",
        "Confirm करूँ?",
        "वैसे 5 लेने पर 45 rupees per piece पड़ता है।"
    )
    @Volatile private var running = false

    fun run(ctx: Context, cfg: Config) {
        if (running || TestCall.running) return
        running = true
        Thread({
            val audio = AudioIo(ctx)
            val frames = ArrayList<ShortArray>()
            try {
                MicService.start(ctx, onCall = false)
                audio.maxVolume()
                audio.startCapture { f -> synchronized(frames) { frames.add(f) } }
                Thread.sleep(500)
                val sarvam = SarvamClient(ctx, cfg)
                for (line in LINES) {
                    val sound = PcmStream()
                    sarvam.speak(line, sound)
                    audio.play(sound)
                    Thread.sleep(400)
                }
                Thread.sleep(400)
            } catch (e: Exception) {
                L.e("Speaker check failed", e)
            } finally {
                audio.stopCapture()
                audio.restoreVolume()
                MicService.stop(ctx)
                val all = synchronized(frames) {
                    val out = ShortArray(frames.sumOf { it.size })
                    var p = 0
                    for (f in frames) { f.copyInto(out, p); p += f.size }
                    out
                }
                runCatching { java.io.File(ctx.filesDir, "speaker_check.wav").writeBytes(Wav.encode(Pcm(all, Pcm.RATE))) }
                L.i("Speaker check finished: ${all.size / Pcm.RATE} s recorded")
                running = false
            }
        }, "autocall-speaker-check").start()
    }
}

// -------------------------------------------------------------- home screen

class MainActivity : AppCompatActivity() {
    private lateinit var cfg: Config
    private lateinit var setupList: LinearLayout
    private lateinit var callsList: LinearLayout
    private lateinit var logView: TextView
    private lateinit var testRow: Row
    private lateinit var checkRow: Row
    private lateinit var audioRow: Row
    private lateinit var ordersRow: Row
    private val ui = Handler(Looper.getMainLooper())
    private val onLog: () -> Unit = { ui.post { if (logView.visibility == View.VISIBLE) logView.text = L.snapshot(); renderActions() } }
    private val onCalls: () -> Unit = { ui.post { renderCalls() } }
    private val onOrders: () -> Unit = { ui.post { renderOrders(); renderStatus() } }
    private val refresh = object : Runnable {
        override fun run() {
            renderStatus(); renderActions()
            LineCheck.refresh(applicationContext) { ui.post { renderStatus() } }
            ui.postDelayed(this, 20_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyPreviewTheme()
        super.onCreate(savedInstanceState)
        cfg = Config(this)
        // Over USB only: "am start ... --es jc_speakercheck 1" (see SpeakerCheck).
        if (intent?.hasExtra("jc_speakercheck") == true) SpeakerCheck.run(applicationContext, cfg)
        setContentView(R.layout.activity_main)

        findViewById<MaterialToolbar>(R.id.toolbar).setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_settings -> startActivity(Intent(this, SettingsActivity::class.java))
                R.id.action_menu -> startActivity(Intent(this, MenuActivity::class.java))
                R.id.action_orders -> startActivity(Intent(this, OrdersActivity::class.java))
            }
            true
        }
        setupList = findViewById(R.id.setup_list)
        callsList = findViewById(R.id.calls)
        logView = findViewById(R.id.log)

        findViewById<View>(R.id.auto_row).setOnClickListener {
            cfg.autoAnswer = !cfg.autoAnswer
            renderStatus()
        }

        val actions = findViewById<LinearLayout>(R.id.actions)
        ordersRow = Row(actions, this).apply {
            icon.setImageResource(R.drawable.ic_receipt)
            title.text = getString(R.string.orders)
            chevron.visibility = View.VISIBLE
            view.setOnClickListener { startActivity(Intent(this@MainActivity, OrdersActivity::class.java)) }
        }
        testRow = Row(actions, this).apply {
            icon.setImageResource(R.drawable.ic_chat)
            title.text = "Test conversation"
            detail.text = testRowText()
            chevron.visibility = View.VISIBLE
            view.setOnClickListener { startTest() }
        }
        checkRow = Row(actions, this).apply {
            icon.setImageResource(R.drawable.ic_sync)
            title.text = "Check connections"
            view.setOnClickListener { checkConnections() }
        }
        audioRow = Row(actions, this).apply {
            icon.setImageResource(R.drawable.ic_graphic_eq)
            title.text = "Sound test (not the assistant)"
            view.setOnClickListener { toggleAudioCheck() }
        }

        val logToggle = findViewById<MaterialButton>(R.id.log_toggle)
        logToggle.setOnClickListener {
            val show = logView.visibility != View.VISIBLE
            logView.visibility = if (show) View.VISIBLE else View.GONE
            logView.text = if (show) L.snapshot() else ""
            logToggle.setText(if (show) R.string.hide_log else R.string.show_log)
        }

        val imported = runCatching { cfg.importFromFile(this) }.getOrElse { L.e("Settings import failed", it); -1 }
        if (imported > 0) L.i("Imported $imported settings from config.properties")
        prepareVoiceLines(this, cfg)
    }

    override fun onResume() {
        super.onResume()
        L.addListener(onLog)
        CallStore.addListener(onCalls)
        OrderStore.addListener(onOrders)
        MenuStore.addListener(onOrders)
        renderCalls()
        renderOrders()
        ui.post(refresh)
    }

    override fun onPause() {
        ui.removeCallbacks(refresh)
        L.removeListener(onLog)
        CallStore.removeListener(onCalls)
        OrderStore.removeListener(onOrders)
        MenuStore.removeListener(onOrders)
        super.onPause()
    }

    // ---------------------------------------------------------------- status

    private class Step(val done: Boolean, val title: String, val why: String, val action: String, val run: () -> Unit)

    private fun steps(): List<Step> {
        val missing = cfg.missing()
        val app = getString(R.string.app_name)
        val menuSize = MenuStore.get(this).items.size
        val settings = { startActivity(Intent(this, SettingsActivity::class.java)) }
        return listOf(
            Step(
                cfg.named, "1. Name your business",
                "Callers hear it in the greeting, and the assistant says it. Also set the opening hours, " +
                    "pickup or delivery, and how the assistant speaks.", "Open settings", settings
            ),
            Step(
                menuSize > 0, "2. Add your menu",
                "The assistant sells only what is on the menu, at the prices you enter. It is kept on this phone.",
                "Open the menu"
            ) { startActivity(Intent(this, MenuActivity::class.java)) },
            Step(
                missing.isEmpty(), "3. Add your API keys",
                "Still missing: ${missing.joinToString()}. Claude (Anthropic) takes the order; Sarvam hears and speaks. " +
                    "Keys stay on this phone only.", "Open settings", settings
            ),
            Step(
                isDefaultDialer(), "Make $app the default phone app",
                "Android lets only the default phone app answer calls. You can switch back to your usual phone app " +
                    "any time in Android settings, Apps, Default apps, Phone app.", "Make it the phone app"
            ) { requestDialerRole() },
            Step(
                permissionsGranted(), "Allow the microphone and calls",
                "Needed to hear the caller and to handle calls.", "Allow"
            ) { requestPermissions(NEEDED_PERMISSIONS, 7) },
            Step(
                accessibilityOn(), "Switch on \"${getString(R.string.a11y_label)}\"",
                "Android mutes the microphone for apps during a call unless they have an accessibility service " +
                    "switched on. This one does nothing else.", "Open accessibility settings"
            ) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            Step(
                Net.online(this), "Connect this phone to the internet",
                "Without it the assistant can neither hear nor speak, so calls just ring.", "Open network settings"
            ) { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) },
            Step(
                !cfg.speechCreditOut, "Add credit for the speech service",
                "Sarvam has stopped serving this account because its credit has run out, so calls are left to ring. " +
                    "Add credit on the Sarvam dashboard, then run Check connections.", "Check connections"
            ) { checkConnections() }
        )
    }

    private fun renderStatus() {
        val todo = steps().filter { !it.done }
        val statusIcon = findViewById<ImageView>(R.id.status_icon)
        val statusTitle = findViewById<TextView>(R.id.status_title)
        val statusDetail = findViewById<TextView>(R.id.status_detail)
        val hours = cfg.hours
        val delay = (cfg.answerDelayMs / 100) / 10.0
        when {
            todo.isNotEmpty() -> {
                statusIcon.show(R.drawable.ic_error, R.color.jc_error)
                statusTitle.text = "Not ready for calls"
                statusDetail.text = "${Fmt.things(todo.size)} fixing before the assistant can answer. Work down the list."
            }
            !cfg.autoAnswer -> {
                statusIcon.show(R.drawable.ic_remove_circle, R.color.jc_on_surface_variant)
                statusTitle.text = "Not answering calls"
                statusDetail.text = "Automatic answering is off. Calls ring and wait for a person."
            }
            hours != null && !hours.isOpenNow() -> {
                statusIcon.show(R.drawable.ic_check_circle, R.color.jc_on_surface_variant)
                statusTitle.text = "Closed right now"
                statusDetail.text = "Callers are told ${cfg.businessName} is open ${cfg.hoursText.trim()}, and no order is taken."
            }
            else -> {
                statusIcon.show(R.drawable.ic_check_circle, R.color.jc_tertiary)
                statusTitle.text = "Ready for calls"
                statusDetail.text = "The assistant answers after $delay seconds" +
                    (if (hours != null) ", ${cfg.hoursText.trim()}." else ", at any hour.") +
                    (if (cfg.hoursUnreadable) " The opening hours in settings could not be read." else "") +
                    when (LineCheck.direct) {
                        true -> if (cfg.directSpeak) " Calls use the direct line both ways: the assistant speaks into the call itself."
                        else " The caller is heard on the direct line; the assistant speaks through the loudspeaker, which callers may not hear."
                        false -> if (cfg.answerWithoutLine) " The direct-line helper is not running: calls use the loudspeaker and microphone, and callers may not hear the assistant."
                        else " The direct-line helper is not running, so the phone will ring and the assistant will NOT answer. Start the helper from the computer."
                        null -> ""
                    }
            }
        }

        setupList.removeAllViews()
        for (step in todo) {
            Row(setupList, this).apply {
                icon.show(R.drawable.ic_error, R.color.jc_error)
                title.text = step.title
                detail.text = step.why
                action.visibility = View.VISIBLE
                action.text = step.action
                action.setOnClickListener { step.run() }
                view.isClickable = false
                view.background = null
            }
        }

        findViewById<MaterialSwitch>(R.id.auto_switch).isChecked = cfg.autoAnswer
        findViewById<TextView>(R.id.auto_detail).text =
            if (cfg.autoAnswer) "The assistant picks up after $delay seconds." else "Calls ring and wait for a person."
    }

    private fun requestDialerRole() {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                @Suppress("DEPRECATION")
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER), 8)
            }
        } else {
            startActivity(
                Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                    .putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName)
            )
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        renderStatus()
    }

    // --------------------------------------------------------------- actions

    /** Says where an order confirmed in a test goes. Read afresh each time: the setting can change under the screen. */
    private fun testRowText() =
        if (cfg.testSendsToPos) "Talk to the assistant on this phone. No call is made. An order you confirm is saved in Orders, " +
            "marked as a test" + (if (cfg.posOn) ", and sent to the POS." else ".")
        else "Talk to the assistant on this phone. No call is made, and this is a practice run: an order you confirm is not saved."

    private fun renderActions() {
        if (!TestCall.running) testRow.detail.text = testRowText()
        checkRow.busy.visibility = if (Checks.busy) View.VISIBLE else View.GONE
        checkRow.detail.text = Checks.text ?: ("Makes sure the voice and Claude" + (if (cfg.posOn) ", and the POS," else "") + " can all be reached.")
        checkRow.detail.setTextColor(color(if (Checks.ok == false && !Checks.busy) R.color.jc_error else R.color.jc_on_surface_variant))
        checkRow.icon.show(
            if (Checks.ok == true && !Checks.busy) R.drawable.ic_check_circle else R.drawable.ic_sync,
            if (Checks.ok == true && !Checks.busy) R.color.jc_tertiary else R.color.jc_on_surface_variant
        )

        val armedUntil = CallService.echoArmedUntil
        val armed = armedUntil > System.currentTimeMillis()
        // Worded so that nobody takes this for switching the assistant on: while it is on,
        // the next call gets the beeps and not the assistant.
        audioRow.title.text = if (armed) "Sound test is ON: the assistant will NOT take the next call" else "Sound test (not the assistant)"
        audioRow.detail.text = when {
            armed -> "The next call before ${Fmt.time(armedUntil)} gets two beeps and the caller's own voice played back, " +
                "instead of the assistant. Tap to cancel and let the assistant answer."
            EchoCheck.lastSummary != null -> EchoCheck.lastSummary + " The assistant answers calls again."
            else -> "Only for checking the line. Turns the next call into two beeps and the caller's voice played back. " +
                "The assistant answers calls without this."
        }
        audioRow.icon.show(R.drawable.ic_graphic_eq, if (armed) R.color.jc_secondary else R.color.jc_on_surface_variant)
    }

    private fun startTest() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(NEEDED_PERMISSIONS, 7)
            return
        }
        val missing = cfg.missing()
        if (missing.isNotEmpty()) { snack("Add these in settings first: ${missing.joinToString()}"); return }
        if (MenuStore.get(this).items.isEmpty()) { snack("Add at least one item to the menu first."); return }
        if (!Net.online(this)) { snack("This phone has no internet connection."); return }
        if (CallUi.callActive && !CallUi.test) { snack("There is a call in progress."); return }
        TestCall.start(this, cfg)
        startActivity(Intent(this, InCallActivity::class.java))
    }

    private fun checkConnections() {
        if (Checks.busy) return
        Checks.run(applicationContext, cfg)
        renderActions()
    }

    private fun toggleAudioCheck() {
        if (CallService.echoArmedUntil > System.currentTimeMillis()) {
            CallService.echoArmedUntil = 0
            L.i("Call audio check cancelled")
            return
        }
        if (!isDefaultDialer()) { snack("Make ${getString(R.string.app_name)} the phone app first."); return }
        if (!permissionsGranted()) { requestPermissions(NEEDED_PERMISSIONS, 7); return }
        CallService.echoArmedUntil = System.currentTimeMillis() + 10 * 60 * 1000L
        EchoCheck.lastSummary = null
        L.i("Call audio check armed for 10 minutes. Call this phone from another phone now.")
        if (!accessibilityOn()) L.e("The accessibility service is off, so the microphone will probably be silent on the call.")
    }

    // ---------------------------------------------------------------- orders

    private fun renderOrders() {
        val today = OrderStore.book(this).today().filter { it.status != LocalOrder.CANCELLED }
        val open = today.count { it.status == LocalOrder.NEW }
        val callbacks = OrderStore.book(this).callbacks().count { !it.done }
        ordersRow.detail.text = when {
            today.isEmpty() && callbacks == 0 -> "No orders today yet."
            else -> listOfNotNull(
                "${today.size} today",
                if (open > 0) "$open still to make" else null,
                if (callbacks > 0) "$callbacks to call back" else null
            ).joinToString(", ") + "."
        }
        ordersRow.icon.show(
            R.drawable.ic_receipt,
            if (open > 0 || callbacks > 0) R.color.jc_secondary else R.color.jc_on_surface_variant
        )
    }

    // ---------------------------------------------------------- recent calls

    private fun renderCalls() {
        val calls = CallStore.list(this).take(20)
        findViewById<View>(R.id.calls_empty).visibility = if (calls.isEmpty()) View.VISIBLE else View.GONE
        callsList.removeAllViews()
        for (call in calls) {
            val row = layoutInflater.inflate(R.layout.row_call, callsList, false)
            val icon = row.findViewById<ImageView>(R.id.icon)
            when (call.outcome) {
                "order_placed" -> icon.show(R.drawable.ic_receipt, R.color.jc_tertiary)
                "order_failed" -> icon.show(R.drawable.ic_error, R.color.jc_error)
                else -> icon.show(R.drawable.ic_call, if (call.callback.isNotBlank()) R.color.jc_error else R.color.jc_on_surface_variant)
            }
            row.findViewById<TextView>(R.id.title).text = callTitle(call)
            // A caller who was promised a call back comes first: somebody has to ring them.
            val wantsCall = if (call.callback.isNotBlank()) "CALL BACK ${Fmt.number(call.number)}: ${call.callback}" else ""
            row.findViewById<TextView>(R.id.detail).text = when {
                call.outcome == "order_failed" && call.orderText.isNotBlank() -> "Not placed: ${call.orderText}"
                wantsCall.isNotEmpty() && call.orderText.isNotBlank() -> "$wantsCall  ·  ${call.orderText}"
                wantsCall.isNotEmpty() -> wantsCall
                call.orderText.isNotBlank() -> call.orderText
                else -> Fmt.outcome(call.outcome)
            }
            row.findViewById<TextView>(R.id.amount).apply {
                text = if (call.total > 0) Fmt.rupees(call.total) else ""
                visibility = if (call.total > 0) View.VISIBLE else View.GONE
            }
            row.findViewById<TextView>(R.id.time).text = Fmt.time(call.startedAt)
            row.setOnClickListener { showCall(call) }
            callsList.addView(row)
        }
    }

    private fun callTitle(call: CallRecord): String = when {
        call.customer.isNotBlank() && call.customer != "Guest" -> call.customer + if (call.test) " (test)" else ""
        call.test -> "Test conversation"
        else -> Fmt.number(call.number)
    }

    private fun showCall(call: CallRecord) {
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_call, null)
        view.findViewById<TextView>(R.id.title).text = callTitle(call)
        view.findViewById<TextView>(R.id.meta).text = listOfNotNull(
            if (call.test) null else Fmt.number(call.number),
            Fmt.dateTime(call.startedAt), Fmt.duration(call.durationSec), Fmt.outcome(call.outcome)
        ).joinToString("  ·  ")
        view.findViewById<TextView>(R.id.order).apply {
            val what = when {
                call.orderText.isBlank() -> call.summary
                call.outcome == "order_failed" ->
                    "The order could not be placed. The caller wanted: ${call.orderText} (${Fmt.rupees(call.total)})."
                else -> "${call.orderText}\n${Fmt.rupees(call.total)}"
            }
            text = if (call.callback.isBlank()) what
                else "The caller was told a staff member will call them back. Ring ${Fmt.number(call.number)} about: ${call.callback}\n\n$what".trim()
            visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        view.findViewById<TextView>(R.id.transcript).text = call.transcript.trim().replace("\n", "\n\n")
        sheet.setContentView(view)
        sheet.show()
    }
}

/** Whether the direct call line is there right now. Asked in the background, shown on the home screen. */
object LineCheck {
    @Volatile var direct: Boolean? = null
    private val asking = AtomicBoolean(false)

    fun refresh(ctx: Context, done: () -> Unit) {
        if (!asking.compareAndSet(false, true)) return
        Thread({
            val now = runCatching { DirectAudio.available(ctx) }.getOrDefault(false)
            val changed = now != direct
            direct = now
            asking.set(false)
            if (changed) done()
        }, "autocall-linecheck").start()
    }
}

/** The "Check connections" run. It outlives the screen, so leaving and coming back still shows the result. */
object Checks {
    @Volatile var busy = false
    @Volatile var ok: Boolean? = null
    @Volatile var text: String? = null

    fun run(ctx: Context, cfg: Config) {
        if (busy) return
        busy = true
        ok = null
        text = "Checking the menu…"
        Thread({
            val good = ArrayList<String>()
            val bad = ArrayList<String>()
            val menu = MenuStore.get(ctx)
            if (menu.items.isEmpty()) bad.add("The menu is empty: add items on the Menu screen.")
            else good.add("the menu (${menu.items.size} items)")
            if (cfg.posOn) try {
                text = "Checking the POS…"
                L.i("Checking the POS...")
                check(PosClient(cfg.posUrl, cfg.posKey).ping()) { "the POS rejected the key" }
                L.i("POS OK")
                good.add("the POS")
            } catch (e: Exception) { L.e("POS check failed", e); bad.add("The POS: ${e.message ?: "no answer"}. Orders are still saved on the phone.") }
            try {
                text = "Checking the voice…"
                L.i("Checking speech...")
                // Also stores the greeting and the other fixed lines on the phone, so they can
                // be spoken at once, and even if the speech service is unreachable mid-call.
                val lines = cfg.lines().all(cfg.greeting, cfg.businessName, cfg.hours, cfg.feminine)
                // One real request first: stored lines would otherwise hide a service that has
                // stopped answering, for instance because its credit has run out.
                SarvamClient(ctx, cfg).alive()
                val ready = SarvamClient(ctx, cfg).prepare(lines)
                // Lines are stored a sentence or two at a time, the way they are spoken.
                val wanted = lines.flatMap { Speech.split(it) }.distinct().size
                check(ready == wanted) { "only $ready of $wanted voice lines could be prepared" }
                L.i("Speech OK: $ready voice lines ready")
                good.add("the voice ($ready lines ready)")
            } catch (e: Exception) { L.e("Speech check failed", e); bad.add("The voice: ${e.message ?: "no answer"}.") }
            try {
                text = "Checking Claude…"
                L.i("Checking Claude (${cfg.claudeModel})...")
                val reply = OrderAgent(cfg.agentSettings(), menu, PracticeSink(), "check", null).ping()
                L.i("Claude OK: $reply")
                good.add("Claude")
            } catch (e: Exception) { L.e("Claude check failed", e); bad.add("Claude: ${e.message?.take(120) ?: "no answer"}.") }

            ok = bad.isEmpty()
            text = if (bad.isEmpty()) "All working: ${good.joinToString(", ")}."
            else "Not working. ${bad.joinToString(" ")}"
            busy = false
            L.i(if (bad.isEmpty()) "Connections check passed" else "Connections check found ${bad.size} problem(s)")
        }, "autocall-check").start()
    }
}

private val preparing = AtomicBoolean(false)

/** Gets the fixed voice lines onto the phone in the background, once the keys are there. */
private fun prepareVoiceLines(ctx: Context, cfg: Config) {
    if (cfg.sarvamKey.isBlank() || !Net.online(ctx) || !preparing.compareAndSet(false, true)) return
    val app = ctx.applicationContext
    Thread({
        try {
            SarvamClient(app, cfg).prepare(cfg.lines().all(cfg.greeting, cfg.businessName, cfg.hours, cfg.feminine))
        } finally {
            preparing.set(false)
        }
    }, "autocall-voice").start()
}

// ----------------------------------------------------------- settings screen

class SettingsActivity : AppCompatActivity() {
    private lateinit var cfg: Config
    private lateinit var form: LinearLayout
    private val savers = ArrayList<() -> Unit>()
    private lateinit var hoursLayout: TextInputLayout

    /** Picks a setup file to import (Backup section). */
    private val pickSetup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importSetup(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyPreviewTheme()
        super.onCreate(savedInstanceState)
        cfg = Config(this)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        form = findViewById(R.id.form)
        findViewById<MaterialButton>(R.id.save).setOnClickListener { save() }
        build()
    }

    private fun build() {
        form.removeAllViews()
        savers.clear()

        section("Business")
        text(
            "Business name", if (cfg.named) cfg.businessName else "",
            helper = "Said in the greeting and by the assistant."
        ) { cfg.businessName = it.ifBlank { Defaults.BUSINESS_NAME } }
        text(
            "What kind of business", cfg.businessType,
            helper = "A word or two, like cafe, bakery, pharmacy, kirana store."
        ) { cfg.businessType = it.ifBlank { Defaults.BUSINESS_TYPE } }
        hoursLayout = text(
            "Opening hours", cfg.hoursText,
            helper = "24-hour clock, like 10:00-22:00. Outside these hours callers are told when you open. " +
                "Leave empty to take orders at any hour."
        ) { cfg.hoursText = it }
        choice(
            "How the assistant speaks. Hinglish mixes Hindi and English words, as most callers do.",
            listOf(Style.HINGLISH to "Hinglish", Style.HINDI to "Hindi", Style.ENGLISH to "English"),
            cfg.style
        ) { cfg.style = it }
        text(
            "Greeting", cfg.stored(Config.K_GREETING), lines = 2,
            helper = "The first thing a caller hears. Empty uses a standard greeting with your business name."
        ) { cfg.greeting = it }
        text(
            "Extra instructions for the assistant", cfg.notes, lines = 4,
            helper = "Anything callers ask about that the menu does not say: your address, offers, " +
                "how long an order takes, what to suggest. Write it as you would tell a new staff member."
        ) { cfg.notes = it }

        section("Orders")
        switch("Customers can pick up", "They collect the order themselves.", cfg.pickup) { cfg.pickup = it }
        switch("You deliver", "The assistant asks where to deliver.", cfg.delivery) { cfg.delivery = it }
        text(
            "Where you deliver", cfg.deliveryArea, lines = 2,
            helper = "In your words, for the assistant: \"within 3 km of the shop\", \"only inside Green Park society\"."
        ) { cfg.deliveryArea = it }
        text(
            "Only these places (optional)", cfg.deliveryAreas, lines = 2,
            helper = "Comma separated. Floors of one building: Ground, 1-10, Basement 1. Or areas: Sector 14, Sector 15. " +
                "A caller anywhere else is offered pickup. Empty: anywhere the description above allows."
        ) { cfg.deliveryAreas = it }
        text("Smallest order, in rupees", cfg.minOrderTotal.toString(), number = true, helper = "0 for no minimum.") {
            it.toDoubleOrNull()?.let { n -> cfg.minOrderTotal = n.toLong() }
        }
        text(
            "Most of one item", cfg.maxQtyPerItem.toString(), number = true,
            helper = "A caller asking for more is told a staff member will call back."
        ) { it.toDoubleOrNull()?.let { n -> cfg.maxQtyPerItem = n.toInt() } }
        text("Largest order, in rupees", cfg.maxOrderTotal.toString(), number = true) {
            it.toDoubleOrNull()?.let { n -> cfg.maxOrderTotal = n.toLong() }
        }
        text("How customers pay", cfg.stored(Config.K_PAYMENT), helper = "Said when the order is placed. Empty: \"${Defaults.PAYMENT_NOTE}\".") {
            cfg.paymentNote = it
        }
        text(
            "Call-back line", cfg.stored(Config.K_CALLBACK_LINE), lines = 2,
            helper = "Said when the assistant cannot help and a staff member has to call the customer back. " +
                "Empty uses a standard line."
        ) { cfg.callbackLine = it }
        switch(
            "Save orders under the caller's number",
            "Off: the assistant always asks for a number to reach the customer.", cfg.useCallerNumber
        ) { cfg.useCallerNumber = it }
        switch(
            "Read back the last 4 digits",
            "The assistant says which number the order is saved under.", cfg.readBackNumber
        ) { cfg.readBackNumber = it }

        section("API keys")
        note("Keys are kept only in this app's private storage on this phone. They are never put in an export.")
        secret("Anthropic API key", cfg.anthropicKey) { cfg.anthropicKey = it }
        secret("Sarvam AI key", cfg.sarvamKey) { cfg.sarvamKey = it }

        section("POS sheet (optional)")
        note(
            "Not needed: the menu and orders live on this phone. With a POS sheet set up, you can import the menu " +
                "from it, and every order and call is copied to it too."
        )
        text("POS web app address", cfg.posUrl, helper = "Ends in /exec. Empty: no POS.", uri = true) { cfg.posUrl = it }
        secret("POS key", cfg.posKey) { cfg.posKey = it }
        if (cfg.posUrl.isNotBlank() || cfg.posKey.isNotBlank()) button("Disconnect the POS") {
            cfg.posUrl = ""
            cfg.posKey = ""
            build()
            snack("The POS is disconnected. Orders stay on the phone.")
        }

        section("Models")
        text("Claude model", cfg.stored(Config.K_CLAUDE_MODEL), helper = "Default ${Defaults.CLAUDE_MODEL}.") { cfg.claudeModel = it }
        text("Speech-to-text model", cfg.stored(Config.K_STT_MODEL), helper = "Sarvam. Default ${Defaults.STT_MODEL}.") { cfg.sttModel = it }
        text("Voice model", cfg.stored(Config.K_TTS_MODEL), helper = "Sarvam. Default ${Defaults.TTS_MODEL}.") { cfg.ttsModel = it }
        text(
            "Voice name", cfg.ttsSpeaker,
            helper = "Empty uses the standard voice, a man's (${Defaults.VOICE} for bulbul:v3, " +
                "${Defaults.VOICE_V4} for bulbul:v4 models)."
        ) { cfg.ttsSpeaker = it.lowercase() }
        speaksAs()
        text(
            "Speech language", cfg.stored(Config.K_LANGUAGE),
            helper = "Default ${Defaults.LANGUAGE}. For English callers, en-IN."
        ) { cfg.language = it }

        section("Calls")
        text("Seconds before answering", ((cfg.answerDelayMs / 100) / 10.0).toString(), number = true) {
            it.toDoubleOrNull()?.let { s -> cfg.answerDelayMs = (s * 1000).toLong() }
        }
        text("Longest call, in seconds", cfg.maxCallSeconds.toString(), number = true) {
            it.toDoubleOrNull()?.let { s -> cfg.maxCallSeconds = s.toInt() }
        }
        switch(
            "Test orders are saved",
            "Off: an order confirmed in a test conversation is a practice run and is not saved.", cfg.testSendsToPos
        ) { cfg.testSendsToPos = it }

        section("Backup")
        note(
            "Copy your setup (settings and menu, never the keys) to a file, to keep or to set up another phone. " +
                "Save first: the export holds what is saved."
        )
        button("Export setup") { exportSetup() }
        button("Import a setup file") { pickSetup.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
        button("Import config.properties") { importFile() }
    }

    /** A line of explanation under a section title. */
    private fun note(textValue: String) {
        val view = TextView(this).apply {
            text = textValue
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(color(R.color.jc_on_surface_variant))
        }
        form.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    private fun button(label: String, run: () -> Unit) {
        val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = label
            stateListAnimator = AnimatorInflater.loadStateListAnimator(context, R.animator.press)
            setOnClickListener { run() }
        }
        form.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
    }

    /** An on/off setting: a title, a line of detail, and a switch. Saved with the rest. */
    private fun switch(title: String, detail: String, value: Boolean, save: (Boolean) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
        })
        texts.addView(TextView(this).apply {
            text = detail
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(color(R.color.jc_on_surface_variant))
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = MaterialSwitch(this).apply { isChecked = value }
        row.addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(16) })
        row.setOnClickListener { sw.toggle() }
        form.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        savers.add { save(sw.isChecked) }
    }

    /** One of a few choices, as a row of buttons. */
    private fun choice(label: String, choices: List<Pair<String, String>>, current: String, save: (String) -> Unit) {
        val caption = TextView(this).apply {
            text = label
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(color(R.color.jc_on_surface_variant))
        }
        form.addView(caption, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
        val group = MaterialButtonToggleGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        val ids = HashMap<Int, String>()
        for ((value, name) in choices) {
            val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                id = View.generateViewId()
                this.text = name
                stateListAnimator = null
            }
            ids[b.id] = value
            group.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val start = ids.entries.firstOrNull { it.value == current } ?: ids.entries.first { it.value == choices.first().first }
        group.check(start.key)
        form.addView(group, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        savers.add { save(ids[group.checkedButtonId] ?: choices.first().first) }
    }

    /**
     * Hindi verbs differ for a man and a woman, so the assistant's wording has to match
     * the voice. It follows the voice name unless this says otherwise.
     */
    private fun speaksAs() {
        val current = cfg.speaksAs.trim().lowercase().let { if (it == "man" || it == "woman") it else "auto" }
        choice(
            "Hindi is worded differently for a man and a woman. Auto follows the voice name.",
            listOf("auto" to "Auto", "man" to "Man", "woman" to "Woman"), current
        ) { cfg.speaksAs = it }
    }

    /** Writes the setup (no keys) to a file and offers it to another app: Drive, mail, WhatsApp. */
    private fun exportSetup() {
        try {
            val json = SetupFile.build(cfg.exportSettings(), MenuStore.get(this)).toString(2)
            val dir = java.io.File(cacheDir, "exports").apply { mkdirs() }
            val file = java.io.File(dir, "autocall-setup.json")
            file.writeText(json)
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType("application/json")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, "Autocall setup")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, "Export setup"))
            L.i("Setup exported (no keys)")
        } catch (e: Exception) {
            L.e("Export failed", e)
            snack("Could not export: ${e.message}")
        }
    }

    private fun importSetup(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?: throw IllegalArgumentException("The file could not be opened.")
            val parsed = SetupFile.parse(text)
            val n = cfg.importSettings(parsed.settings)
            val menu = parsed.menu
            if (menu != null && menu.all.isNotEmpty()) MenuStore.save(this, menu)
            L.i("Imported a setup file: $n settings" + (if (menu != null) ", ${menu.all.size} menu items" else ""))
            build()
            snack("Imported $n settings" + (if (menu != null) " and ${menu.all.size} menu items." else ".") + " Keys are not in setup files: add them here.")
        } catch (e: Exception) {
            L.e("Setup import failed", e)
            snack(e.message ?: "Could not import that file.")
        }
    }

    private fun section(title: String) {
        val view = TextView(this).apply {
            text = title
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            setTextColor(color(R.color.jc_secondary))
        }
        form.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(if (form.childCount == 0) 8 else 32)
        })
    }

    private fun field(label: String, helper: String?): Pair<TextInputLayout, TextInputEditText> {
        val layout = TextInputLayout(this).apply {
            hint = label
            if (helper != null) helperText = helper
        }
        val edit = TextInputEditText(layout.context)
        layout.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        form.addView(layout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })
        return layout to edit
    }

    private fun text(
        label: String, value: String, helper: String? = null, lines: Int = 1,
        number: Boolean = false, uri: Boolean = false, save: (String) -> Unit
    ): TextInputLayout {
        val (layout, edit) = field(label, helper)
        edit.setText(value)
        edit.inputType = when {
            number -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            uri -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            lines > 1 -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        if (lines > 1) edit.minLines = lines
        savers.add { save(edit.text?.toString().orEmpty().trim()) }
        return layout
    }

    /** A key is never shown again once saved; typing in the box replaces it. */
    private fun secret(label: String, value: String, save: (String) -> Unit) {
        val (layout, edit) = field(label, if (value.isNotBlank()) "Saved. Type here to replace it." else "Not set yet.")
        layout.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        savers.add {
            val typed = edit.text?.toString().orEmpty().trim()
            if (typed.isNotEmpty()) {
                save(typed)
                edit.setText("")
                layout.helperText = "Saved. Type here to replace it."
            }
        }
    }

    private fun save() {
        savers.forEach { it() }
        hoursLayout.error = if (cfg.hoursUnreadable) "Could not read this. Write it like 10:00-22:00." else null
        L.i("Settings saved")
        prepareVoiceLines(this, cfg)
        snack(if (cfg.hoursUnreadable) "Saved, but the opening hours need fixing." else "Saved")
    }

    private fun importFile() {
        val n = runCatching { cfg.importFromFile(this) }.getOrElse { L.e("Settings import failed", it); -1 }
        if (n > 0) {
            L.i("Imported $n settings from config.properties")
            build()
            snack("Imported $n settings.")
        } else {
            snack("No config.properties file was found in ${getExternalFilesDir(null)}")
        }
    }
}

// ------------------------------------------------------------- call screen

/** A call in progress, or a test conversation: who, what the assistant is doing, and what is being said. */
class InCallActivity : AppCompatActivity() {
    private lateinit var who: TextView
    private lateinit var sub: TextView
    private lateinit var phase: TextView
    private lateinit var hint: TextView
    private lateinit var bubbles: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var secondary: MaterialButton
    private lateinit var hangup: MaterialButton
    private var shown = 0
    private val ui = Handler(Looper.getMainLooper())
    private val listener: () -> Unit = { ui.post { render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Always dark: the screen has to stay lit for the whole call, in a place where
        // nobody is meant to be looking at it.
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        // The screen stays on so the app keeps microphone access for the whole call.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(R.layout.activity_call)
        who = findViewById(R.id.who)
        sub = findViewById(R.id.sub)
        phase = findViewById(R.id.phase)
        hint = findViewById(R.id.hint)
        bubbles = findViewById(R.id.bubbles)
        scroll = findViewById(R.id.scroll)
        secondary = findViewById(R.id.secondary)
        hangup = findViewById(R.id.hangup)
        findViewById<LevelLine>(R.id.level).source = { CallUi.level }

        secondary.setOnClickListener { onSecondary() }
        hangup.setOnClickListener { onHangup() }
    }

    private fun onSecondary() {
        if (CallUi.test) {
            if (!CallUi.callActive) { TestCall.start(this, Config(this)); shown = 0; bubbles.removeAllViews() }
            return
        }
        val svc = CallService.instance ?: return
        when {
            CallUi.agentActive -> svc.takeOver()
            CallUi.status.startsWith("Ringing") -> svc.answerByHand()
            else -> svc.toggleSpeaker()
        }
    }

    private fun onHangup() {
        when {
            CallUi.test && CallUi.callActive -> TestCall.stop()
            CallUi.test -> finish()
            else -> CallService.instance?.hangUp() ?: finish()
        }
    }

    override fun onStart() {
        super.onStart()
        CallUi.addListener(listener)
        render()
    }

    override fun onStop() {
        CallUi.removeListener(listener)
        super.onStop()
    }

    private fun render() {
        val test = CallUi.test
        val active = CallUi.callActive
        val ringing = CallUi.status.startsWith("Ringing")

        who.text = if (test) "Test conversation" else Fmt.number(CallUi.number)
        sub.text = when {
            test && active -> "On this phone. No call is being made."
            test -> CallUi.status
            else -> CallUi.status
        }
        phase.text = when {
            !active -> "Ended"
            ringing -> "Ringing"
            CallUi.agentActive -> CallUi.phase.substringBefore(':').ifBlank { "Starting" }
            else -> "On call"
        }
        hint.text = when {
            test && active && CallUi.phase == "Listening" -> "Speak now. The line above moves when the phone hears you."
            test && active && CallUi.openMic && CallUi.phase == "Speaking" -> "Talk over the assistant whenever you like. It stops and listens."
            test && active && CallUi.phase == "Speaking" -> "Wait for the assistant to finish, then speak."
            test && active -> "One moment."
            test -> if (Config(this).testSendsToPos) "Anything you confirmed as an order is on the POS, marked with the test number."
            else "This was a practice run. Nothing was sent to the POS."
            CallUi.agentActive -> "The assistant is taking this call. Take over to speak to the caller yourself, on the earpiece."
            else -> ""
        }
        hint.visibility = if (hint.text.isNullOrEmpty()) View.GONE else View.VISIBLE

        val lines = CallUi.lines()
        if (lines.size < shown) { bubbles.removeAllViews(); shown = 0 }
        while (shown < lines.size) {
            addBubble(lines[shown].first, lines[shown].second)
            shown++
        }

        when {
            test && active -> { secondary.visibility = View.GONE; hangup.text = "End test" }
            test -> { secondary.visibility = View.VISIBLE; secondary.text = "Start again"; hangup.text = "Close" }
            ringing -> { secondary.visibility = View.VISIBLE; secondary.text = "Answer myself"; hangup.text = "Decline" }
            CallUi.agentActive -> { secondary.visibility = View.VISIBLE; secondary.text = "Take over"; hangup.text = "Hang up" }
            else -> {
                secondary.visibility = View.VISIBLE
                secondary.text = if (CallUi.speakerOn) "Speaker off" else "Speaker on"
                hangup.text = "Hang up"
            }
        }
        // Red means "this ends a call". Closing a finished test is an ordinary action.
        val ending = !(test && !active)
        if (ending) hangup.setIconResource(R.drawable.ic_call_end) else hangup.icon = null
        hangup.backgroundTintList = ColorStateList.valueOf(color(if (ending) R.color.jc_hangup else R.color.jc_primary))
        val onButton = ColorStateList.valueOf(color(if (ending) R.color.jc_on_hangup else R.color.jc_on_primary))
        hangup.setTextColor(onButton)
        hangup.iconTint = onButton

        // A finished phone call clears itself; a finished test stays up to be read.
        if (!active && !test) ui.postDelayed({ if (!CallUi.callActive && !isFinishing) finish() }, 2500)
    }

    private fun addBubble(speaker: String, text: String) {
        val mine = speaker == "Agent"
        val bubble = TextView(this).apply {
            this.text = text
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
            setTextColor(color(if (mine) R.color.jc_on_surface else R.color.jc_on_secondary_container))
            setBackgroundResource(if (mine) R.drawable.bubble_agent else R.drawable.bubble_caller)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setLineSpacing(0f, 1.15f)
            contentDescription = (if (mine) "Assistant: " else "Caller: ") + text
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (mine) Gravity.START else Gravity.END
            topMargin = dp(if (bubbles.childCount == 0) 0 else 10)
            // Leaves a margin on the far side, so it is plain at a glance who said what.
            if (mine) marginEnd = dp(44) else marginStart = dp(44)
        }
        bubbles.addView(bubble, lp)
        // New lines rise into place. Android's own "remove animations" setting turns this off.
        bubble.alpha = 0f
        bubble.translationY = dp(8).toFloat()
        bubble.animate().alpha(1f).translationY(0f).setDuration(220).setInterpolator(DecelerateInterpolator(2f)).start()
        scroll.post { scroll.smoothScrollTo(0, bubbles.bottom) }
    }
}

// --------------------------------------------------------------- dial screen

/** Minimal dial pad. Android requires the default phone app to be able to place calls. */
class DialActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_dial)
        val number = findViewById<TextInputEditText>(R.id.number)
        number.setText(intent?.data?.schemeSpecificPart.orEmpty())
        findViewById<MaterialButton>(R.id.call).setOnClickListener {
            val n = number.text?.toString().orEmpty().trim()
            if (n.isEmpty()) return@setOnClickListener
            if (checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.CALL_PHONE), 3)
                return@setOnClickListener
            }
            try {
                (getSystemService(Context.TELECOM_SERVICE) as TelecomManager)
                    .placeCall(Uri.fromParts("tel", n, null), Bundle())
                finish()
            } catch (e: SecurityException) {
                snack("Calling is not allowed: ${e.message}")
            }
        }
        findViewById<MaterialButton>(R.id.open_app).setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }
    }
}
