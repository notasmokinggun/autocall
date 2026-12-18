package com.autocall.phone

import org.json.JSONObject
import java.util.Calendar

/** Works out whether the chosen voice is a woman's, so the assistant's Hindi grammar matches it. */
object Voice {
    // First names of the speech service's voices, as it lists them (the voice "shalini_enhi_customer" is Shalini).
    private val women = setOf(
        "aarti", "aditi", "amelia", "aparna", "chaitra", "chandrika", "chhavi", "ishita", "kangkana", "kavitha",
        "kavya", "mouchumi", "neha", "nupur", "payal", "pooja", "priya", "ritu", "roopa", "rupali", "sanchita",
        "sarika", "shabana", "shalini", "shilpa", "shreya", "shruti", "simran", "sophia", "suchitra", "suhani",
        "tanya", "vandana", "zarina"
    )

    /**
     * [speaksAs] is the setting: "man", "woman", or anything else to follow the voice name.
     * The standard voice (no name) is a man's, and so is any name this list does not know.
     */
    fun isFeminine(speaker: String, speaksAs: String): Boolean = when (speaksAs.trim().lowercase()) {
        "woman", "female" -> true
        "man", "male" -> false
        else -> speaker.trim().lowercase().substringBefore('_') in women
    }
}

/** Where confirmed orders go. LocalSink (the phone's own order list, and the POS if one is set) is the real one; tests use a fake. */
interface OrderSink {
    /**
     * Server JSON: {ok, id, total, replaced?} or {ok:false, error, ...}. Throws if unreachable.
     * [phone] is the number to reach the customer on. [calledFrom] is the number the call
     * came from, kept on every order whatever number the caller asked for. [deliverTo] is
     * where to bring the order (a floor such as "3", or an address or area as the caller
     * said it), or null when they collect it themselves.
     */
    fun createOrder(
        callId: String, name: String, phone: String?, lines: List<OrderLine>, notes: String, replace: Boolean,
        calledFrom: String?, deliverTo: String?
    ): JSONObject

    /** Withdraws this call's order while staff have not picked it up yet. */
    fun cancelOrder(callId: String): JSONObject

    /**
     * Asks the staff to ring this caller back, and says what about. [phone] is the number
     * to ring; [calledFrom] the number the call came from. A POS that does not know the
     * request answers {ok:false, error:"unknown_action"}; the phone keeps its own record
     * of it either way.
     */
    fun requestCallback(callId: String, name: String, phone: String?, calledFrom: String?, reason: String): JSONObject =
        JSONObject().put("ok", false).put("error", "unknown_action")
}

/**
 * Opening hours written as "10:00-22:00" (also "10-22"). A range may cross midnight,
 * as in "18:00-02:00". Blank or unreadable text means there are no hours to enforce.
 */
class Hours private constructor(val openMin: Int, val closeMin: Int) {

    fun isOpen(minuteOfDay: Int): Boolean = when {
        openMin == closeMin -> true
        openMin < closeMin -> minuteOfDay in openMin until closeMin
        else -> minuteOfDay >= openMin || minuteOfDay < closeMin
    }

    fun isOpenNow(): Boolean {
        val c = Calendar.getInstance()
        return isOpen(c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE))
    }

    /** The hours as a caller should hear them: "सुबह 10 बजे से रात 10 बजे तक". */
    fun spoken(): String = "${speakTime(openMin)} से ${speakTime(closeMin)} तक"

    /** The hours in English: "from 10 AM to 10 PM". */
    fun spokenEnglish(): String = "from ${englishTime(openMin)} to ${englishTime(closeMin)}"

    companion object {
        private val SPEC = Regex("""^\s*(\d{1,2})(?:[:.](\d{2}))?\s*(?:-|–|to)\s*(\d{1,2})(?:[:.](\d{2}))?\s*$""")

        fun parse(spec: String): Hours? {
            val m = SPEC.find(spec) ?: return null
            val (h1, m1, h2, m2) = m.destructured
            val open = h1.toInt() * 60 + (m1.toIntOrNull() ?: 0)
            val close = h2.toInt() * 60 + (m2.toIntOrNull() ?: 0)
            if (open > 24 * 60 || close > 24 * 60) return null
            if ((m1.toIntOrNull() ?: 0) > 59 || (m2.toIntOrNull() ?: 0) > 59) return null
            return Hours(open % (24 * 60), close % (24 * 60))
        }

        fun englishTime(minuteOfDay: Int): String {
            val h = (minuteOfDay / 60) % 24
            val m = minuteOfDay % 60
            val h12 = if (h % 12 == 0) 12 else h % 12
            return (if (m == 0) "$h12" else "$h12:${m.toString().padStart(2, '0')}") + if (h < 12) " AM" else " PM"
        }

        fun speakTime(minuteOfDay: Int): String {
            val h = (minuteOfDay / 60) % 24
            val m = minuteOfDay % 60
            val part = when (h) {
                in 5..11 -> "सुबह"
                in 12..15 -> "दोपहर"
                in 16..19 -> "शाम"
                else -> "रात"
            }
            val h12 = if (h % 12 == 0) 12 else h % 12
            return if (m == 0) "$part $h12 बजे" else "$part $h12 बजकर $m मिनट"
        }
    }
}

