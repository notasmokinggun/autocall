package com.autocall.phone

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.TextViewCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

// ------------------------------------------------------------------ menu screen

/**
 * The menu, edited on the phone: add an item, change its price, mark it sold out,
 * delete it. Saved in the app's own files; the assistant reads it at the start of
 * each call. A POS, if one is set up, can fill it in (Import from POS).
 */
class MenuActivity : AppCompatActivity() {
    private lateinit var cfg: Config
    private lateinit var list: LinearLayout
    private val ui = Handler(Looper.getMainLooper())
    private val onMenu: () -> Unit = { ui.post { render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyPreviewTheme()
        super.onCreate(savedInstanceState)
        cfg = Config(this)
        setContentView(R.layout.activity_list)
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.title = getString(R.string.menu)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.inflateMenu(R.menu.menu_items)
        toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_import_pos) importFromPos()
            true
        }
        list = findViewById(R.id.list)
        findViewById<MaterialButton>(R.id.main_action).apply {
            setText(R.string.add_item)
            setOnClickListener { edit(null) }
        }
    }

    override fun onResume() {
        super.onResume()
        MenuStore.addListener(onMenu)
        // The POS import is offered only when a POS is set up.
        findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(R.id.action_import_pos)?.isVisible = cfg.posOn
        render()
    }

    override fun onPause() {
        MenuStore.removeListener(onMenu)
        super.onPause()
    }

    private fun render() {
        val menu = MenuStore.get(this)
        val items = menu.all
        findViewById<TextView>(R.id.empty).apply {
            setText(R.string.menu_empty)
            visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        }
        findViewById<TextView>(R.id.intro).apply {
            text = getString(R.string.menu_intro) +
                (if (menu.unavailable.isNotEmpty()) " ${menu.unavailable.size} marked sold out." else "")
            visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        }
        list.removeAllViews()
        var lastCategory: String? = null
        for ((index, item) in items.withIndex()) {
            val category = item.category.ifBlank { "Other" }
            if (category != lastCategory && items.any { it.category.isNotBlank() }) {
                header(category)
                lastCategory = category
            }
            Row(list, this).apply {
                icon.show(
                    if (item.available) R.drawable.ic_check_circle else R.drawable.ic_remove_circle,
                    if (item.available) R.color.jc_tertiary else R.color.jc_on_surface_variant
                )
                title.text = item.name
                detail.text = buildList {
                    add(Fmt.price(item.price))
                    if (item.bulkPrice != null && item.bulkMinQty != null)
                        add("${Fmt.price(item.bulkPrice)} each from ${item.bulkMinQty}")
                    if (item.aliases.isNotEmpty()) add("also: " + item.aliases.joinToString(", "))
                    if (!item.available) add("sold out")
                }.joinToString("  ·  ")
                chevron.visibility = View.VISIBLE
                view.setOnClickListener { edit(index) }
            }
        }
    }

    private fun header(name: String) {
        val view = TextView(this).apply {
            text = name
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            setTextColor(color(R.color.jc_secondary))
            setPadding(dp(20), dp(20), dp(20), dp(4))
        }
        list.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** Adds an item ([index] null) or changes the item at [index] in the menu's list. */
    private fun edit(index: Int?) {
        val items = MenuStore.get(this).all
        val old = index?.let { items.getOrNull(it) }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        fun field(label: Int, value: String, type: Int, helper: Int? = null): Pair<TextInputLayout, TextInputEditText> {
            val layout = TextInputLayout(this).apply {
                hint = getString(label)
                if (helper != null) helperText = getString(helper)
            }
            val input = TextInputEditText(layout.context).apply {
                setText(value)
                inputType = type
            }
            layout.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            form.addView(layout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            return layout to input
        }
        val textType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        val numberType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val (nameLayout, name) = field(R.string.item_name, old?.name.orEmpty(), textType)
        val (priceLayout, price) = field(R.string.item_price, old?.price?.let { Menu.fmtPrice(it) }.orEmpty(), numberType)
        val (_, category) = field(R.string.item_category, old?.category.orEmpty(), textType)
        val (_, aliases) = field(R.string.item_aliases, old?.aliases?.joinToString(", ").orEmpty(), InputType.TYPE_CLASS_TEXT, R.string.item_aliases_help)
        val (_, bulkPrice) = field(R.string.item_bulk_price, old?.bulkPrice?.let { Menu.fmtPrice(it) }.orEmpty(), numberType)
        val (_, bulkQty) = field(R.string.item_bulk_qty, old?.bulkMinQty?.toString().orEmpty(), InputType.TYPE_CLASS_NUMBER)
        val available = MaterialSwitch(this).apply {
            setText(R.string.item_available)
            isChecked = old?.available ?: true
        }
        form.addView(available, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(if (old == null) getString(R.string.add_item) else old.name)
            .setView(android.widget.ScrollView(this).apply { addView(form) })
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
        if (index != null) builder.setNeutralButton(R.string.delete) { _, _ -> confirmDelete(index) }
        val dialog = builder.create()
        dialog.setOnShowListener {
            // Checked before the dialog closes, so a mistake can be fixed in place.
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val n = name.text?.toString().orEmpty().trim().replace(Regex("\\s+"), " ")
                val p = price.text?.toString()?.trim()?.toDoubleOrNull()
                nameLayout.error = null
                priceLayout.error = null
                val current = MenuStore.get(this).all
                val clash = current.withIndex().any { (i, it) -> i != index && it.name.equals(n, ignoreCase = true) }
                when {
                    n.isEmpty() -> nameLayout.error = "Give the item a name."
                    clash -> nameLayout.error = "There is already an item with this name."
                    p == null || p <= 0 -> priceLayout.error = "Enter the price in rupees."
                    else -> {
                        val bp = bulkPrice.text?.toString()?.trim()?.toDoubleOrNull()?.takeIf { it > 0 }
                        val bq = bulkQty.text?.toString()?.trim()?.toIntOrNull()?.takeIf { it > 1 }
                        val item = MenuItem(
                            name = n, price = p, category = category.text?.toString().orEmpty().trim(),
                            bulkPrice = if (bp != null && bq != null) bp else null,
                            bulkMinQty = if (bp != null && bq != null) bq else null,
                            aliases = Menu.aliasesOf(aliases.text?.toString().orEmpty()),
                            available = available.isChecked
                        )
                        val updated = if (index == null || index >= current.size) current + item
                            else current.mapIndexed { i, it -> if (i == index) item else it }
                        MenuStore.save(this, Menu(updated))
                        L.i(if (old == null) "Menu: added ${item.name}" else "Menu: changed ${item.name}")
                        dialog.dismiss()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmDelete(index: Int) {
        val item = MenuStore.get(this).all.getOrNull(index) ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete ${item.name}?")
            .setMessage("Callers will no longer be able to order it. To stop it only for today, mark it sold out instead.")
            .setPositiveButton(R.string.delete) { _, _ ->
                val current = MenuStore.get(this).all
                MenuStore.save(this, Menu(current.filterIndexed { i, _ -> i != index }))
                L.i("Menu: deleted ${item.name}")
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun importFromPos() {
        if (!cfg.posOn) { snack("Set up the POS in settings first."); return }
        snack("Importing the menu from the POS…")
        Thread({
            val result = runCatching { MenuStore.importFromPos(applicationContext, PosClient(cfg.posUrl, cfg.posKey)) }
            ui.post {
                result.onSuccess { snack("Imported. The menu has ${it.all.size} items.") }
                    .onFailure { L.e("Menu import failed", it); snack("Could not import: ${it.message ?: "no answer"}") }
            }
        }, "autocall-menu-import").start()
    }
}

// ---------------------------------------------------------------- orders screen

/**
 * Today's orders and the callers waiting for a call back, kept on the phone. Staff tap
 * an order once it is made, and a call back once they have rung the caller.
 */
class OrdersActivity : AppCompatActivity() {
    private lateinit var list: LinearLayout
    private val ui = Handler(Looper.getMainLooper())
    private val onChange: () -> Unit = { ui.post { render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyPreviewTheme()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_list)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = getString(R.string.orders)
            setNavigationOnClickListener { finish() }
        }
        list = findViewById(R.id.list)
        // Nothing to add here: orders come from calls.
        findViewById<View>(R.id.main_action).visibility = View.GONE
        findViewById<View>(R.id.bottom_divider).visibility = View.GONE
    }

    override fun onResume() {
        super.onResume()
        OrderStore.addListener(onChange)
        render()
    }

    override fun onPause() {
        OrderStore.removeListener(onChange)
        super.onPause()
    }

    private fun render() {
        val book = OrderStore.book(this)
        val orders = book.today()
        val callbacks = book.callbacks().filter { !it.done }
        val nothing = orders.isEmpty() && callbacks.isEmpty()
        findViewById<TextView>(R.id.empty).apply {
            setText(R.string.orders_empty)
            visibility = if (nothing) View.VISIBLE else View.GONE
        }
        findViewById<TextView>(R.id.intro).apply {
            setText(R.string.orders_intro)
            visibility = if (nothing) View.GONE else View.VISIBLE
        }
        list.removeAllViews()

        if (callbacks.isNotEmpty()) {
            header("To call back (${callbacks.size})")
            for (c in callbacks) {
                Row(list, this).apply {
                    icon.show(R.drawable.ic_phone_callback, R.color.jc_error)
                    title.text = listOf(c.name.takeIf { it.isNotBlank() && it != "Guest" }, Fmt.number(c.phone.ifBlank { c.calledFrom }))
                        .filterNotNull().joinToString("  ·  ") + if (c.test) " (test)" else ""
                    detail.text = "${Fmt.time(c.createdAt)}  ·  ${c.reason}"
                    action.visibility = View.VISIBLE
                    action.text = "Called, done"
                    action.setOnClickListener { book.setCallbackDone(c.id, true); OrderStore.changed() }
                    val number = c.phone.ifBlank { c.calledFrom }
                    if (number.isNotBlank()) view.setOnClickListener {
                        runCatching { startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))) }
                    } else view.isClickable = false
                }
            }
            list.addView(MaterialDivider(this), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }

        val open = orders.filter { it.status == LocalOrder.NEW }
        val done = orders.filter { it.status != LocalOrder.NEW }
        if (open.isNotEmpty()) header("New (${open.size})")
        for (o in open) orderRow(o)
        if (done.isNotEmpty()) header("Done today (${done.size})")
        for (o in done) orderRow(o)
    }

    private fun orderRow(o: LocalOrder) {
        val book = OrderStore.book(this)
        Row(list, this).apply {
            when (o.status) {
                LocalOrder.NEW -> icon.show(R.drawable.ic_receipt, R.color.jc_secondary)
                LocalOrder.DONE -> icon.show(R.drawable.ic_check_circle, R.color.jc_tertiary)
                else -> icon.show(R.drawable.ic_remove_circle, R.color.jc_on_surface_variant)
            }
            title.text = "${o.name.ifBlank { "Customer" }}  ·  ${Fmt.rupees(o.total)}" + if (o.test) " (test)" else ""
            detail.text = listOfNotNull(
                Fmt.time(o.createdAt),
                o.itemsText,
                o.handover.takeIf { it.isNotBlank() },
                o.phone.ifBlank { o.calledFrom }.takeIf { it.isNotBlank() },
                if (o.status == LocalOrder.CANCELLED) "cancelled by the caller" else null
            ).joinToString("  ·  ")
            if (o.status != LocalOrder.CANCELLED) {
                action.visibility = View.VISIBLE
                action.text = if (o.status == LocalOrder.NEW) "Mark done" else "Mark not done"
                action.setOnClickListener {
                    book.setStatus(o.id, if (o.status == LocalOrder.NEW) LocalOrder.DONE else LocalOrder.NEW)
                    OrderStore.changed()
                }
            }
            view.setOnClickListener { showOrder(o) }
        }
    }

    private fun showOrder(o: LocalOrder) {
        val lines = o.lines.joinToString("\n") { "${it.qty} × ${it.name}   ${Fmt.price(it.lineTotal)}" }
        val text = listOfNotNull(
            lines,
            "Total ${Fmt.rupees(o.total)}",
            o.handover.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() },
            o.phone.takeIf { it.isNotBlank() }?.let { "Contact: $it" },
            o.calledFrom.takeIf { it.isNotBlank() && it != o.phone }?.let { "Called from: $it" },
            o.notes.takeIf { it.isNotBlank() }?.let { "Notes: $it" },
            Fmt.dateTime(o.createdAt)
        ).joinToString("\n\n")
        MaterialAlertDialogBuilder(this)
            .setTitle(o.name.ifBlank { "Order" })
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun header(name: String) {
        val view = TextView(this).apply {
            text = name
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            setTextColor(color(R.color.jc_secondary))
            setPadding(dp(20), dp(20), dp(20), dp(4))
        }
        list.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
}
