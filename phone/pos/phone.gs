/**
 * ============================================================
 *  AUTOCALL — OPTIONAL POS SHEET (add-on to a Google Sheets POS backend)
 *  Google Apps Script | phone.gs
 * ============================================================
 *
 *  This file is self-contained. It does not change code.gs.
 *  The Autocall app works without it: the menu and the orders live on the phone.
 *  With it, the app can import the menu from the sheet, and copies every order,
 *  call-back request and call to it.
 *
 *  What it adds:
 *    - doPost(e): a small JSON webhook the phone app calls
 *        action "ping"         -> health check
 *        action "menu"         -> menu rows + bulk rules for the voice agent
 *        action "create_order" -> saves a PENDING phone order for staff to confirm
 *                                 (with replace:true, rewrites this call's order
 *                                 while staff have not loaded it yet). Each order
 *                                 says whether it is a pickup or a delivery (and
 *                                 where to), and keeps the number the call came
 *                                 from as well as the contact number.
 *        action "cancel_order" -> withdraws this call's order while still PENDING
 *        action "request_callback" -> asks staff to ring a caller back, with the reason
 *                                 (the assistant could not help: a large order, a
 *                                 discount, a question it cannot answer, a failed order)
 *        action "log_call"     -> appends a call record (summary + transcript)
 *    - getPendingPhoneOrders() / setPhoneOrderStatus(): used by the POS screen
 *      (phone_panel.html) to show and clear phone orders. Staff who doubt an
 *      order can mark it "call to confirm" (status CALLBACK): it stays on the
 *      screen with the number to ring until they load it or reject it.
 *    - getPendingPhoneCallbacks() / setPhoneCallbackDone(): the callers who were told
 *      "a staff member will call you shortly", for the same screen.
 *
 *  One-time setup: open the Apps Script editor, pick setupPhoneLine
 *  in the function dropdown and press Run. The Execution log prints
 *  the API key to paste into the phone app's config file.
 */

const PHONE_ORDERS_SHEET = "Phone_Orders";
const PHONE_CALLS_SHEET  = "Phone_Calls";
const PHONE_KEY_PROP     = "PHONE_API_KEY";

// New columns only ever go on the end: a Phone_Orders sheet made by an earlier
// version keeps its first ten columns exactly where they were.
const PHONE_ORDER_HEADERS = [
  "Phone Order ID", "Timestamp", "Customer Name", "Phone", "Items (text)",
  "Items (JSON)", "Notes", "Quoted Total", "Status", "Call ID",
  "Called From", "Handover", "Floor", "Confirm Call"
];
const PHONE_CALLBACKS_SHEET = "Phone_Callbacks";
const PHONE_CALLBACK_HEADERS = [
  "Callback ID", "Timestamp", "Customer Name", "Phone", "Called From", "Reason", "Status", "Call ID", "Done At"
];
const PHONE_CALL_HEADERS = [
  "Call ID", "Started", "Phone", "Duration (s)", "Outcome", "Summary", "Transcript"
];

/**
 * Mirror of BULK_MIN_QTY_5 in index.html. Items listed here need 5+ pieces
 * for the bulk price; every other bulk-eligible item needs 3+.
 * Keep the two lists in sync if items are renamed or added.
 */
const PHONE_BULK_MIN_QTY_5 = [
  'Veg Classic Burger',
  'Veg Big Classic Burger',
  'Green Garden Burger',
  'Green Cheesy Burger',
  'Vegetable Maggi',
  'Peri Peri Maggi',
  'Cheese Maggi',
  'Plain Maggi',
  'Veg Sandwich'
];
const PHONE_DEFAULT_BULK_MIN_QTY = 3;

/** A backstop. The phone app applies its own, lower limit before an order gets here. */
const PHONE_MAX_QTY = 200;

/**
 * Optional backstop for a business that delivers to the floors of one building: with
 * PHONE_CHECK_FLOORS true, a delivery is accepted only to the ground floor, floors 1 to
 * PHONE_MAX_FLOOR, and this many basement levels (1 = basement 1 only, 0 = none). The
 * phone app checks its own list of places first ("Only these places" in its settings);
 * keep these in step with it. Off by default: any delivery address is accepted.
 */
const PHONE_CHECK_FLOORS = false;
const PHONE_MAX_FLOOR = 10;
const PHONE_BASEMENTS = 1;