/** Pickup, or delivery to a floor or a place: how that is written down for the staff. */
object Handover {
    private val FLOOR_WORDS = setOf("floor", "फ्लोर", "फ़्लोर", "मंज़िल", "मंजिल", "माला", "level")
    private val GROUND = setOf("ground", "ग्राउंड", "ग्राउण्ड")
    private val BASEMENT = setOf("basement", "बेसमेंट", "बेसमेन्ट")
    private val SKIPPED = setOf("number", "नंबर", "no")
    /** Words that may stand around a floor when it is all a caller says: "जी, तीसरा", "5 पर". */
    private val AROUND = setOf("जी", "हाँ", "हां", "पर", "में", "है", "वाला", "वाले", "वाली", "ji", "sir", "the", "on", "is", "it", "number", "नंबर")

    /** "third", "तीसरा": said of a floor and of nothing else in an order. */
    private val ORDINALS: Map<String, Int> = buildMap {
        listOf(
            listOf("first", "पहला", "पहली", "पहले", "फर्स्ट"),
            listOf("second", "दूसरा", "दूसरी", "दूसरे", "सेकंड"),
            listOf("third", "तीसरा", "तीसरी", "तीसरे", "थर्ड"),
            listOf("fourth", "चौथा", "चौथी", "चौथे", "फोर्थ"),
            listOf("fifth", "पाँचवाँ", "पांचवां", "पाँचवां", "पाँचवें", "पांचवें", "पाँचवीं", "पांचवीं", "फिफ्थ"),
            listOf("sixth", "छठा", "छठी", "छठे", "छठवाँ", "छठवें", "सिक्स्थ"),
            listOf("seventh", "सातवाँ", "सातवां", "सातवें", "सातवीं", "सेवंथ"),
            listOf("eighth", "आठवाँ", "आठवां", "आठवें", "आठवीं"),
            listOf("ninth", "नौवाँ", "नौवां", "नौवें", "नवाँ", "नवें", "नाइंथ"),
            listOf("tenth", "दसवाँ", "दसवां", "दसवें", "दसवीं", "टेंथ"),
            listOf("eleventh", "ग्यारहवाँ", "ग्यारहवां", "ग्यारहवें"),
            listOf("twelfth", "बारहवाँ", "बारहवां", "बारहवें"),
            listOf("thirteenth", "तेरहवाँ", "तेरहवां", "तेरहवें"),
            listOf("fourteenth", "चौदहवाँ", "चौदहवां", "चौदहवें"),
            listOf("fifteenth", "पंद्रहवाँ", "पंद्रहवां", "पंद्रहवें"),
            listOf("sixteenth", "सोलहवें"), listOf("seventeenth", "सत्रहवें"), listOf("eighteenth", "अठारहवें"),
            listOf("nineteenth", "उन्नीसवें"), listOf("twentieth", "बीसवाँ", "बीसवां", "बीसवें")
        ).forEachIndexed { i, words -> for (w in words) put(w, i + 1) }
    }

    /**
     * "three", "तीन": also how many of something a caller wants, and "दो" is besides the
     * end of "भेज दो" and "कर दो". So these only count as a floor where nothing else can
     * be meant: straight after the word ("floor दो"), or as the whole answer to "which floor?".
     */
    private val CARDINALS: Map<String, Int> = buildMap {
        listOf(
            listOf("one", "एक", "वन"), listOf("two", "दो", "टू"), listOf("three", "तीन", "थ्री"), listOf("four", "चार", "फोर"),
            listOf("five", "पाँच", "पांच", "फाइव"), listOf("six", "छह", "छः", "छे", "सिक्स"), listOf("seven", "सात", "सेवन"),
            listOf("eight", "आठ", "एट"), listOf("nine", "नौ", "नाइन"), listOf("ten", "दस", "टेन"), listOf("eleven", "ग्यारह"),
            listOf("twelve", "बारह"), listOf("thirteen", "तेरह"), listOf("fourteen", "चौदह"), listOf("fifteen", "पंद्रह", "पन्द्रह"),
            listOf("sixteen", "सोलह"), listOf("seventeen", "सत्रह"), listOf("eighteen", "अठारह"), listOf("nineteen", "उन्नीस"),
            listOf("twenty", "बीस")
        ).forEachIndexed { i, words -> for (w in words) put(w, i + 1) }
    }
    private val DIGITS = Regex("^(\\d{1,3})(?:st|nd|rd|th|वें|वाँ|वां|वीं|रे|रा|री|था|थे|थी|ठा|ठे|ठी|ला|ले|ली)?$")

