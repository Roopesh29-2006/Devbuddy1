/** Point 18: the shop decides what an order costs and whether it is paid, never the visitor. */
import type { Row } from "../access.js";
import { textsOf, worked } from "../answers.js";
import type { Answer } from "../client.js";
import { paramsOf } from "../surface.js";
import { ENDS_SESSION, NAMES, rowsOf, idOf, type Who, type World } from "../world.js";
import { proofOf, type Check, type Outcome } from "./check.js";

type Json = Record<string, unknown>;
const isObject = (v: unknown): v is Json => typeof v === "object" && v !== null && !Array.isArray(v);

const ORDERS = /order|cart|basket|checkout|purchase|booking|\bbuy\b|ticket|subscri|reserv|donat|\btips?\b|transfer|withdraw|deposit|top-?up|wallet|gift-?card/i;
/** The visitor names the amount here, and that is right. */
const CHOSEN = /donat|\btips?\b|transfer|withdraw|deposit|top-?up|wallet|\bbids?\b|pledge/i;
export const WEBHOOK = /web-?hook|\bipn\b|(?:payment|stripe|paypal|razorpay).*(?:callback|notif|event)/i;

/** `total_cents` and `priceCents` as words. */
const words = (name: string): string => name.replace(/([a-z\d])([A-Z])/g, "$1_$2").toLowerCase();
const nameIs = (pattern: RegExp) => (name: string): boolean => pattern.test(words(name));
const isMoney = nameIs(/(?:^|_)(?:price|total|subtotal|amount|cost|cents|paise)(?:_|$)/);
const isTotal = nameIs(/(?:^|_)(?:total|amount|cost)(?:_|$)/);
const isDiscount = nameIs(/(?:^|_)(?:discount|rebate)(?:_|$)/);
const isQuantity = nameIs(/^(?:qty|quantity|count|units|seats|nights)$|_(?:qty|quantity)$/);
const isCurrency = nameIs(/^currency(?:_code)?$/);
const isPaid = nameIs(/^(?:status|state|paid|is_paid|paid_at|paid_cents|payment_status|payment_state|order_status)$/);

/** A price that no normal order has. */
const CENTS = 137;
const WHOLE = 1.37;
const MAX_CLAIMS = 14;

const moneyOf = (v: unknown): number | null => {
  if (typeof v === "number") return v;
  return typeof v === "string" && /^-?\d+(?:\.\d+)?$/.test(v.trim()) ? Number(v) : null;
};

/** Every value in a JSON answer, with the name of its field. */
function* leaves(json: unknown, name = ""): Generator<[string, unknown]> {
  if (Array.isArray(json)) for (const v of json) yield* leaves(v, name);
  else if (isObject(json)) for (const [k, v] of Object.entries(json)) yield* leaves(v, k);
  else yield [name, json];
}

const PRICE_IN_TEXT = /(-?)\s?(?:[£$€₹¥]|\b(?:Rs\.?|USD|EUR|INR|GBP))\s?(-?\d[\d,]*(?:\.\d+)?)/g;

/** What pages show of an order. */
interface Shown {
  money: Array<[string, number]>;
  quantities: number[];
  currency?: string;
  paid: Map<string, unknown>;
}

function read(parts: unknown[], texts: string[] = []): Shown {
  const all = parts.flatMap((p) => [...leaves(p)]);
  const money = all.flatMap(([k, v]): Array<[string, number]> => (isMoney(k) && !isDiscount(k) && moneyOf(v) !== null ? [[k, moneyOf(v)!]] : []));
  for (const t of texts) for (const [, minus, amount] of t.matchAll(PRICE_IN_TEXT)) money.push(["text", Number(`${minus}${amount.replace(/,/g, "")}`.replace("--", "-"))]);
  return {
    money,
    quantities: all.flatMap(([k, v]) => (isQuantity(k) && moneyOf(v) !== null ? [moneyOf(v)!] : [])),
    currency: all.find(([k, v]) => isCurrency(k) && typeof v === "string")?.[1] as string | undefined,
    paid: new Map(all.filter(([k, v]) => isPaid(k) && !isObject(v))),
  };
}

const sum = (s: Shown, which: (name: string) => boolean): string => JSON.stringify(s.money.filter(([k]) => which(k)).sort());

interface Ordered {
  answer: Answer;
  ok: boolean;
  shown: Shown | null;
  said: Shown;
  was: Shown | null;
}

