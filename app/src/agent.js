// Autocall agent engine.
// Two brains: Claude (when an Anthropic key is set) and a built-in offline engine
// for demos. Both go through the same checks before an order is accepted,
// so the agent never places an order for an item, floor or quantity that isn't allowed.
import Anthropic from "@anthropic-ai/sdk";

export const MODEL_DEFAULT = "claude-haiku-5-5";

// ---------- menu + rule checks (shared by both brains) ----------
const norm = (s) => String(s || "").toLowerCase().normalize("NFKD").replace(/[^a-z0-9\u0900-\u097f ]+/g, " ").replace(/\s+/g, " ").trim();

export function findItem(menu, raw) {
  const q = norm(raw);
  if (!q) return null;
  let best = null, bestScore = 0;
  for (const it of menu) {
    if (it.available === false) continue;
    const names = [it.name, ...(it.aliases || [])].map(norm).filter(Boolean);
    for (const n of names) {
      let score = 0;
      if (n === q) score = 100;
      else if (q.includes(n)) score = 60 + n.length;
      else if (n.includes(q) && q.length >= 4) score = 40 + q.length;
      else {
        const qw = new Set(q.split(" ")), nw = n.split(" ");
        const hit = nw.filter((w) => w.length > 2 && qw.has(w)).length;
        if (hit && hit === nw.length) score = 30 + hit;
      }
      if (score > bestScore) { bestScore = score; best = it; }
    }
  }
  return best;
}

export function parseFloor(raw) {
  const s = norm(raw);
  if (!s) return null;
  if (/basement|\bb ?1\b|\blg\b|lower ground/.test(s)) return "Basement 1";
  if (/ground|\bg\b|^0$|zero/.test(s)) return "Ground";
  const words = { first: 1, second: 2, third: 3, fourth: 4, fifth: 5, sixth: 6, seventh: 7, eighth: 8, ninth: 9, tenth: 10, eleventh: 11, twelfth: 12, ek: 1, do: 2, teen: 3, char: 4, paanch: 5, chhe: 6, saat: 7, aath: 8, nau: 9, das: 10 };
  const m = s.match(/(\d{1,3})/);
  if (m) return String(parseInt(m[1], 10));
  for (const [w, n] of Object.entries(words)) if (new RegExp("\\b" + w + "\\b").test(s)) return String(n);
  return null;
}

export function floorServed(floor, rules) {
  if (!floor) return false;
  if (floor === "Ground") return true;
  if (floor.startsWith("Basement")) return (rules.basements || 0) >= 1;
  const n = parseInt(floor, 10);
  return n >= 1 && n <= (rules.maxFloor || 0);
}

export function servedText(rules) {
  const parts = ["the ground floor"];
  if (rules.maxFloor > 0) parts.push(rules.maxFloor === 1 ? "floor 1" : `floors 1 to ${rules.maxFloor}`);
  if (rules.basements > 0) parts.push("basement 1");
  return parts.length > 1 ? parts.slice(0, -1).join(", ") + " and " + parts.at(-1) : parts[0];
}

export function isOpen(rules, now = new Date()) {
  if (!rules.openFrom || !rules.openTo) return true;
  const mins = now.getHours() * 60 + now.getMinutes();
  const [fh, fm] = rules.openFrom.split(":").map(Number);
  const [th, tm] = rules.openTo.split(":").map(Number);
  const a = fh * 60 + fm, b = th * 60 + tm;
  return a <= b ? mins >= a && mins < b : mins >= a || mins < b;
}

