package com.autocall.phone

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The generic setup: everything the assistant knows comes from the owner's settings and
 * the menu kept on the phone, and nothing from any one business is built in.
 */
class SetupTest {
    @get:Rule val tmp = TemporaryFolder()

    private val menu = Menu(
        listOf(
            MenuItem("Masala Tea", 20.0, "Drinks", aliases = listOf("chai", "cutting chai")),
            MenuItem("Samosa", 15.0, "Snacks", 12.0, 10),
            MenuItem("Kaju Katli (250 g)", 300.0, "Sweets"),
            MenuItem("Rasmalai", 60.0, "Sweets", available = false)
        )
    )

    private fun settings(vararg changes: (AgentSettings) -> AgentSettings): AgentSettings =
        changes.fold(AgentSettings("key", Defaults.CLAUDE_MODEL)) { s, f -> f(s) }

    // -------------------------------------------------------------- system prompt

    @Test fun theSystemPromptIsBuiltFromTheSettings() {
        val s = settings({
            it.copy(
                businessName = "Sharma Sweets", businessType = "sweet shop", hoursText = "09:00-21:00",
                pickup = true, delivery = true, deliveryArea = "within 3 km of Lajpat Nagar market",
                deliveryAreas = listOf("Lajpat Nagar", "Defence Colony"), minOrderTotal = 200,
                paymentNote = "cash या UPI से", notes = "Every Sunday the shop opens at 11."
            )
        })
        val p = Prompt.system(s, menu)
        assertTrue(p.contains("Sharma Sweets"))
        assertTrue(p.contains("sweet shop"))
        assertTrue(p.contains("09:00-21:00"))
        assertTrue(p.contains("within 3 km of Lajpat Nagar market"))
        assertTrue(p.contains("Lajpat Nagar and Defence Colony"))
        assertTrue(p.contains("200"))
        assertTrue(p.contains("Every Sunday the shop opens at 11."))
        // The menu is the phone's: every price, the other names, and what is sold out.
        assertTrue(p.contains("Masala Tea"))
        assertTrue(p.contains("chai"))
        assertTrue(p.contains("Kaju Katli (250 g)"))
        assertTrue(p.contains("300"))
        assertTrue(p.contains("Rasmalai"))
        // Nothing of any one business is built in.
        for (word in listOf("floor", "Floor", "basement", "Basement")) assertFalse("\"$word\" in a prompt with no floors", p.contains(word))
    }

    @Test fun theSameCodeDescribesAnotherBusinessDifferently() {
        val pickupOnly = Prompt.system(settings({ it.copy(businessName = "Gupta Kirana", pickup = true, delivery = false) }), menu)
        val deliveryOnly = Prompt.system(settings({ it.copy(businessName = "Gupta Kirana", pickup = false, delivery = true) }), menu)
        assertTrue(pickupOnly.contains("Gupta Kirana"))
        assertFalse(pickupOnly.contains("Sharma Sweets"))
        assertFalse("a pickup-only shop never asks where to deliver", Regex("(?i)delivery address").containsMatchIn(pickupOnly))
        assertTrue(Regex("(?i)deliver").containsMatchIn(deliveryOnly))
        assertTrue(pickupOnly != deliveryOnly)
    }

    @Test fun floorsComeUpOnlyWhenTheOwnerListedFloors() {
        val building = settings({ it.copy(delivery = true, deliveryAreas = listOf("Ground", "1-10", "Basement 1")) })
        assertTrue(building.floorMode)
        val p = Prompt.system(building, menu)
        assertTrue(p.contains("the ground floor, floors 1 to 10 and basement 1"))
        assertFalse(settings({ it.copy(delivery = true) }).floorMode)
    }

    @Test fun theStyleSettingChangesTheLanguage() {
        val english = settings({ it.copy(style = Style.ENGLISH, businessName = "Corner Bakery") })
        assertTrue(english.english)
        val p = Prompt.system(english, menu)
        assertTrue(p.contains("Corner Bakery"))
        assertTrue(Regex("(?i)english").containsMatchIn(p))
        assertEquals("Thank you! Bye.", Lines.of(english).BYE)
        assertTrue(Lines.of(english).HELLO.startsWith("Hello?"))
        assertEquals("Closing line set by the owner.", Lines.of(english.copy(callbackLine = "Closing line set by the owner.")).CALL_BACK)
        assertEquals(Defaults.CALLBACK_LINE_ENGLISH, Lines.of(english.copy(callbackLine = "")).CALL_BACK)
    }

    @Test fun theDefaultsAreNeutral() {
        val s = AgentSettings("key", Defaults.CLAUDE_MODEL)
        assertEquals("My Business", s.businessName)
        assertEquals("claude-haiku-5-5", s.model)
        assertTrue(s.pickupOn)
        assertFalse(s.delivery)
        assertTrue(Prompt.system(s, Menu(emptyList())).contains("menu is empty"))
    }

    // --------------------------------------------------------- local menu matching

    @Test fun theLocalMenuMatchesNamesAndOtherNames() {
        assertEquals("Masala Tea", menu.find("masala tea")?.name)
        assertEquals("Masala Tea", menu.find("Chai")?.name)
        assertEquals("Masala Tea", menu.find("cutting chai")?.name)
        assertEquals("Kaju Katli (250 g)", menu.find("kaju katli 250g")?.name)
        assertNull(menu.find("Pizza"))
        val q = menu.quote(listOf("chai" to 2, "samosa" to 10))
        assertTrue(q.ok)
        assertEquals(2 * 20L + 10 * 12L, q.total)
        assertEquals(listOf("Masala Tea", "Samosa"), q.lines.map { it.name })
    }