/**
 * What the POS screen points out on a phone order, so staff can decide whether to
 * ring the customer before making it. Nothing is ever held back or refused on
 * these grounds: calling is the staff's decision.
 */
const PHONE_CHECK_TOTAL = 500;   // rupees
const PHONE_CHECK_QTY   = 10;    // pieces of one item


// ============================================================
//  ONE-TIME SETUP  (run from the Apps Script editor)
// ============================================================

function setupPhoneLine() {
  const ss = SpreadsheetApp.getActiveSpreadsheet();
  phoneGetOrCreateSheet_(ss, PHONE_ORDERS_SHEET, PHONE_ORDER_HEADERS);
  phoneGetOrCreateSheet_(ss, PHONE_CALLS_SHEET, PHONE_CALL_HEADERS);
  phoneGetOrCreateSheet_(ss, PHONE_CALLBACKS_SHEET, PHONE_CALLBACK_HEADERS);

  const props = PropertiesService.getScriptProperties();
  let key = props.getProperty(PHONE_KEY_PROP);
  if (!key) {
    key = (Utilities.getUuid() + Utilities.getUuid()).replace(/-/g, "");
    props.setProperty(PHONE_KEY_PROP, key);
  }

  // Daily cleanup of old phone orders, alongside the 5 AM audit.
  for (const t of ScriptApp.getProjectTriggers()) {
    if (t.getHandlerFunction() === 'clearOldPhoneOrders') ScriptApp.deleteTrigger(t);
  }
  ScriptApp.newTrigger('clearOldPhoneOrders').timeBased().everyDays(1).atHour(5).create();

  Logger.log("Phone line is set up.");
  Logger.log("POS API key (paste into the phone app config as pos.key): " + key);
  return "Phone line ready. See the Execution log for the API key.";
}

/** Replaces the API key. The phone app stops working until it gets the new one. */
function rotatePhoneApiKey() {
  const key = (Utilities.getUuid() + Utilities.getUuid()).replace(/-/g, "");
  PropertiesService.getScriptProperties().setProperty(PHONE_KEY_PROP, key);
  Logger.log("New POS API key: " + key);
  return "Key rotated. See the Execution log.";
}


/**
 * Read-only check to run from the editor BEFORE publishing a new version.
 * Confirms the POS page still renders with the phone panel included and that
 * the phone can read and price the menu. It creates nothing.
 */
function phoneSelfTest() {
  const html = HtmlService.createTemplateFromFile('index').evaluate().getContent();
  const panelIncluded = html.indexOf('phone-orders') >= 0;
  Logger.log("index.html renders: " + html.length + " characters");
  Logger.log("phone panel included: " + (panelIncluded ? "YES" : "NO - add the include line to index.html"));

  const menu = phoneMenu_();
  Logger.log("menu items readable by the phone: " + menu.length);
  Logger.log("menu: " + menu.map(m => m.name + " [" + m.category + "] " + m.price +
    (m.bulkPrice !== null ? " (bulk " + m.bulkPrice + " at " + m.bulkMinQty + "+)" : "")).join(" | "));

  const keySet = !!PropertiesService.getScriptProperties().getProperty(PHONE_KEY_PROP);
  Logger.log("API key set: " + (keySet ? "yes" : "no - run setupPhoneLine"));

  const priced = phonePriceItems_(menu.slice(0, 2).map(m => ({ name: m.name, qty: 1 })));
  Logger.log("pricing check: " + (priced.ok ? "OK" : "FAILED " + priced.error));

  const pass = panelIncluded && menu.length > 0 && keySet && priced.ok;
  Logger.log("SELF-TEST: " + (pass ? "PASS" : "CHECK THE LINES ABOVE"));
  return pass ? "PASS" : "CHECK THE LOG";
}


// ============================================================
//  WEBHOOK  (called by the phone app)
// ============================================================

