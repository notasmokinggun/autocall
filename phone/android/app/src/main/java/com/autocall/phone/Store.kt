package com.autocall.phone

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** One finished call. */
data class CallRecord(
    val id: String,
    val startedAt: Long,
    val number: String,
    val durationSec: Long,
    /** order_placed, no_order, order_failed, caller_hung_up, no_response, closed, handoff, ... */
    val outcome: String,
    val summary: String,
    val customer: String,
    val orderText: String,
    val total: Long,
    val test: Boolean,
    val transcript: String,
    /** What the staff were asked to ring this caller back about; empty if they were not. */
    val callback: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("startedAt", startedAt).put("number", number).put("durationSec", durationSec)
        .put("outcome", outcome).put("summary", summary).put("customer", customer)
        .put("orderText", orderText).put("total", total).put("test", test).put("transcript", transcript).put("callback", callback)

    companion object {
        fun fromJson(o: JSONObject) = CallRecord(
            id = o.optString("id"), startedAt = o.optLong("startedAt"), number = o.optString("number"),
            durationSec = o.optLong("durationSec"), outcome = o.optString("outcome"), summary = o.optString("summary"),
            customer = o.optString("customer"), orderText = o.optString("orderText"), total = o.optLong("total"),
            test = o.optBoolean("test"), transcript = o.optString("transcript"), callback = o.optString("callback")
        )
    }
}

/**
 * The last calls, kept on the phone. If the POS could not be reached during a call,
 * this is where staff can still see who rang and what they wanted.
 */
object CallStore {
    private const val MAX = 60
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private fun file(ctx: Context) = File(ctx.filesDir, "calls.json")

