package com.autocall.phone

import android.content.Context
import android.util.Log
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** In-memory log shown on the main screen. Never pass secrets to it. */
object L {
    private const val MAX_LINES = 400
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun i(msg: String) {
        Log.i("Autocall", msg)
        add(msg)
    }

    /** Measurements for whoever is tuning the app over USB. Not shown on the phone. */
    fun d(msg: String) {
        Log.d("Autocall", msg)
    }

    fun e(msg: String, t: Throwable? = null) {
        Log.e("Autocall", msg, t)
        add("ERROR: $msg" + (t?.let { " (${it.javaClass.simpleName}: ${it.message})" } ?: ""))
    }

    private fun add(msg: String) {
        synchronized(lines) {
            lines.addLast("${fmt.format(Date())}  $msg")
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        listeners.forEach { runCatching { it() } }
    }

    fun snapshot(): String = synchronized(lines) { lines.joinToString("\n") }
    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
}

/**
 * Settings, stored in the app's private preferences (file "autocall"). Everything the
 * business sets up lives here or in the phone's own files (menu, orders): nothing needs
 * a server. The same keys are used in config.properties and in a settings export.
 */
class Config(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun s(key: String, def: String) = p.getString(key, def) ?: def
    private fun put(key: String, value: String) = p.edit().putString(key, value.trim()).apply()
    private fun flag(key: String, def: Boolean) = s(key, def.toString()).equals("true", ignoreCase = true)
    private fun setFlag(key: String, v: Boolean) = put(key, v.toString())

    /** What is saved for [key], empty if nothing is (the setting then uses its default). */
    fun stored(key: String): String = s(key, "")

    // ---- keys, entered on the phone and never exported
    var anthropicKey: String get() = s(K_ANTHROPIC_KEY, ""); set(v) = put(K_ANTHROPIC_KEY, v)
    var sarvamKey: String get() = s(K_SARVAM_KEY, ""); set(v) = put(K_SARVAM_KEY, v)
    /** Optional: a Google Apps Script POS to import the menu from and copy orders to. */
    var posUrl: String get() = s(K_POS_URL, ""); set(v) = put(K_POS_URL, v)
    var posKey: String get() = s(K_POS_KEY, ""); set(v) = put(K_POS_KEY, v)
    val posOn: Boolean get() = posUrl.isNotBlank() && posKey.isNotBlank()

    // ---- the business
    var businessName: String get() = s(K_NAME, Defaults.BUSINESS_NAME); set(v) = put(K_NAME, v)
    var businessType: String get() = s(K_TYPE, Defaults.BUSINESS_TYPE); set(v) = put(K_TYPE, v)
    /** True once the owner has given the business a name of its own. */
    val named: Boolean get() = businessName.isNotBlank() && businessName != Defaults.BUSINESS_NAME
    var style: String get() = Style.of(s(K_STYLE, Style.HINGLISH)); set(v) = put(K_STYLE, Style.of(v))
    var greeting: String
        get() = s(K_GREETING, "").ifBlank {
            val hello = if (style == Style.ENGLISH) Defaults.GREETING_ENGLISH else Defaults.GREETING
            if (named) hello.replaceFirst("Hello!", "Hello, $businessName!") else hello
        }
        set(v) = put(K_GREETING, v)
    /** Extra instructions for the assistant: anything callers ask about that the menu does not say. */
    var notes: String get() = s(K_NOTES, ""); set(v) = put(K_NOTES, v)

    /** Opening hours such as "10:00-22:00". Blank: the assistant takes orders at any time. */
    var hoursText: String get() = s(K_HOURS, ""); set(v) = put(K_HOURS, v)
    val hours: Hours? get() = Hours.parse(hoursText)
    val hoursUnreadable: Boolean get() = hoursText.isNotBlank() && hours == null

    // ---- orders
    var pickup: Boolean get() = flag(K_PICKUP, true); set(v) = setFlag(K_PICKUP, v)
    var delivery: Boolean get() = flag(K_DELIVERY, false); set(v) = setFlag(K_DELIVERY, v)
    var deliveryArea: String get() = s(K_DELIVERY_AREA, ""); set(v) = put(K_DELIVERY_AREA, v)
    /** The only places delivered to, comma separated ("Ground, 1-10, Basement 1"). Empty: anywhere in the delivery area. */
    var deliveryAreas: String get() = s(K_DELIVERY_AREAS, ""); set(v) = put(K_DELIVERY_AREAS, v)
    var minOrderTotal: Long
        get() = s(K_MIN_TOTAL, "0").toLongOrNull()?.coerceIn(0, 100000) ?: 0
        set(v) = put(K_MIN_TOTAL, v.toString())
    var maxQtyPerItem: Int
        get() = s(K_MAX_QTY, "50").toIntOrNull()?.coerceIn(1, 500) ?: 50
        set(v) = put(K_MAX_QTY, v.toString())
    var maxOrderTotal: Long
        get() = s(K_MAX_TOTAL, "5000").toLongOrNull()?.coerceIn(100, 1000000) ?: 5000
        set(v) = put(K_MAX_TOTAL, v.toString())
    var paymentNote: String
        get() = s(K_PAYMENT, "").ifBlank { if (style == Style.ENGLISH) Defaults.PAYMENT_NOTE_ENGLISH else Defaults.PAYMENT_NOTE }
        set(v) = put(K_PAYMENT, v)
    var callbackLine: String
        get() = s(K_CALLBACK_LINE, "").ifBlank { if (style == Style.ENGLISH) Defaults.CALLBACK_LINE_ENGLISH else Defaults.CALLBACK_LINE }
        set(v) = put(K_CALLBACK_LINE, v)
    var useCallerNumber: Boolean get() = flag(K_USE_CALLER_NUMBER, true); set(v) = setFlag(K_USE_CALLER_NUMBER, v)
    var readBackNumber: Boolean get() = flag(K_READ_BACK_NUMBER, true); set(v) = setFlag(K_READ_BACK_NUMBER, v)

    fun agentSettings() = AgentSettings(
        apiKey = anthropicKey, model = claudeModel, businessName = businessName, businessType = businessType,
        notes = notes, maxQtyPerItem = maxQtyPerItem, maxOrderTotal = maxOrderTotal, minOrderTotal = minOrderTotal,
        feminine = feminine, style = style, hoursText = hoursText, pickup = pickup, delivery = delivery,
        deliveryArea = deliveryArea, deliveryAreas = Areas.parse(deliveryAreas), paymentNote = paymentNote,
        callbackLine = callbackLine, useCallerNumber = useCallerNumber, readBackNumber = readBackNumber
    )

    /** The fixed lines in this business's style. */
    fun lines() = Lines(style == Style.ENGLISH, callbackLine)

    // ---- models and voice
    var claudeModel: String get() = s(K_CLAUDE_MODEL, "").ifBlank { Defaults.CLAUDE_MODEL }; set(v) = put(K_CLAUDE_MODEL, v)
    var sttModel: String get() = s(K_STT_MODEL, "").ifBlank { Defaults.STT_MODEL }; set(v) = put(K_STT_MODEL, v)
    var ttsModel: String get() = s(K_TTS_MODEL, "").ifBlank { Defaults.TTS_MODEL }; set(v) = put(K_TTS_MODEL, v)
    /** Empty means the standard voice below, which was picked because it is made for Hindi mixed with English. */
    var ttsSpeaker: String get() = s(K_TTS_SPEAKER, ""); set(v) = put(K_TTS_SPEAKER, v)
    /**
     * The voice to ask for. Each voice model has its own voices (plain names like "sunny"
     * for bulbul:v3, names like "sunny_enhi_customer" for bulbul:v4-flash), and asking a
     * model for the other kind is refused, so a name of the wrong kind falls back to the
     * model's standard voice.
     */
    val voice: String
        get() {
            val v4 = ttsModel.contains("v4")
            val standard = if (v4) Defaults.VOICE_V4 else Defaults.VOICE
            val chosen = ttsSpeaker
            return if (chosen.isNotBlank() && chosen.contains('_') == v4) chosen else standard
        }
    /** "auto" follows the voice name; "man" or "woman" overrides it. Decides the assistant's Hindi grammar. */
    var speaksAs: String get() = s(K_SPEAKS_AS, "auto"); set(v) = put(K_SPEAKS_AS, v)
    val feminine: Boolean get() = Voice.isFeminine(voice, speaksAs)
    /** Speech language code for speech-to-text and the voice. English style suits "en-IN". */
    var language: String get() = s(K_LANGUAGE, "").ifBlank { Defaults.LANGUAGE }; set(v) = put(K_LANGUAGE, v)

    // ---- the call line
    /**
     * With the direct-line helper running, the caller is always heard on the direct line,
     * and the assistant speaks on it too: its voice goes into the call itself, not out of
     * the loudspeaker. (Out of the loudspeaker callers cannot hear it on some phones: the
     * phone's echo cancelling takes its own loudspeaker's sound out of the call.)
     */
    var directSpeak: Boolean get() = flag(K_DIRECT_SPEAK, true); set(v) = setFlag(K_DIRECT_SPEAK, v)

    /**
     * Whether the assistant answers when the direct line is not there (the helper is not
     * running, as after the phone restarts). It then has only the loudspeaker to speak
     * through, which callers on some phones cannot hear, so by default the phone just rings.
     */
    var answerWithoutLine: Boolean get() = flag(K_ANSWER_WITHOUT_LINE, false); set(v) = setFlag(K_ANSWER_WITHOUT_LINE, v)

    /**
     * Whether the phone's own microphone is muted while the assistant is on the direct
     * line, so that nothing said in the room reaches the caller.
     */
    var muteRoom: Boolean get() = flag(K_MUTE_ROOM, false); set(v) = setFlag(K_MUTE_ROOM, v)

    /**
     * Whether an order confirmed in a test conversation is saved (marked as a test, and sent
     * to the POS if one is set). With this off the test is a practice run: everything works
     * as on a call, and the order goes nowhere. Real calls are never affected.
     */
    var testSendsToPos: Boolean
        get() = !s(K_TEST_POS, "true").equals("false", ignoreCase = true)
        set(v) = put(K_TEST_POS, v.toString())

    var autoAnswer: Boolean get() = flag(K_AUTO_ANSWER, true); set(v) = setFlag(K_AUTO_ANSWER, v)
    var answerDelayMs: Long
        get() = s(K_ANSWER_DELAY, "1500").toLongOrNull()?.coerceIn(0, 20000) ?: 1500
        set(v) = put(K_ANSWER_DELAY, v.toString())
    var maxCallSeconds: Int
        get() = s(K_MAX_CALL, "300").toIntOrNull()?.coerceIn(30, 1800) ?: 300
        set(v) = put(K_MAX_CALL, v.toString())

    /**
     * True once the speech service has refused a request because its credit has run out.
     * Until credit is added the assistant can neither hear nor speak, so it does not
     * answer calls: the phone rings and a person picks it up. Cleared by the next
     * request that goes through.
     */
    var speechCreditOut: Boolean
        get() = p.getBoolean(K_CREDIT_OUT, false)
        set(v) { if (v != speechCreditOut) p.edit().putBoolean(K_CREDIT_OUT, v).apply() }

    /** The keys still to be entered before the assistant can answer. The POS is optional. */
    fun missing(): List<String> = buildList {
        if (anthropicKey.isBlank()) add("Anthropic key")
        if (sarvamKey.isBlank()) add("Sarvam key")
    }

    /**
     * Reads config.properties from the app's private or external files folder, stores every known key,
     * then deletes the file so keys do not sit on shared storage. Returns how many
     * values were imported, or -1 if there was no file.
     */
    fun importFromFile(ctx: Context): Int {
        val file = listOfNotNull(ctx.filesDir, ctx.getExternalFilesDir(null))
            .map { File(it, "config.properties") }
            .firstOrNull { it.exists() } ?: return -1
        val props = Properties()
        file.inputStream().use { props.load(InputStreamReader(it, Charsets.UTF_8)) }
        val values = HashMap<String, String>()
        for (key in ALL_KEYS) props.getProperty(key)?.let { values[key] = it }
        val n = putAll(values)
        file.delete()
        return n
    }

    private fun putAll(values: Map<String, String>): Int {
        var n = 0
        val edit = p.edit()
        for ((key, raw) in values) {
            if (key !in ALL_KEYS) continue
            val v = raw.trim()
            if (v.startsWith("PASTE_")) continue
            // A blank in a file clears a setting, but never a key that is already entered.
            if (v.isEmpty() && key in SECRET_KEYS) continue
            edit.putString(key, v)
            n++
        }
        edit.apply()
        return n
    }

    /** Every setting that is not a secret, for copying a setup to another phone. */
    fun exportSettings(): Map<String, String> =
        ALL_KEYS.filter { it !in SECRET_KEYS }.mapNotNull { k -> p.getString(k, null)?.let { k to it } }.toMap()

    /** Takes in settings from an export. Secret keys in it, if anyone added them by hand, are ignored. */
    fun importSettings(values: Map<String, String>): Int = putAll(values.filterKeys { it !in SECRET_KEYS })

    companion object {
        const val PREFS = "autocall"
        const val K_POS_URL = "pos.url"
        const val K_POS_KEY = "pos.key"
        const val K_ANTHROPIC_KEY = "anthropic.key"
        const val K_SARVAM_KEY = "sarvam.key"
        const val K_NAME = "business.name"
        const val K_TYPE = "business.type"
        const val K_STYLE = "agent.style"
        const val K_GREETING = "agent.greeting"
        const val K_NOTES = "agent.notes"
        const val K_HOURS = "business.hours"
        const val K_PICKUP = "order.pickup"
        const val K_DELIVERY = "order.delivery"
        const val K_DELIVERY_AREA = "delivery.area"
        const val K_DELIVERY_AREAS = "delivery.allowed"
        const val K_MIN_TOTAL = "order.minTotal"
        const val K_MAX_QTY = "order.maxQtyPerItem"
        const val K_MAX_TOTAL = "order.maxTotal"
        const val K_PAYMENT = "order.paymentNote"
        const val K_CALLBACK_LINE = "agent.callbackLine"
        const val K_USE_CALLER_NUMBER = "order.useCallerNumber"
        const val K_READ_BACK_NUMBER = "order.readBackNumber"
        const val K_CLAUDE_MODEL = "claude.model"
        const val K_STT_MODEL = "stt.model"
        const val K_CREDIT_OUT = "speech.creditOut"
        const val K_TTS_MODEL = "tts.model"
        const val K_TTS_SPEAKER = "tts.speaker"
        const val K_LANGUAGE = "speech.language"
        const val K_AUTO_ANSWER = "call.autoAnswer"
        const val K_ANSWER_DELAY = "call.answerDelayMs"
        const val K_MAX_CALL = "call.maxSeconds"
        const val K_SPEAKS_AS = "agent.speaksAs"
        const val K_DIRECT_SPEAK = "call.directSpeak"
        const val K_ANSWER_WITHOUT_LINE = "call.answerWithoutLine"
        const val K_MUTE_ROOM = "call.muteRoomMic"
        const val K_TEST_POS = "test.sendToPos"

        /** Never written to an export, and never read from one. */
        val SECRET_KEYS = setOf(K_ANTHROPIC_KEY, K_SARVAM_KEY, K_POS_KEY, K_POS_URL)

        val ALL_KEYS = listOf(
            K_POS_URL, K_POS_KEY, K_ANTHROPIC_KEY, K_SARVAM_KEY, K_NAME, K_TYPE, K_STYLE, K_GREETING, K_NOTES, K_HOURS,
            K_PICKUP, K_DELIVERY, K_DELIVERY_AREA, K_DELIVERY_AREAS, K_MIN_TOTAL, K_MAX_QTY, K_MAX_TOTAL, K_PAYMENT,
            K_CALLBACK_LINE, K_USE_CALLER_NUMBER, K_READ_BACK_NUMBER, K_CLAUDE_MODEL, K_STT_MODEL, K_TTS_MODEL,
            K_TTS_SPEAKER, K_LANGUAGE, K_AUTO_ANSWER, K_ANSWER_DELAY, K_MAX_CALL, K_SPEAKS_AS, K_DIRECT_SPEAK,
            K_TEST_POS, K_ANSWER_WITHOUT_LINE, K_MUTE_ROOM
        )
    }
}

/**
 * A setup file: the settings without any key, and the menu. Written by "Export setup",
 * read by "Import setup", so a business can be set up once and copied to another phone.
 */
object SetupFile {
    const val FORMAT = "autocall-setup"
    const val VERSION = 1

    fun build(settings: Map<String, String>, menu: Menu?, savedAt: Long = System.currentTimeMillis()): JSONObject =
        JSONObject().put("format", FORMAT).put("version", VERSION).put("savedAt", savedAt)
            .put("settings", JSONObject().apply { for ((k, v) in settings) if (k !in Config.SECRET_KEYS) put(k, v) })
            .apply { if (menu != null) put("menu", menu.toJson()) }

    class Parsed(val settings: Map<String, String>, val menu: Menu?)

    /** Throws IllegalArgumentException with a message for the owner if the text is not a setup file. */
    fun parse(text: String): Parsed {
        val o = runCatching { JSONObject(text) }.getOrElse { throw IllegalArgumentException("This is not a setup file (not JSON).") }
        if (o.optString("format") != FORMAT) throw IllegalArgumentException("This is not an Autocall setup file.")
        val s = o.optJSONObject("settings") ?: JSONObject()
        val settings = HashMap<String, String>()
        for (k in s.keys()) if (k in Config.ALL_KEYS && k !in Config.SECRET_KEYS) settings[k] = s.optString(k)
        val menu = o.optJSONArray("menu")?.let { Menu.fromJson(it) }
        return Parsed(settings, menu)
    }
}