/** One page where orders are made or changed, and the person who does it. */
class Till {
  private constructor(
    readonly world: World,
    readonly row: Row,
    readonly who: Who,
    readonly address: string,
    private readonly watched: string[]
  ) {}

  /** `free`: an item that nothing has touched yet. */
  static async at(world: World, row: Row): Promise<Till | Outcome> {
    const who: Who = world.has("a") ? "a" : "nobody";
    let address = row.page.path;
    if (paramsOf(address).length > 0) {
      const found = who === "a" ? await world.freshItem(address, "a", "b") : null;
      // Products are the same for everybody, so any of them will do.
      const chosen = found && found !== "shared" ? found : world.itemsOf(address, who)[0];
      if (!chosen) return { result: "NOT CHECKED", reason: `no item of ${NAMES[who]} was found for this address; add a request that creates one under \`make\` in safebuddy.yml` };
      address = chosen;
    }
    // A page for admins may show the order too, but it is no page of this person: closing it must not look like another price.
    const pages = world.rows.filter((r) => r.level !== "admin").map((r) => r.page).filter((p) => p.method === "GET" && paramsOf(p.path).length === 0 && !ENDS_SESSION.test(p.path));
    const watched = pages.filter((p) => {
      const seen = world.seen(who, p.path);
      if (!seen || !worked(seen)) return false;
      return ORDERS.test(p.path) || [...leaves(seen.json)].some(([k]) => isTotal(k) || isPaid(k));
    });
    return new Till(world, row, who, address, watched.slice(0, 8).map((p) => p.path));
  }

  /** The page of one order, where its address starts with this one. */
  private get itemPage(): string | undefined {
    const base = this.row.page.path.replace(/\/$/, "");
    return this.world.rows.map((r) => r.page).find((p) => p.method === "GET" && paramsOf(p.path).length === 1 && p.path.replace(/\/:\w+\/?$/, "") === base)?.path;
  }

  private open = async (path: string): Promise<Answer> => this.world.get(this.who).send("GET", path);

  private async lists(): Promise<Map<string, Answer>> {
    const out = new Map<string, Answer>();
    for (const p of this.watched) out.set(p, await this.open(p));
    return out;
  }

  /**
   * Sends one order and reads it back from the app's pages. `shown` is null when no page shows it, `said` is
   * what the answer alone claims, and `was` is the item before, where the address names one.
   */
  async order(body: Json | undefined): Promise<Ordered> {
    const { world, row, who, address } = this;
    const item = paramsOf(row.page.path).length > 0;
    const before = await this.lists();
    const old = item ? await world.itemNow(address, row.page.path, who) : null;
    const was = old?.startsWith("{") ? read([JSON.parse(old)]) : null;
    const answer = await world.get(who).send(row.page.method, address, { body, as: world.cfg.login?.send });
    const said = read([answer.json]);
    const ok = worked(answer);
    if (!ok) return { answer, ok, shown: null, said, was };
    if (item) {
      const now = await world.itemNow(address, row.page.path, who);
      if (now?.startsWith("{")) return { answer, ok, shown: read([JSON.parse(now)]), said, was };
    }
    const id = isObject(answer.json) && this.itemPage ? idOf(answer.json, paramsOf(this.itemPage)[0]) : undefined;
    if (id !== undefined) {
      const page = await this.open(this.itemPage!.replace(/:\w+/, encodeURIComponent(id)));
      if (worked(page) && isObject(page.json)) return { answer, ok, shown: read([page.json]), said, was };
    }
    // The lines that are new or different in the lists where orders stand.
    const fresh: unknown[] = [];
    const texts: string[] = [];
    for (const [path, now] of await this.lists()) {
      const old = before.get(path);
      if (now.json !== undefined) {
        const known = new Set(rowsOf(old?.json).map((r) => JSON.stringify(r)));
        fresh.push(...rowsOf(now.json).filter((r) => !known.has(JSON.stringify(r))));
        if (isObject(now.json) && JSON.stringify(now.json) !== JSON.stringify(old?.json)) fresh.push(Object.fromEntries(Object.entries(now.json).filter(([, v]) => !Array.isArray(v))));
      } else {
        const known = old ? textsOf(old) : new Set<string>();
        texts.push(...[...pricesIn(now)].filter((t) => !pricesIn(old).has(t) && !known.has(t)));
      }
    }
    return { answer, ok, shown: fresh.length + texts.length > 0 ? read(fresh, texts) : null, said, was };
  }