    @Synchronized
    fun list(ctx: Context): List<CallRecord> = runCatching {
        val arr = JSONArray(file(ctx).readText())
        (0 until arr.length()).map { CallRecord.fromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    /** Newest first. */
    @Synchronized
    fun add(ctx: Context, record: CallRecord) {
        val all = (listOf(record) + list(ctx)).take(MAX)
        file(ctx).writeText(JSONArray().apply { all.forEach { put(it.toJson()) } }.toString())
        listeners.forEach { runCatching { it() } }
    }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
}

// ------------------------------------------------------------ orders and call backs

/** One order taken on the phone. */
data class LocalOrder(
    val id: String,
    val callId: String,
    val createdAt: Long,
    val name: String,
    /** The number to reach the customer on; empty if none was given. */
    val phone: String,
    /** The number the call came from; empty if hidden. */
    val calledFrom: String,
    val lines: List<OrderLine>,
    val total: Long,
    /** "pickup", or "deliver to …". */
    val handover: String,
    val notes: String,
    /** [NEW], [DONE] or [CANCELLED]. */
    val status: String,
    val test: Boolean,
    val updatedAt: Long = createdAt
) {
    val itemsText: String get() = lines.joinToString(", ") { "${it.qty} × ${it.name}" }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("callId", callId).put("createdAt", createdAt).put("name", name).put("phone", phone)
        .put("calledFrom", calledFrom).put("total", total).put("handover", handover).put("notes", notes)
        .put("status", status).put("test", test).put("updatedAt", updatedAt)
        .put("lines", JSONArray().apply {
            for (l in lines) put(
                JSONObject().put("name", l.name).put("qty", l.qty).put("unitPrice", l.unitPrice)
                    .put("lineTotal", l.lineTotal).put("bulk", l.bulk)
            )
        })

    companion object {
        const val NEW = "new"
        const val DONE = "done"
        const val CANCELLED = "cancelled"

        fun fromJson(o: JSONObject): LocalOrder {
            val arr = o.optJSONArray("lines") ?: JSONArray()
            val lines = (0 until arr.length()).mapNotNull { i ->
                val l = arr.optJSONObject(i) ?: return@mapNotNull null
                OrderLine(l.optString("name"), l.optInt("qty"), l.optDouble("unitPrice", 0.0), l.optDouble("lineTotal", 0.0), l.optBoolean("bulk"))
            }
            return LocalOrder(
                id = o.optString("id"), callId = o.optString("callId"), createdAt = o.optLong("createdAt"),
                name = o.optString("name"), phone = o.optString("phone"), calledFrom = o.optString("calledFrom"),
                lines = lines, total = o.optLong("total"), handover = o.optString("handover"), notes = o.optString("notes"),
                status = o.optString("status", NEW), test = o.optBoolean("test"), updatedAt = o.optLong("updatedAt", o.optLong("createdAt"))
            )
        }
    }
}

/** A caller the staff were asked to ring back. */
data class CallbackRequest(
    val id: String,
    val callId: String,
    val createdAt: Long,
    val name: String,
    val phone: String,
    val calledFrom: String,
    val reason: String,
    val done: Boolean,
    val test: Boolean
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("callId", callId).put("createdAt", createdAt).put("name", name).put("phone", phone)
        .put("calledFrom", calledFrom).put("reason", reason).put("done", done).put("test", test)

    companion object {
        fun fromJson(o: JSONObject) = CallbackRequest(
            id = o.optString("id"), callId = o.optString("callId"), createdAt = o.optLong("createdAt"), name = o.optString("name"),
            phone = o.optString("phone"), calledFrom = o.optString("calledFrom"), reason = o.optString("reason"),
            done = o.optBoolean("done"), test = o.optBoolean("test")
        )
    }
}

/**
 * Every order and call-back request, kept as JSON files in [dir] (the app's private files
 * folder on the phone). This is the business's own record: it works with no POS at all.
 */
class OrderBook(private val dir: File, private val now: () -> Long = System::currentTimeMillis) {
    private val ordersFile get() = File(dir, "orders.json")
    private val callbacksFile get() = File(dir, "callbacks.json")

    private fun read(file: File): JSONArray = runCatching { JSONArray(file.readText()) }.getOrDefault(JSONArray())

    /** Writes to a temporary file first, so a crash half way cannot leave a broken list. */
    private fun write(file: File, arr: JSONArray) {
        dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) { file.writeText(arr.toString()); tmp.delete() }
    }

    /** Newest first. */
    @Synchronized
    fun orders(): List<LocalOrder> = read(ordersFile).let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(LocalOrder::fromJson) } }

    @Synchronized
    fun callbacks(): List<CallbackRequest> =
        read(callbacksFile).let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(CallbackRequest::fromJson) } }

    /** The order this call placed and that still stands, if any. */
    fun forCall(callId: String): LocalOrder? = orders().firstOrNull { it.callId == callId && it.status != LocalOrder.CANCELLED }

    @Synchronized
    private fun saveOrders(list: List<LocalOrder>) =
        write(ordersFile, JSONArray().apply { list.take(MAX_ORDERS).forEach { put(it.toJson()) } })

    @Synchronized
    private fun saveCallbacks(list: List<CallbackRequest>) =
        write(callbacksFile, JSONArray().apply { list.take(MAX_CALLBACKS).forEach { put(it.toJson()) } })

    /** Adds the order, or replaces this call's earlier one. Returns the order as saved. */
    @Synchronized
    fun put(order: LocalOrder): LocalOrder {
        val all = orders()
        val earlier = all.firstOrNull { it.callId == order.callId && it.status != LocalOrder.CANCELLED }
        val saved = if (earlier != null) order.copy(id = earlier.id, createdAt = earlier.createdAt, updatedAt = now()) else order
        saveOrders(if (earlier != null) all.map { if (it.id == earlier.id) saved else it } else listOf(saved) + all)
        return saved
    }

    @Synchronized
    fun setStatus(id: String, status: String) {
        saveOrders(orders().map { if (it.id == id) it.copy(status = status, updatedAt = now()) else it })
    }

    @Synchronized
    fun addCallback(request: CallbackRequest): CallbackRequest {
        val all = callbacks()
        // One request per call: a second reason on the same call is added to the first.
        val earlier = all.firstOrNull { it.callId == request.callId && !it.done }
        val saved = earlier?.copy(reason = request.reason, phone = request.phone.ifEmpty { earlier.phone }, name = request.name) ?: request
        saveCallbacks(if (earlier != null) all.map { if (it.id == earlier.id) saved else it } else listOf(saved) + all)
        return saved
    }

    @Synchronized
    fun setCallbackDone(id: String, done: Boolean) {
        saveCallbacks(callbacks().map { if (it.id == id) it.copy(done = done) else it })
    }

    /** Orders taken since midnight, newest first. */
    fun today(): List<LocalOrder> {
        val c = java.util.Calendar.getInstance().apply {
            timeInMillis = now()
            set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }
        return orders().filter { it.createdAt >= c.timeInMillis }
    }

    fun newId(prefix: String): String = prefix + "-" + now().toString(36).uppercase() + "-" + (100..999).random()

    companion object {
        const val MAX_ORDERS = 1000
        const val MAX_CALLBACKS = 300
    }
}

/**
 * Where confirmed orders go on the phone: into its own [OrderBook] always, and on to the
 * POS as well when one is set up ([pos] not null). The phone's list is the record; the POS
 * is told in the background and a POS that cannot be reached loses nothing.
 */
