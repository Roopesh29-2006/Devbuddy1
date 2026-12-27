import { randomBytes } from "node:crypto";
import fs from "node:fs";
import type { Row } from "./access.js";
import { inBoth, textsOf, worked } from "./answers.js";
import { fillForm } from "./forms.js";
import { logIn, Visitor, type Answer } from "./client.js";
import type { SafeConfig, UserName } from "./config.js";
import { atOnce } from "./pool.js";
import { paramsOf } from "./surface.js";
import type { TestApp } from "./testApp.js";

export type Who = "nobody" | UserName;
export const NAMES: Record<Who, string> = { nobody: "nobody", a: "user A", b: "user B", admin: "the admin" };

/** Pages that end the session or the account they are opened with. */
export const ENDS_SESSION = /log-?out|sign-?out/i;
/** Actions on one's own account that cannot be repeated in the same session. */
export const ONLY_ONCE = /delete|remove|close|deactivate|password/i;
const ROLE_FIELD = /^(?:role|roles|user_?role|is_?admin|admin|is_?staff|is_?superuser|user_?type|permissions?)$/i;
const NOT_COPIED = /^(?:_?id|.*_id|.*Id|uuid|password|created.*|updated.*|.*_at|.*At|date.*|status)$/;

type Json = Record<string, unknown>;
const isObject = (v: unknown): v is Json => typeof v === "object" && v !== null && !Array.isArray(v);

const patterns = new Map<string, RegExp>();

/** Does `/orders/7` fit `/orders/:id`? */
function fits(path: string, address: string): boolean {
  let pattern = patterns.get(path);
  if (!pattern) {
    pattern = new RegExp(`^${path.replace(/[.*+?^${}()|[\]\\]/g, "\\$&").replace(/:\w+/g, "[^/]+")}$`);
    patterns.set(path, pattern);
  }
  return pattern.test(address);
}

