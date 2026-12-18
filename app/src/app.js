import { ClaudeBrain, OfflineBrain, MODEL_DEFAULT, servedText, isOpen } from "./agent.js";

// ---------------- state ----------------
const KEY = "autocall.v1";
try { const old = localStorage.getItem("riyadesk.v1"); if (old && !localStorage.getItem(KEY)) { localStorage.setItem(KEY, old); localStorage.removeItem("riyadesk.v1"); } } catch {}
const uid = () => Math.random().toString(36).slice(2, 10);
const now = () => new Date().toISOString();

function seed() {
  return {
    business: { name: "Joy Cafe", type: "Cafe", city: "", phone: "" },
    agent: { name: "Asha", feminine: true, greeting: "Namaste, Joy Cafe se Asha bol rahi hoon. Kya order karna chahenge?", handover: "We have noted your number, and a staff member will call you shortly.", extra: "", voiceLang: "hi-IN" },
    rules: { pickup: true, delivery: true, maxFloor: 10, basements: 1, openFrom: "08:00", openTo: "22:00", minOrder: 0, maxQty: 20, payment: "cash or UPI on delivery" },
    menu: [
      { id: uid(), name: "Cold Coffee", price: 120, aliases: ["cold coffee", "iced coffee"] },
      { id: uid(), name: "Masala Chai", price: 40, aliases: ["chai", "tea", "cutting"] },
      { id: uid(), name: "Cappuccino", price: 130, aliases: [] },
      { id: uid(), name: "Veg Sandwich", price: 90, aliases: ["sandwich", "veg sandwich"] },
      { id: uid(), name: "Paneer Wrap", price: 150, aliases: ["wrap", "paneer roll"] },
      { id: uid(), name: "Maggi", price: 70, aliases: ["noodles", "maggie"] },
      { id: uid(), name: "Samosa", price: 25, aliases: [] },
    ],
    integrations: { anthropicKey: "", model: MODEL_DEFAULT, posWebhook: "", feedUrl: "" },
    orders: [], callbacks: [], calls: [], seq: 100,
    plan: "Growth",
  };
}
let S;
try { S = JSON.parse(localStorage.getItem(KEY)) || seed(); } catch { S = seed(); }
S = Object.assign(seed(), S);
const save = () => { try { localStorage.setItem(KEY, JSON.stringify(S)); } catch { toast("Couldn't save on this device. Export a backup and clear old calls."); } };

// ---------------- helpers ----------------
const $ = (s, r = document) => r.querySelector(s);
const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const rupee = (n) => "₹" + Number(n || 0).toLocaleString("en-IN");
const time = (iso) => new Date(iso).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
const day = (iso) => new Date(iso).toLocaleDateString([], { day: "numeric", month: "short" });
const isToday = (iso) => new Date(iso).toDateString() === new Date().toDateString();
const last4 = (p) => (p ? "••" + String(p).replace(/\D/g, "").slice(-4) : "Unknown");
function toast(msg) {
  const t = $("#toast"); t.textContent = msg; t.classList.add("show");
  clearTimeout(toast.t); toast.t = setTimeout(() => t.classList.remove("show"), 2600);
}
async function pushWebhook(kind, payload) {
  const url = S.integrations.posWebhook.trim();
  if (!url) return;
  try {
    await fetch(url, { method: "POST", mode: "no-cors", headers: { "Content-Type": "text/plain" }, body: JSON.stringify({ type: kind, business: S.business.name, ...payload }) });
  } catch (e) { toast("Couldn't reach your POS link"); }
}


// ---------------- updates ----------------
const APP_VERSION = "1.0.0";
const UPDATE_URL = "https://raw.githubusercontent.com/notasmokinggun/autocall/main/version.json";
const RELEASES_URL = "https://github.com/notasmokinggun/autocall/releases/latest";
function newer(a, b) { const x = a.split(".").map(Number), y = b.split(".").map(Number); for (let i = 0; i < 3; i++) { if ((x[i] || 0) !== (y[i] || 0)) return (x[i] || 0) > (y[i] || 0); } return false; }
async function checkUpdate(loud) {
  try {
    const r = await fetch(UPDATE_URL + "?t=" + Date.now(), { cache: "no-store" });
    const d = await r.json();
    if (d.version && newer(String(d.version), APP_VERSION)) {
      const bar = $("#update"); bar.innerHTML = `Autocall ${esc(String(d.version))} is ready. <a href="${RELEASES_URL}" target="_blank" rel="noopener">Download the update</a>`; bar.hidden = false;
    } else if (loud) toast("You're on the latest version");
  } catch { if (loud) toast("Couldn't check for updates right now"); }
}

