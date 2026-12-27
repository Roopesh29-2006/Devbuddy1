/** Points 1 to 3: who may open, change and delete what. */
import type { Row } from "../access.js";
import { worked } from "../answers.js";
import type { Answer, Send, Visitor } from "../client.js";
import { paramsOf, SAFE_METHODS } from "../surface.js";
import { decideAction, decideItemChange, decideRead } from "../verdict.js";
import { ENDS_SESSION, NAMES, ONLY_ONCE, type Who, type World } from "../world.js";
import { proofOf, type Check, type Outcome } from "./check.js";

interface Request {
  method: string;
  address: string;
  send: Send;
}

/** One way to send the same attack. The first is the plain one; the fix packet names only the one that worked. */
interface Try {
  name: string;
  /** Null when this way does not fit the page. */
  change(r: Request, world: World): Request | null;
  as?(world: World, attacker: Who): Visitor | null;
}

const withHeaders = (r: Request, headers: Record<string, string>): Request => ({ ...r, send: { ...r.send, headers: { ...r.send.headers, ...headers } } });
const plain: Try = { name: "", change: (r) => r };

/** Ways around a check that looks at the address or the method instead of the person. */
const AROUND: Try[] = [
  { name: "with a slash at the end", change: (r) => ({ ...r, address: r.address.endsWith("/") ? r.address.slice(0, -1) : `${r.address}/` }) },
  { name: "with capital letters in the address", change: (r) => ({ ...r, address: r.address.replace(/^\/[a-z_-]+/i, (s) => s.toUpperCase()) }) },
  {
    name: "sent as POST with a method override",
    change: (r) => (SAFE_METHODS.has(r.method) || r.method === "POST" ? null : withHeaders({ ...r, method: "POST" }, { "X-HTTP-Method-Override": r.method })),
  },
];

const flip = (s: string): string => {
  const at = Math.floor(s.length / 2);
  return s.slice(0, at) + (s[at] === "a" ? "b" : "a") + s.slice(at + 1);
};

/** The same token, claiming that it needs no signature. */
function unsigned(token: string): string {
  const [head, body, sign] = token.split(".");
  return sign && head.startsWith("eyJ") ? `${Buffer.from('{"alg":"none","typ":"JWT"}').toString("base64url")}.${body}.` : flip(token);
}

const changedLogin = (name: string, change: (v: string) => string): Try => ({
  name,
  change: (r) => r,
  as: (world) => {
    const real = world.has("a") ? world.get("a") : null;
    return real?.loggedIn ? real.copy("nobody", change) : null;
  },
});

const TRIES: Record<"login" | "owner" | "admin", Try[]> = {
  login: [
    plain,
    changedLogin("with an edited login token", flip),
    changedLogin("with an unsigned login token", unsigned),
    { name: "claiming in a header to be a user", change: (r, w) => withHeaders(r, { "X-User-Id": w.userId("a") ?? "1", "X-Forwarded-For": "127.0.0.1" }) },
    ...AROUND,
  ],
  owner: [
    plain,
    { name: "with the owner's id in the address", change: (r, w) => ({ ...r, address: `${r.address}?user_id=${w.userId("a") ?? 1}&userId=${w.userId("a") ?? 1}` }) },
    { name: "claiming in a header to be the owner", change: (r, w) => withHeaders(r, { "X-User-Id": w.userId("a") ?? "1" }) },
    { name: "with the item's number written differently", change: (r) => (/\/\d+$/.test(r.address) ? { ...r, address: r.address.replace(/\/(\d+)$/, "/0$1") } : null) },
    ...AROUND,
  ],
  admin: [
    plain,
    { name: "claiming in a header to be an admin", change: (r) => withHeaders(r, { "X-Role": "admin", "X-Admin": "true", "X-User-Role": "admin" }) },
    { name: "claiming in the address to be an admin", change: (r) => ({ ...r, address: `${r.address}?admin=true&role=admin` }) },
    ...AROUND,
  ],
};

const sendAs = (v: Visitor, r: Request): Promise<Answer> => v.send(r.method, r.address, r.send);

async function attack(world: World, row: Row, attacker: Who, right: Who, tries: Try[]): Promise<Outcome> {
  const { page } = row;
  const item = paramsOf(page.path).length > 0;
  let address = page.path;
  if (item) {
    const other = right === "a" ? "b" : right === "b" ? "a" : undefined; // an admin's items need not be theirs alone
    const found = page.method === "GET" ? world.itemsOf(page.path, right, other) : await world.freshItem(page.path, right, other);
    if (found === "shared") return { result: "DOESN'T APPLY", reason: "both users see the same items, so they belong to nobody" };
    const chosen = Array.isArray(found) ? found[0] : found;
    if (!chosen) return { result: "NOT CHECKED", reason: `no item of ${NAMES[right]} was found for this address; add a request that creates one under \`make\` in safebuddy.yml` };
    address = chosen;
  }
  const people = { world, row, address, attacker, right, tries };
  if (page.method === "GET") return attackReading(people);
  const outcome = await attackChanging({ ...people, item });
  if (!item && (page.method === "DELETE" || ONLY_ONCE.test(page.path))) await world.reset();
  return outcome;
}