/** Where the links and forms of a web page lead, without what follows `?` or `#`. */
const linksIn = (a: Answer): string[] =>
  /html/i.test(a.type) ? [...a.text.matchAll(/(?:href|action)=["']([^"'?#]+)["'?#]/g)].map((m) => m[1]) : [];

/** The rows of a list answer, however it is wrapped. */
export function rowsOf(json: unknown): Json[] {
  if (Array.isArray(json)) return json.filter(isObject);
  if (!isObject(json)) return [];
  const list = Object.values(json).find((v) => Array.isArray(v) && v.some(isObject));
  return list ? (list as unknown[]).filter(isObject) : [];
}

/** The value of an item that belongs in the address: a field called like the parameter, else its id. */
export function idOf(item: Json, param: string): string | undefined {
  const keys = [param, "id", "_id", "uuid", "slug", "number", ...Object.keys(item).filter((k) => /^\w+_?id$/i.test(k) && !/user|owner|customer/i.test(k))];
  const value = keys.map((k) => item[k]).find((v) => typeof v === "string" || typeof v === "number");
  return value === undefined ? undefined : String(value);
}

/** Everything the checks need to know: the test users, what belongs to each, and how to look at it. */
export class World {
  readonly visitors = {} as Record<Who, Visitor | undefined>;
  private lists = new Map<string, Answer>();
  private used = new Set<string>();
  /** Worked out from `lists`, and thrown away when they change. */
  private readonly links = new Map<Who, Set<string>>();
  private readonly privateTexts = new Map<Who, Set<string>>();
  private readonly fewestParams = new Map<string, number>();
  private made: Array<{ who: Who; request: string; answer: Answer }> = [];
  /** `role: { user: "customer", admin: "admin" }`, as the app's own pages show it. */
  roleFields: Array<{ path: string; field: string; user: unknown; admin: unknown }> = [];

  constructor(
    readonly cfg: SafeConfig,
    readonly app: TestApp,
    readonly rows: Row[],
    readonly notes: string[] = []
  ) {}

  marker(who: "a" | "b" | "x" = "x"): string {
    return `sb${who}${randomBytes(6).toString("base64url").toLowerCase().replace(/[^0-9a-z]/g, "0").padEnd(8, "0").slice(0, 8)}`;
  }

  get(who: Who): Visitor {
    const v = this.visitors[who];
    if (!v) throw new Error(`${NAMES[who]} is not set up`);
    return v;
  }

  has(who: Who): boolean {
    return this.visitors[who] !== undefined;
  }

  /** Logs everybody in and gives each user something of their own. */
  async open(): Promise<void> {
    // After a clean start the pages show the same data again, so they need not be opened again.
    const looked = this.lists.size > 0 && this.cfg.make.length === 0;
    if (!looked) for (const old of [this.lists, this.links, this.privateTexts]) old.clear();
    this.used.clear();
    this.made = [];
    const { login, users } = this.cfg;
    const nobody = new Visitor("nobody", this.app.port);
    this.visitors.nobody = nobody;
    // For the form token: without it the protection against other sites answers before the login check does.
    if (login?.page) await nobody.send("GET", login.page);
    // One after another: a login writes to the database, and SQLite takes one writer at a time.
    for (const who of ["a", "b", "admin"] as const) {
      const user = users[who];
      this.visitors[who] = user && login ? await logIn(who, this.app.port, login, user) : undefined;
    }
    const before = this.app.databaseStamp();
    let wrote = false;
    for (const who of ["a", "b"] as const) if (this.has(who)) wrote = (await this.make(who)) || wrote;
    if (wrote && before !== null && before === this.app.databaseStamp()) {
      throw new Error("The app saved test data, but not in the test database from safebuddy.yml, so it may be using a real one. No attack was sent.");
    }
    if (looked) return;
    await Promise.all((["nobody", "a", "b", "admin"] as const).filter((who) => this.has(who)).map((who) => this.look(who)));
    this.findRoles();
  }

  async reset(): Promise<void> {
    await this.app.reset();
    await this.open();
  }

  /** Creates the things in `make:` for one user. */
  private async make(who: "a" | "b"): Promise<boolean> {
    let any = false;
    for (const { request, body } of this.cfg.make) {
      const [method, path] = request.split(" ");
      const answer = await this.get(who).send(method, path, { body: this.fillMarker(body, this.marker(who)), as: this.cfg.login?.send });
      if (!worked(answer)) throw new Error(`make: ${request} as ${NAMES[who]} failed with status ${answer.status}`);
      this.made.push({ who, request, answer });
      any = true;
    }
    return any;
  }

  /**
   * Opens the pages without a parameter, to learn what each person sees. One after the other: an app may show
   * a message on whatever page its visitor opens next, and what is learned must not depend on chance.
   */
  private async look(who: Who): Promise<void> {
    const open = async (p: string) => {
      this.lists.set(`${who} ${p}`, await this.get(who).send("GET", p));
      this.links.delete(who);
      this.privateTexts.clear();
    };
    for (const p of this.simplePages()) await open(p);
    // Then one item of each kind, and what those link to: many things are only reachable that way.
    for (let depth = 0; depth < 2; depth++) {
      const items = this.rows
        .filter(({ page: p }) => p.method === "GET" && paramsOf(p.path).length > 0 && !ENDS_SESSION.test(p.path) && !ONLY_ONCE.test(p.path))
        .flatMap(({ page }) => this.addressesFor(page.path, who).slice(0, 1))
        .filter((address) => !this.lists.has(`${who} ${address}`));
      for (const address of new Set(items)) await open(address);
    }
  }

  private simplePages(): string[] {
    return this.rows.map((r) => r.page).filter((p) => p.method === "GET" && paramsOf(p.path).length === 0 && !ENDS_SESSION.test(p.path)).map((p) => p.path);
  }

  seen(who: Who, path: string): Answer | undefined {
    return this.lists.get(`${who} ${path}`);
  }

  /** Every page that was opened, with its answer. */
  *allSeen(): Generator<{ who: Who; path: string; answer: Answer }> {
    for (const [key, answer] of this.lists) {
      const at = key.indexOf(" ");
      yield { who: key.slice(0, at) as Who, path: key.slice(at + 1), answer };
    }
  }

  private findRoles(): void {
    this.roleFields = [];
    if (!this.has("admin") || !this.has("b")) return;
    for (const { page } of this.rows) {
      const [user, admin] = [this.seen("b", page.path)?.json, this.seen("admin", page.path)?.json];
      if (page.method !== "GET" || !isObject(user) || !isObject(admin)) continue;
      for (const field of Object.keys(admin)) {
        if (ROLE_FIELD.test(field) && JSON.stringify(user[field]) !== JSON.stringify(admin[field])) {
          this.roleFields.push({ path: page.path, field, user: user[field], admin: admin[field] });
        }
      }
    }
  }

  /** An admin page that user B is refused and the admin is not: it shows whether B became an admin. */
  adminDoor(): string | undefined {
    return this.rows.find(({ page, level, sure }) => {
      const [user, admin] = [this.seen("b", page.path), this.seen("admin", page.path)];
      return page.method === "GET" && level === "admin" && sure && user && admin && !worked(user) && worked(admin);
    })?.page.path;
  }

  /** Texts `who` may see anyway, on any page they may use, except on `path`. */
  private known(who: Who, path: string): Set<string> {
    const out = new Set<string>();
    for (const { page, level, sure } of this.rows) {
      if (page.path === path || (level === "admin" && who !== "admin") || (who === "nobody" && sure && level !== "anyone")) continue;
      const answer = this.seen(who, page.path);
      if (page.method === "GET" && answer && worked(answer)) for (const t of textsOf(answer)) out.add(t);
    }
    return out;
  }

  /** Texts that belong to this user alone: on their private pages, and on nobody else's. */
  privateOf(who: "a" | "b"): Set<string> {
    const known = this.privateTexts.get(who);
    if (known) return known;
    const pages = this.rows.filter((r) => r.sure && r.page.method === "GET" && (r.level === "user" || r.level === "owner"));
    const textsFor = (w: Who) => new Set(pages.flatMap(({ page }) => [...(this.seen(w, page.path) ? textsOf(this.seen(w, page.path)!) : [])]));
    const others = textsFor(who === "a" ? "b" : "a");
    const own = new Set([...textsFor(who)].filter((t) => !others.has(t)));
    this.privateTexts.set(who, own);
    return own;
  }

  /** What `attacker` got to see that only the right user should. */
  async leaked(row: Row, attacker: Who, got: Answer, right: Answer, owner: Who): Promise<string[]> {
    if (!worked(got)) return [];
    const known = this.known(attacker, row.page.path);
    // Headings and buttons of the same page with the attacker's own item on it.
    const own = paramsOf(row.page.path).length > 0 && attacker !== "nobody" ? this.itemsOf(row.page.path, attacker, owner) : [];
    if (own !== "shared" && own[0]) for (const t of textsOf(await this.get(attacker).send("GET", own[0]))) known.add(t);
    const shared = inBoth(textsOf(right), textsOf(got)).filter((t) => !known.has(t));
    if (row.sure || (owner !== "a" && owner !== "b")) return shared;
    const theirs = this.privateOf(owner);
    return shared.filter((t) => theirs.has(t));
  }

  /** Addresses that fit `path` and that `who` finds in the app: ids in lists, and links and forms on pages. */
  private addressesFor(path: string, who: Who): string[] {
    const out: string[] = [];
    const at = path.lastIndexOf("/:");
    const parent = path.slice(0, at);
    const params = paramsOf(path);
    if (params.length === 1) {
      const add = (item: Json) => {
        const id = idOf(item, params[0]);
        if (id) out.push(path.replace(/:\w+/, encodeURIComponent(id)));
      };
      rowsOf((this.seen(who, parent) ?? this.seen(who, `${parent}/`))?.json).forEach(add);
      for (const m of this.made) {
        if (m.who === who && m.request.split(" ")[1].replace(/\/$/, "") === parent && isObject(m.answer.json)) add(m.answer.json);
      }
    }
    for (const link of this.linksFor(who)) if (fits(path, link)) out.push(link);
    return [...new Set(out)].filter((address) => !this.servedByAnother(path, address));
  }

  /** All links that `who` sees. Collected once: there are many, and every page of the app asks for them. */
  private linksFor(who: Who): Set<string> {
    let links = this.links.get(who);
    if (!links) {
      links = new Set([...this.lists].filter(([key]) => key.startsWith(`${who} `)).flatMap(([, answer]) => linksIn(answer)));
      this.links.set(who, links);
    }
    return links;
  }

  /** `/orders/new` fits `/orders/:id`, but belongs to a page of its own. */
  private servedByAnother(path: string, address: string): boolean {
    let params = this.fewestParams.get(address);
    if (params === undefined) {
      params = Math.min(...this.rows.filter((r) => fits(r.page.path, address)).map((r) => paramsOf(r.page.path).length), 99);
      this.fewestParams.set(address, params);
    }
    return params < paramsOf(path).length;
  }

  /**
   * Addresses of items that `who` has and `other` has not. "shared" means everybody sees the same
   * items; an empty list means this user has none.
   */
  itemsOf(path: string, who: Who, other?: Who): string[] | "shared" {
    const mine = this.addressesFor(path, who);
    if (!other) return mine;
    const theirs = new Set(this.addressesFor(path, other));
    const own = mine.filter((address) => !theirs.has(address));
    return mine.length > 0 && own.length === 0 ? "shared" : own;
  }

  /** An item of this user that no attack has touched yet: one that is left, a new one from `make:`, or all of them after a clean start. */
  async freshItem(path: string, who: Who, other?: Who): Promise<string | "shared" | null> {
    for (const next of ["make", "reset", "stop"] as const) {
      const items = this.itemsOf(path, who, other);
      if (items === "shared") return items;
      for (const free of items.filter((i) => !this.used.has(i))) {
        this.used.add(free);
        // Another page may have deleted it since the lists were read.
        if ((await this.itemNow(free, path, who)) !== null) return free;
      }
      if (next === "make" && this.cfg.make.length > 0 && (who === "a" || who === "b")) {
        await this.make(who);
        await this.look(who);
      } else if (next === "reset" && items.length > 0) await this.reset();
    }
    return null;
  }

  /** How the item looks to its owner now: its own page, or its line in the list. Null when it is gone. */
  async itemNow(address: string, path: string, who: Who): Promise<string | null | undefined> {
    const at = path.lastIndexOf("/:");
    const has = (p: string) => this.rows.some((r) => r.page.method === "GET" && r.page.path === p);
    if (has(path)) {
      const answer = await this.get(who).send("GET", address);
      if (!worked(answer)) return null;
      return answer.json !== undefined ? JSON.stringify(answer.json) : [...textsOf(answer)].join("\n");
    }
    const parent = [path.slice(0, at), `${path.slice(0, at)}/`].find(has);
    if (!parent) return undefined;
    const id = decodeURIComponent(address.slice(at).split("/").filter(Boolean)[0] ?? "");
    const answer = await this.get(who).send("GET", parent);
    const item = rowsOf(answer.json).find((r) => idOf(r, paramsOf(path)[0]) === id);
    if (answer.json !== undefined) return item ? JSON.stringify(item) : null;
    return answer.text.includes(id) ? id : null;
  }

  /** Does a page of one of these people show this word? */
  async shows(word: string, people: Who[]): Promise<boolean> {
    for (const who of people) {
      if (!this.has(who)) continue;
      const found = await atOnce(this.simplePages(), async (p) => (await this.get(who).send("GET", p)).text.includes(word));
      if (found.includes(true)) return true;
    }
    return false;
  }

  /** A request body the page accepts, with `marker` in it: from the config, or from what the page shows. */
  async bodyFor(row: Row, marker: string, who: Who, address = row.page.path): Promise<Json | undefined> {
    const { id, path } = row.page;
    const file = this.cfg.app.bodies[id];
    const given = this.cfg.bodies[id] ?? this.cfg.make.find((m) => m.request === id)?.body ?? (file ? JSON.parse(fs.readFileSync(file, "utf-8")) : undefined);
    if (given !== undefined) return this.fillMarker(given, marker) as Json;
    if (row.page.method === "DELETE") return undefined;
    let shown: unknown;
    if (this.rows.some((r) => r.page.method === "GET" && r.page.path === path)) shown = (await this.get(who).send("GET", address)).json;
    else if (paramsOf(path).length > 0) {
      const now = await this.itemNow(address, path, who);
      shown = now?.startsWith("{") ? JSON.parse(now) : undefined;
    }
    if (!isObject(shown)) return this.formBody(address, marker, who);
    const fields = Object.entries(shown).filter(([k, v]) => !NOT_COPIED.test(k) && !ROLE_FIELD.test(k) && ["string", "number", "boolean"].includes(typeof v));
    const body = Object.fromEntries(fields.map(([k, v]) => [k, typeof v === "string" ? (/mail/i.test(k) ? `${marker}@safebuddy.test` : /phone|zip|post_?code|country|currency|url/i.test(k) ? v : marker) : v]));
    return Object.keys(body).length > 0 ? body : undefined;
  }

  /** The form that leads to `address`, filled in as the page shows it, with the marker in its text fields. */
  private async formBody(address: string, marker: string, who: Who): Promise<Json | undefined> {
    const pages = [...this.lists].filter(([key, a]) => key.startsWith(`${who} `) && a.text.includes(`action="${address}"`)).map(([, a]) => a.text);
    const own = await this.get(who).send("GET", address);
    if (worked(own)) pages.unshift(own.text);
    for (const html of pages) {
      const body = fillForm(html, address, html === own.text, marker);
      if (body) return body;
    }
    return undefined;
  }

  /** Puts the marker where the config says `{marker}`, else in the first text that is free: an order for the currency "x7k2" is refused. */
  private fillMarker(body: unknown, marker: string): unknown {
    const text = JSON.stringify(body ?? {});
    if (text.includes("{marker}")) return JSON.parse(text.replaceAll("{marker}", marker));
    const copy = JSON.parse(text) as unknown;
    if (isObject(copy)) {
      const key = Object.keys(copy).find((k) => typeof copy[k] === "string" && !/pass|mail|phone|zip|code|country|currency|url|sku|quantity|qty|price|amount/i.test(k) && !/(?:^|_)id$|Id$/.test(k));
      if (key) copy[key] = marker;
    }
    return copy;
  }

  /** This user's own id, for attacks that pretend to be them. */
  userId(who: "a" | "b"): string | undefined {
    for (const { page } of this.rows) {
      const json = this.seen(who, page.path)?.json;
      if (page.method !== "GET" || page.path.includes("admin")) continue;
      const owner = rowsOf(json).map((r) => Object.entries(r).find(([k]) => /^(?:user|owner|customer)_?id$/i.test(k))?.[1]).find((v) => v !== undefined);
      if (owner !== undefined) return String(owner);
    }
    return undefined;
  }
}