// ---------------- views ----------------
const VIEWS = {
  today: { label: "Today", icon: `<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 12h4l3 8 4-16 3 8h4"/></svg>` },
  orders: { label: "Orders", icon: `<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 3h12v18l-3-2-3 2-3-2-3 2z"/><path d="M9 8h6M9 12h6"/></svg>` },
  callbacks: { label: "Callbacks", icon: `<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 4h4l2 5-2.5 1.5a11 11 0 0 0 5 5L15 13l5 2v4a2 2 0 0 1-2 2A16 16 0 0 1 3 6a2 2 0 0 1 2-2"/></svg>` },
  test: { label: "Practice call", icon: `<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="9" y="3" width="6" height="11" rx="3"/><path d="M5 11a7 7 0 0 0 14 0M12 18v3"/></svg>` },
  agent: { label: "Agent setup", icon: `<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="8" r="4"/><path d="M4 21a8 8 0 0 1 16 0"/></svg>` },
  menu: { label: "Menu", icon: `<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M7 3v8a2 2 0 0 0 4 0V3M9 11v10M17 3c-2 0-3 2-3 6s1 4 3 4v8"/></svg>` },
  calls: { label: "Call log", icon: `<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 6h16M4 12h16M4 18h10"/></svg>` },
  settings: { label: "Settings", icon: `<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="3"/><path d="M12 2v3M12 19v3M4.9 4.9l2.1 2.1M17 17l2.1 2.1M2 12h3M19 12h3M4.9 19.1 7 17M17 7l2.1-2.1"/></svg>` },
};
let view = location.hash.slice(1) in VIEWS ? location.hash.slice(1) : "today";

function nav() {
  const open = isOpen(S.rules);
  $("#nav").innerHTML = Object.entries(VIEWS).map(([k, v]) => {
    const badge = k === "orders" ? S.orders.filter((o) => o.status === "new").length : k === "callbacks" ? S.callbacks.filter((c) => c.status === "open").length : 0;
    return `<a href="#${k}" class="${k === view ? "on" : ""}" data-v="${k}"><span class="ic">${v.icon}</span><span class="lb">${v.label}</span>${badge ? `<b class="badge">${badge}</b>` : ""}</a>`;
  }).join("");
  $("#bizname").textContent = S.business.name;
  $("#status").innerHTML = `<span class="dot ${open ? "ok" : "off"}"></span>${esc(S.agent.name)} is ${open ? "on duty" : "off duty"}`;
}

function orderCard(o) {
  const lines = o.lines.map((l) => `<div class="ol"><span>${l.qty} × ${esc(l.item)}</span><span>${rupee(l.qty * l.price)}</span></div>`).join("");
  const where = o.mode === "delivery" ? `Deliver to ${o.floor === "Ground" ? "ground floor" : o.floor?.startsWith("Basement") ? o.floor : "floor " + esc(o.floor)}` : "Counter pickup";
  const acts = o.status === "new" ? `<button class="btn pri" data-act="accept" data-id="${o.id}">Accept</button><button class="btn" data-act="cb-order" data-id="${o.id}">Call to confirm</button><button class="btn ghost" data-act="reject" data-id="${o.id}">Reject</button>`
    : o.status === "accepted" ? `<button class="btn pri" data-act="done" data-id="${o.id}">Mark done</button>` : "";
  return `<div class="card order st-${o.status}">
    <div class="oh"><div><b>#${o.number}</b> · ${esc(o.name)} ${o.test ? '<span class="tag">Test</span>' : ""}${o.source === "phone" ? '<span class="tag ph">Phone</span>' : ""}</div><span class="muted">${time(o.at)}</span></div>
    <div class="chip ${o.mode}">${where}</div>
    ${lines}
    <div class="ol tot"><span>Total</span><span>${rupee(o.total)}</span></div>
    <div class="muted sm">Called from ${last4(o.phone)} · ${o.status === "new" ? "Waiting" : o.status[0].toUpperCase() + o.status.slice(1)}</div>
    ${acts ? `<div class="acts">${acts}</div>` : ""}
  </div>`;
}