function doPost(e) {
  try {
    const body = JSON.parse((e && e.postData && e.postData.contents) || "{}");
    const expected = PropertiesService.getScriptProperties().getProperty(PHONE_KEY_PROP);
    if (!expected) return phoneJson_({ ok: false, error: "not_set_up" });
    if (!body.key || body.key !== expected) return phoneJson_({ ok: false, error: "unauthorized" });

    switch (body.action) {
      case "ping":
        return phoneJson_({ ok: true, time: new Date().toISOString() });
      case "menu":
        return phoneJson_({ ok: true, menu: phoneMenu_() });
      case "create_order":
        return phoneJson_(phoneCreateOrder_(body));
      case "cancel_order":
        return phoneJson_(phoneCancelOrder_(body));
      case "request_callback":
        return phoneJson_(phoneRequestCallback_(body));
      case "log_call":
        return phoneJson_(phoneLogCall_(body));
      default:
        return phoneJson_({ ok: false, error: "unknown_action" });
    }
  } catch (err) {
    return phoneJson_({ ok: false, error: "server_error", message: String(err && err.message || err) });
  }
}

function phoneJson_(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}


// ============================================================
//  MENU + PRICING  (same rules as the POS screen)
// ============================================================

/** Menu row layout: [0]Name [1]Price [2]Category [3]Bulk Eligible [4]Bulk unit price */
function phoneMenu_() {
  const rows = getMenuData();
  const out = [];
  for (const r of rows) {
    const name = r[0] ? r[0].toString().trim() : "";
    if (!name) continue;
    const price = Number(r[1]) || 0;
    const flag = (r[3] === undefined || r[3] === null) ? "" : r[3].toString().trim().toLowerCase();
    const eligible = flag === 'true' || flag === 'yes' || flag === 'y' || flag === '1';
    const bulkPrice = Number(r[4]) > 0 ? Number(r[4]) : null;
    out.push({
      name: name,
      price: price,
      category: r[2] ? r[2].toString().trim() : "",
      bulkPrice: (eligible && bulkPrice !== null) ? bulkPrice : null,
      bulkMinQty: (eligible && bulkPrice !== null)
        ? (PHONE_BULK_MIN_QTY_5.indexOf(name) >= 0 ? 5 : PHONE_DEFAULT_BULK_MIN_QTY)
        : null
    });
  }
  return out;
}

/**
 * Validates items against the Menu sheet and prices them.
 * Returns { ok, lines:[{name, qty, unitPrice, lineTotal, bulk}], total } or
 * { ok:false, error:"unknown_items", unknown:[...] }.
 */
function phonePriceItems_(items) {
  const menu = phoneMenu_();
  const byLower = {};
  // If the sheet lists a name twice, the first row counts, as on the POS screen.
  for (const m of menu) { const k = m.name.toLowerCase(); if (!byLower[k]) byLower[k] = m; }

  const merged = {};
  const unknown = [];
  const tooMany = [];
  for (const it of (items || [])) {
    const rawName = it && it.name ? it.name.toString().trim() : "";
    const qty = Math.floor(Number(it && it.qty));
    if (!rawName || !(qty > 0)) continue;
    // Refused out loud rather than dropped, so an order is never saved with a line missing.
    if (qty > PHONE_MAX_QTY) { tooMany.push(rawName + " x" + qty); continue; }
    const m = byLower[rawName.toLowerCase()];
    if (!m) { unknown.push(rawName); continue; }
    merged[m.name] = (merged[m.name] || 0) + qty;
  }
  if (unknown.length) return { ok: false, error: "unknown_items", unknown: unknown };
  if (tooMany.length) return { ok: false, error: "quantity_too_large", items: tooMany, max: PHONE_MAX_QTY };

  const lines = [];
  let total = 0;
  for (const name in merged) {
    const m = byLower[name.toLowerCase()];
    const qty = merged[name];
    const bulk = m.bulkPrice !== null && qty >= m.bulkMinQty;
    const unitPrice = bulk ? m.bulkPrice : m.price;
    lines.push({ name: name, qty: qty, unitPrice: unitPrice, lineTotal: unitPrice * qty, bulk: bulk });
    total += unitPrice * qty;
  }
  if (!lines.length) return { ok: false, error: "empty_order" };
  return { ok: true, lines: lines, total: Math.round(total) };
}


// ============================================================
//  CREATE A PENDING PHONE ORDER
// ============================================================

