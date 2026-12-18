package com.autocall.phone

/**
 * Everything about the business that the assistant works from. Plain data, so the
 * agent and its checks also run in tests without Android. On the phone it is filled
 * from [Config], which keeps it in the app's private preferences.
 */
data class AgentSettings(
    val apiKey: String,
    val model: String,
    val businessName: String = Defaults.BUSINESS_NAME,
    /** Free text such as "cafe", "bakery", "pharmacy". Used only to describe the business to the assistant. */
    val businessType: String = Defaults.BUSINESS_TYPE,
    /** Extra instructions from the owner: anything callers ask about that the menu does not say. */
    val notes: String = "",
    /** More than this many of one item is not taken on the phone. */
    val maxQtyPerItem: Int = 50,
    /** Orders above this amount are not taken on the phone. */
    val maxOrderTotal: Long = 5000,
    /** Orders below this amount are not taken (0: no minimum). */
    val minOrderTotal: Long = 0,
    /**
     * Hindi verbs carry the speaker's gender ("कर रहा हूँ" for a man, "कर रही हूँ" for a
     * woman), so the words have to match the voice that says them.
     */
    val feminine: Boolean = false,
    /** How the assistant speaks: [Style.HINGLISH] (default), [Style.HINDI] or [Style.ENGLISH]. */
    val style: String = Style.HINGLISH,
    /** Opening hours as the owner wrote them, for answering "when are you open?". */
    val hoursText: String = "",
    /** Customers may collect the order themselves. */
    val pickup: Boolean = true,
    /** The business delivers. */
    val delivery: Boolean = false,
    /** Where it delivers, in the owner's words: "within 3 km", "inside Tower B". */
    val deliveryArea: String = "",
    /**
     * The only places it delivers to, if the owner listed them ("Ground, 1-10, Basement 1",
     * "Sector 14, Sector 15"). Empty: anywhere the description allows.
     */
    val deliveryAreas: List<String> = emptyList(),
    /** How customers pay, said in the closing line: "cash or UPI on delivery or at pickup". */
    val paymentNote: String = Defaults.PAYMENT_NOTE,
    /** The fixed line said once a call back is on record. */
    val callbackLine: String = Defaults.CALLBACK_LINE,
    /** Save orders under the number the call came from (true), or always ask for a contact number. */
    val useCallerNumber: Boolean = true,
    /** Read back the last four digits of the number an order is saved under. */
    val readBackNumber: Boolean = true
) {
    val english: Boolean get() = style == Style.ENGLISH
    /** At least one way to hand over an order; with both off the order is simply collected. */
    val pickupOn: Boolean get() = pickup || !delivery
    val bothWays: Boolean get() = pickupOn && delivery
    /** The places delivered to, written the same way the order will be. */
    val areas: List<String> get() = Areas.parse(deliveryAreas)
    /** True when the places delivered to are floors of one building, so floors can be read from the caller's words. */
    val floorMode: Boolean get() = Areas.floorsOnly(areas)
}

/** How the assistant speaks. */
object Style {
    const val HINGLISH = "hinglish"
    const val HINDI = "hindi"
    const val ENGLISH = "english"
    val ALL = listOf(HINGLISH, HINDI, ENGLISH)

    fun of(value: String): String = value.trim().lowercase().takeIf { it in ALL } ?: HINGLISH
}