function render() {
  nav();
  const v = $("#view");
  const R = {
    today() {
      const t = S.orders.filter((o) => isToday(o.at) && o.status !== "rejected");
      const calls = S.calls.filter((c) => isToday(c.at)).length;
      const open = S.callbacks.filter((c) => c.status === "open");
      const live = S.orders.filter((o) => o.status === "new" || o.status === "accepted");
      return `<h1>Good ${new Date().getHours() < 12 ? "morning" : new Date().getHours() < 17 ? "afternoon" : "evening"}</h1>
      <div class="stats">
        <div class="stat"><span>Calls today</span><b>${calls}</b></div>
        <div class="stat"><span>Orders today</span><b>${t.length}</b></div>
        <div class="stat"><span>Sales today</span><b>${rupee(t.reduce((s, o) => s + o.total, 0))}</b></div>
        <div class="stat"><span>Callbacks open</span><b>${open.length}</b></div>
      </div>
      <h2>Live orders</h2>
      ${live.length ? `<div class="grid">${live.map(orderCard).join("")}</div>` : `<div class="empty">No live orders. Try a practice call in <a href="#test">Talk to ${esc(S.agent.name)}</a>.</div>`}
      ${open.length ? `<h2>Callbacks to make</h2><div class="grid">${open.map(cbCard).join("")}</div>` : ""}`;
    },
    orders() {
      const list = [...S.orders].sort((a, b) => b.at.localeCompare(a.at));
      return `<h1>Orders</h1>${list.length ? `<div class="grid">${list.map(orderCard).join("")}</div>` : `<div class="empty">No orders yet.</div>`}`;
    },
    callbacks() {
      const list = [...S.callbacks].sort((a, b) => (a.status === b.status ? b.at.localeCompare(a.at) : a.status === "open" ? -1 : 1));
      return `<h1>Callbacks</h1><p class="muted">When ${esc(S.agent.name)} can't settle something, the caller hears: "${esc(S.agent.handover)}"</p>${list.length ? `<div class="grid">${list.map(cbCard).join("")}</div>` : `<div class="empty">No callbacks.</div>`}`;
    },
    calls() {
      const list = [...S.calls].sort((a, b) => b.at.localeCompare(a.at));
      return `<h1>Call log</h1>${list.length ? list.map((c) => `<details class="card call"><summary><b>${day(c.at)} ${time(c.at)}</b> · ${last4(c.from)} · ${esc(c.outcome || "No order")}${c.test ? ' <span class="tag">Test</span>' : ""}</summary>${c.transcript.map((m) => `<div class="tl ${m.who}"><span>${m.who === "agent" ? esc(S.agent.name) : "Caller"}</span>${esc(m.text)}</div>`).join("")}</details>`).join("") : `<div class="empty">No calls yet.</div>`}`;
    },
    test() {
      const mode = S.integrations.anthropicKey ? `Claude (${esc(S.integrations.model)})` : "Built-in demo brain";
      return `<h1>Talk to ${esc(S.agent.name)}</h1>
      <p class="muted">A practice call with your agent, using your real menu and rules. Orders from practice calls are marked Test. Brain: <b>${mode}</b>${S.integrations.anthropicKey ? "" : '. Add an Anthropic key in <a href="#settings">Settings</a> for full conversations.'}</p>
      <div class="phone card">
        <div class="ph-top"><div><b>${esc(S.business.name)}</b><div class="muted sm" id="callstate">Not on a call</div></div><button class="btn pri" id="callbtn">Start practice call</button></div>
        <div id="convo" class="convo"></div>
        <form id="say" class="say"><button type="button" class="btn mic" id="mic" title="Speak" aria-label="Speak" disabled><svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><rect x="9" y="3" width="6" height="11" rx="3"/><path d="M5 11a7 7 0 0 0 14 0M12 18v3"/></svg></button><input id="sayin" placeholder="Type what the caller says…" autocomplete="off" disabled><button class="btn pri" disabled id="saybtn">Send</button></form>
        <label class="row sm muted"><input type="checkbox" id="speak" ${S.agent.speak !== false ? "checked" : ""}> Speak ${esc(S.agent.name)}'s replies out loud</label>
      </div>`;
    },
    agent() {
      const a = S.agent, b = S.business, r = S.rules;
      return `<h1>Agent setup</h1><form id="agentform" class="form">
      <fieldset><legend>Business</legend>
        <label>Business name<input name="b.name" value="${esc(b.name)}"></label>
        <label>Type of business<input name="b.type" value="${esc(b.type)}"></label>
        <label>City<input name="b.city" value="${esc(b.city)}"></label>
      </fieldset>
      <fieldset><legend>Agent</legend>
        <label>Agent name<input name="a.name" value="${esc(a.name)}"></label>
        <label class="row"><input type="checkbox" name="a.feminine" ${a.feminine ? "checked" : ""}> Female voice and verb forms</label>
        <label>Greeting<textarea name="a.greeting" rows="2">${esc(a.greeting)}</textarea></label>
        <label>Hand-over line (when staff need to call back)<textarea name="a.handover" rows="2">${esc(a.handover)}</textarea></label>
        <label>Extra instructions<textarea name="a.extra" rows="3" placeholder="e.g. Recommend the cold coffee in summer. Never promise delivery under 10 minutes.">${esc(a.extra)}</textarea></label>
        <label>Voice language<select name="a.voiceLang">${["hi-IN", "en-IN"].map((l) => `<option ${a.voiceLang === l ? "selected" : ""}>${l}</option>`).join("")}</select></label>
      </fieldset>
      <fieldset><legend>Rules</legend>
        <label class="row"><input type="checkbox" name="r.pickup" ${r.pickup ? "checked" : ""}> Counter pickup</label>
        <label class="row"><input type="checkbox" name="r.delivery" ${r.delivery ? "checked" : ""}> Delivery</label>
        <div class="two"><label>Highest floor served<input type="number" min="0" max="200" name="r.maxFloor" value="${r.maxFloor}"></label><label>Basements served<input type="number" min="0" max="5" name="r.basements" value="${r.basements}"></label></div>
        <p class="muted sm">The agent delivers to ${esc(servedText(r))}, and refuses every other floor.</p>
        <div class="two"><label>Opens<input type="time" name="r.openFrom" value="${r.openFrom}"></label><label>Closes<input type="time" name="r.openTo" value="${r.openTo}"></label></div>
        <div class="two"><label>Minimum order (₹)<input type="number" min="0" name="r.minOrder" value="${r.minOrder}"></label><label>Most of one item<input type="number" min="1" max="200" name="r.maxQty" value="${r.maxQty}"></label></div>
        <label>Payment line<input name="r.payment" value="${esc(r.payment)}"></label>
      </fieldset>
      <button class="btn pri big">Save changes</button></form>`;
    },
    menu() {
      return `<h1>Menu</h1><p class="muted">${esc(S.agent.name)} only offers what's on this list, at these prices. Untick an item when it runs out.</p>
      <div class="card"><table class="menu"><thead><tr><th>In stock</th><th>Item</th><th>Price ₹</th><th>Also called</th><th></th></tr></thead><tbody>
      ${S.menu.map((m) => `<tr data-id="${m.id}"><td><input type="checkbox" data-f="available" ${m.available !== false ? "checked" : ""}></td><td><input data-f="name" value="${esc(m.name)}"></td><td><input data-f="price" type="number" min="0" value="${m.price}"></td><td><input data-f="aliases" value="${esc((m.aliases || []).join(", "))}" placeholder="other names, comma separated"></td><td><button class="btn ghost sm" data-act="delitem" data-id="${m.id}">Remove</button></td></tr>`).join("")}
      </tbody></table><div class="acts"><button class="btn" data-act="additem">Add item</button></div></div>`;
    },
    settings() {
      const i = S.integrations;
      return `<h1>Settings</h1><form id="setform" class="form">
      <fieldset><legend>AI brain</legend>
        <label>Anthropic API key<input name="anthropicKey" type="password" value="${esc(i.anthropicKey)}" placeholder="sk-ant-…" autocomplete="off"></label>
        <p class="muted sm">Stored only on this device. Without a key, ${esc(S.agent.name)} uses the built-in demo brain.</p>
        <label>Model<input name="model" value="${esc(i.model)}"></label>
      </fieldset>
      <fieldset><legend>Connections</legend>
        <label>Send orders to (POS or Google Apps Script web app URL)<input name="posWebhook" value="${esc(i.posWebhook)}" placeholder="https://…"></label>
        <p class="muted sm">Each order and callback is sent as JSON with type "order" or "callback".</p>
        <label>Live phone order feed (JSON URL)<input name="feedUrl" value="${esc(i.feedUrl)}" placeholder="https://…"></label>
        <p class="muted sm">Autocall checks this link every 20 seconds and shows new phone orders here.</p>
      </fieldset>
      <button class="btn pri big">Save settings</button></form>
      <h2>Your data</h2><div class="acts"><button class="btn" data-act="export">Export backup</button><button class="btn" data-act="import">Import backup</button><button class="btn ghost" data-act="clear">Clear orders and calls</button></div>
      <p class="muted sm">Autocall · plan: ${esc(S.plan)} · build ${APP_VERSION} · <a href="#" data-act="check-update">Check for updates</a></p>`;
    },
  };
  v.innerHTML = R[view]();
  if (view === "test") bindTest();
}