function phoneCreateOrder_(body) {
  const priced = phonePriceItems_(body.items);
  if (!priced.ok) return priced;

  const lock = LockService.getScriptLock();
  lock.waitLock(15000);
  try {
    const ss = SpreadsheetApp.getActiveSpreadsheet();
    const sheet = phoneGetOrCreateSheet_(ss, PHONE_ORDERS_SHEET, PHONE_ORDER_HEADERS);

    const itemsText = priced.lines.map(l => l.name + " x" + l.qty).join(", ");
    const itemsJson = JSON.stringify(priced.lines.map(l => ({ name: l.name, qty: l.qty })));
    // The phone app writes the floor and the calling number into "notes" too, for a
    // POS that does not know the fields below. Here they have their own columns, so
    // the notes are only what the caller asked for.
    const notes = phoneClean_(body.plainNotes !== undefined ? body.plainNotes : body.notes, 300);
    const handover = phoneHandover_(body.handover);
    // Where to deliver: the app sends it as "address" (and as "floor", for older scripts).
    const floor = handover === "DELIVERY" ? phoneClean_(body.address || body.floor, 120) : "";
    if (handover === "DELIVERY" && PHONE_CHECK_FLOORS && !phoneFloorServed_(floor)) return { ok: false, error: "floor_not_served", floor: floor };

    // One call has one live order. A retry from the app must not create a second,
    // and a change of mind during the call rewrites the first (replace: true).
    const callId = (body.callId || "").toString().slice(0, 80);
    const found = phoneFindCallOrder_(sheet, callId);
    if (found) {
      if (body.replace !== true) {
        return { ok: true, id: found.row[0], total: Number(found.row[7]) || priced.total, duplicate: true };
      }
      // Once staff have loaded it into the till, the phone can no longer change it.
      if (!phoneIsOpen_(found.row[8])) return { ok: false, error: "already_taken", status: found.row[8] };
      sheet.getRange(found.rowNumber, 3, 1, 6).setValues([[
        phoneClean_(body.name, 60) || found.row[2] || "Guest",
        phoneDigits_(body.phone) || found.row[3],
        itemsText,
        itemsJson,
        notes,
        priced.total
      ]]);
      // The number the call came from never changes. Pickup or delivery can.
      if (handover) sheet.getRange(found.rowNumber, 12, 1, 2).setValues([[handover, floor]]);
      return { ok: true, id: found.row[0], total: priced.total, lines: priced.lines, replaced: true };
    }

    const id = "P" + Utilities.formatDate(new Date(), Session.getScriptTimeZone(), "HHmmss") +
      "-" + Math.floor(Math.random() * 900 + 100);

    sheet.appendRow([
      id,
      new Date(),
      phoneClean_(body.name, 60) || "Guest",
      phoneDigits_(body.phone) || "N/A",
      itemsText,
      itemsJson,
      notes,
      priced.total,
      "PENDING",
      callId,
      phoneDigits_(body.calledFrom) || "N/A",
      handover,
      floor,
      ""
    ]);
    return { ok: true, id: id, total: priced.total, lines: priced.lines };
  } finally {
    lock.releaseLock();
  }
}

/** "PICKUP", "DELIVERY", or "" from a phone app that does not say. */
function phoneHandover_(value) {
  const v = (value || "").toString().trim().toUpperCase();
  return v === "PICKUP" || v === "DELIVERY" ? v : "";
}

/** True for "Ground", "1" to the highest floor served, and "Basement 1" down to the lowest basement served. */
function phoneFloorServed_(floor) {
  const f = (floor || "").toString().trim();
  if (f === "Ground") return true;
  if (/^[0-9]{1,3}$/.test(f)) { const n = Number(f); return n >= 1 && n <= PHONE_MAX_FLOOR; }
  const b = /^Basement ([0-9])$/.exec(f);
  return !!b && Number(b[1]) >= 1 && Number(b[1]) <= PHONE_BASEMENTS;
}

/** Still on the POS screen and not yet in the till: waiting, or waiting on a call to the customer. */
function phoneIsOpen_(status) {
  return status === "PENDING" || status === "CALLBACK";
}


/** The newest order of this call that has not been cancelled, or null. */
function phoneFindCallOrder_(sheet, callId) {
  if (!callId || sheet.getLastRow() < 2) return null;
  const rows = sheet.getRange(2, 1, sheet.getLastRow() - 1, PHONE_ORDER_HEADERS.length).getValues();
  for (let i = rows.length - 1; i >= 0; i--) {
    if (rows[i][9] && rows[i][9].toString() === callId && rows[i][8] !== "CANCELLED") {
      return { row: rows[i], rowNumber: i + 2 };
    }
  }
  return null;
}