    /** "3", "3rd", "5वें", "third", "तीसरा". */
    private fun ordinal(token: String): Int? = DIGITS.find(token)?.groupValues?.get(1)?.toIntOrNull() ?: ORDINALS[token]

    /** The same, and "three", "तीन" as well. */
    private fun number(token: String): Int? = ordinal(token) ?: CARDINALS[token]

    private fun tokens(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }

    /**
     * A floor as it is written down: "3", "Ground", "Basement 1". "3rd floor", "floor 3",
     * "तीसरा" and "3" are all "3"; a basement with no number is basement 1. A floor that
     * is none of these is kept as it was said, and is then not one the business delivers to.
     */
    fun floor(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        val words = tokens(t)
        if (words.any { it in BASEMENT } || Regex("(?i)^b\\s?\\d$").matches(t)) {
            return "Basement " + (words.firstNotNullOfOrNull { number(it) } ?: t.filter { it.isDigit() }.take(1).toIntOrNull() ?: 1)
        }
        Regex("\\d{1,3}").find(t)?.let { return it.value.trimStart('0').ifEmpty { "Ground" } }
        if (words.any { it in GROUND } || t.equals("g", ignoreCase = true)) return "Ground"
        words.firstNotNullOfOrNull { ORDINALS[it] ?: CARDINALS[it] }?.let { return it.toString() }
        return t.replace(Regex("(?i)(floor|फ्लोर|फ़्लोर|मंज़िल|मंजिल)"), " ").replace(Regex("\\s+"), " ").trim().take(20)
    }

    /**
     * The floors a caller named in [text], as [floor] writes them. Only wording that can
     * mean nothing else is read as a floor: "3rd floor", "पाँचवें floor", "तीसरी मंज़िल" (a
     * digit or a word like "third" in front of the word), "floor 3", "floor number दो"
     * (any number straight after it), "ground floor", "basement"; or, when they have just
     * been [asked] which floor, a number that is all they say ("तीसरा", "जी, 5"). Anything
     * less plain is left for the assistant to ask about: "भेज दो floor पर" names no floor.
     * The order's floor is checked against these, so that it is the caller's and not a guess.
     */
    fun floorsIn(text: String, asked: Boolean = false): List<String> {
        val t = tokens(text)
        val found = ArrayList<String>()
        fun add(n: Int) = found.add(if (n == 0) "Ground" else n.toString())
        var sawFloorWord = false
        for ((i, w) in t.withIndex()) {
            when (w) {
                in BASEMENT -> {
                    sawFloorWord = true
                    val n = t.getOrNull(i + 1)?.let { ordinal(it) } ?: t.getOrNull(i - 1)?.let { ordinal(it) } ?: 1
                    found.add("Basement $n")
                }
                in GROUND -> { sawFloorWord = true; found.add("Ground") }
                in FLOOR_WORDS -> {
                    sawFloorWord = true
                    if (t.getOrNull(i - 1) in GROUND || t.getOrNull(i - 1) in BASEMENT) continue
                    val before = t.getOrNull(i - 1)?.let { ordinal(it) }
                    var k = i + 1
                    while (t.getOrNull(k) in SKIPPED) k++
                    val after = t.getOrNull(k)?.let { number(it) }
                    (before ?: after)?.let { add(it) }
                }
            }
        }
        // The whole answer to "कौन सा floor?": a number, with at most a "जी" or a "पर" around it.
        if (found.isEmpty() && !sawFloorWord && asked) {
            val numbers = t.mapNotNull { number(it) }
            if (numbers.size == 1 && t.all { number(it) != null || it in AROUND }) add(numbers.single())
        }
        return found.distinct()
    }

    /** For the staff and the call record: "pickup", "deliver to floor 3", "deliver to Sector 14". */
    fun label(deliverTo: String?): String = when {
        deliverTo == null -> "pickup"
        deliverTo.isNotEmpty() && deliverTo.all { it.isDigit() } -> "deliver to floor $deliverTo"
        deliverTo == "Ground" -> "deliver to the ground floor"
        deliverTo.startsWith("Basement ") -> "deliver to ${deliverTo.replaceFirstChar { it.lowercaseChar() }}"
        else -> "deliver to $deliverTo"
    }

    /**
     * The notes as a POS script from before these details had their own columns shows
     * them: that script shows staff nothing but the notes, so the floor has to be in there.
     */
    fun notes(deliverTo: String?, phone: String?, calledFrom: String?, notes: String): String {
        val last10 = { n: String? -> n.orEmpty().filter { it.isDigit() }.takeLast(10) }
        return listOfNotNull(
            label(deliverTo).uppercase(),
            calledFrom?.takeIf { last10(it).isNotEmpty() && last10(it) != last10(phone) }?.let { "called from ${last10(it)}" },
            notes.takeIf { it.isNotBlank() }
        ).joinToString(". ")
    }
}