function cbCard(c) {
  return `<div class="card cb st-${c.status}"><div class="oh"><b>${esc(c.name || "Caller")}</b><span class="muted">${day(c.at)} ${time(c.at)}</span></div>
  <p>${esc(c.reason)}</p><div class="muted sm">Number ${last4(c.phone)}${c.test ? ' · <span class="tag">Test</span>' : ""}</div>
  ${c.status === "open" ? `<div class="acts"><button class="btn pri" data-act="cbdone" data-id="${c.id}">Called back</button></div>` : '<div class="muted sm">Done</div>'}</div>`;
}

// ---------------- actions ----------------
document.addEventListener("click", (e) => {
  const b = e.target.closest("[data-act]");
  if (!b) return;
  const id = b.dataset.id, act = b.dataset.act;
  const o = S.orders.find((x) => x.id === id);
  if (act === "check-update") { e.preventDefault?.(); checkUpdate(true); return; }
  if (act === "accept" && o) { o.status = "accepted"; toast(`Order #${o.number} accepted`); }
  if (act === "done" && o) { o.status = "done"; }
  if (act === "reject" && o) { if (!confirm(`Reject order #${o.number}?`)) return; o.status = "rejected"; }
  if (act === "cb-order" && o) { S.callbacks.push({ id: uid(), at: now(), name: o.name, phone: o.phone, reason: `Confirm order #${o.number}`, status: "open", test: o.test }); toast("Added to callbacks"); }
  if (act === "cbdone") { const c = S.callbacks.find((x) => x.id === id); if (c) c.status = "done"; }
  if (act === "additem") S.menu.push({ id: uid(), name: "New item", price: 0, aliases: [] });
  if (act === "delitem") S.menu = S.menu.filter((m) => m.id !== id);
  if (act === "clear") { if (!confirm("Clear all orders, callbacks and calls on this device?")) return; S.orders = []; S.callbacks = []; S.calls = []; }
  if (act === "export") {
    const json = JSON.stringify({ ...S, integrations: { ...S.integrations, anthropicKey: "" } }, null, 2);
    if (window.AutocallNative?.share) { window.AutocallNative.share("autocall-backup.json", json); return; }
    const blob = new Blob([json], { type: "application/json" });
    const a = document.createElement("a"); a.href = URL.createObjectURL(blob); a.download = "autocall-backup.json"; a.click();
    return;
  }
  if (act === "import") {
    const inp = document.createElement("input"); inp.type = "file"; inp.accept = ".json,application/json";
    inp.onchange = async () => { try { const d = JSON.parse(await inp.files[0].text()); const key = S.integrations.anthropicKey; S = Object.assign(seed(), d); S.integrations.anthropicKey = S.integrations.anthropicKey || key; save(); render(); toast("Backup imported"); } catch { toast("That file isn't an Autocall backup"); } };
    inp.click(); return;
  }
  save(); render();
});
document.addEventListener("change", (e) => {
  const tr = e.target.closest("tr[data-id]");
  if (!tr) return;
  const m = S.menu.find((x) => x.id === tr.dataset.id);
  const f = e.target.dataset.f;
  if (!m || !f) return;
  if (f === "available") m.available = e.target.checked;
  else if (f === "price") m.price = Number(e.target.value) || 0;
  else if (f === "aliases") m.aliases = e.target.value.split(",").map((s) => s.trim()).filter(Boolean);
  else m[f] = e.target.value;
  save();
});
document.addEventListener("submit", (e) => {
  if (e.target.id === "agentform") {
    e.preventDefault();
    const fd = new FormData(e.target);
    const map = { b: S.business, a: S.agent, r: S.rules };
    for (const el of e.target.querySelectorAll("[name]")) {
      const [g, k] = el.name.split(".");
      map[g][k] = el.type === "checkbox" ? el.checked : el.type === "number" ? Math.max(Number(el.min || 0), Number(el.value) || 0) : fd.get(el.name);
    }
    save(); render(); toast("Saved. The agent uses this on the next call.");
  }
  if (e.target.id === "setform") {
    e.preventDefault();
    const fd = new FormData(e.target);
    for (const k of ["anthropicKey", "model", "posWebhook", "feedUrl"]) S.integrations[k] = String(fd.get(k) || "").trim();
    if (!S.integrations.model) S.integrations.model = MODEL_DEFAULT;
    save(); render(); startFeed(); toast("Settings saved");
  }
});
window.addEventListener("hashchange", () => { const h = location.hash.slice(1); if (h in VIEWS) { view = h; endCall(true); render(); window.scrollTo(0, 0); } });