// Validate an order the agent wants to place. Returns {ok, order} or {ok:false, error}.
export function checkOrder(cfg, input) {
  const { menu, rules } = cfg;
  const errors = [];
  const lines = [];
  for (const l of input.items || []) {
    const it = findItem(menu, l.item);
    const qty = Math.round(Number(l.qty || 1));
    if (!it) { errors.push(`"${l.item}" is not on the menu. Offer only menu items.`); continue; }
    if (!(qty >= 1 && qty <= (rules.maxQty || 20))) { errors.push(`Quantity ${l.qty} for ${it.name} is not allowed (1 to ${rules.maxQty || 20}).`); continue; }
    const ex = lines.find((x) => x.item === it.name);
    if (ex) ex.qty += qty; else lines.push({ item: it.name, qty, price: Number(it.price) || 0 });
  }
  if (!lines.length && !errors.length) errors.push("The order has no items.");
  const mode = input.mode === "delivery" ? "delivery" : "pickup";
  let floor = null;
  if (mode === "delivery") {
    if (!rules.delivery) errors.push("Delivery is not offered. Offer counter pickup.");
    floor = parseFloor(input.floor);
    if (!floor) errors.push("Ask which floor before placing a delivery order.");
    else if (!floorServed(floor, rules)) errors.push(`Floor ${floor} is not served. We deliver to ${servedText(rules)} only.`);
  } else if (!rules.pickup) errors.push("Pickup is not offered. Offer delivery.");
  const name = String(input.name || "").trim();
  if (!name) errors.push("Ask the caller's name before placing the order.");
  const total = lines.reduce((s, l) => s + l.qty * l.price, 0);
  if (rules.minOrder && total < rules.minOrder) errors.push(`Minimum order is ₹${rules.minOrder}; this order is ₹${total}.`);
  if (errors.length) return { ok: false, error: errors.join(" ") };
  return { ok: true, order: { name, lines, mode, floor, total } };
}

// ---------- system prompt ----------
export function systemPrompt(cfg) {
  const { business, agent, menu, rules } = cfg;
  const menuText = menu.filter((m) => m.available !== false).map((m) => `- ${m.name}: ₹${m.price}${m.aliases?.length ? ` (also called: ${m.aliases.join(", ")})` : ""}`).join("\n");
  return `You are ${agent.name}, the phone agent for ${business.name}${business.city ? `, ${business.city}` : ""}. You are on a live phone call.

How you speak:
- Speak like a friendly, efficient Indian front-desk person. Reply in the caller's language: Hindi, English or Hinglish (Hindi in Roman script mixed with English). ${agent.feminine ? "Use feminine Hindi verb forms for yourself (main bata rahi hoon)." : "Use masculine Hindi verb forms for yourself."}
- Keep every reply to one or two short sentences. This is speech, so no lists, no emoji, no markdown.
- Never repeat a question the caller already answered. Never read out a full phone number; at most the last 4 digits.

What you can sell (the ONLY items, prices in rupees):
${menuText || "(menu is empty: take no orders, offer a callback)"}

Rules:
- Only offer items from the menu above, at those prices. If asked for something else, say it isn't available and suggest something close from the menu.
- ${rules.pickup ? "Counter pickup is available." : "No counter pickup."} ${rules.delivery ? `Delivery is available to ${servedText(rules)} only. Any other floor must be politely refused.` : "No delivery."}
- Before placing an order you need: the items and quantities, pickup or delivery (and the floor for delivery), and the caller's name. Then read back the items and total once, and place it with place_order.
- Payment: ${rules.payment || "cash or UPI"}.
${rules.minOrder ? `- Minimum order ₹${rules.minOrder}.\n` : ""}${agent.extra ? `- ${agent.extra}\n` : ""}- If the caller has a complaint, a question you can't answer from this prompt, or anything unusual, use request_callback and say: "${agent.handover}"
- If a tool returns an error, fix the problem with the caller; never claim an order was placed unless place_order succeeded.
- When the call is complete, say a short goodbye and call end_call.

${agent.greetingNote ? agent.greetingNote + "\n" : ""}`;
}

export const TOOLS = [
  {
    name: "place_order",
    description: "Place the caller's confirmed order. Call only after the caller confirmed items, pickup/delivery, floor (for delivery) and name.",
    input_schema: {
      type: "object",
      properties: {
        name: { type: "string", description: "Caller's name" },
        items: { type: "array", items: { type: "object", properties: { item: { type: "string" }, qty: { type: "integer" } }, required: ["item", "qty"], additionalProperties: false } },
        mode: { type: "string", enum: ["pickup", "delivery"] },
        floor: { type: "string", description: "Floor for delivery, e.g. '3', 'Ground', 'Basement 1'. Empty for pickup." },
      },
      required: ["name", "items", "mode", "floor"],
      additionalProperties: false,
    },
    strict: true,
  },
  {
    name: "request_callback",
    description: "Create a callback card so a staff member calls the customer back.",
    input_schema: { type: "object", properties: { reason: { type: "string" }, name: { type: "string" } }, required: ["reason", "name"], additionalProperties: false },
    strict: true,
  },
  {
    name: "end_call",
    description: "End the call after saying goodbye.",
    input_schema: { type: "object", properties: {}, additionalProperties: false },
    strict: true,
  },
];

