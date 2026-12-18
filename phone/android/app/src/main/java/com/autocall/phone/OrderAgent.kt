package com.autocall.phone

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.core.jsonMapper
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.helpers.MessageAccumulator
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.MessageParam
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.messages.ThinkingConfigDisabled
import com.anthropic.models.messages.Tool
import com.anthropic.models.messages.ToolResultBlockParam
import com.anthropic.models.messages.ToolUseBlock
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.Duration
import java.util.Date
import java.util.Locale

/** What one caller turn led to. */
class Turn(val endCall: Boolean, val outcome: String?, val summary: String?, val failed: Boolean)

/**
 * The conversation with Claude for one phone call.
 * Claude hears the caller as text, replies in text (spoken by the session),
 * and uses four tools: quote_order, place_order, cancel_order, end_call.
 *
 * The rules that must never break are enforced here in code, not only asked for in
 * the instructions: an order is placed only if exactly those items were priced
 * first and the caller has replied since; totals come from the menu, never from
 * Claude; size limits are checked; and "order placed" is only ever reported when
 * the POS accepted it.
 */
class OrderAgent(
    private val settings: AgentSettings,
    private val menu: Menu,
    private val sink: OrderSink,
    private val callId: String,
    private val callerNumber: String?,
    /** Checks each sentence against the menu and the tool results before it is spoken. (Tests pass their own.) */
    private val facts: Facts = Facts(menu, knownNotes(settings))
) {
    private val lines = Lines.of(settings)
    private val say = Say(settings)
    private val client: AnthropicClient = AnthropicOkHttpClient.builder()
        .apiKey(settings.apiKey)
        .timeout(Duration.ofSeconds(12))
        .maxRetries(1)
        .build()

    private val history = ArrayList<MessageParam>()
    /** Every word of every item name, for telling when a sentence only repeats the order. */
    private val menuWords: Set<String> = facts.menuWords
    /** The sums of money the assistant may say: the menu's, and what quotes on this call came to. */
    private val knownAmounts = HashSet<Long>(facts.menuAmounts).apply {
        add(settings.maxOrderTotal)
        if (settings.minOrderTotal > 0) add(settings.minOrderTotal)
    }
    /** Those of them that are what an order, or one line of it, comes to. */
    private val quotedSums = HashSet<Long>()
    /** Everything the caller has said on this call, lower-cased. */
    private val callerSaid = StringBuilder()
    /** The floors the caller has named, as they are written on an order (only when the business delivers to floors). */
    private val heardFloors = LinkedHashSet<String>()
    private val systemPrompt = Prompt.system(settings, menu)
    private val tools = buildTools()

    /** True while this call has an order placed. */
    var orderPlaced = false
        private set
    /** The order as it stands, for the call record. */
    var placedLines: List<OrderLine> = emptyList()
        private set
    var placedTotal = 0L
        private set
    /** How that order reaches the customer: "pickup", "deliver to floor 3", "deliver to Sector 14". */
    var placedHandover = ""
        private set
    var customerName = ""
        private set
    /** True if an order was confirmed by the caller but could not be delivered to the POS. */
    var orderFailed = false
        private set
    /** What that undelivered order was, so staff can still read it on the phone. */
    var failedLines: List<OrderLine> = emptyList()
        private set
    var failedTotal = 0L
        private set

    private var turn = 0
    /** What the assistant said in the turn before this one, and in this one so far. */
    private var heardBefore = ""
    private var saying = StringBuilder()
    private var quotedSig: String? = null
    private var quotedTurn = -1
    private var placedSig: String? = null
    private var placedResult: String? = null
    private var endCallCorrected = false
    /** True once the caller has been told about a quantity price they were just short of. */
    private var quantityPriceTold = false
    /** True once the assistant has made its one suggestion of something to go with the order. */
    private var suggested = false
    /** Every ten-digit number the caller has said on this call. */
    private val heardNumbers = LinkedHashSet<String>()
    /** How many times the caller has said only "hello" so far, with nothing else said yet. */
    private var hellos = 0
    private var onlyHellosSoFar = true
    /** What the staff have been asked to ring this caller back about; empty if they have not been. */
    var callbackReason = ""
        private set
    /** True once a call-back request is on record for this call. Only then may the caller be told the staff will ring. */
    private val callbackOnFile: Boolean get() = callbackReason.isNotEmpty()
    private var callbackSaid = false
    /** Sentences that were kept back from the caller on this call, because they said something not known to be true. */
    val refusals = ArrayList<String>()
    /** True once pickup or delivery has come up: the assistant asked, or the caller said. Nothing to ask when only one is offered. */
    private var handoverRaised = !settings.bothWays
    /** True while the caller has tried to give a number that did not come through as ten digits. */
    private var numberGarbled = false
    /** True once the assistant has been sent back to ask a caller with a hidden number for one. */
    private var numberAskedFor = false
    /** The pickup or delivery place of the order already placed, so a change of only that is not ignored. */
    private var placedWhere: String? = null
    /** The part of the last reply the caller talked over, and the turn in which that matters. */
    private var missed = ""
    private var missedTurn = -1

    /**
     * The caller cut in on the last reply and did not hear [unheard]. If that was where
     * the total was, a yes in their next words is not a yes to the total.
     */
    fun callerMissed(unheard: String) {
        missed = unheard
        missedTurn = turn + 1
    }

    /** Records the opening line the session already spoke, so Claude knows the call has begun. */
    fun begin(greeting: String) {
        val time = SimpleDateFormat("EEEE d MMM, h:mm a", Locale.ENGLISH).format(Date())
        // A hidden number leaves staff no way to reach the customer, so the note asks for one.
        val digits = callerNumber.orEmpty().filter { it.isDigit() }
        // The assistant only ever says the last four digits of a number, so that is all it is given.
        val number = when {
            !settings.useCallerNumber -> "Ask for a contact number after their name (\"${say.askContact}\")"
            digits.length >= 4 -> "The number they are calling from ends in ${Say.spaced(digits.takeLast(4))}"
            else -> "The number they are calling from is hidden, so after their name ask for a contact number (\"${say.askContact}\")"
        }
        history.add(MessageParam.ofUser("[Call connected. $number. Local time: $time.]"))
        history.add(MessageParam.ofAssistant(greeting))
    }

    /**
     * Handles what the caller just said. Each piece of speech is passed to [speak]
     * as soon as it is known, so the caller hears "one second" while a tool runs.
     */
    fun respond(callerText: String, speak: (String) -> Unit): Turn {
        turn++
        heardBefore = saying.toString()
        saying = StringBuilder()
        // A phone number the caller said is worked out here, digit for digit, and handed over.
        val words = callerText.substringAfterLast("] ")
        // The greeting has been said. A caller who answers it with a bare "hello" is told to
        // go ahead, in two words: left to the model, they were greeted and welcomed all over
        // again and asked the same question twice.
        if (onlyHellosSoFar && hellos < 2 && words == callerText && Speech.onlyHello(words, settings.businessName)) {
            val line = if (hellos++ == 0) lines.GO_ON else lines.GO_ON_AGAIN
            history.add(MessageParam.ofUser(callerText))
            history.add(MessageParam.ofAssistant(line))
            saying.append(line).append(' ')
            speak(line)
            return Turn(false, null, null, failed = false)
        }
        onlyHellosSoFar = false
        val numbers = Speech.phoneNumbersIn(words)
        heardNumbers.addAll(numbers)
        if (numbers.isNotEmpty()) numberGarbled = false else if (Speech.soundsLikeANumber(words)) numberGarbled = true
        callerSaid.append(words.lowercase()).append(' ')
        // Where the business delivers to floors of a building, the floor is read from their
        // words here and handed over, like a phone number: the assistant is told which floor
        // it was, and whether the business goes there.
        val floorNote = if (!settings.delivery || !settings.floorMode) "" else {
            val floorsNow = Handover.floorsIn(words, asked = ASKED_FLOOR.containsMatchIn(heardBefore))
            heardFloors.addAll(floorsNow)
            floorsNow.lastOrNull()?.let { f ->
                val said = Handover.label(f).removePrefix("deliver to ")
                if (Areas.match(f, settings.areas) != null)
                    "\n[The floor heard in their words: $said. If that fits what they said, take it as that without asking again, and pass it as address in place_order.]"
                else "\n[The floor heard in their words, $said, is not one the business delivers to. It delivers only to " +
                    "${Areas.describe(settings.areas)}. Tell them so in one sentence" + (if (settings.pickupOn) " and offer pickup.]" else ".]")
            }.orEmpty()
        }
        var withNotes = if (numbers.isEmpty()) callerText else {
            val four = numbers.last().takeLast(4)
            "$callerText\n[They said a phone number. All ten digits have been written down; it ends in ${Say.spaced(four)}. " +
                "Say back only those four digits (\"${say.numberHeard(four)}\"), never the whole number, " +
                "and pass $four as contact_number when you place the order. If you had already read the order back, do not read " +
                "it again: after the four digits just ask \"${say.confirm}\".]"
        }
        withNotes += floorNote
        if (WHERE.containsMatchIn(words) || ASKED_WHERE.containsMatchIn(heardBefore)) handoverRaised = true
        // The assistant suggests something to go with the order once. Left to itself it asks
        // again when the caller answers with something else, which is pushing. So straight
        // after the suggestion it is reminded what counts as a yes, and that it had its one go.
        if (!suggested && SUGGESTION.containsMatchIn(heardBefore)) {
            suggested = true
            withNotes += "\n[Your last reply made your one suggestion of the call. If their words above are not a clear yes to it, " +
                "that is a no: do not mention it again and do not suggest anything else. Go on with the order: their name and " +
                "how they get it if you still need them, then the read-back and \"${say.confirm}\".]"
        }
        history.add(MessageParam.ofUser(withNotes))
        var endCall = false
        var outcome: String? = null
        var summary: String? = null

        // How often in this turn a sentence was kept back because it said something that is
        // not known to be true. The assistant is asked again twice; after that, whatever
        // still fails is simply left out.
        var corrections = 0
        var saidThisTurn = false

        try {
            for (step in 0 until 8) {
                // The reply is read as it is being written. Each sentence is spoken the moment
                // it is complete, so the caller hears the start of the answer while the rest is
                // still on its way. A sentence that could be about an order having gone
                // through waits for the whole reply, because whether it is true is only
                // known once the reply's actions are in.
                val arriving = StringBuilder()
                var spokenUpTo = 0
                var holding = false
                var spokeThisStep = false
                val stepSaid = StringBuilder()
                // Sentences left out because they only said the order back to the caller.
                val echoes = StringBuilder()
                fun withoutEchoes(text: String): String = Speech.sentences(text).mapNotNull { one ->
                    if (Speech.onlyEcho(one, menuWords)) { echoes.append(one).append(' '); null }
                    else Speech.bareQuestion(one)
                }.joinToString(" ")
                // The first sentence of this reply that says something not known to be true, and
                // what is wrong with it. Nothing from that sentence on is spoken.
                var refused: Pair<String, String>? = null
                val askAgain = corrections < 2
                fun vetted(text: String): String {
                    if (refused != null) return ""
                    val fine = ArrayList<String>()
                    for (one in Speech.sentences(text)) {
                        val why = if (!callbackOnFile && promisesCallback(one))
                            "You told the caller the staff will call them, but no call back has been asked for. Call request_callback " +
                                "first, with what the staff should ring about, and say that line only after it has returned ok."
                        else facts.problem(one, knownAmounts, quotedSums, callerSaid.toString())
                        if (why == null) { fine.add(one); continue }
                        refusals.add(one)
                        L.i("Kept back, because it is not known to be true: \"$one\"")
                        if (askAgain) { refused = one to why; break }
                    }
                    return fine.joinToString(" ")
                }
                fun out(text: String) {
                    if (text.isEmpty()) return
                    saying.append(text).append(' ')
                    stepSaid.append(text).append(' ')
                    speak(text)
                    spokeThisStep = true
                    saidThisTurn = true
                }
                val whole = MessageAccumulator.create()
                client.messages().createStreaming(params()).use { stream ->
                    stream.stream().forEach { event ->
                        whole.accumulate(event)
                        event.contentBlockStart().ifPresent { if (arriving.isNotEmpty()) arriving.append(' ') }
                        event.contentBlockDelta().ifPresent { part ->
                            part.delta().text().ifPresent { more ->
                                arriving.append(more.text())
                                val end = if (holding) spokenUpTo else sentenceEnd(arriving, spokenUpTo)
                                if (end > spokenUpTo) {
                                    val sentences = arriving.substring(spokenUpTo, end)
                                    if (WAITS_FOR_ACTIONS.containsMatchIn(sentences)) {
                                        holding = true
                                    } else {
                                        spokenUpTo = end
                                        out(vetted(cleanForSpeech(withoutEchoes(sentences))))
                                        if (refused != null) holding = true
                                    }
                                }
                            }
                        }
                    }
                }
                val message = whole.message()
                history.add(message.toParam())

                val toolUses = message.content().mapNotNull { it.toolUse().orElse(null) }
                var text = if (refused != null) "" else cleanForSpeech(withoutEchoes(arriving.substring(spokenUpTo)))
                // Nothing else to say in this reply: then the echo is better than silence.
                if (text.isEmpty() && refused == null && !spokeThisStep && toolUses.isEmpty()) text = cleanForSpeech(echoes.toString())

                // The goodbye sent along with the order itself, before anyone knows whether the
                // order went through. Only the words that promise nothing are said now; the
                // hang-up waits, and the closing line is asked for once the result is in.
                val endsTooEarly = toolUses.any { it.name() == "end_call" } &&
                    toolUses.any { it.name() == "place_order" || it.name() == "cancel_order" }
                if (endsTooEarly) text = Speech.sentences(text).takeWhile { !CLAIMS.containsMatchIn(it) }.joinToString(" ")
                // Anything about the staff ringing back that is sent in the same step as the
                // request for it waits: the request's result gives the one line to say, a moment
                // from now. Said here as well, the caller would hear it twice.
                if (toolUses.any { it.name() == "request_callback" }) {
                    text = Speech.sentences(text).filterNot { CALLBACK_TALK.containsMatchIn(it) }.joinToString(" ")
                }
                text = vetted(text)

                // A goodbye that claims an order which does not exist must not be spoken.
                val falseClaim = !endsTooEarly && toolUses.any { isFalseOrderClaim(it) }
                if (!falseClaim) out(text)

                val stop = message.stopReason().orElse(null)
                if (stop == StopReason.REFUSAL) {
                    L.e("Claude declined to answer this turn")
                    speak(lines.declined(settings.feminine))
                    return Turn(false, null, null, failed = false)
                }

                // Something was kept back: the assistant is told what, why, and how much of its
                // reply the caller did hear, and answers again from there.
                val keptBack = refused
                if (keptBack != null) corrections++
                val correction = keptBack?.let { (sentence, why) ->
                    "[Checked before it was spoken, and NOT said to the caller: \"$sentence\", nor anything after it. $why " +
                        (if (stepSaid.isBlank()) "The caller has heard nothing of this reply."
                        else "Of this reply the caller has heard only: \"${stepSaid.toString().trim()}\".") +
                        " Answer again from there, without repeating what they heard. Say only what the menu, the tool results and " +
                        "the caller's own words give you. If you do not know something, say that you are not sure and ask the " +
                        "staff to call them back (request_callback). Do not mention this check to the caller, and do not apologise for " +
                        "a mistake they never heard: just give the right answer.]"
                }
                if (toolUses.isEmpty()) {
                    if (correction == null) break
                    history.add(MessageParam.ofUser(correction))
                    continue
                }

                // Every tool call in the message gets its result, all in one user message.
                val results = ArrayList<ContentBlockParam>()
                for (use in toolUses) {
                    val (content, isError) = when {
                        use.name() == "end_call" && endsTooEarly -> error(
                            "too_early",
                            "You asked to end the call in the same step as the order, before its result was known. The result is in " +
                                "this message. In this reply the caller has heard only: \"$text\". Now say the closing line that fits " +
                                "the result, and call end_call again together with it."
                        )
                        // The goodbye itself was kept back: the call must not end on words nobody heard.
                        use.name() == "end_call" && keptBack != null -> error(
                            "not_yet",
                            "Your closing words were not spoken (the note below says why), so the call has not ended. " +
                                "Say them again correctly, and call end_call again together with them."
                        )
                        else -> runTool(use)
                    }
                    if (use.name() == "end_call" && !isError) {
                        endCall = true
                        val input = inputOf(use)
                        outcome = input.optString("outcome").ifBlank { null }
                        summary = input.optString("summary").ifBlank { null }
                    }
                    results.add(
                        ContentBlockParam.ofToolResult(
                            ToolResultBlockParam.builder().toolUseId(use.id()).content(content).isError(isError).build()
                        )
                    )
                }
                if (correction != null) results.add(ContentBlockParam.ofText(correction))
                history.add(MessageParam.ofUserOfContentBlockParams(results))
                if (endCall) break
            }
            // Every sentence it tried was kept back, three times running. The caller is not
            // left in silence, and is not told something made up either.
            if (!saidThisTurn && corrections > 0) {
                // This line promises a call back, so one goes on record first.
                noteCallback("The assistant could not answer this: \"${words.take(160)}\"", customerName.ifBlank { "Guest" }, callerNumber)
                saying.append(lines.NOT_SURE).append(' ')
                speak(lines.NOT_SURE)
            }
            return Turn(endCall, if (endCall) trueOutcome(outcome) else null, summary, failed = false)
        } catch (e: UnauthorizedException) {
            L.e("Anthropic rejected the API key", e)
        } catch (e: RateLimitException) {
            L.e("Anthropic rate limit reached", e)
        } catch (e: AnthropicServiceException) {
            L.e("Anthropic returned HTTP ${e.statusCode()}", e)
        } catch (e: AnthropicIoException) {
            L.e("Could not reach Anthropic", e)
        } catch (e: Exception) {
            L.e("Agent turn failed", e)
        }
        return Turn(false, null, null, failed = true)
    }

    /** The outcome for the call record comes from what happened, not from what Claude wrote. */
    fun trueOutcome(claimed: String?): String = when {
        orderPlaced -> "order_placed"
        // The caller said yes and the POS never got it: staff need to see that above all else.
        orderFailed -> "order_failed"
        // Nothing was ordered, and somebody now has to ring this caller.
        callbackOnFile -> "callback"
        claimed == null || claimed == "order_placed" -> "no_order"
        else -> claimed
    }

    private fun isFalseOrderClaim(use: ToolUseBlock): Boolean =
        use.name() == "end_call" && !orderPlaced && !endCallCorrected &&
            inputOf(use).optString("outcome") == "order_placed"

    /** One tiny request, used by the "Check connections" button. */
    fun ping(): String {
        val message = client.messages().create(
            MessageCreateParams.builder()
                .model(settings.model)
                .maxTokens(64L)
                .thinking(ThinkingConfigDisabled.builder().build())
                .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
                .addUserMessage("Reply with the single word: ready")
                .build()
        )
        return message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString(" ").trim()
    }

    private fun params(messages: List<MessageParam> = history, maxTokens: Long = 1024L): MessageCreateParams {
        val b = MessageCreateParams.builder()
            .model(settings.model)
            .maxTokens(maxTokens)
            // Replies must come back quickly on a live call: no thinking, lowest effort.
            .thinking(ThinkingConfigDisabled.builder().build())
            .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
            .systemOfTextBlockParams(
                listOf(
                    TextBlockParam.builder()
                        .text(systemPrompt)
                        .cacheControl(CacheControlEphemeral.builder().build())
                        .build()
                )
            )
            .messages(messages)
        for (t in tools) b.addTool(t)
        return b.build()
    }

    /**
     * The first request of a call is the slow one: the connection has to be opened and
     * the long instructions read in, which takes two or three seconds, where later ones
     * take under one. This makes that first request while the greeting is playing, with
     * nothing in it, so that the caller's first words get a quick answer too. It touches
     * nothing the conversation uses, and if it fails nothing is lost.
     */
    fun warmUp() {
        runCatching { client.messages().create(params(listOf(MessageParam.ofUser("hello")), maxTokens = 1L)) }
    }

    // ------------------------------------------------------------------ tools

    private fun inputOf(use: ToolUseBlock): JSONObject =
        runCatching { JSONObject(jsonMapper().writeValueAsString(use._input())) }.getOrElse { JSONObject() }

    private fun itemsOf(input: JSONObject): List<Pair<String, Int>> {
        val arr = input.optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = o.optString("name").trim()
            val qty = o.optInt("qty", 0)
            if (name.isEmpty() || qty <= 0) null else name to qty
        }
    }

    private fun quoteJson(q: Quote): JSONObject = JSONObject()
        .put("lines", JSONArray().apply {
            for (l in q.lines) put(
                JSONObject().put("name", l.name).put("qty", l.qty)
                    .put("unit_price", l.unitPrice).put("line_total", l.lineTotal)
                    .put("bulk_price_applied", l.bulk)
            )
        })
        .put("total_rupees", q.total)

    private fun error(code: String, hint: String, fill: (JSONObject) -> Unit = {}): Pair<String, Boolean> =
        JSONObject().put("error", code).also(fill).put("hint", hint).toString() to true

    private fun signature(q: Quote): String =
        q.lines.sortedBy { it.name }.joinToString("|") { "${it.name}x${it.qty}" }

    /** Prices the items and applies the limits. Returns the quote, or the error to hand back to Claude. */
    private fun check(input: JSONObject): Pair<Quote?, Pair<String, Boolean>?> {
        val q = menu.quote(itemsOf(input))
        if (q.unavailable.isNotEmpty() && q.unknown.isEmpty()) {
            return null to error(
                "not_available",
                "These are on the menu but not available right now. Tell the caller and offer something else."
            ) { o -> o.put("not_available", JSONArray(q.unavailable)) }
        }
        if (q.unknown.isNotEmpty()) {
            return null to error(
                "unknown_items",
                "These are not on the menu under that name. Offer the closest items or ask the caller which one they mean."
            ) { o ->
                o.put("unknown", JSONArray(q.unknown))
                o.put("closest", JSONObject().apply { for (u in q.unknown) put(u, JSONArray(menu.suggest(u))) })
            }
        }
        if (q.lines.isEmpty()) return null to error("empty_order", "There are no items yet. Ask what they would like.")

        val tooMany = q.lines.filter { it.qty > settings.maxQtyPerItem }
        if (tooMany.isNotEmpty()) {
            return null to error(
                "quantity_too_large",
                "The phone line does not take this many. Check you heard the number right; if they really want it, " +
                    "call request_callback with the order they want as the reason, and tell them a staff member will call them. Do not place it."
            ) { o ->
                o.put("max_per_item", settings.maxQtyPerItem)
                o.put("items", JSONArray(tooMany.map { "${it.name} x${it.qty}" }))
            }
        }
        if (q.total > settings.maxOrderTotal) {
            return null to error(
                "order_too_large",
                "The total is above what the phone line takes. Call request_callback with the order they want as the reason, " +
                    "and tell them a staff member will call them about it. Do not place it."
            ) { o -> o.put("total_rupees", q.total).put("max_total_rupees", settings.maxOrderTotal) }
        }
        return q to null
    }

    private fun runTool(use: ToolUseBlock): Pair<String, Boolean> {
        val input = inputOf(use)
        return try {
            when (use.name()) {
                "quote_order" -> quoteOrder(input)
                "place_order" -> placeOrder(input)
                "cancel_order" -> cancelOrder()
                "request_callback" -> requestCallback(input)
                "end_call" -> endCall(input)
                else -> error("unknown_tool", "There is no such tool.")
            }
        } catch (e: Exception) {
            L.e("Tool ${use.name()} failed", e)
            error("temporary_failure", "The order system had a problem. Apologise, call request_callback with what they wanted, and tell them a staff member will call them.")
        }
    }

    private fun quoteOrder(input: JSONObject): Pair<String, Boolean> {
        val (q, problem) = check(input)
        if (q == null) return problem!!
        // Pricing the same order again after the caller said yes must not reset the clock:
        // what counts is the first turn in which this exact order was priced.
        val sig = signature(q)
        if (sig != quotedSig) {
            quotedSig = sig
            quotedTurn = turn
        }
        // What this order comes to may now be said: nothing else may be said as a total.
        knownAmounts.add(q.total); quotedSums.add(q.total)
        for (l in q.lines) {
            knownAmounts.add(Math.round(l.lineTotal)); quotedSums.add(Math.round(l.lineTotal))
            knownAmounts.add(Math.round(l.unitPrice))
        }
        val json = quoteJson(q)
        // One short of a quantity price (or two short, where it starts at five): the caller is
        // told what that price is, once in the call, as a fact about what things cost. The
        // menu knows this for certain; left to notice it by itself the model mostly does not.
        if (!quantityPriceTold) {
            val near = q.lines.mapNotNull { l ->
                val item = menu.find(l.name) ?: return@mapNotNull null
                val min = item.bulkMinQty ?: return@mapNotNull null
                val each = item.bulkPrice ?: return@mapNotNull null
                if (l.qty == min - 1 || (min >= 5 && l.qty == min - 2)) "${l.name}: $min or more at ${Menu.fmtPrice(each)} rupees per piece" else null
            }
            if (near.isNotEmpty()) {
                quantityPriceTold = true
                json.put("almost_a_quantity_price", JSONArray(near))
                json.put(
                    "tell_the_caller",
                    "In the read-back, add one short sentence telling them this, as information only, with the per-piece price " +
                        "(for example " + (if (settings.english) "\"By the way, it's 45 rupees per piece if you take 5.\"" else "\"वैसे 5 लेने पर 45 rupees per piece पड़ता है।\"") +
                        "). Do not ask them to change the quantity."
                )
            }
        }
        if (!handoverRaised) {
            json.put(
                "ask_first",
                "You have not yet asked whether this is a pickup or a delivery. Unless they have just " +
                    "asked what it costs, do not say the total yet: ask \"${say.askHandover}\" and give the " +
                    "one read-back, with the total, after they answer."
            )
        }
        if (settings.minOrderTotal > 0 && q.total < settings.minOrderTotal) {
            json.put(
                "below_minimum",
                "This comes to less than the minimum order of ${settings.minOrderTotal} rupees, so it cannot be placed as it is. " +
                    "Tell the caller and ask whether they would like to add something."
            )
        }
        val big = q.lines.filter { it.qty >= 10 }
        if (big.isNotEmpty()) {
            json.put("double_check", JSONArray(big.map { "${it.name} x${it.qty}" }))
            json.put("hint", "These quantities are unusually large. Say each number again clearly and get an explicit yes.")
        }
        return json.toString() to false
    }

    private fun placeOrder(input: JSONObject): Pair<String, Boolean> {
        val (q, problem) = check(input)
        if (q == null) return problem!!
        val sig = signature(q)
        knownAmounts.add(q.total); quotedSums.add(q.total)

        if (settings.minOrderTotal > 0 && q.total < settings.minOrderTotal) {
            return error(
                "below_minimum",
                "The minimum order is ${settings.minOrderTotal} rupees and this comes to ${q.total}. Tell the caller and ask whether " +
                    "they would like to add something. Do not place it as it is."
            ) { o -> o.put("total_rupees", q.total).put("min_total_rupees", settings.minOrderTotal) }
        }

        // Pickup, or delivered. Where both are offered the caller has to have been asked, or to
        // have said: an order must not go out as a pickup because nobody raised it.
        val how = when {
            !settings.delivery -> "pickup"
            !settings.pickupOn -> "delivery"
            else -> input.optString("handover").trim().lowercase()
        }
        if ((how != "pickup" && how != "delivery") || !handoverRaised) {
            handoverRaised = true
            return error(
                "ask_pickup_or_delivery",
                "You have not asked whether they will pick it up or want it delivered. " +
                    "Ask now, as one short question: \"${say.askHandover}\". Place the order when they have " +
                    "answered; you do not need to read the order back again."
            )
        }
        val said = (input.optString("address").ifBlank { input.optString("floor") }).trim()
        if (how == "delivery" && said.isEmpty()) {
            return error(
                "ask_address",
                "A delivery needs to know where to go. Ask \"${say.askWhere}\" and place the order when they have answered."
            )
        }
        val deliverTo: String? = if (how != "delivery") null else Areas.match(said, settings.areas)
        if (how == "delivery" && deliverTo == null) {
            return error(
                "area_not_served",
                "The business does not deliver there. It delivers only to ${Areas.describe(settings.areas)}. " +
                    "Tell the caller that in one sentence" + (if (settings.pickupOn) " and offer pickup instead (\"${say.offerPickup}\")" else "") +
                    ". Do not place this as a delivery."
            ) { o -> o.put("address", said) }
        }
        // A floor has to be the one the caller said. Where their words could be made out,
        // a different floor is the model's slip, and an order sent to it would be lost.
        if (deliverTo != null && settings.floorMode && heardFloors.isNotEmpty() && deliverTo !in heardFloors) {
            return error(
                "floor_not_said",
                "The caller did not say that floor. The floor they said was ${heardFloors.last()}. If that is right, place the order " +
                    "with it. If you are not sure, ask \"${say.askWhere}\" again."
            )
        }
        val where = Handover.label(deliverTo)

        // Asked again for the order that is already placed: nothing more to do.
        if (orderPlaced && sig == placedSig && where == placedWhere) return placedResult!! to false

        // For a simple order the assistant sometimes reads the price straight off the menu
        // without pricing it first. That is fine as long as what the caller just agreed to
        // was the right total: check that this total is what they were told.
        if (sig != quotedSig && Regex("(?<!\\d)${q.total}(?!\\d)").containsMatchIn(heardBefore)) {
            quotedSig = sig
            quotedTurn = turn - 1
        }
        if (sig != quotedSig) {
            return error(
                "not_quoted",
                "These exact items have not been priced. Call quote_order with the full list, read the order and total " +
                    "to the caller, and place it only after they say yes."
            )
        }
        if (quotedTurn >= turn) {
            return error(
                "not_confirmed",
                "The caller has not heard this total yet. Read the order and total back now, and call place_order only " +
                    "after their next reply is a clear yes."
            )
        }
        if (missedTurn == turn && Regex("(?<!\\d)${q.total}(?!\\d)").containsMatchIn(missed)) {
            return error(
                "not_heard",
                "The caller cut in before you had said the total, so they have not agreed to it. Tell them the order and " +
                    "the total again now, and call place_order only after their next reply is a clear yes."
            )
        }

        val name = input.optString("customer_name").trim().ifBlank { "Guest" }
        val notes = input.optString("notes").trim()
        val replacing = orderPlaced
        // A number the caller dictated wins over the one the call came from. The assistant
        // is only given its last four digits; the whole number was written down here as it
        // was said, so a digit the model gets wrong can never reach the order.
        // A number that did not come through is asked for once more, not for ever: a caller
        // who then drops the idea still gets their order, under the number they rang from.
        val garbled = numberGarbled
        numberGarbled = false
        val calling = if (settings.useCallerNumber) callerNumber else null
        val (phone, numberProblem) = contactNumber(input.optString("contact_number"), calling, heardNumbers, garbled)
        if (numberProblem != null) return error("bad_contact_number", numberProblem)
        // No number leaves staff no way to reach them. Asked for once; a caller who will not
        // give one can still order, and staff see that on the order.
        if (phone == null && !numberAskedFor) {
            numberAskedFor = true
            return error(
                "ask_contact_number",
                "You have no contact number for this order. Ask for one (\"${say.askContact}\") and place " +
                    "the order when they have answered. If they would rather not give one, place it without."
            )
        }

        val resp = try {
            sendWithRetry {
                sink.createOrder(callId, name, phone, q.lines, notes, replace = replacing, calledFrom = callerNumber, deliverTo = deliverTo)
            }
        } catch (e: Exception) {
            L.e("Could not save the order", e)
            if (!replacing) markFailed(q, name)
            return error(
                "pos_unreachable",
                if (replacing) "The change did NOT go through; the earlier order still stands. Say so honestly, call request_callback with the change they wanted, and tell them a staff member will call them."
                else "The order did NOT go through. Say so honestly. Then call request_callback with the whole order as the reason, and tell them a staff member will call them. Do not say it is confirmed."
            )
        }

        if (!resp.optBoolean("ok")) {
            val code = resp.optString("error", "pos_error")
            L.e("The order was refused: $code")
            return when (code) {
                "already_taken" -> error(
                    "already_taken",
                    "The staff have already started on the first order, so it can no longer be changed from the phone. " +
                        "Tell the caller the first order stands, call request_callback with the change they wanted, and tell them a staff member will call them."
                )
                "floor_not_served", "area_not_served" -> error(
                    "area_not_served",
                    "The business does not deliver there. Tell the caller" + (if (settings.pickupOn) ", and offer pickup instead" else "") + ". Nothing has been placed."
                )
                "unknown_items" -> error("unknown_items", "The order system does not have these items any more. Tell the caller and offer something else.") { o ->
                    o.put("unknown", resp.optJSONArray("unknown") ?: JSONArray())
                }
                else -> {
                    if (!replacing) markFailed(q, name)
                    error(code, "The order did NOT go through. Say so honestly, call request_callback with the whole order as the reason, and tell them a staff member will call them.")
                }
            }
        }
        // An older POS script ignores "replace" and answers with the first order unchanged.
        if (replacing && !resp.optBoolean("replaced")) {
            return error(
                "change_not_supported",
                "The first order stands and could not be changed from the phone. Call request_callback with the change they wanted, and tell the caller a staff member will call them."
            )
        }

        orderPlaced = true
        orderFailed = false
        placedSig = sig
        placedLines = q.lines
        placedTotal = q.total
        placedWhere = where
        placedHandover = where
        customerName = name
        val practice = resp.optString("id") == "PRACTICE"
        L.i((if (practice) "Practice run, order taken and saved nowhere: " else if (replacing) "Order updated: " else "Order saved: ") +
            "${q.lines.joinToString { "${it.name} x${it.qty}" }} (₹${q.total}), $where")
        val result = quoteJson(q).put("ok", true)
            .put("handover", where)
            .put("status", if (replacing) "The earlier order was replaced with this one."
            else "The order is placed. The staff have it now.")
            .toString()
        placedResult = result
        return result to false
    }

    private fun markFailed(q: Quote, name: String) {
        orderFailed = true
        failedLines = q.lines
        failedTotal = q.total
        customerName = name
    }

    private fun cancelOrder(): Pair<String, Boolean> {
        if (!orderPlaced) return """{"ok":true,"status":"No order had been placed on this call, so there is nothing to cancel."}""" to false
        val resp = try {
            sendWithRetry { sink.cancelOrder(callId) }
        } catch (e: Exception) {
            L.e("Could not cancel the order", e)
            return error("pos_unreachable", "The order was NOT cancelled. Say so honestly, call request_callback saying they want it cancelled, and tell them a staff member will call them.")
        }
        if (!resp.optBoolean("ok")) {
            return when (val code = resp.optString("error", "pos_error")) {
                "already_taken" -> error("already_taken", "The staff have already started on the order, so it cannot be cancelled from the phone. Call request_callback saying they want it cancelled, and tell them a staff member will call them.")
                else -> error(code, "The order could not be cancelled from the phone. Call request_callback saying they want it cancelled, and tell them a staff member will call them.")
            }
        }
        L.i("Order cancelled at the caller's request")
        orderPlaced = false
        placedSig = null
        placedResult = null
        placedLines = emptyList()
        placedTotal = 0
        placedWhere = null
        placedHandover = ""
        return """{"ok":true,"status":"The order was withdrawn. No order stands for this call now."}""" to false
    }

    /**
     * Puts a call-back request on record: in the phone's own list always, and on the POS
     * too if one is set up. Only after this may the caller be told the staff will ring.
     */
    private fun noteCallback(reason: String, name: String, phone: String?) {
        val first = !callbackOnFile
        val why = reason.trim().replace(Regex("\\s+"), " ").take(240).ifEmpty { "The caller asked for a call back." }
        if (why !in callbackReason) callbackReason = listOf(callbackReason, why).filter { it.isNotEmpty() }.joinToString(" Also: ").take(480)
        L.i((if (first) "Call back asked for: " else "Call back, also: ") + why)
        // The POS is told in the background: the caller is not kept waiting on it, and the
        // phone's own record of the call carries the request whatever the POS answers.
        val all = callbackReason
        Thread({
            runCatching { sink.requestCallback(callId, name, phone, callerNumber, all) }
                .onFailure { L.e("The call-back request could not be saved. It is in this phone's Recent calls.", it) }
                .onSuccess { r -> if (!r.optBoolean("ok")) L.i("The call-back request was not saved (${r.optString("error")}). It is in this phone's Recent calls.") }
        }, "autocall-callback").apply { isDaemon = true }.start()
    }

    private fun requestCallback(input: JSONObject): Pair<String, Boolean> {
        val reason = input.optString("reason").trim()
        if (reason.length < 4) return error("no_reason", "Say in one English sentence what the staff should ring this caller about, and call request_callback again.")
        val garbled = numberGarbled
        numberGarbled = false
        val (phone, numberProblem) = contactNumber(input.optString("contact_number"), callerNumber, heardNumbers, garbled)
        if (numberProblem != null) return error("bad_contact_number", numberProblem)
        if (phone == null) {
            return error(
                "ask_contact_number",
                "Their number is hidden, so the staff would have nothing to ring. Ask for a contact number " +
                    "(\"${say.askContact}\"), and call request_callback again when they have given it."
            )
        }
        val name = input.optString("customer_name").trim().ifBlank { customerName.ifBlank { "Guest" } }
        if (customerName.isBlank() && name != "Guest") customerName = name
        val again = callbackOnFile && callbackSaid
        noteCallback(reason, name, phone)
        callbackSaid = true
        val o = JSONObject().put("ok", true)
        if (again) {
            o.put("status", "Added to the call back the staff already owe this caller.")
            o.put("say", lines.CALL_BACK_MORE)
            o.put("note", "Say just that. Do not say again that the number is noted: they have heard it once on this call.")
        } else {
            o.put("status", "The staff have been asked to ring this caller.")
            o.put("say", lines.CALL_BACK)
            o.put("note", "Say exactly that sentence now, once" +
                (if (!settings.english) " (to a caller speaking English: \"${Defaults.CALLBACK_LINE_ENGLISH}\")" else "") + ". " +
                "Then go on with their order if there is one. If there is nothing more to do, say a short goodbye and end the call.")
        }
        return o.toString() to false
    }

    private fun endCall(input: JSONObject): Pair<String, Boolean> {
        if (input.optString("outcome") == "order_placed" && !orderPlaced && !endCallCorrected) {
            endCallCorrected = true
            return error(
                "no_order_placed",
                "No order has been placed on this call, so do not tell the caller it is confirmed. If they said yes to the " +
                    "read-back, call place_order now. Otherwise say goodbye and end the call with outcome no_order."
            )
        }
        return """{"ok":true}""" to false
    }

    /** One quick second try: the POS webhook is slow to wake and safe to repeat (it recognises the call). */
    /**
     * True while an order is on its way to the POS. The call session does not cut this
     * short when the caller hangs up: the order may already have arrived, and what the
     * phone records has to match what the staff see.
     */
    @Volatile var sending = false
        private set

    /** True when an order has been read out and is waiting for the caller's yes. */
    val waitingForYes: Boolean get() = quotedSig != null && quotedSig != placedSig

    private fun sendWithRetry(send: () -> JSONObject): JSONObject {
        sending = true
        try {
            return try {
                send()
            } catch (first: Exception) {
                L.e("POS request failed, trying once more", first)
                Thread.sleep(700)
                send()
            }
        } finally {
            sending = false
        }
    }

    private fun buildTools(): List<Tool> {
        val items = mapOf(
            "type" to "array",
            "description" to "The complete order: every item with its exact menu name and a quantity.",
            "items" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "name" to mapOf("type" to "string", "description" to "Exact item name from the menu"),
                    "qty" to mapOf("type" to "integer", "description" to "How many pieces")
                ),
                "required" to listOf("name", "qty")
            )
        )
        fun tool(name: String, description: String, props: Map<String, Any>, required: List<String>): Tool {
            val properties = Tool.InputSchema.Properties.builder()
            for ((k, v) in props) properties.putAdditionalProperty(k, JsonValue.from(v))
            return Tool.builder()
                .name(name)
                .description(description)
                .inputSchema(Tool.InputSchema.builder().properties(properties.build()).required(required).build())
                .build()
        }
        return listOf(
            tool(
                "quote_order",
                "Price the complete order using the menu's real prices, including quantity prices. " +
                    "Call this before telling the caller any total, and again whenever the order changes.",
                mapOf("items" to items), listOf("items")
            ),
            tool(
                "place_order",
                "Save the confirmed order for the staff. Only works after quote_order priced exactly these items " +
                    "and the caller then said a clear yes to the read-back. If an order from this call has already been " +
                    "placed, calling it with a new complete list replaces that order.",
                buildMap<String, Any> {
                    put("customer_name", mapOf("type" to "string", "description" to "The caller's name as they said it"))
                    put("items", items)
                    put(
                        "notes", mapOf(
                            "type" to "string",
                            "description" to "Anything the staff should know: 'less spicy', a time to collect, directions. Empty if nothing."
                        )
                    )
                    if (settings.bothWays) put(
                        "handover", mapOf(
                            "type" to "string",
                            "enum" to listOf("pickup", "delivery"),
                            "description" to "What the caller chose: they pick it up, or it is delivered."
                        )
                    )
                    if (settings.delivery) put(
                        "address", mapOf(
                            "type" to "string",
                            "description" to if (settings.floorMode)
                                "For a delivery: the floor the caller said, as a number (\"3\"), or \"Ground\" or \"Basement 1\". Leave out for pickup."
                            else "For a delivery: where to deliver, exactly as the caller said it. Leave out for pickup."
                        )
                    )
                    put(
                        "contact_number", mapOf(
                            "type" to "string",
                            "description" to "Leave this out, unless the caller dictated a number other than the one they are calling from, or their number is hidden, or you were told to ask for one. Then: the last four digits of the number they dictated, as the note under their words gave them. Never the number they are calling from."
                        )
                    )
                },
                listOf("customer_name", "items") + (if (settings.bothWays) listOf("handover") else emptyList())
            ),
            tool(
                "cancel_order",
                "Withdraw the order this call already placed, when the caller no longer wants it.",
                emptyMap(), emptyList()
            ),
            tool(
                "request_callback",
                "Ask the staff to ring this caller back. Use it whenever the caller needs something you cannot do or do not " +
                    "know. Their number is noted with it. Only after it returns ok may you tell the caller that a staff member will call.",
                mapOf(
                    "reason" to mapOf(
                        "type" to "string",
                        "description" to "One sentence in English for the staff: what to ring this caller about, with any items and quantities they mentioned."
                    ),
                    "customer_name" to mapOf("type" to "string", "description" to "The caller's name, if they have said it."),
                    "contact_number" to mapOf(
                        "type" to "string",
                        "description" to "Leave this out, unless the caller dictated a number other than the one they are calling from, or their number is hidden. Then: the last four digits of the number they dictated."
                    )
                ),
                listOf("reason")
            ),
            tool(
                "end_call",
                "Hang up. Call this in the same turn as your goodbye, once the conversation is finished.",
                mapOf(
                    "outcome" to mapOf(
                        "type" to "string",
                        "enum" to listOf("order_placed", "no_order", "handoff", "wrong_number", "abusive")
                    ),
                    "summary" to mapOf(
                        "type" to "string",
                        "description" to "One sentence in English for the call log: who called and what happened."
                    )
                ),
                listOf("outcome", "summary")
            )
        )
    }

    /** Telling the caller that the staff will ring them, in the usual words or in the owner's own call-back line. */
    private fun promisesCallback(sentence: String): Boolean {
        if (CALLBACK_PROMISE.containsMatchIn(sentence)) return true
        fun norm(t: String) = t.lowercase().filter { it.isLetterOrDigit() }
        val line = norm(lines.CALL_BACK)
        val said = norm(sentence)
        return line.length >= 12 && said.length >= 12 && (said.contains(line) || line.contains(said))
    }

    companion object {
        /** What the owner wrote that the assistant may repeat: the notes, the delivery area, the payment note and the hours. */
        fun knownNotes(s: AgentSettings): String =
            listOf(s.notes, s.deliveryArea, s.paymentNote, s.hoursText, s.deliveryAreas.joinToString(", "))
                .filter { it.isNotBlank() }.joinToString("\n")

        /** Removes characters a voice should not read out. */
        // Two formal words the model still reaches for now and then, and a few Hindi words it
        // sometimes spells in Latin letters, which the voice then mispronounces.
        private val EVERYDAY = listOf(
            Regex("धन्यवाद|शुक्रिया|\\bshukriya\\b", RegexOption.IGNORE_CASE) to "thank you", Regex("कृपया") to "please",
            // "व" for "and" is written Hindi; nobody says it on the phone.
            Regex("(?<=\\s)व(?=\\s)") to "और",
            Regex("\\baur\\b", RegexOption.IGNORE_CASE) to "और", Regex("\\bnaam\\b", RegexOption.IGNORE_CASE) to "नाम",
            Regex("\\babhi\\b", RegexOption.IGNORE_CASE) to "अभी", Regex("\\bhai\\b", RegexOption.IGNORE_CASE) to "है",
            Regex("\\bnahi[n]?\\b", RegexOption.IGNORE_CASE) to "नहीं", Regex("\\bkya\\b", RegexOption.IGNORE_CASE) to "क्या"
        )

        /** Words that mark a sentence which may claim an order went through, or say goodbye. */
        private val WAITS_FOR_ACTIONS = Regex(
            "(?i)order|ऑर्डर|आर्डर|ओर्डर|bye|thank|धन्यवाद|शुक्रिया|place|confirm|कन्फर्म|भेज|counter|काउंटर|ready|तैयार|हो गया|कर दिया|" +
                "staff|स्टाफ|call कर|call back|will call|note कर"
        )

        /**
         * Where the finished sentences in [text] end, looking from [from]. A sentence is
         * finished once the next one has begun. Returns [from] if there is not yet a
         * sentence worth saying on its own.
         */
        fun sentenceEnd(text: CharSequence, from: Int): Int {
            var end = from
            for (i in from until text.length - 1) {
                val c = text[i]
                val stop = c == '।' || c == '?' || c == '!' ||
                    // a full stop, but not the one in "Rs. 50" or "1.5"
                    (c == '.' && i - from >= 3 && text[i - 1].isLetter() && text[i - 2].isLetter() && text[i - 3].isLetter())
                if ((stop && text[i + 1].isWhitespace()) || c == '\n') end = i + 1
            }
            return if (end - from >= 12) end else from
        }

        /**
         * The number an order is saved under, and what to tell the assistant if it cannot
         * be settled. [given] is what the assistant passed as contact_number: the last four
         * digits of a number the caller dictated, or nothing. [heard] are the ten-digit
         * numbers the caller said on this call. [garbled] is true if they tried to give
         * one that did not come through as ten digits.
         */
        fun contactNumber(given: String, callerNumber: String?, heard: Collection<String>, garbled: Boolean): Pair<String?, String?> {
            val digits = given.filter { it.isDigit() }
            val calling = callerNumber.orEmpty().filter { it.isDigit() }.takeLast(10)
            val hidden = calling.length < 4
            fun same(number: String) = if (digits.length >= 10) number == digits.takeLast(10) else number.endsWith(digits.takeLast(4))
            return when {
                // A try at a number that was not made out must not be passed over in silence.
                garbled -> null to "The number was not heard as ten digits. Ask the caller to say it once more, digit by digit, " +
                    "then say back its last four digits."
                digits.isEmpty() -> (if (hidden) heard.lastOrNull() else callerNumber) to null
                heard.any { same(it) } -> heard.last { same(it) } to null
                // The assistant passing the last four digits of the calling number itself: that is
                // the number the order is saved under anyway.
                !hidden && same(calling) -> callerNumber to null
                heard.isNotEmpty() -> null to "That is not the number the caller said. Theirs ends in " +
                    "${heard.last().takeLast(4).toList().joinToString(" ")}. Say those four digits back to them, and place the " +
                    "order with them after they say yes."
                digits.length in 10..13 -> digits.takeLast(10) to null
                // No number was dictated on this call: the order stays under the calling number,
                // which is the one the caller was told in the read-back.
                !hidden -> callerNumber to null
                else -> null to "The number was not heard as ten digits. Ask the caller to say it once more, digit by digit, " +
                    "then say back its last four digits."
            }
        }

        /** Telling the caller that the staff will ring them: true only once a call back is on record. */
        private val CALLBACK_PROMISE = Regex(
            "(?i)(?:\\bstaff\\b|स्टाफ|\\bmember\\b|हम|\\bwe\\b)[^।.!?]*(?:call कर|कॉल कर|call back|will call|call you)|number note कर|noted your number"
        )

        /** Any mention of the staff or of being rung: held back in the step that asks for the call back. */
        private val CALLBACK_TALK = Regex("(?i)\\bstaff\\b|स्टाफ|call back|call कर|कॉल|number note कर|noted your number|will call")

        /** Words that tell the caller how an order turned out, or take leave of them. */
        private val CLAIMS = Regex("(?i)हो गया|हो गई|हो चुका|placed|भेज दिया|thank|bye|पहुँचा|pickup कर|payment|cancel(?:led)? (?:हो|कर दिया)")

        /** The caller saying how they want the order: collected, or brought to their floor. */
        private val WHERE = Regex(
            "(?i)pick\\s?-?up|पिक\\s?अप|deliver|डिलीवर|डिलिवर|floor|फ्लोर|फ़्लोर|मंज़िल|मंजिल|counter से|काउंटर से|" +
                "ऊपर भेज|भिजवा|लेने आ|आकर ले|खुद ले|collect|address|एड्रेस|घर पर|home"
        )

        /** The assistant asking which floor, and only that. A bare "तीसरा" in reply is then a floor. */
        private val ASKED_FLOOR = Regex(
            "(?i)(?:कौन\\s?सा|कौन\\s?सी|कौन\\s?से|किस|which|what)\\s+(?:floor|फ्लोर|फ़्लोर|मंज़िल|मंजिल)|" +
                "(?:floor|फ्लोर|फ़्लोर)\\s+(?:number\\s+)?(?:बता|कौन|क्या)"
        )

        /** The assistant asking them: a question with pickup, delivery or the floor in it. */
        private val ASKED_WHERE = Regex("(?i)(?:pick\\s?-?up|पिक\\s?अप|deliver|डिलीवर|डिलिवर|floor|फ्लोर|फ़्लोर|address|एड्रेस)[^।.!?]*[?।]")

        /** How the assistant's suggestion of an extra item, or of a bigger quantity, is worded. */
        private val SUGGESTION = Regex("ले लें क्या|भी लेंगे क्या|और ले लें|कर दूँ क्या|try करेंगे क्या|would you like (?:a|an|some|to add)")

        // The model's name for looking up a price. Callers hear "Quote निकाल रहा हूँ" as jargon.
        private val QUOTE = Regex("(?i)\\bquot(?:e|es|ed|ing|ation)\\b")

        fun cleanForSpeech(text: String): String =
            EVERYDAY.fold(text) { t, (from, to) -> from.replace(t, to) }
                .replace(QUOTE, "price")
                // A quantity price is said as "45 rupees per piece", in those words.
                .replace(Regex("(?:हर|प्रति|एक)\\s+(burger|piece|item|plate|unit|pack|box)\\b(?=[^।?!.]*\\d|\\s*\\d)"), "per $1")
                .replace(Regex("(\\d+\\s+rupees)\\s+(?:हर|प्रति)\\s+(burger|piece|item|plate|unit|pack|box)\\b"), "$1 per $2")
                .replace(Regex("[*_#`~|<>\\[\\]{}]"), " ")
                .replace(Regex("₹\\s*(\\d+)"), "$1 rupees")
                .replace("₹", " rupees ")
                .replace(Regex("\\s+"), " ")
                .trim()
    }
}