/**
 * Checks what the assistant is about to say against what is actually known, sentence by
 * sentence, before any of it reaches the voice. A language model will now and then state
 * a price that is not on the menu, name an item the business does not sell, or promise
 * something nobody told it; asking it not to only makes that rarer. So the things that
 * can be checked are checked here, where it cannot get past: every amount of money,
 * every item named, any offer, any promise of time.
 */
class Facts(menu: Menu, notes: String = "") {
    // What the owner wrote in its own notes is known too: an offer, a time, a sum given there may be said.
    private val notesNumbers: Set<Long> = Regex("\\d+").findAll(notes).mapNotNull { it.value.toLongOrNull() }.toSet()
    private val notesHaveOffers = OFFER.containsMatchIn(notes)
    private val notesHaveTimes = TIME.containsMatchIn(notes)

    /** Every name an item goes by: its menu name and the other names the owner gave it. */
    private val names: List<Pair<String, MenuItem>> = menu.items.flatMap { item -> (listOf(item.name) + item.aliases).map { it to item } }
    /** The words of each item's name: "veg classic burger" -> {veg, classic, burger}. */
    private val items: List<Set<String>> = names.map { words(it.first) }.filter { it.isNotEmpty() }
    /** For each name, what may be said as its price: the price, the quantity price, and the saving per piece. */
    private val prices: List<Pair<Set<String>, Set<Long>>> = names.map { (name, item) ->
        words(name) to buildSet {
            add(Math.round(item.price))
            item.bulkPrice?.let { b -> add(Math.round(b)); add(Math.round(item.price - b)) }
        }
    }
    /** Every word that appears in an item name. */
    val menuWords: Set<String> = items.flatten().toSet()
    /** The word an item name ends on: burger, fries, maggi, coffee. A phrase ending on one names an item. */
    private val heads: Set<String> = names.mapNotNull { words(it.first).lastOrNull() }.toSet()
    /** Prices on the menu, quantity prices, and what a quantity price saves on each piece. */
    val menuAmounts: Set<Long> = buildSet {
        for (it in menu.items) {
            add(Math.round(it.price))
            it.bulkPrice?.let { b -> add(Math.round(b)); add(Math.round(it.price - b)) }
        }
    }

    private fun words(name: String) = Regex("[A-Za-z]+").findAll(name).map { it.value.lowercase() }.filter { it.length >= 2 }.toCollection(LinkedHashSet())

    /**
     * The items a sentence was talking about just before an amount: "… Veg Big Classic"
     * names one burger. In an English sentence a few other words come between the name
     * and the price ("Cold Coffee is listed at"), and those are stepped over.
     */
    private fun namedBefore(text: String): List<Set<Long>> {
        val run = Regex("[A-Za-z]+(?:[ -]+[A-Za-z]+)*").findAll(text).lastOrNull { r -> r.value.split(Regex("[ -]+")).any { it.lowercase() in menuWords } }
            ?: return emptyList()
        val words = run.value.split(Regex("[ -]+")).map { it.lowercase() }
        var end = words.size
        while (end > 0 && words[end - 1] !in menuWords) end--
        if (end == 0 || words.size - end > 6) return emptyList()
        var start = end
        while (start > 0 && words[start - 1] in menuWords) start--
        val name = words.subList(start, end).toSet()
        return prices.filter { it.first.containsAll(name) }.map { it.second }
    }

    /**
     * What is wrong with [sentence], as something the assistant can be told, or null if
     * nothing is. [amounts] are the sums of money it may say (the menu's, and what a quote
     * has given); [sums] are the ones among them that are an order's total or a line of
     * it. [callerSaid] is everything the caller has said so far, lower-cased: a thing the
     * caller brought up may be said back to them ("pizza नहीं है").
     */
    fun problem(sentence: String, amounts: Set<Long>, sums: Set<Long>, callerSaid: String): String? {
        val denies = DENIES.containsMatchIn(sentence)
        val callerNumbers = Regex("\\d+").findAll(callerSaid).mapNotNull { it.value.toLongOrNull() }.toSet() +
            TENS_SAID.filter { callerSaid.contains(it.key) }.values

        // Money. Sums under ten are not prices here ("5 rupees कम" is checked as the menu's saving).
        var from = 0
        for (m in AMOUNT.findAll(sentence)) {
            val n = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }?.toLongOrNull() ?: continue
            val before = sentence.substring(from, m.range.first)
            from = m.range.last + 1
            if (n < 10 || n in callerNumbers || n in notesNumbers) continue
            if (n !in amounts) {
                return "\"$n rupees\" is not a price on the menu, and not a total that quote_order has given you. " +
                    "Say only prices from the menu, and call quote_order before you say any total."
            }
            // The right sum, of the right thing: a real price said of another item is as wrong as an invented one.
            val isTotal = m.groupValues[4].isNotEmpty() || TOTAL.containsMatchIn(before.takeLast(24))
            if (isTotal || n in sums) continue
            val named = namedBefore(before)
            if (named.isNotEmpty() && named.none { n in it }) {
                return "\"$n rupees\" is not the menu's price for the item you said it of. Look the item up in the menu and say its own price."
            }
        }

