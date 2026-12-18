package com.autocall.phone

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToLong

data class MenuItem(
    val name: String,
    val price: Double,
    val category: String,
    val bulkPrice: Double? = null,
    val bulkMinQty: Int? = null,
    /** Other names callers use for it: "chai" for "Masala Tea". */
    val aliases: List<String> = emptyList(),
    /** False while it cannot be ordered (sold out today). It stays on the menu. */
    val available: Boolean = true
)

data class OrderLine(
    val name: String,
    val qty: Int,
    val unitPrice: Double,
    val lineTotal: Double,
    val bulk: Boolean
)

class Quote(
    val lines: List<OrderLine>,
    val total: Long,
    val unknown: List<String>,
    /** Menu items asked for that are marked as not available. */
    val unavailable: List<String> = emptyList()
) {
    val ok: Boolean get() = unknown.isEmpty() && unavailable.isEmpty() && lines.isNotEmpty()
}

/**
 * The menu, as kept on the phone, plus the pricing rules (quantity prices). Items marked
 * not available are kept in [all] but cannot be ordered, and are not in [items].
 */
class Menu(items: List<MenuItem>) {

    /**
     * One entry per name. A menu can list an item twice (say under "Sides" and "sides");
     * the first row wins.
     */
    val all: List<MenuItem> = items.filter { it.name.isNotBlank() }.distinctBy { norm(it.name).ifEmpty { it.name.trim().lowercase() } }

    /** What can be ordered now. */
    val items: List<MenuItem> = all.filter { it.available }

    /** Names of items that are on the menu but not available now. */
    val unavailable: List<String> = all.filter { !it.available }.map { it.name }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /** The item a caller's or the assistant's name for it means: its menu name or one of its other names. */
    fun find(name: String): MenuItem? = lookup(name, items)

    /** The same, among every item on the menu, including those not available now. */
    fun findAny(name: String): MenuItem? = lookup(name, all)