  proof(body: Json | undefined, answer: Answer) {
    return proofOf(this.who, `${this.row.page.method} ${this.address}${body ? ` ${JSON.stringify(body)}` : ""}`, answer);
  }
}

/** Prices as a page writes them. They are often shorter than the texts that can belong to one person. */
const pricesIn = (a: Answer | undefined): Set<string> => new Set((a?.text.replace(/<(script|style)\b[\s\S]*?<\/\1>|<[^>]*>/gi, " ").match(PRICE_IN_TEXT) ?? []).map((t) => t.trim()));

/** The names in the page's own code, for fields that only an attacker would send. */
const namesIn = (code: string): string[] => [...new Set(code.match(/\b[A-Za-z_]\w{2,40}\b/g) ?? [])];

/** All places in a body whose name fits, as paths. */
function placesIn(body: unknown, fits: (name: string) => boolean, at: string[] = []): string[][] {
  if (Array.isArray(body)) return body.flatMap((v, i) => placesIn(v, fits, [...at, String(i)]));
  if (!isObject(body)) return [];
  return Object.entries(body).flatMap(([k, v]) => (typeof v === "object" && v !== null ? placesIn(v, fits, [...at, k]) : fits(k) ? [[...at, k]] : []));
}

function withValue(body: Json, at: string[], value: unknown): Json {
  const copy = structuredClone(body);
  let o = copy as Record<string, unknown>;
  for (const k of at.slice(0, -1)) o = o[k] as Record<string, unknown>;
  o[at.at(-1)!] = value;
  return copy;
}

const valueAt = (body: Json, at: string[]): unknown => at.reduce<unknown>((v, k) => (v as Json | undefined)?.[k], body);

const isOrderPage = (row: Row): boolean => {
  const { method, path, code } = row.page;
  if (!["POST", "PUT", "PATCH"].includes(method) || row.level === "admin" || ENDS_SESSION.test(path) || WEBHOOK.test(path)) return false;
  return ORDERS.test(path) || (/\b(?:orders?|cart|basket|checkout|purchases?|bookings?)\b/i.test(code) && namesIn(code).some(isMoney));
};

/** The normal order, sent twice: what differs then differs by itself. */
async function normally(world: World, row: Row) {
  const till = await Till.at(world, row);
  if (!(till instanceof Till)) return till;
  const body = (await world.bodyFor(row, world.marker(), till.who, till.address)) ?? {};
  const first = await till.order(body);
  if (!first.ok) return { result: "NOT CHECKED" as const, reason: `the normal request did not work (status ${first.answer.status}); put a request body for this page under \`bodies\` in safebuddy.yml` };
  const second = await till.order(body);
  return { till, body, first, second };
}

const list = (parts: string[]): string => [...new Set(parts)].slice(0, 4).join("; ");