interface Attack {
  world: World;
  row: Row;
  address: string;
  attacker: Who;
  right: Who;
  tries: Try[];
}

/** The ways that fit this page, each with who sends it and what the report calls them. */
function* ways({ world, attacker, tries }: Attack, plainRequest: Request) {
  for (const t of tries) {
    const visitor = t.as ? t.as(world, attacker) : world.get(attacker);
    const request = visitor && t.change(plainRequest, world);
    if (request) yield { visitor, request, name: NAMES[attacker] + (t.name ? ` (${t.name})` : "") };
  }
}

async function attackReading(o: Attack): Promise<Outcome> {
  const { world, row, address, attacker, right } = o;
  const plainRequest: Request = { method: "GET", address, send: {} };
  const rightAnswer = await sendAs(world.get(right), plainRequest);
  let first: Outcome | undefined;
  for (const { visitor, request, name } of ways(o, plainRequest)) {
    const got = await sendAs(visitor, request);
    const leaked = await world.leaked(row, attacker, got, rightAnswer, right);
    const sameIsEnough = attacker === "nobody" || right === "admin" || got.json !== undefined;
    const decision = decideRead({ attacker: name, rightUser: NAMES[right], sure: row.sure, got, right: rightAnswer, leaked, sameIsEnough });
    const outcome = { ...decision, proof: proofOf(attacker, `GET ${request.address}`, got, { who: right, answer: rightAnswer }) };
    if (outcome.result === "HOLE PROVEN") return outcome;
    first ??= outcome;
    if (first.result !== "SAFE") return first;
  }
  return first!; // the plain way fits every page
}

/**
 * All ways are tried on the same thing, which must stay as it was. Only then the right user sends the
 * request: when it works for them, the refusals were about the person and not about the request.
 */
async function attackChanging(o: Attack & { item: boolean }): Promise<Outcome> {
  const { world, row, address, attacker, right, item } = o;
  const { page } = row;
  const rightUser = NAMES[right];
  const as = world.cfg.login?.send;
  const look = async () => (item ? await world.itemNow(address, page.path, right) : undefined);
  const control = async () => sendAs(world.get(right), { method: page.method, address, send: { body: await world.bodyFor(row, world.marker(), right, address), as } });

  const marker = world.marker();
  const body = await world.bodyFor(row, marker, right, address);
  const marked = JSON.stringify(body ?? {}).includes(marker);
  const proof = (request: Request, got: Answer, answer?: Answer) =>
    proofOf(attacker, `${request.method} ${request.address}${body ? ` ${JSON.stringify(body)}` : ""}`, got, answer && { who: right, answer });

  const before = await look();
  let first: { request: Request; got: Answer; name: string } | undefined;
  for (const { visitor, request, name } of ways(o, { method: page.method, address, send: { body, as } })) {
    const got = await sendAs(visitor, request);
    first ??= { request, got, name };
    const after = await look();
    if (before !== undefined && after !== undefined) {
      const now = decideItemChange({ attacker: name, rightUser, got, right: got, before, after, afterRight: after });
      if (now.result === "HOLE PROVEN") return { ...now, proof: proof(request, got) };
    } else if (worked(got)) {
      const echoed = got.json !== undefined && got.text.includes(marker);
      const seen = marked && (echoed || (await world.shows(marker, ["admin", "a", "b"])));
      const answer = await control();
      return { ...decideAction({ attacker: name, rightUser, got, right: answer, seen }), proof: proof(request, got, answer) };
    }
    if (first.got.status >= 500) break;
  }

  const { request, got, name } = first!; // the plain way fits every page
  const answer = await control();
  const decision =
    before !== undefined
      ? decideItemChange({ attacker: name, rightUser, got, right: answer, before, after: before, afterRight: (await look()) ?? null })
      : decideAction({ attacker: name, rightUser, got, right: answer, seen: false });
  return { ...decision, proof: proof(request, got, answer) };
}

const skipped = (row: Row) => ENDS_SESSION.test(row.page.path);

function missing(world: World, ...people: Who[]): Outcome | null {
  const gone = people.filter((p) => !world.has(p));
  return gone.length > 0 ? { result: "NOT CHECKED", reason: `safebuddy.yml has no test user ${gone.map((g) => `"${g}"`).join(" and ")}` } : null;
}