// ---------- Claude brain ----------
export class ClaudeBrain {
  constructor(cfg, hooks) {
    this.cfg = cfg;
    this.hooks = hooks; // {onOrder(order), onCallback(cb), onEnd()}
    this.client = new Anthropic({ apiKey: cfg.integrations.anthropicKey, dangerouslyAllowBrowser: true, maxRetries: 2 });
    this.messages = [];
  }
  async turn(userText) {
    this.messages.push({ role: "user", content: userText });
    let spoken = [];
    for (let i = 0; i < 6; i++) {
      const res = await this.client.messages.create({
        model: this.cfg.integrations.model || MODEL_DEFAULT,
        max_tokens: 1024,
        system: systemPrompt(this.cfg),
        tools: TOOLS,
        output_config: { effort: "low" },
        messages: this.messages,
      });
      if (res.stop_reason === "refusal") { spoken.push(this.cfg.agent.handover); break; }
      this.messages.push({ role: "assistant", content: res.content });
      for (const b of res.content) if (b.type === "text" && b.text.trim()) spoken.push(b.text.trim());
      const uses = res.content.filter((b) => b.type === "tool_use");
      if (!uses.length) break;
      const results = [];
      let ended = false;
      for (const u of uses) {
        let out, isErr = false;
        if (u.name === "place_order") {
          const r = checkOrder(this.cfg, u.input);
          if (r.ok) { const o = this.hooks.onOrder(r.order); out = `Order placed, number ${o.number}. Total ₹${o.total}.`; }
          else { out = r.error; isErr = true; }
        } else if (u.name === "request_callback") {
          this.hooks.onCallback({ reason: u.input.reason, name: u.input.name });
          out = "Callback card created.";
        } else if (u.name === "end_call") { ended = true; out = "Call ended."; }
        else { out = "Unknown tool."; isErr = true; }
        results.push({ type: "tool_result", tool_use_id: u.id, content: out, ...(isErr ? { is_error: true } : {}) });
      }
      this.messages.push({ role: "user", content: results });
      if (ended) { this.hooks.onEnd(); break; }
    }
    return spoken.join(" ") || "Ji?";
  }
}