// ---------------- practice call ----------------
let call = null;
const native = window.AutocallNative;
const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
function speak(text) {
  if (!$("#speak")?.checked) return;
  const lang = S.agent.voiceLang || "hi-IN";
  if (native?.speak) { native.speak(text, lang); return; }
  if (!window.speechSynthesis) return;
  speechSynthesis.cancel();
  const u = new SpeechSynthesisUtterance(text); u.lang = lang; u.rate = 1.02;
  const v = speechSynthesis.getVoices().find((x) => x.lang === lang) || speechSynthesis.getVoices().find((x) => x.lang.startsWith(lang.slice(0, 2)));
  if (v) u.voice = v;
  speechSynthesis.speak(u);
}
function addMsg(who, text) {
  const c = $("#convo"); if (!c) return;
  c.insertAdjacentHTML("beforeend", `<div class="bub ${who}">${esc(text)}</div>`);
  c.scrollTop = c.scrollHeight;
  if (call) call.transcript.push({ who, text });
}
function startCall() {
  const hooks = {
    onOrder(o) {
      const ord = { id: uid(), number: ++S.seq, at: now(), phone: call.from, status: "new", test: true, source: "practice", ...o };
      S.orders.push(ord); call.outcome = `Order #${ord.number}`; save(); nav();
      pushWebhook("order", { order: ord });
      return ord;
    },
    onCallback(c) {
      const cb = { id: uid(), at: now(), phone: call.from, status: "open", test: true, ...c };
      S.callbacks.push(cb); call.outcome = call.outcome || "Callback"; save(); nav();
      pushWebhook("callback", { callback: cb });
    },
    onEnd() { setTimeout(() => endCall(), 1800); },
  };
  call = { id: uid(), at: now(), from: "+91 98" + String(Math.floor(10000000 + Math.random() * 89999999)), transcript: [], test: true };
  call.brain = S.integrations.anthropicKey ? new ClaudeBrain(S, hooks) : new OfflineBrain(S, hooks);
  $("#convo").innerHTML = "";
  $("#callstate").textContent = `On a call · caller ${last4(call.from)}`;
  $("#callbtn").textContent = "Hang up"; $("#callbtn").classList.remove("pri"); $("#callbtn").classList.add("danger");
  for (const el of ["#sayin", "#saybtn"]) $(el).disabled = false;
  $("#mic").disabled = !(native?.listen || SR);
  const greet = isOpen(S.rules) ? S.agent.greeting : `Namaste, ${S.business.name} abhi band hai. Hum ${S.rules.openFrom} se ${S.rules.openTo} tak khule hain.`;
  addMsg("agent", greet); speak(greet); $("#sayin").focus();
}
function endCall(silent) {
  if (!call) return;
  const c = call; call = null;
  delete c.brain;
  if (c.transcript.length > 1) { S.calls.push(c); save(); }
  if (silent) return;
  $("#callstate") && ($("#callstate").textContent = "Call ended");
  const btn = $("#callbtn"); if (btn) { btn.textContent = "Start practice call"; btn.classList.add("pri"); btn.classList.remove("danger"); }
  for (const el of ["#sayin", "#saybtn", "#mic"]) $(el) && ($(el).disabled = true);
  nav();
}
async function callerSays(text) {
  if (!call || !text.trim()) return;
  addMsg("caller", text);
  const typing = document.createElement("div"); typing.className = "bub agent typing"; typing.textContent = "…"; $("#convo").append(typing);
  $("#saybtn").disabled = true;
  try {
    const reply = await call.brain.turn(text);
    typing.remove(); addMsg("agent", reply); speak(reply);
  } catch (e) {
    typing.remove();
    const msg = e?.status === 401 ? "The Anthropic key was refused. Check it in Settings." : e?.status === 429 ? "Too many requests right now. Try again in a moment." : "Couldn't reach the AI service. Check your internet or key.";
    addMsg("system", msg);
  } finally { $("#saybtn") && ($("#saybtn").disabled = !call); }
}
function bindTest() {
  $("#callbtn").onclick = () => (call ? endCall() : startCall());
  $("#say").onsubmit = (e) => { e.preventDefault(); const t = $("#sayin").value; $("#sayin").value = ""; callerSays(t); };
  $("#speak").onchange = (e) => { S.agent.speak = e.target.checked; save(); };
  $("#mic").onclick = () => {
    const lang = S.agent.voiceLang || "hi-IN";
    $("#mic").classList.add("live");
    if (native?.listen) { native.listen(lang); return; }
    const r = new SR(); r.lang = lang; r.interimResults = false;
    r.onresult = (ev) => window.__acHeard(ev.results[0][0].transcript);
    r.onerror = (ev) => window.__acListenError(ev.error);
    r.onend = () => $("#mic")?.classList.remove("live");
    r.start();
  };
}
window.__acHeard = (t) => { $("#mic")?.classList.remove("live"); callerSays(t); };
window.__acListenError = (m) => { $("#mic")?.classList.remove("live"); toast(m === "not-allowed" || m === "permission" ? "Microphone permission is off" : "Didn't catch that. Try again or type."); };