    @Test fun aSoldOutItemCannotBeOrderedButIsKnown() {
        assertNull(menu.find("Rasmalai"))
        assertNotNull(menu.findAny("Rasmalai"))
        assertEquals(listOf("Rasmalai"), menu.unavailable)
        val q = menu.quote(listOf("Rasmalai" to 1, "Samosa" to 1))
        assertFalse(q.ok)
        assertEquals(listOf("Rasmalai"), q.unavailable)
        assertTrue(q.unknown.isEmpty())
        assertFalse(menu.promptText().contains("Rasmalai: ₹60"))
    }

    @Test fun theMenuSurvivesSavingAndAnImportFromThePos() {
        val back = Menu.fromJson(JSONArray(menu.toJson().toString()))
        assertEquals(menu.all, back.all)
        // The POS brings new prices and items; the phone keeps its own other names and sold-out marks.
        val fromPos = Menu(listOf(MenuItem("Masala Tea", 25.0, "Drinks"), MenuItem("Rasmalai", 70.0, "Sweets"), MenuItem("Jalebi", 40.0, "Sweets")))
        val merged = Menu.merge(menu, fromPos)
        assertEquals(25.0, merged.findAny("chai")!!.price, 0.0)
        assertEquals(listOf("chai", "cutting chai"), merged.findAny("Masala Tea")!!.aliases)
        assertFalse(merged.findAny("Rasmalai")!!.available)
        assertNotNull(merged.find("Jalebi"))
        assertNotNull("an item only on the phone stays", merged.find("Samosa"))
        assertEquals(listOf("chai", "cutting chai"), Menu.aliasesOf(" chai, cutting chai ,, "))
    }

    @Test fun anEmptyMenuSaysSo() {
        val empty = Menu(emptyList())
        assertTrue(empty.items.isEmpty())
        assertNull(empty.find("anything"))
        assertFalse(empty.quote(listOf("Tea" to 1)).ok)
    }

    @Test fun factsCheckAgainstTheLocalMenu() {
        val facts = Facts(menu)
        fun wrong(s: String) = facts.problem(s, facts.menuAmounts, emptySet(), "")
        assertNull(wrong("Masala Tea 20 rupees की है।"))
        assertNotNull(wrong("Masala Tea 25 rupees की है।"))
        assertNotNull(wrong("हमारे पास Paneer Samosa भी है।"))
    }

    // ------------------------------------------------------- orders kept on the phone

    @Test fun ordersAndCallBacksAreKeptOnThePhone() {
        var clock = 1_800_000_000_000L
        val book = OrderBook(tmp.root) { clock }
        var changes = 0
        val sink = LocalSink(book, pos = null, changed = { changes++ })
        val lines = menu.quote(listOf("chai" to 2)).lines
        val r = sink.createOrder("call-1", "Asha", "9876543210", lines, "", replace = false, calledFrom = "+919876543210", deliverTo = null)
        assertTrue(r.optBoolean("ok"))
        assertEquals(1, book.orders().size)
        assertEquals("pickup", book.orders()[0].handover)
        assertEquals(40L, book.orders()[0].total)
        assertEquals(LocalOrder.NEW, book.orders()[0].status)

        // The same call changing its order replaces it, and does not add a second.
        clock += 1000
        sink.createOrder("call-1", "Asha", "9876543210", menu.quote(listOf("chai" to 3)).lines, "", replace = true, calledFrom = null, deliverTo = "Defence Colony")
        assertEquals(1, book.orders().size)
        assertEquals("deliver to Defence Colony", book.orders()[0].handover)

        // Staff mark it done: the caller can no longer change it.
        book.setStatus(book.orders()[0].id, LocalOrder.DONE)
        assertEquals("already_taken", sink.cancelOrder("call-1").optString("error"))

        sink.requestCallback("call-2", "Ravi", "9111222333", null, "wants 5 kg for a wedding")
        sink.requestCallback("call-2", "Ravi", null, null, "wants 5 kg for a wedding, on Friday")
        assertEquals(1, book.callbacks().size)
        assertEquals("9111222333", book.callbacks()[0].phone)
        book.setCallbackDone(book.callbacks()[0].id, true)
        assertTrue(book.callbacks()[0].done)
        assertEquals(4, changes)

        // Kept in files: a new book on the same folder reads the same orders.
        assertEquals(1, OrderBook(tmp.root) { clock }.orders().size)
    }

    // --------------------------------------------------------------- setup files

    @Test fun aSetupFileNeverCarriesAKey() {
        val settings = mapOf(
            Config.K_NAME to "Sharma Sweets", Config.K_ANTHROPIC_KEY to "sk-secret", Config.K_SARVAM_KEY to "secret",
            Config.K_POS_KEY to "secret", Config.K_POS_URL to "https://example.invalid/exec", Config.K_DELIVERY to "true"
        )
        val text = SetupFile.build(settings, menu, savedAt = 1L).toString()
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("example.invalid"))
        val back = SetupFile.parse(text)
        assertEquals("Sharma Sweets", back.settings[Config.K_NAME])
        assertEquals("true", back.settings[Config.K_DELIVERY])
        assertEquals(menu.all, back.menu!!.all)
        // A key added to a file by hand is not taken in.
        val tampered = text.replace("\"settings\":{", "\"settings\":{\"anthropic.key\":\"sk-other\",")
        assertNull(SetupFile.parse(tampered).settings[Config.K_ANTHROPIC_KEY])
        assertTrue(runCatching { SetupFile.parse("{\"format\":\"other\"}") }.isFailure)
    }
}