/** The caller changed their mind during the call: take the order off the POS screen. */
function phoneCancelOrder_(body) {
  const lock = LockService.getScriptLock();
  lock.waitLock(15000);
  try {
    const sheet = SpreadsheetApp.getActiveSpreadsheet().getSheetByName(PHONE_ORDERS_SHEET);
    const callId = (body.callId || "").toString().slice(0, 80);
    const found = sheet ? phoneFindCallOrder_(sheet, callId) : null;
    if (!found) return { ok: false, error: "not_found" };
    if (!phoneIsOpen_(found.row[8])) return { ok: false, error: "already_taken", status: found.row[8] };
    sheet.getRange(found.rowNumber, 9).setValue("CANCELLED");
    return { ok: true, id: found.row[0] };
  } finally {
    lock.releaseLock();
  }
}


// ============================================================
//  CALL-BACK REQUESTS
//  The caller was told "a staff member will call you shortly".
// ============================================================

/**
 * One open request per call: if the same call asks again (something else came up), the
 * reason is rewritten, since the phone app sends everything it has so far each time.
 */
function phoneRequestCallback_(body) {
  const reason = phoneClean_(body.reason, 500);
  if (!reason) return { ok: false, error: "no_reason" };
  const lock = LockService.getScriptLock();
  lock.waitLock(15000);
  try {
    const ss = SpreadsheetApp.getActiveSpreadsheet();
    const sheet = phoneGetOrCreateSheet_(ss, PHONE_CALLBACKS_SHEET, PHONE_CALLBACK_HEADERS);
    const callId = (body.callId || "").toString().slice(0, 80);
    if (callId && sheet.getLastRow() >= 2) {
      const rows = sheet.getRange(2, 1, sheet.getLastRow() - 1, PHONE_CALLBACK_HEADERS.length).getValues();
      for (let i = rows.length - 1; i >= 0; i--) {
        if (rows[i][7] && rows[i][7].toString() === callId && rows[i][6] === "OPEN") {
          sheet.getRange(i + 2, 3, 1, 4).setValues([[
            phoneClean_(body.name, 60) || rows[i][2] || "Guest",
            phoneDigits_(body.phone) || rows[i][3],
            rows[i][4],
            reason
          ]]);
          return { ok: true, id: rows[i][0], updated: true };
        }
      }
    }
    const id = "C" + Utilities.formatDate(new Date(), Session.getScriptTimeZone(), "HHmmss") +
      "-" + Math.floor(Math.random() * 900 + 100);
    sheet.appendRow([
      id, new Date(), phoneClean_(body.name, 60) || "Guest", phoneDigits_(body.phone) || "N/A",
      phoneDigits_(body.calledFrom) || "N/A", reason, "OPEN", callId, ""
    ]);
    return { ok: true, id: id };
  } finally {
    lock.releaseLock();
  }
}

/** For the POS screen: the callers who are still owed a call. */
function getPendingPhoneCallbacks() {
  const sheet = SpreadsheetApp.getActiveSpreadsheet().getSheetByName(PHONE_CALLBACKS_SHEET);
  if (!sheet || sheet.getLastRow() < 2) return [];
  const rows = sheet.getRange(2, 1, sheet.getLastRow() - 1, PHONE_CALLBACK_HEADERS.length).getValues();
  const out = [];
  for (const r of rows) {
    if (r[6] !== "OPEN") continue;
    out.push({
      id: r[0].toString(),
      time: (r[1] instanceof Date) ? r[1].toISOString() : "",
      name: r[2] ? r[2].toString() : "Guest",
      phone: r[3] ? r[3].toString() : "",
      calledFrom: r[4] ? r[4].toString() : "",
      reason: r[5] ? r[5].toString() : ""
    });
  }
  return out;
}

/** Staff have rung the caller (or decided not to): the request leaves the screen. */
function setPhoneCallbackDone(id) {
  const lock = LockService.getScriptLock();
  lock.waitLock(15000);
  try {
    const sheet = SpreadsheetApp.getActiveSpreadsheet().getSheetByName(PHONE_CALLBACKS_SHEET);
    if (!sheet || sheet.getLastRow() < 2) return false;
    const ids = sheet.getRange(2, 1, sheet.getLastRow() - 1, 1).getValues();
    for (let i = 0; i < ids.length; i++) {
      if (ids[i][0].toString() === id) {
        if (sheet.getRange(i + 2, 7).getValue() !== "OPEN") return false;
        sheet.getRange(i + 2, 7).setValue("DONE");
        sheet.getRange(i + 2, 9).setValue(new Date());
        return true;
      }
    }
    return false;
  } finally {
    lock.releaseLock();
  }
}