        // An item the business does not sell, offered as if it did.
        if (!denies) {
            for (run in Regex("[A-Za-z]+(?:[ -]+[A-Za-z]+)*").findAll(sentence)) {
                val w = run.value.split(Regex("[ -]+"))
                for ((i, word) in w.withIndex()) {
                    if (word.lowercase() !in heads) continue
                    // The name is the head word and the capitalised words standing in front of it.
                    val name = LinkedHashSet<String>().apply { add(word.lowercase()) }
                    var k = i - 1
                    while (k >= 0 && i - k <= 3 && w[k].first().isUpperCase() && w[k].lowercase() !in NOT_NAMES) { name.add(w[k].lowercase()); k-- }
                    if (items.any { it.containsAll(name) }) continue
                    // Something the caller asked for by that name may be talked about.
                    if (name.all { callerSaid.contains(it) }) continue
                    return "\"${w.subList(k + 1, i + 1).joinToString(" ")}\" is not an item on the menu. Name only items that are on the menu, " +
                        "by their menu names, with no sizes or kinds added."
                }
            }
        }

        if (!denies && !notesHaveOffers && OFFER.containsMatchIn(sentence)) {
            return "You do not know of any offer, discount or free item, so do not mention one. Ask for a call back from the staff instead (request_callback)."
        }
        // What sells, what people usually take, what the place is known for: nobody told it.
        if (!denies && POPULAR.containsMatchIn(sentence) && !POPULAR.containsMatchIn(callerSaid)) {
            return "You do not know what is popular here or what other people order, so do not say so. " +
                "You may name an item and its price; say nothing about how well it sells or who likes it."
        }
        if (!denies && !notesHaveTimes) TIME.find(sentence)?.let { m ->
            val n = m.groupValues[1].toLongOrNull()
            if (n == null || n !in callerNumbers) return "You do not know how long anything takes, so do not give a time. Say the staff will see the order straight away."
        }
        return null
    }

    companion object {
        /** "नहीं है", "not", "sorry": the sentence is saying no to something, not offering it. */
        private val DENIES = Regex("(?i)नहीं|नही(?![\\p{L}\\p{M}])|नहीँ|\\bnot\\b|n't|\\bno\\b|\\bsorry\\b|बिना|पता नहीं")
        /** A sum of money: "₹55", "55 rupees", "60 का", "total 155". */
        private val AMOUNT = Regex(
            "(?i)(?:₹|\\brs\\.?)\\s*(\\d+)|(?<![\\d.])(\\d+)\\s*(?:rupees?|रुपीज़)|(?<![\\d.])(\\d+)\\s+(?:का|के|की)(?![\\p{L}\\p{M}])|(?:total|टोटल)[^\\d।.?!]{0,14}(\\d+)"
        )
        private val TOTAL = Regex("(?i)total|टोटल|मिलाकर|कुल")
        /** "People usually take these", "our best-seller", "famous for". */
        private val POPULAR = Regex(
            "(?i)best[- ]?sell|popular|famous|favou?rite|most (?:people|customers)|everyone (?:orders|loves|takes)|" +
                "लोग अक्सर|अक्सर ले|ज़्यादातर लोग|ज्यादातर लोग|सबसे ज़्यादा (?:बिक|चल|पसंद|order)|सबसे ज्यादा (?:बिक|चल|पसंद|order)|" +
                "सब लेते|सभी लेते|मशहूर|फेमस|पॉपुलर|हिट है"
        )
        private val OFFER = Regex("(?i)discount|डिस्काउंट|percent|%|\\boffers?\\b|ऑफर|\\bfree\\b|फ्री|मुफ़्त|मुफ्त|cashback|coupon|complimentary")
        private val TIME = Regex("(?i)(\\d+)\\s*(?:-|से|to)?\\s*\\d*\\s*(?:minutes?|mins?|मिनट|घंटे|घंटा|hours?)(?![\\p{L}\\p{M}])")
        /** Capitalised words that begin a sentence or belong to the call, and are never part of an item's name. */
        private val NOT_NAMES = setOf(
            "okay", "ok", "sorry", "total", "order", "thank", "thanks", "you", "please", "counter", "pickup", "delivery", "payment",
            "confirm", "cash", "upi", "hello", "floor", "number", "sure", "and", "or", "with", "the", "one", "two", "three", "four",
            "five", "six", "seven", "eight", "nine", "ten", "your", "our", "we", "have", "has", "is", "are", "of", "for", "to", "in",
            "a", "an", "only", "just", "also", "then", "so", "yes", "no", "ji", "sir", "madam", "per", "each", "piece", "plate", "item"
        )
        /** Round sums a caller may say as a word, which the assistant may then say back as a number. */
        private val TENS_SAID = mapOf(
            "दस" to 10L, "बीस" to 20L, "तीस" to 30L, "चालीस" to 40L, "पचास" to 50L, "साठ" to 60L, "सत्तर" to 70L, "अस्सी" to 80L,
            "नब्बे" to 90L, "सौ" to 100L, "ten" to 10L, "twenty" to 20L, "thirty" to 30L, "forty" to 40L, "fifty" to 50L,
            "sixty" to 60L, "seventy" to 70L, "eighty" to 80L, "ninety" to 90L, "hundred" to 100L
        )
    }
}