/** Neutral starting values. No real business is described here. */
object Defaults {
    const val BUSINESS_NAME = "My Business"
    const val BUSINESS_TYPE = "shop"
    const val GREETING = "Hello! बताइए, क्या order करना है?"
    const val GREETING_ENGLISH = "Hello! What would you like to order?"
    const val PAYMENT_NOTE = "cash या UPI से"
    const val PAYMENT_NOTE_ENGLISH = "by cash or UPI"
    const val CALLBACK_LINE = "हमने आपका number note कर लिया है, staff member आपको shortly call करेंगे।"
    const val CALLBACK_LINE_ENGLISH = "We have noted your number, and a staff member will call you shortly."
    const val CLAUDE_MODEL = "claude-haiku-5-5"
    const val STT_MODEL = "saaras:v4"
    /**
     * bulbul:v3 keeps a steadier tone from one sentence to the next than bulbul:v4-flash,
     * whose pitch wanders by half as much again, and it starts just as fast.
     */
    const val TTS_MODEL = "bulbul:v3"
    const val VOICE = "sunny"
    const val VOICE_V4 = "sunny_enhi_customer"
    const val LANGUAGE = "hi-IN"
}

/**
 * The places an owner delivers to. Written as a list ("Ground, 1-10, Basement 1" or
 * "Sector 14, Sector 15"). Floor-like entries are written the way [Handover.floor]
 * writes a floor, and a range of numbers stands for every floor in it.
 */
object Areas {
    private val RANGE = Regex("^(\\d{1,3})\\s*(?:-|–|to)\\s*(\\d{1,3})$")
    private val FLOOR_LIKE = Regex("(?i)^(?:\\d{1,3}(?:st|nd|rd|th)?(?:\\s*floor)?|floor\\s*\\d{1,3}|ground(?:\\s*floor)?|g|basement(?:\\s*\\d)?|b\\s?\\d)$")
    private val FLOOR = Regex("^(?:Ground|\\d{1,3}|Basement \\d)$")

    /** One entry per place, in order, without repeats. Entries may be separated by commas, semicolons or new lines. */
    fun parse(text: String): List<String> = parse(text.split(Regex("[,;\\n]+")))

    fun parse(entries: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in entries) {
            val e = raw.trim()
            if (e.isEmpty()) continue
            val range = RANGE.find(e)
            if (range != null) {
                val (a, b) = range.destructured
                val from = minOf(a.toInt(), b.toInt())
                val to = maxOf(a.toInt(), b.toInt()).coerceAtMost(from + 200)
                for (n in from..to) out.add(if (n == 0) "Ground" else n.toString())
                continue
            }
            out.add(if (FLOOR_LIKE.matches(e)) Handover.floor(e) else e.replace(Regex("\\s+"), " "))
        }
        return out.toList()
    }

    /** True when every place is a floor ("Ground", "3", "Basement 1"). */
    fun floorsOnly(areas: List<String>): Boolean = areas.isNotEmpty() && areas.all { FLOOR.matches(it) }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /**
     * The listed place that [said] is, or null if it is none of them. With no list,
     * any place that was said counts and comes back as it was said.
     */
    fun match(said: String, areas: List<String>): String? {
        val t = said.trim()
        if (t.isEmpty()) return null
        if (areas.isEmpty()) return t
        if (floorsOnly(areas)) return Handover.floor(t).takeIf { it in areas }
        val n = norm(t)
        if (n.isEmpty()) return null
        areas.firstOrNull { norm(it) == n }?.let { return it }
        // "Sector 14, near the park" is in Sector 14. The longest listed name that fits wins.
        return areas.filter { norm(it).length >= 3 && n.contains(norm(it)) }.maxByOrNull { it.length }
    }

    /** The places, short enough to say: "the ground floor, floors 1 to 10 and basement 1". */
    fun describe(areas: List<String>): String {
        if (areas.isEmpty()) return ""
        if (!floorsOnly(areas)) return joinAnd(areas)
        val parts = ArrayList<String>()
        if ("Ground" in areas) parts.add("the ground floor")
        val numbers = areas.mapNotNull { it.toIntOrNull() }.sorted()
        var i = 0
        val runs = ArrayList<String>()
        while (i < numbers.size) {
            var j = i
            while (j + 1 < numbers.size && numbers[j + 1] == numbers[j] + 1) j++
            runs.add(if (j > i) "floors ${numbers[i]} to ${numbers[j]}" else "floor ${numbers[i]}")
            i = j + 1
        }
        parts.addAll(runs)
        parts.addAll(areas.filter { it.startsWith("Basement ") }.map { it.replaceFirstChar { c -> c.lowercaseChar() } })
        return joinAnd(parts)
    }

    private fun joinAnd(parts: List<String>): String = when (parts.size) {
        0 -> ""
        1 -> parts[0]
        else -> parts.dropLast(1).joinToString(", ") + " and " + parts.last()
    }
}