// ============================================================
//  CALL LOG
// ============================================================

function phoneLogCall_(body) {
  const ss = SpreadsheetApp.getActiveSpreadsheet();
  const sheet = phoneGetOrCreateSheet_(ss, PHONE_CALLS_SHEET, PHONE_CALL_HEADERS);
  sheet.appendRow([
    phoneClean_(body.callId, 80),
    body.startedAt ? new Date(body.startedAt) : new Date(),
    phoneDigits_(body.phone) || "N/A",
    Math.max(0, Math.round(Number(body.durationSec) || 0)),
    phoneClean_(body.outcome, 40),
    phoneClean_(body.summary, 500),
    phoneClean_(body.transcript, 20000)
  ]);
  return { ok: true };
}


// ============================================================
//  POS SCREEN API  (google.script.run from phone_panel.html)
// ============================================================

function getPendingPhoneOrders() {
  const ss = SpreadsheetApp.getActiveSpreadsheet();
  const sheet = ss.getSheetByName(PHONE_ORDERS_SHEET);
  if (!sheet || sheet.getLastRow() < 2) return [];

  const rows = sheet.getRange(2, 1, sheet.getLastRow() - 1, PHONE_ORDER_HEADERS.length).getValues();
  const number = v => { const d = phoneDigits_(v); return d.length >= 10 ? d : ""; };
  // Numbers that had an order rejected since the sheet was last cleared (5 AM).
  const rejected = {};
  for (const r of rows) {
    if (r[8] === "DISMISSED") { const n = number(r[10]) || number(r[3]); if (n) rejected[n] = true; }
  }

  const out = [];
  for (const r of rows) {
    if (!phoneIsOpen_(r[8])) continue;
    let items = [];
    try { items = JSON.parse(r[5] || "[]"); } catch (err) { items = []; }
    const phone = number(r[3]);
    const calledFrom = number(r[10]);
    const total = Number(r[7]) || 0;
    // An order saved before the "Called From" column existed has nothing in it.
    const knowsCaller = r[10] !== "" && r[10] !== null && r[10] !== undefined;

    const check = [];
    if (knowsCaller && !calledFrom) check.push("calling number hidden");
    if (calledFrom && phone && calledFrom !== phone) check.push("contact number is not the number they called from");
    if (total >= PHONE_CHECK_TOTAL || items.some(it => Number(it.qty) >= PHONE_CHECK_QTY)) check.push("large order");
    if (rejected[calledFrom || phone]) check.push("an order from this number was rejected earlier today");

    out.push({
      id: r[0].toString(),
      time: (r[1] instanceof Date) ? r[1].toISOString() : "",
      name: r[2] ? r[2].toString() : "Guest",
      phone: r[3] ? r[3].toString() : "",
      itemsText: r[4] ? r[4].toString() : "",
      items: items,
      notes: r[6] ? r[6].toString() : "",
      total: total,
      calledFrom: r[10] ? r[10].toString() : "",
      handover: phoneHandover_(r[11]),
      floor: r[12] ? r[12].toString() : "",
      callback: r[8] === "CALLBACK",
      check: check
    });
  }
  return out;
}

/**
 * status: "LOADED" (staff pulled it into the cart), "DISMISSED" (rejected),
 * "CALLBACK" (staff want to ring the customer before making it; it stays on the
 * screen) or "PENDING" (put back).
 * Returns false if it could not be done. For LOADED it returns the order as it is
 * right now, because the caller may have changed it since the screen last refreshed.
 */