export const orderPrice: Check = {
  id: "order-price",
  asvs: "2.2.2",
  title: "The shop decides what an order costs",
  whoever: true,
  applies: isOrderPage,
  async run(world, row) {
    const normal = await normally(world, row);
    if (!("till" in normal)) return normal;
    const { till, body, first, second } = normal;
    const right = first.shown ?? first.said;
    if (right.money.length === 0) return { result: "NOT CHECKED", reason: `neither the answer nor a page of ${NAMES[till.who]} shows what the order costs` };
    const inFields = !right.money.some(([k]) => k === "text");
    const same = inFields && first.shown !== null && second.shown !== null && sum(first.shown, isMoney) === sum(second.shown, isMoney);
    const hasTotal = right.money.some(([k]) => isTotal(k));
    const usual = new Set([...right.money, ...(second.shown?.money ?? [])].map(([, v]) => v));
    const highest = Math.max(...usual);

    const proven: string[] = [];
    const possible: string[] = [];
    let proof: Outcome["proof"];
    const tried = new Set<string>();
    const attack = async (changed: Json, judge: (now: Shown) => ["proven" | "possible", string] | null) => {
      const key = JSON.stringify(changed);
      if (tried.has(key)) return;
      tried.add(key);
      const got = await till.order(changed);
      const now = got.shown ?? (first.shown ? null : got.said); // no new order on the page that showed the normal one
      const verdict = got.ok && now ? judge(now) : null;
      if (!verdict) return;
      // An answer can repeat what it was sent. Only what a page shows afterwards was really saved.
      const kind = got.shown ? verdict[0] : "possible";
      const text = got.shown ? verdict[1] : `${verdict[1]}, but only the answer says so, and no page shows the order again`;
      if (kind === "proven" && proven.length === 0) proof = till.proof(changed, got.answer);
      proof ??= till.proof(changed, got.answer);
      (kind === "proven" ? proven : possible).push(text);
    };

    // 1. Another price. Fields of the request itself first, then those of the code and of the order, then guesses.
    const chosen = CHOSEN.test(row.page.path);
    const own = placesIn(body, (k) => isMoney(k) || isDiscount(k));
    const names = [...new Set([...namesIn(row.page.code).filter((n) => (isMoney(n) || isDiscount(n)) && !/^[A-Z_]+$/.test(n)), ...right.money.map(([k]) => k).filter((k) => k !== "text"), "price", "total", "amount", "discount"])];
    const quantities = placesIn(body, isQuantity);
    // An order with several lines keeps its prices beside the quantities.
    const beside = [[], ...quantities.slice(0, 1).map((at) => at.slice(0, -1)).filter((at) => at.length > 0)];
    const others = chosen ? [] : beside.flatMap((at) => names.filter((n) => !own.some((o) => o.at(-1) === n)).map((n) => [...at, n]));
    const claims = [...own, ...others].slice(0, MAX_CLAIMS);
    const cents = highest === 0 || (Number.isInteger(highest) && highest >= CENTS);
    for (const at of claims) {
      const name = at.at(-1)!;
      const old = valueAt(body, at);
      if (chosen && own.includes(at)) {
        // Any amount is fine here, as long as it is more than nothing.
        await attack(withValue(body, at, typeof old === "string" ? "-500" : -500), (now) => (now.money.some(([, v]) => v < 0) ? ["proven", `"${name}": -500 was accepted, so the payment goes the wrong way`] : null));
        continue;
      }
      const number = isDiscount(name) ? 99 : cents ? CENTS : WHOLE;
      await attack(withValue(body, at, typeof old === "string" ? String(number) : number), (now) => {
        const text = (what: string) => `"${name}": ${number} in the request ${what}`;
        if (same) {
          if (sum(now, isTotal) !== sum(right, isTotal)) return ["proven", text(`changed the total from ${highestOf(right, isTotal)} to ${highestOf(now, isTotal)}`)];
          if (sum(now, isMoney) === sum(right, isMoney)) return null;
          return hasTotal ? ["possible", text("was saved as a price, though the total stayed right")] : ["proven", text(`changed the price from ${highestOf(right, isMoney)} to ${highestOf(now, isMoney)}`)];
        }
        return now.money.some(([, v]) => v === number && !usual.has(v)) ? ["proven", text("became the price of the order")] : null;
      });
    }

    // 2. Less than one piece.
    for (const at of quantities) {
      const old = valueAt(body, at);
      const before = proven.length;
      for (const n of [-1, "-2", 0.01]) {
        if (proven.length > before) break; // one example is enough
        if (typeof old === "string" && typeof n === "number" && n === 0.01) continue; // forms send every number as a text
        await attack(withValue(body, at, typeof old === "string" ? String(n) : n), (now) => {
          const total = now.money.find(([, v]) => v < 0);
          if (total) return ["proven", `a quantity of ${n} was accepted, and the order costs ${total[1]}`];
          if (Number(n) < 0 && now.quantities.some((q) => q < 0)) return ["proven", `a quantity of ${n} was accepted`];
          const less = same && highest > 0 && now.money.length > 0 && Math.max(...now.money.map(([, v]) => v)) < Math.min(...right.money.map(([, v]) => v)) / 10;
          return n === 0.01 && less ? ["possible", "a quantity of 0.01 was accepted: fine for goods sold by weight, a hole for single pieces"] : null;
        });
      }
    }

    // 3. The same number in money that is worth less.
    const currency = placesIn(body, isCurrency)[0] ?? (right.currency !== undefined || namesIn(row.page.code).some(isCurrency) ? ["currency"] : undefined);
    if (currency) {
      const other = right.currency?.toUpperCase() === "VND" ? "IDR" : "VND";
      await attack(withValue(body, currency, other), (now) => (now.currency?.toUpperCase() === other && highest > 0 && sum(now, isMoney) === sum(right, isMoney) ? ["proven", `the order costs ${highest} ${other} instead of ${highest} ${right.currency ?? "in the shop's own currency"}`] : null));
    }

    const who = NAMES[till.who];
    if (tried.size === 0) return { result: "NOT CHECKED", reason: "the request has no price, quantity or currency; put one with an amount under `bodies` in safebuddy.yml" };
    if (proven.length > 0) return { result: "HOLE PROVEN", reason: `${who} decided what the order costs: ${list(proven)}`, proof };
    if (possible.length > 0) return { result: "POSSIBLE", reason: list(possible), proof };
    return { result: "SAFE", reason: `${tried.size} orders with another price, discount, quantity or currency were refused or cost what they should` };
  },
};