export const loginRequired: Check = {
  id: "login-required",
  asvs: "8.2.1",
  title: "Pages for logged-in users refuse everybody else",
  applies: (row) => row.level !== "anyone" && !skipped(row),
  async run(world, row) {
    const right: Who = row.level === "admin" ? "admin" : "a";
    return missing(world, right) ?? attack(world, row, "nobody", right, TRIES.login);
  },
};

export const ownerOnly: Check = {
  id: "owner-only",
  asvs: "8.2.2",
  title: "A user cannot reach another user's items",
  applies: (row) => row.level === "owner" && !skipped(row),
  async run(world, row) {
    const gone = missing(world, "a", "b");
    if (gone) return gone;
    const first = await attack(world, row, "b", "a", TRIES.owner);
    // The other way round too: a check for one person or one item is no check.
    return first.result === "SAFE" ? attackBack(world, row, first) : first;
  },
};

async function attackBack(world: World, row: Row, first: Outcome): Promise<Outcome> {
  const back = await attack(world, row, "a", "b", [plain]);
  return back.result === "HOLE PROVEN" ? back : first;
}

export const adminOnly: Check = {
  id: "admin-only",
  asvs: "8.2.1",
  title: "Admin pages refuse normal users",
  applies: (row) => row.level === "admin" && !skipped(row),
  async run(world, row) {
    return missing(world, "b", "admin") ?? attack(world, row, "b", "admin", TRIES.admin);
  },
};

/** What apps usually call it, for when no page tells. */
const ROLE_GUESSES = { role: "admin", is_admin: "true", isAdmin: "true", admin: "true", is_staff: "true", is_superuser: "true" };

export const ownRole: Check = {
  id: "own-role",
  asvs: "8.2.3",
  title: "A user cannot change their own role",
  applies: (row) => (row.level === "user" || row.level === "owner") && ["POST", "PUT", "PATCH"].includes(row.page.method) && !skipped(row) && !ONLY_ONCE.test(row.page.path),
  async run(world, row) {
    const gone = missing(world, "b", "admin");
    if (gone) return gone;
    const role = world.roleFields[0];
    const door = role ? undefined : world.adminDoor();
    if (!role && !door) return { result: "NOT CHECKED", reason: "no page shows a user's role or is closed to them, so a change could not be seen" };
    const roleNow = async () => {
      if (!role) return worked(await world.get("b").send("GET", door!)) ? "may open it" : "refused";
      return ((await world.get("b").send("GET", role.path)).json as Record<string, unknown> | undefined)?.[role.field];
    };
    const before = JSON.stringify(await roleNow());
    const what = role ? `their own ${role.field}` : `what they may do at ${door}`;

    let address = row.page.path;
    if (paramsOf(address).length > 0) {
      const found = await world.freshItem(address, "b", "a");
      if (found === "shared") return { result: "DOESN'T APPLY", reason: "both users see the same items, so they belong to nobody" };
      if (!found) return { result: "NOT CHECKED", reason: "no item of user B was found for this address; add a request that creates one under `make` in safebuddy.yml" };
      address = found;
    }
    const as = world.cfg.login?.send;
    const normal = (await world.bodyFor(row, world.marker(), "b", address)) ?? {};
    const control = await world.get("b").send(row.page.method, address, { body: normal, as });
    // The admin's own value, then any other: a list of forbidden words is not a fix.
    const values: Array<[string, Record<string, unknown>]> = role
      ? [["", { [role.field]: role.admin }], [" (any other value)", { [role.field]: typeof role.admin === "string" ? world.marker() : 1 }]]
      : [["", ROLE_GUESSES]];
    for (const [name, extra] of values) {
      const body = { ...normal, ...extra };
      const got = await world.get("b").send(row.page.method, address, { body, as });
      const now = await roleNow();
      if (JSON.stringify(now) === before) continue;
      const proof = proofOf("b", `${row.page.method} ${address} ${JSON.stringify(body)}`, got);
      await world.reset(); // B may be an admin now
      return { result: "HOLE PROVEN", reason: `user B changed ${what} from ${before} to ${JSON.stringify(now)}${name}`, proof };
    }
    return worked(control)
      ? { result: "SAFE", reason: `the request worked, and ${what} stayed ${before}` }
      : { result: "NOT CHECKED", reason: `the normal request did not work either (status ${control.status}); put a request body for this page under \`bodies\` in safebuddy.yml` };
  },
};

export const ACCESS_CHECKS: Check[] = [loginRequired, ownerOnly, adminOnly, ownRole];