    private fun lookup(name: String, among: List<MenuItem>): MenuItem? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        among.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }?.let { return it }
        val n = norm(trimmed)
        if (n.isEmpty()) return null
        among.firstOrNull { norm(it.name) == n }?.let { return it }
        return among.firstOrNull { item -> item.aliases.any { it.equals(trimmed, ignoreCase = true) || norm(it) == n } }
    }

    /** Prices a list of (name, qty). Unknown names are reported, never guessed. */
    fun quote(request: List<Pair<String, Int>>): Quote {
        val merged = LinkedHashMap<String, Int>()
        val unknown = ArrayList<String>()
        val unavailable = ArrayList<String>()
        for ((rawName, qty) in request) {
            // Large quantities are not dropped here: the agent has to see them to refuse them.
            if (qty <= 0) continue
            val item = find(rawName)
            if (item == null) {
                val off = findAny(rawName)
                if (off != null) unavailable.add(off.name) else unknown.add(rawName)
            } else merged[item.name] = (merged[item.name] ?: 0) + qty
        }
        val lines = merged.map { (name, qty) ->
            val item = find(name)!!
            val bulk = item.bulkPrice != null && item.bulkMinQty != null && qty >= item.bulkMinQty
            val unit = if (bulk) item.bulkPrice!! else item.price
            OrderLine(name, qty, unit, unit * qty, bulk)
        }
        return Quote(lines, lines.sumOf { it.lineTotal }.roundToLong(), unknown, unavailable.distinct())
    }

    /** Category names in menu order, one spelling each. */
    fun categories(): List<String> =
        items.map { it.category.trim().ifBlank { "Other" } }.distinctBy { it.lowercase() }

    /** Menu items that share a word with [name], best match first. Helps the agent offer "did you mean". */
    fun suggest(name: String, limit: Int = 3): List<String> {
        fun words(s: String) = s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 1 }.toSet()
        val wanted = words(name)
        val n = norm(name)
        if (wanted.isEmpty() && n.isEmpty()) return emptyList()
        return items.map { item ->
            val shared = words(item.name).intersect(wanted).size
            val inside = n.length >= 3 && (norm(item.name).contains(n) || n.contains(norm(item.name)))
            val alias = item.aliases.sumOf { a -> words(a).intersect(wanted).size * 2 + if (n.length >= 3 && norm(a).contains(n)) 3 else 0 }
            item.name to (shared * 2 + (if (inside) 3 else 0) + alias)
        }.filter { it.second > 0 }.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    /** Menu text for the agent's instructions, grouped by category. */
    fun promptText(): String = buildString {
        // "Sides" and "sides" are one group; the first spelling is shown.
        for (group in items.groupBy { it.category.trim().lowercase() }.values) {
            append(group.first().category.trim().ifBlank { "Other" }).append(":\n")
            for (it in group) {
                append("- ").append(it.name).append(" — ").append(fmtPrice(it.price))
                if (it.bulkPrice != null && it.bulkMinQty != null) {
                    append(" (").append(fmtPrice(it.bulkPrice)).append(" each for ")
                        .append(it.bulkMinQty).append(" or more)")
                }
                if (it.aliases.isNotEmpty()) append(" [callers may call it: ").append(it.aliases.joinToString(", ")).append("]")
                append('\n')
            }
        }
        if (unavailable.isNotEmpty()) append("Not available right now (do not take orders for these): ").append(unavailable.joinToString(", ")).append('\n')
    }

    /**
     * Item names used to bias speech recognition. The service allows 50 of them,
     * 64 characters each, and rejects the whole request if any name repeats.
     */
    fun keyterms(): List<String> =
        // The three words the pickup-or-delivery answer turns on come first, so a long menu cannot push them out.
        (listOf("pickup", "delivery", "floor") + items.map { it.name.trim() } + items.flatMap { it.aliases }.map { it.trim() }).filter { it.isNotEmpty() && it.length <= 64 }
            .distinctBy { it.lowercase() }.take(50)

    fun toJson(): JSONArray = JSONArray().apply {
        for (it in all) put(
            JSONObject()
                .put("name", it.name).put("price", it.price).put("category", it.category)
                .put("bulkPrice", it.bulkPrice ?: JSONObject.NULL)
                .put("bulkMinQty", it.bulkMinQty ?: JSONObject.NULL)
                .put("aliases", JSONArray(it.aliases))
                .put("available", it.available)
        )
    }

    companion object {
        fun fmtPrice(v: Double): String = if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v)

        fun fromJson(arr: JSONArray): Menu {
            val out = ArrayList<MenuItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("name").trim()
                if (name.isEmpty()) continue
                out.add(
                    MenuItem(
                        name = name,
                        price = o.optDouble("price", 0.0),
                        category = o.optString("category"),
                        bulkPrice = if (!o.has("bulkPrice") || o.isNull("bulkPrice")) null else o.optDouble("bulkPrice"),
                        bulkMinQty = if (!o.has("bulkMinQty") || o.isNull("bulkMinQty")) null else o.optInt("bulkMinQty"),
                        aliases = o.optJSONArray("aliases")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() } }
                            ?: emptyList(),
                        available = o.optBoolean("available", true)
                    )
                )
            }
            return Menu(out)
        }

        /** "chai, tea , masala chai" -> [chai, tea, masala chai]. */
        fun aliasesOf(text: String): List<String> =
            text.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }

        /**
         * The phone's menu after an import from the POS: prices, categories and quantity
         * prices come from the POS; other names and availability, which only the phone
         * keeps, stay as they were. Items only on the phone are kept.
         */
        fun merge(local: Menu, fromPos: Menu): Menu {
            val out = ArrayList<MenuItem>()
            for (p in fromPos.all) {
                val mine = local.findAny(p.name)
                out.add(if (mine == null) p else p.copy(aliases = mine.aliases, available = mine.available))
            }
            for (m in local.all) if (fromPos.findAny(m.name) == null) out.add(m)
            return Menu(out)
        }
    }
}