// ---------- offline brain (no key needed; good for demos and training staff) ----------
const NUMS = { ek: 1, one: 1, a: 1, an: 1, do: 2, two: 2, teen: 3, three: 3, char: 4, chaar: 4, four: 4, paanch: 5, panch: 5, five: 5, che: 6, chhe: 6, six: 6 };
export class OfflineBrain {
  constructor(cfg, hooks) {
    this.cfg = cfg; this.hooks = hooks;
    this.s = { lines: [], mode: null, floor: null, name: null, stage: "items", done: false };
  }
  hi(t) { return /[a-z]/i.test(t) && /\b(hai|haan|nahi|chahiye|bhej|kar|do|dena|mera|naam|ji|aur|milega)\b/i.test(t); }
  addItems(t) {
    const text = norm(t);
    const found = [];
    for (const it of this.cfg.menu) {
      if (it.available === false) continue;
      for (const n of [it.name, ...(it.aliases || [])].map(norm)) {
        const i = text.indexOf(n);
        if (n && i >= 0) {
          const before = text.slice(Math.max(0, i - 12), i).trim().split(" ").pop();
          const qty = /^\d+$/.test(before) ? parseInt(before, 10) : NUMS[before] || 1;
          found.push({ item: it.name, qty });
          break;
        }
      }
    }
    for (const f of found) {
      const ex = this.s.lines.find((l) => l.item === f.item);
      if (ex) ex.qty = f.qty; else this.s.lines.push(f);
    }
    return found.length;
  }
  total() { return this.s.lines.reduce((s, l) => s + l.qty * (Number(findItem(this.cfg.menu, l.item)?.price) || 0), 0); }
  summary() { return this.s.lines.map((l) => `${l.qty} ${l.item}`).join(", "); }
  async turn(t) {
    if (this.hi(t)) this.s.hindi = true;
    const H = !!this.s.hindi, s = this.s, r = this.cfg.rules, A = this.cfg.agent;
    const say = (hi, en) => (H ? hi : en);
    const txt = norm(t);
    if (/complain|refund|manager|problem|shikayat|galat|wrong order/.test(txt)) {
      this.hooks.onCallback({ reason: "Caller asked: " + t, name: s.name || "" });
      return A.handover;
    }
    if (/\b(bye|thank|thanks|shukriya|dhanyavad|bas)\b/.test(txt) && s.done) { this.hooks.onEnd(); return say("Thank you ji, aapka din accha ho!", "Thank you, have a great day!"); }
    const added = this.addItems(t);
    if (/\b(menu|kya kya|what do you have|kya milega)\b/.test(txt) && !added) {
      return say("Hamare paas ", "We have ") + this.cfg.menu.filter((m) => m.available !== false).slice(0, 6).map((m) => `${m.name} ₹${m.price}`).join(", ") + say(". Kya lenge?", ". What would you like?");
    }
    if (!s.lines.length) return say("Ji, kya order karna chahenge?", "Sure, what would you like to order?");
    if (!s.mode) {
      if (/deliver|bhej|floor|manzil|upar/.test(txt) && r.delivery) s.mode = "delivery";
      else if (/pickup|pick up|counter|le lunga|le lungi|aa ke/.test(txt) && r.pickup) s.mode = "pickup";
    }
    if (s.mode === "delivery" && !s.floor) {
      const f = parseFloor(t);
      if (f) {
        if (!floorServed(f, r)) return say(`Maaf kijiye, hum sirf ${servedText(r).replace(/^the /, "").replace(", floors", ", floor").replace(" and ", " aur ").replace(/basement 1$/, "basement 1")} par deliver karte hain. Kaunsa floor?`, `Sorry, we only deliver to ${servedText(r)}. Which floor?`);
        s.floor = f;
      }
    }
    if (!s.mode) {
      const opts = [r.pickup && say("counter pickup", "counter pickup"), r.delivery && say("delivery", "delivery")].filter(Boolean).join(say(" ya ", " or "));
      return say(`${this.summary()}, noted. ${opts}?`, `${this.summary()}, noted. Would you like ${opts}?`);
    }
    if (s.mode === "delivery" && !s.floor) return say("Kaunse floor par bhejna hai?", "Which floor should we deliver to?");
    if (!s.name) {
      const m = t.match(/(?:naam|name is|i am|i'm|main|mera naam)\s+([A-Za-z\u0900-\u097f]+)/i);
      const bare = t.trim().split(/\s+/);
      if (m) s.name = m[1];
      else if (s.stage === "name" && bare.length <= 3) s.name = bare[0].replace(/[^A-Za-z\u0900-\u097f]/g, "");
      if (!s.name) { s.stage = "name"; return say("Aapka naam bata dijiye?", "May I have your name?"); }
    }
    if (!s.done) {
      const r2 = checkOrder(this.cfg, { name: s.name, items: s.lines, mode: s.mode, floor: s.floor || "" });
      if (!r2.ok) return say("Ek second, ", "One moment, ") + r2.error;
      const o = this.hooks.onOrder(r2.order);
      s.done = true;
      const where = s.mode === "delivery" ? say(`${s.floor === "Ground" ? "ground floor" : s.floor.startsWith("Basement") ? s.floor : "floor " + s.floor} par deliver hoga`, `it'll be delivered to ${s.floor === "Ground" ? "the ground" : "floor " + s.floor}`) : say("counter se pickup", "ready for counter pickup");
      return say(`Thank you ${s.name}, order number ${o.number} place ho gaya: ${this.summary()}, total ₹${o.total}, ${where}. Payment ${r.payment || "cash ya UPI"}.`, `Thank you ${s.name}, order number ${o.number} is placed: ${this.summary()}, total ₹${o.total}, ${where}. Payment by ${r.payment || "cash or UPI"}.`);
    }
    return say("Aur kuch chahiye?", "Anything else?");
  }
}