class LocalSink(
    private val book: OrderBook,
    private val pos: OrderSink? = null,
    private val test: Boolean = false,
    private val changed: () -> Unit = {}
) : OrderSink {

    private fun forward(what: String, send: (OrderSink) -> JSONObject) {
        val target = pos ?: return
        Thread({
            runCatching { send(target) }
                .onSuccess { r -> if (!r.optBoolean("ok")) L.i("The POS did not take the $what (${r.optString("error")}). It is saved on the phone.") }
                .onFailure { L.e("Could not send the $what to the POS. It is saved on the phone.", it) }
        }, "autocall-pos").apply { isDaemon = true }.start()
    }

    override fun createOrder(
        callId: String, name: String, phone: String?, lines: List<OrderLine>, notes: String, replace: Boolean,
        calledFrom: String?, deliverTo: String?
    ): JSONObject {
        val earlier = book.forCall(callId)
        if (earlier != null && earlier.status == LocalOrder.DONE) return JSONObject().put("ok", false).put("error", "already_taken")
        val order = book.put(
            LocalOrder(
                id = book.newId("O"), callId = callId, createdAt = System.currentTimeMillis(), name = name,
                phone = phone.orEmpty(), calledFrom = calledFrom.orEmpty(), lines = lines,
                total = Math.round(lines.sumOf { it.lineTotal }), handover = Handover.label(deliverTo), notes = notes,
                status = LocalOrder.NEW, test = test
            )
        )
        changed()
        forward("order") { it.createOrder(callId, name, phone, lines, notes, replace, calledFrom, deliverTo) }
        val answer = JSONObject().put("ok", true).put("id", order.id).put("total", order.total)
        if (earlier != null) answer.put(if (replace) "replaced" else "duplicate", true)
        return answer
    }

    override fun cancelOrder(callId: String): JSONObject {
        val order = book.forCall(callId) ?: return JSONObject().put("ok", false).put("error", "not_found")
        if (order.status == LocalOrder.DONE) return JSONObject().put("ok", false).put("error", "already_taken")
        book.setStatus(order.id, LocalOrder.CANCELLED)
        changed()
        forward("cancellation") { it.cancelOrder(callId) }
        return JSONObject().put("ok", true)
    }

    override fun requestCallback(callId: String, name: String, phone: String?, calledFrom: String?, reason: String): JSONObject {
        val saved = book.addCallback(
            CallbackRequest(
                id = book.newId("C"), callId = callId, createdAt = System.currentTimeMillis(), name = name,
                phone = phone.orEmpty(), calledFrom = calledFrom.orEmpty(), reason = reason, done = false, test = test
            )
        )
        changed()
        forward("call-back request") { it.requestCallback(callId, name, phone, calledFrom, reason) }
        return JSONObject().put("ok", true).put("id", saved.id)
    }
}

/** The phone's own order book, with listeners for the screens. */
object OrderStore {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile private var shared: OrderBook? = null

    /** One book for the whole app, so a call and the Orders screen never write over each other. */
    @Synchronized
    fun book(ctx: Context): OrderBook = shared ?: OrderBook(ctx.applicationContext.filesDir).also { shared = it }
    fun changed() = listeners.forEach { runCatching { it() } }
    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
}

// ---------------------------------------------------------------------- menu

/**
 * The menu, kept on the phone and edited on the phone. A POS, if one is set up, is only
 * a place to import it from (see [Menu.merge]); calls never wait on it.
 */
object MenuStore {
    @Volatile private var cached: Menu? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "menu.json")

    @Synchronized
    fun get(ctx: Context): Menu {
        cached?.let { return it }
        val f = file(ctx)
        val menu = if (f.exists()) runCatching { Menu.fromJson(JSONArray(f.readText())) }.getOrElse {
            L.e("The saved menu could not be read", it); Menu(emptyList())
        } else Menu(emptyList())
        cached = menu
        return menu
    }

    @Synchronized
    fun save(ctx: Context, menu: Menu) {
        val f = file(ctx)
        val tmp = File(f.parentFile, "menu.json.tmp")
        tmp.writeText(menu.toJson().toString())
        if (!tmp.renameTo(f)) { f.writeText(menu.toJson().toString()); tmp.delete() }
        cached = menu
        listeners.forEach { runCatching { it() } }
    }

    /** Fetches the POS menu and merges it into the phone's. Throws if the POS cannot be reached. */
    fun importFromPos(ctx: Context, pos: PosClient): Menu {
        val fromPos = pos.fetchMenu()
        if (fromPos.all.isEmpty()) throw PosException("The POS returned an empty menu")
        val merged = Menu.merge(get(ctx), fromPos)
        save(ctx, merged)
        return merged
    }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
}