// ---------------- live phone feed ----------------
let feedTimer = null;
async function pollFeed() {
  const url = S.integrations.feedUrl;
  if (!url) return;
  try {
    const res = await fetch(url, { cache: "no-store" });
    const data = await res.json();
    const list = Array.isArray(data) ? data : data.orders || [];
    let added = 0;
    for (const x of list) {
      const id = "feed-" + (x.id ?? x.number);
      if (S.orders.some((o) => o.id === id)) continue;
      const lines = (x.items || x.lines || []).map((l) => ({ item: l.item || l.name, qty: Number(l.qty || 1), price: Number(l.price || 0) }));
      S.orders.push({ id, number: x.number || ++S.seq, at: x.at || x.time || now(), name: x.name || "Caller", phone: x.phone || "", lines, mode: x.mode === "delivery" || x.floor ? "delivery" : "pickup", floor: x.floor ? String(x.floor) : null, total: Number(x.total) || lines.reduce((s, l) => s + l.qty * l.price, 0), status: "new", source: "phone" });
      added++;
    }
    if (added) { save(); render(); toast(`${added} new phone order${added > 1 ? "s" : ""}`); try { new Audio("data:audio/wav;base64,UklGRiQAAABXQVZFZm10IBAAAAABAAEAQB8AAEAfAAABAAgAZGF0YQAAAAA=").play(); } catch {} }
  } catch { /* stay quiet; try again next round */ }
}
function startFeed() { clearInterval(feedTimer); if (S.integrations.feedUrl) { pollFeed(); feedTimer = setInterval(pollFeed, 20000); } }

render(); startFeed(); checkUpdate(false); setInterval(() => checkUpdate(false), 6 * 3600 * 1000);