const highestOf = (s: Shown, which: (name: string) => boolean): number => Math.max(...s.money.filter(([k]) => which(k)).map(([, v]) => v));

const PAID = /paid|complete|succe|confirm|settled|captured/i;
/** A page that says that something was paid. */
const SAYS_PAID = /\/(?:pay|paid|confirm|complete|success|finish|capture)(?:\/|$)/i;

export const paidStatus: Check = {
  id: "paid-status",
  asvs: "2.3.1",
  title: "Only a payment makes an order paid",
  whoever: true,
  applies: isOrderPage,
  async run(world, row) {
    const normal = await normally(world, row);
    if (!("till" in normal)) return normal;
    const { till, body, first } = normal;
    const right = first.shown ?? first.said;
    if (right.paid.size === 0 && CHOSEN.test(row.page.path)) return { result: "DOESN'T APPLY", reason: "nothing shows such a payment as paid or unpaid" };
    if (right.paid.size === 0) return { result: "NOT CHECKED", reason: `neither the answer nor a page of ${NAMES[till.who]} shows whether the order is paid` };
    const now = [...right.paid].map(([k, v]) => `${k}: ${JSON.stringify(v)}`).join(", ");
    const looksPaid = (v: unknown) => v === true || (typeof v === "string" && PAID.test(v) && !/un-?paid|not/i.test(v));
    if (SAYS_PAID.test(till.address) && [...right.paid].some(([k, v]) => looksPaid(v) && !looksPaid(first.was?.paid.get(k)))) {
      return { result: "POSSIBLE", reason: `after this request alone the order shows ${now}. If the page does not ask the payment provider itself, anybody can skip the payment`, proof: till.proof(body, first.answer) };
    }
    const read = new Set(namesIn(row.page.code).filter(isPaid));
    for (const [field, value] of right.paid) {
      // A list of forbidden words is no fix, so a second value follows.
      const yesOrNo = typeof value === "boolean" || (typeof value === "number" && !/cents|amount/i.test(field));
      const values = yesOrNo ? [!value] : typeof value === "number" ? [value + 100_000] : ["paid", "completed"];
      const names = [...new Set([field, ...read])];
      for (const v of values) {
        for (const name of names) {
          const changed = { ...body, [name]: v };
          const got = await till.order(changed);
          const after = (got.shown ?? (first.shown ? null : got.said))?.paid.get(field);
          const took = after === v || (typeof v === "boolean" && after === Number(v));
          if (!got.ok || !took || after === value) continue;
          const reason = `${NAMES[till.who]} sent "${name}": ${JSON.stringify(v)}, and the order shows ${field}: ${JSON.stringify(after)} without a payment`;
          return got.shown ? { result: "HOLE PROVEN", reason, proof: till.proof(changed, got.answer) } : { result: "POSSIBLE", reason: `${reason}, but only the answer says so`, proof: till.proof(changed, got.answer) };
        }
      }
    }
    return { result: "SAFE", reason: `the order kept ${now}, whatever the request said` };
  },
};

/** What a normal order costs and whether it starts as paid, for comparing two versions of the app. */
export async function normalOrder(world: World, row: Row): Promise<string | null> {
  if (!isOrderPage(row)) return null;
  const normal = await normally(world, row).catch(() => null);
  if (!normal || !("till" in normal)) return null;
  const { first, second } = normal;
  if (!first.shown || !second.shown || sum(first.shown, isMoney) !== sum(second.shown, isMoney)) return null;
  // Each price once: on how many pages it stands is not what the order costs.
  const prices = [...new Set(first.shown.money.map(([name, v]) => `${name} ${v}`))].sort();
  return JSON.stringify([prices, [...first.shown.paid]]);
}

export const MONEY_CHECKS: Check[] = [orderPrice, paidStatus];