function setPhoneOrderStatus(id, status) {
  const allowed = ["LOADED", "DISMISSED", "PENDING", "CALLBACK"];
  if (allowed.indexOf(status) < 0) throw new Error("Bad status");

  const lock = LockService.getScriptLock();
  lock.waitLock(15000);
  try {
    const sheet = SpreadsheetApp.getActiveSpreadsheet().getSheetByName(PHONE_ORDERS_SHEET);
    if (!sheet || sheet.getLastRow() < 2) return false;
    const ids = sheet.getRange(2, 1, sheet.getLastRow() - 1, 1).getValues();
    for (let i = 0; i < ids.length; i++) {
      if (ids[i][0].toString() === id) {
        const cell = sheet.getRange(i + 2, 9);
        const now = cell.getValue();
        // Two POS screens must not both load the same order.
        if (status === "LOADED" && !phoneIsOpen_(now)) return false;
        // Only an order still waiting can be marked for a call: not one already in the
        // till, rejected, or withdrawn by the caller.
        if (status === "CALLBACK" && !phoneIsOpen_(now)) return false;
        cell.setValue(status);
        if (status === "CALLBACK") {
          sheet.getRange(i + 2, 14).setValue(
            "asked " + Utilities.formatDate(new Date(), Session.getScriptTimeZone(), "HH:mm"));
          return true;
        }
        if (status !== "LOADED") return true;
        const r = sheet.getRange(i + 2, 1, 1, PHONE_ORDER_HEADERS.length).getValues()[0];
        let items = [];
        try { items = JSON.parse(r[5] || "[]"); } catch (err) { items = []; }
        return {
          id: id, name: r[2] ? r[2].toString() : "Guest", phone: r[3] ? r[3].toString() : "", items: items,
          handover: phoneHandover_(r[11]), floor: r[12] ? r[12].toString() : "", notes: r[6] ? r[6].toString() : ""
        };
      }
    }
    return false;
  } finally {
    lock.releaseLock();
  }
}


// ============================================================
//  DAILY CLEANUP  (5 AM trigger created by setupPhoneLine)
// ============================================================

/**
 * Removes phone orders from before today's 5 AM cutoff, and call-back requests from
 * before it that have been dealt with. The call log is kept. A call-back request nobody
 * has rung yet stays, however old: the caller was promised a call.
 */
function clearOldPhoneOrders() {
  const ss = SpreadsheetApp.getActiveSpreadsheet();
  const now = new Date();
  const cutoff = new Date(now);
  cutoff.setHours(5, 0, 0, 0);
  if (now < cutoff) cutoff.setDate(cutoff.getDate() - 1);

  const sheet = ss.getSheetByName(PHONE_ORDERS_SHEET);
  if (sheet && sheet.getLastRow() >= 2) {
    const stamps = sheet.getRange(2, 2, sheet.getLastRow() - 1, 1).getValues();
    for (let i = stamps.length - 1; i >= 0; i--) {
      const ts = stamps[i][0];
      if (!(ts instanceof Date) || ts < cutoff) sheet.deleteRow(i + 2);
    }
  }

  const calls = ss.getSheetByName(PHONE_CALLBACKS_SHEET);
  if (calls && calls.getLastRow() >= 2) {
    const rows = calls.getRange(2, 1, calls.getLastRow() - 1, PHONE_CALLBACK_HEADERS.length).getValues();
    for (let i = rows.length - 1; i >= 0; i--) {
      if (rows[i][6] !== "OPEN" && (!(rows[i][1] instanceof Date) || rows[i][1] < cutoff)) calls.deleteRow(i + 2);
    }
  }
}


// ============================================================
//  HELPERS
// ============================================================

function phoneGetOrCreateSheet_(ss, name, headers) {
  let sheet = ss.getSheetByName(name);
  if (!sheet) {
    sheet = ss.insertSheet(name);
    sheet.appendRow(headers);
    sheet.setFrozenRows(1);
  } else if (sheet.getLastRow() >= 1) {
    // A sheet made by an earlier version: name the columns added since. The rows
    // already in it are left as they are.
    const have = sheet.getRange(1, 1, 1, headers.length).getValues()[0];
    for (let c = 0; c < headers.length; c++) {
      if (have[c] === "" || have[c] === null) sheet.getRange(1, c + 1).setValue(headers[c]);
    }
  }
  return sheet;
}

/** Trims text and stops it being read as a spreadsheet formula. */
function phoneClean_(value, maxLen) {
  if (value === undefined || value === null) return "";
  let s = value.toString().replace(/[\u0000-\u001f]+/g, " ").trim().slice(0, maxLen);
  if (/^[=+\-@]/.test(s)) s = "'" + s;
  return s;
}

/** Keeps the last 10 digits of a phone number (drops +91 / 0 prefixes). */
function phoneDigits_(value) {
  if (!value) return "";
  const d = value.toString().replace(/[^0-9]/g, "");
  return d.length > 10 ? d.slice(-10) : d;
}