/**
 * The lines the session speaks by itself, without asking Claude. They are stored on the
 * phone ahead of time, so they play at once and even when the speech service is down.
 */
class Lines(val english: Boolean = false, callbackLine: String = "") {
    val CALL_BACK: String = callbackLine.trim().ifEmpty { if (english) Defaults.CALLBACK_LINE_ENGLISH else Defaults.CALLBACK_LINE }
    val HELLO = if (english) "Hello? Can you hear me?" else "Hello? आप मुझे सुन पा रहे हैं?"
    val NO_VOICE = if (english) "I can't hear you. Please call again. Thank you!" else "आवाज़ नहीं आ रही है। Please दोबारा call कीजिए। Thank you!"
    val SAY_AGAIN = if (english) "Sorry, could you say that again?" else "Sorry, एक बार फिर बोलिए?"
    val NOT_CLEAR = if (english) "Sorry, that wasn't clear. Could you say it again?" else "Sorry, आवाज़ clear नहीं आई। एक बार फिर बोलिए?"
    val TECHNICAL = if (english) "Sorry, we have a technical problem right now. Please call again in a little while."
        else "Sorry, अभी थोड़ी technical problem आ रही है। Please थोड़ी देर में दोबारा call कीजिए।"
    val TIME_UP = if (english) "Sorry, the call has run out of time. Please call again. Thank you!"
        else "Sorry, call का time पूरा हो गया है। Please दोबारा call कीजिए। Thank you!"
    val BYE = "Thank you! Bye."
    /** To a caller who answers the greeting with only "hello": go on, without greeting them again. */
    val GO_ON = if (english) "Yes, please go ahead." else "जी, बताइए।"
    val GO_ON_AGAIN = if (english) "Yes, tell me. What would you like?" else "जी, बोलिए। क्या लेंगे?"
    /** Said when the assistant could not be got to answer with only what it knows. */
    val NOT_SURE = (if (english) "Sorry, I'm not sure about that. " else "Sorry, यह मुझे पक्का नहीं पता। ") + CALL_BACK
    /** Said when something more is added to a call back already on record. */
    val CALL_BACK_MORE = if (english) "I'll pass that on to the staff as well." else "वो भी staff call पर बता देंगे।"

    fun declined(feminine: Boolean): String =
        if (english) "Sorry, I can't help with that. Would you like to order something?"
        else "Sorry, इसमें मैं help नहीं कर ${if (feminine) "पाऊँगी" else "पाऊँगा"}। कुछ order करना है?"

    fun closed(businessName: String, hours: Hours): String =
        if (english) "Hello! $businessName is closed right now. We are open ${hours.spokenEnglish()}. Please call then. Thank you!"
        else "Hello! $businessName अभी बंद है। हम ${hours.spoken()} खुले रहते हैं। Please उस time call कीजिए। Thank you!"

    /** Everything worth having on the phone before a call starts. */
    fun all(greeting: String, businessName: String, hours: Hours?, feminine: Boolean): List<String> = buildList {
        if (greeting.isNotBlank()) add(greeting)
        addAll(listOf(HELLO, NO_VOICE, SAY_AGAIN, NOT_CLEAR, TECHNICAL, TIME_UP, BYE, GO_ON, GO_ON_AGAIN, NOT_SURE, CALL_BACK, declined(feminine)))
        if (hours != null) add(closed(businessName, hours))
    }

    companion object {
        fun of(settings: AgentSettings) = Lines(settings.english, settings.callbackLine)
    }
}