/** Stands in for the POS in a practice run: takes the order, and sends it nowhere. */
class PracticeSink : OrderSink {
    private var has = false

    override fun createOrder(
        callId: String, name: String, phone: String?, lines: List<OrderLine>, notes: String, replace: Boolean,
        calledFrom: String?, deliverTo: String?
    ): JSONObject {
        val answer = JSONObject().put("ok", true).put("id", "PRACTICE")
        if (has) answer.put(if (replace) "replaced" else "duplicate", true)
        has = true
        return answer
    }

    override fun cancelOrder(callId: String): JSONObject {
        if (!has) return JSONObject().put("ok", false).put("error", "not_found")
        has = false
        return JSONObject().put("ok", true)
    }

    override fun requestCallback(callId: String, name: String, phone: String?, calledFrom: String?, reason: String): JSONObject =
        JSONObject().put("ok", true).put("id", "PRACTICE")
}

object Speech {
    private val ONES = listOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve",
        "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen"
    )
    private val TENS = listOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")

    /** 155 -> "one hundred fifty five". */
    fun inEnglish(n: Long): String = when {
        n < 20 -> ONES[n.toInt()]
        n < 100 -> TENS[(n / 10).toInt()] + if (n % 10 > 0) " " + ONES[(n % 10).toInt()] else ""
        n < 1000 -> ONES[(n / 100).toInt()] + " hundred" + if (n % 100 > 0) " " + inEnglish(n % 100) else ""
        else -> inEnglish(n / 1000) + " thousand" + if (n % 1000 > 0) " " + inEnglish(n % 1000) else ""
    }

    private val ORDINALS = listOf(
        "zeroth", "first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth",
        "eleventh", "twelfth", "thirteenth", "fourteenth", "fifteenth", "sixteenth", "seventeenth", "eighteenth", "nineteenth"
    )

    /** "3rd" as it is said: "third". Floors are spoken this way. */
    fun ordinal(n: Long): String = when {
        n < 20 -> ORDINALS[n.toInt()]
        n < 100 && n % 10 == 0L -> TENS[(n / 10).toInt()].dropLast(1) + "ieth"
        n < 100 -> TENS[(n / 10).toInt()] + " " + ORDINALS[(n % 10).toInt()]
        n % 100 == 0L -> inEnglish(n) + "th"
        else -> inEnglish(n - n % 100) + " " + ordinal(n % 100)
    }

    /**
     * The text as the voice should say it. Left to itself the Hindi voice reads "55" as
     * "पचपन", and the written word "rupees" as "रुपये". The owner wants both in English,
     * so "55 rupees" goes to the voice as "fifty five रुपीज़": the number spelled out, and
     * the word written the way it sounds, which is the only spelling the voice reads as
     * "rupees". Long digit strings (a phone number) are read digit by digit.
     */
    fun spoken(text: String, english: Boolean = false): String =
        text.replace(Regex("(?<=\\d),(?=\\d{3}(?!\\d))"), "")        // "1,250" is one number
            .replace(Regex("(?:₹|(?i:\\brs\\.?))\\s*(\\d+)"), "$1 rupees")
            .replace(Regex("रुपये|रुपए|रुपया|रूपये|रूपए|रुपयों|रुपय\\b|रुपीस|रूपीज़"), "rupees")
            .replace(Regex("(?i)\\b(rupees|rupee|rupaye|rupaiye|rupay|rupiye|rupiya|rupya|rs\\.?)(?![A-Za-z])"), if (english) "rupees" else RUPEES)
            // "3rd floor" is "third floor"; spelled out digit first it would come out as "threerd".
            .replace(Regex("(?i)(?<![\\d.])(\\d{1,3})(?:st|nd|rd|th)\\b")) { m -> ordinal(m.groupValues[1].toLong()) }
            // The same written the Hindi way, as speech-to-text does: "5वें floor", "3रे floor".
            .replace(Regex("(?<![\\d.])(\\d{1,3})\\s?(?:वें|वाँ|वां|वीं|ला|ली|ले|रा|री|रे|था|थी|थे|ठा|ठी|ठे)(?![\\p{L}\\p{M}])")) { m ->
                ordinal(m.groupValues[1].toLong())
            }
            .replace(Regex("\\d+")) { m ->
                val digits = m.value
                if (digits.length > 6) digits.map { ONES[it - '0'] }.joinToString(" ")
                else inEnglish(digits.toLong())
            }
            .replace(Regex("\\s+"), " ").trim()

    private val AGREEMENT = setOf(
        "हाँ", "हां", "हा", "जी", "हम्म", "हूँ", "हूं", "ठीक", "है", "अच्छा", "ओके", "यस",
        "haan", "han", "ha", "ji", "hmm", "hm", "ok", "okay", "yes", "yeah", "ya", "theek", "thik", "hai", "achha", "accha"
    )

    /**
     * True if [text] is nothing but a word or two of agreement: "हाँ", "जी हाँ", "ok".
     * These are the words the speech service makes out of a noise, and the ones that
     * would confirm an order.
     */
    fun onlyAgreement(text: String): Boolean {
        val words = text.lowercase().split(Regex("[^\\p{L}\\p{M}]+")).filter { it.isNotEmpty() }
        return words.isNotEmpty() && words.size <= 3 && words.all { it in AGREEMENT }
    }

    private val SMALL_TALK = Regex(
        "(?i)(?<![\\p{L}\\p{M}])(जी|हाँ|हां|ठीक है|ठीक|अच्छा|बिल्कुल|तो|और|एक|दो|okay|ok|sure|alright|right|and|a|an|one|two|" +
            "नोट कर लिया|नोट कर लिया है|note कर लिया|लिख लिया|ले लिया|हो गया|noted|got it)(?![\\p{L}\\p{M}])"
    )

    /**
     * True when [sentence] does nothing but say the caller's order back to them: "जी, दो
     * Cold Coffee और एक Masala Fries।". The order is read back once, with its total, before
     * it is placed; said back as it is given as well, the caller hears everything twice.
     * A question ("दो Cold Coffee?") or a sentence with anything else in it is not an echo.
     */
    fun onlyEcho(sentence: String, menuWords: Set<String>): Boolean {
        val t = sentence.trim()
        if (t.isEmpty() || t.endsWith("?")) return false
        var named = false
        val rest = t.replace(Regex("[A-Za-z]+")) { m ->
            if (m.value.lowercase() in menuWords) { named = true; " " } else m.value
        }
        if (!named) return false
        return rest.replace(Regex("[A-Z][a-z]+\\s+जी"), " ")        // "Rahul जी"
            .replace(Regex("\\d+"), " ")
            .let { SMALL_TALK.replace(it, " ") }
            .replace(Regex("[\\s,।.!:;-]+"), "").isEmpty()
    }

    private val NAME_FIRST = Regex("^(?:(?:जी|नाम|ठीक है|अच्छा|okay|ok),?\\s+)?[A-Z][A-Za-z]+\\s+जी[,।]?\\s+(?=\\S)")

    /**
     * A question without the caller's name in front of it: "Kabir जी, counter pickup या
     * floor पर delivery?" becomes "Counter pickup या floor पर delivery?". The voice only
     * sounds like it is asking when the question is short, and a name on every question
     * is the name said too often. Anything that is not a question is returned as it is.
     */
    fun bareQuestion(sentence: String): String {
        val t = sentence.trim()
        if (!t.endsWith("?")) return sentence
        val rest = NAME_FIRST.replaceFirst(t, "")
        return if (rest == t) sentence else rest.replaceFirstChar { it.uppercaseChar() }
    }

    /** [text] cut into its sentences, each with its closing mark. */
    fun sentences(text: String): List<String> =
        text.split(Regex("(?<=[।?!])\\s+|(?<=[\\p{L}]{3}\\.)\\s+")).map { it.trim() }.filter { it.isNotEmpty() }

    private val HELLOS = setOf(
        "hello", "helo", "hallo", "hullo", "hi", "hey", "हेलो", "हैलो", "हलो", "हेल्लो", "हैल्लो", "हाय",
        "namaste", "namaskar", "नमस्ते", "नमस्कार"
    )
    private val WITH_HELLO = setOf(
        "जी", "हाँ", "हां", "sir", "madam", "भैया", "भाई", "सुनिए", "सुनो", "ji", "haan"
    )

    /**
     * True if [text] is a greeting and nothing else: "Hello.", "हेलो जी", "Hello, My Business?".
     * [name] is the business's name, whose words may stand beside the greeting.
     */
    fun onlyHello(text: String, name: String = ""): Boolean {
        val extra = name.lowercase().split(Regex("[^\\p{L}\\p{M}]+")).filter { it.isNotEmpty() }.toSet()
        val words = text.lowercase().split(Regex("[^\\p{L}\\p{M}]+")).filter { it.isNotEmpty() }
        return words.size in 1..(4 + extra.size) && words.any { it in HELLOS } &&
            words.all { it in HELLOS || it in WITH_HELLO || it in extra }
    }

    private val DIGIT_WORDS = mapOf(
        "zero" to 0, "oh" to 0, "शून्य" to 0, "ज़ीरो" to 0, "जीरो" to 0, "सिफर" to 0,
        "one" to 1, "एक" to 1, "वन" to 1, "two" to 2, "दो" to 2, "टू" to 2, "three" to 3, "तीन" to 3, "थ्री" to 3,
        "four" to 4, "चार" to 4, "फोर" to 4, "five" to 5, "पाँच" to 5, "पांच" to 5, "फाइव" to 5,
        "six" to 6, "छह" to 6, "छः" to 6, "छे" to 6, "छ" to 6, "सिक्स" to 6, "seven" to 7, "सात" to 7, "सेवन" to 7,
        "eight" to 8, "आठ" to 8, "एट" to 8, "nine" to 9, "नौ" to 9, "नाइन" to 9
    )
    private val TIMES = mapOf("double" to 2, "डबल" to 2, "triple" to 3, "ट्रिपल" to 3)

    /**
     * True if [text] has a run of digits in it long enough to be someone giving a phone
     * number, whether or not all ten came through: six or more, as digits or as words.
     */
    fun soundsLikeANumber(text: String): Boolean {
        var run = 0
        for (token in text.lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }) {
            run = when {
                token.all { it.isDigit() } -> run + token.length
                token in DIGIT_WORDS -> run + 1
                token in TIMES -> run + TIMES.getValue(token) - 1     // "double seven" is two digits
                else -> 0
            }
            if (run >= 6) return true
        }
        return false
    }

    /**
     * The phone numbers in what a caller said, digit for digit: "नौ एक एक एक दो दो दो तीन
     * तीन तीन", "nine eight double seven...", "98765 43210". A language model asked to
     * count three ones and three twos in a row gets it wrong often enough to save an
     * order under somebody else's number, so the counting is done here.
     */
    fun phoneNumbersIn(text: String): List<String> {
        val found = ArrayList<String>()
        val run = StringBuilder()
        var times = 1
        fun end() { if (run.length in 10..13) found.add(run.toString().takeLast(10)); run.setLength(0); times = 1 }
        for (word in text.lowercase().split(Regex("[\\s,.।\\-–:;!?()\"']+")).filter { it.isNotEmpty() }) {
            when {
                word.all { it.isDigit() } -> { run.append(word); times = 1 }
                word in TIMES -> times = TIMES.getValue(word)
                word in DIGIT_WORDS -> { repeat(times) { run.append(DIGIT_WORDS.getValue(word)) }; times = 1 }
                else -> end()
            }
        }
        end()
        return found.distinct()
    }

    /** "rupees", spelled so that the Hindi voice says it in English. */
    const val RUPEES = "रुपीज़"

    /**
     * Breaks a reply into pieces to be turned into sound one after another.
     *
     * The voice takes a slightly different tone every time it is asked for something, so
     * the fewer the pieces, the more even the reply sounds: sentences that state things
     * are kept together. A question is a piece of its own, because that is where callers
     * answer early: someone who says yes over "Confirm करूँ?" has missed that question
     * and not the total in the sentences before it. It is also the only way the voice
     * makes it sound like a question: given a short question on its own it raises its
     * pitch at the end, and given one at the end of a longer piece it mostly does not.
     * A word or two that is not a question ("जी।", "Bye.") stays with its neighbour.
     */
    fun split(text: String, minLen: Int = 12, maxLen: Int = 200, firstMax: Int = maxLen): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        val sentences = clean.split(Regex("(?<=[।?!.])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }

        val pieces = ArrayList<String>()
        val cur = StringBuilder()
        fun flush() { if (cur.isNotEmpty()) { pieces.add(cur.toString()); cur.setLength(0) } }
        for (s in sentences) {
            val question = s.endsWith("?")
            // A question starts a new piece, and so does anything that would make this one too long.
            if (cur.length >= minLen && (question || cur.length + s.length + 1 > maxLen)) flush()
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(s)
            // And nothing is added after a question, however short it is: the voice only
            // raises its pitch for a question that it is given on its own ("और कुछ?").
            if (question) flush()
        }
        if (cur.isNotEmpty()) {
            // A tiny tail ("धन्यवाद!") sounds better attached to the sentence before it.
            if (pieces.isNotEmpty() && cur.length < minLen && pieces.last().length + cur.length < firstMax) {
                pieces[pieces.size - 1] = pieces.last() + " " + cur
            } else {
                pieces.add(cur.toString())
            }
        }
        val out = ArrayList<String>()
        for (piece in pieces) out.addAll(wrap(piece, maxLen, if (out.isEmpty()) firstMax else maxLen))
        return out
    }

    /** Cuts an over-long piece at a comma or space. The first cut can be made earlier than the rest. */
    private fun wrap(piece: String, maxLen: Int, firstMax: Int): List<String> {
        if (piece.length <= firstMax) return listOf(piece)
        val out = ArrayList<String>()
        var rest = piece
        var limit = firstMax
        while (rest.length > limit) {
            var cut = rest.lastIndexOf(',', limit - 1)
            if (cut < limit / 3) cut = rest.lastIndexOf(' ', limit - 1)
            if (cut < limit / 3) cut = limit - 1
            out.add(rest.substring(0, cut + 1).trim())
            rest = rest.substring(cut + 1).trim()
            limit = maxLen
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out
    }
}
