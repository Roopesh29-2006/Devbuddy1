/** Prices, payment messages and stored data on small made-up shops. examples/leaky-shop has the whole loop. */
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import type { AddressInfo } from "node:net";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";
import type { Row } from "./access.js";
import { hidePrivate } from "./answers.js";
import { normalOrder, orderPrice, paidStatus } from "./checks/money.js";
import { signed, webhookSignature } from "./checks/webhooks.js";
import { connectionFindings } from "./code/connections.js";
import { readSafeConfig, type SafeConfig, type WebhookConfig } from "./config.js";
import { isCard, readable } from "./data/kinds.js";
import { compareStored, judgeStored } from "./data/stored.js";
import type { Column, Stored } from "./data/read.js";
import type { TestApp } from "./testApp.js";
import { World } from "./world.js";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const made: string[] = [];
after(() => made.forEach((d) => fs.rmSync(d, { recursive: true, force: true })));
const temp = (files: Record<string, string>): string => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "safebuddy-money-"));
  made.push(dir);
  for (const [f, text] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(dir, f)), { recursive: true });
    fs.writeFileSync(path.join(dir, f), text);
  }
  return dir;
};

type Json = Record<string, any>;
type Page = (body: Json, id: string) => unknown;

/** A shop without a login: `pages` answer with JSON, or with HTML when they give a text. */
async function inShop(pages: Record<string, Page>, bodies: Record<string, unknown>, use: (world: World, row: (id: string) => Row) => Promise<void>, code: Record<string, string> = {}) {
  const rows: Row[] = Object.keys(pages).map((id) => {
    const [method, p] = id.split(" ");
    return { page: { id, method, path: p, guards: [], code: code[id] ?? "" }, level: "user", sure: false, why: "" };
  });
  const server = http.createServer((req, res) => {
    let text = "";
    req.on("data", (c) => (text += c));
    req.on("end", () => {
      const at = `${req.method} ${req.url}`;
      const id = Object.keys(pages).find((p) => new RegExp(`^${p.replace(/:\w+/g, "[^/]+")}$`).test(at));
      const body = /json/.test(req.headers["content-type"] ?? "") ? JSON.parse(text) : Object.fromEntries(new URLSearchParams(text));
      const said = id ? pages[id](body, /\/(\d+)/.exec(req.url ?? "")?.[1] ?? "") : null;
      if (said === null) return void res.writeHead(400).end();
      res.writeHead(200, { "content-type": typeof said === "string" ? "text/html" : "application/json" }).end(typeof said === "string" ? said : JSON.stringify(said));
    });
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  const app = { port: (server.address() as AddressInfo).port, databaseStamp: () => null, reset: async () => {} } as unknown as TestApp;
  const cfg = { users: {}, make: [], webhooks: [], app: { bodies: {} }, bodies } as unknown as SafeConfig;
  const world = new World(cfg, app, rows);
  try {
    await world.open();
    await use(world, (id) => rows.find((r) => r.page.id === id)!);
  } finally {
    server.closeAllConnections();
    server.close();
  }
}

test("an order with several lines: a price beside the quantity is found, and its total is what counts", async () => {
  const orders: Json[] = [];
  const buy = (price: (line: Json) => number): Page => ({ items }) => {
    if (items.some((l: Json) => !(l.quantity >= 1))) return null;
    const order = { id: orders.length + 1, total: items.reduce((t: number, l: Json) => t + price(l) * l.quantity, 0) };
    orders.push(order);
    return order;
  };
  const pages = { "GET /orders": () => orders, "POST /orders": buy((l) => l.unitPrice ?? 25.5), "POST /orders/quick": buy(() => 25.5) };
  const body = { items: [{ sku: "a", quantity: 2 }] };
  await inShop(pages, { "POST /orders": body, "POST /orders/quick": body }, async (world, row) => {
    const hole = await orderPrice.run(world, row("POST /orders"));
    assert.equal(hole.result, "HOLE PROVEN");
    assert.match(hole.reason, /"unitPrice": 1\.37 in the request changed the total from 51 to 2\.74/);
    assert.equal((await orderPrice.run(world, row("POST /orders/quick"))).result, "SAFE");
  }, { "POST /orders": "const { items } = req.body; const p = line.unitPrice" });
});

test("a basket that grows with every request is no false alarm, and a price of its own is still seen", async () => {
  const lines: Json[] = [];
  const total = () => lines.reduce((t, l) => t + l.price, 0);
  const basket = () => ({ total: total(), items: lines });
  const add = (price: (b: Json) => number): Page => (b) => {
    if (!Number.isInteger(b.quantity) || b.quantity < 1) return null;
    lines.push({ id: lines.length + 1, price: price(b) * b.quantity });
    return { ok: true };
  };
  const body = { productId: 1, quantity: 1 };
  await inShop({ "GET /basket": basket, "POST /basket": add(() => 1200), "POST /basket/offer": add((b) => b.price ?? 1200) }, { "POST /basket": body, "POST /basket/offer": body }, async (world, row) => {
    assert.equal((await orderPrice.run(world, row("POST /basket"))).result, "SAFE");
    assert.match((await orderPrice.run(world, row("POST /basket/offer"))).reason, /"price": 137 in the request became the price of the order/);
  });
});

test("a web shop with forms: a hidden price that is believed, and a negative quantity", async () => {
  const lines: string[] = [];
  const page = () => `<h1>Basket</h1>${lines.map((l) => `<p>£${l}</p>`).join("")}<form method="post" action="/basket/add"><input type="hidden" name="price" value="12.00"><input type="number" name="quantity" value="1"></form>`;
  const add = (own: boolean): Page => (b) => {
    lines.push((Number(own ? 12 : b.price) * Number(b.quantity)).toFixed(2));
    return page();
  };
  await inShop({ "GET /basket": page, "POST /basket/add": add(false) }, {}, async (world, row) => {
    world.cfg.login = { request: "POST /login", body: {}, send: "form" };
    const hole = await orderPrice.run(world, row("POST /basket/add"));
    assert.equal(hole.result, "HOLE PROVEN");
    assert.match(hole.reason, /"price": 1\.37 in the request became the price/);
    assert.match(hole.reason, /a quantity of -1 was accepted, and the order costs -12/);
  });
});

test("the same number in another currency is a hole; an amount that only the answer repeats is a question", async () => {
  const orders: Json[] = [];
  const pages: Record<string, Page> = {
    "GET /orders": () => orders,
    "POST /buy": (b) => (orders.push({ id: orders.length + 1, total: 900, currency: b.currency ?? "EUR" }), { ok: true }),
    "POST /checkout": (b) => ({ sent: b, total: b.total ?? 900 }),
  };
  await inShop(pages, { "POST /buy": { productId: 1, currency: "EUR" }, "POST /checkout": { productId: 1 } }, async (world, row) => {
    assert.match((await orderPrice.run(world, row("POST /buy"))).reason, /the order costs 900 VND instead of 900 EUR/);
    const echo = await orderPrice.run(world, row("POST /checkout"));
    assert.equal(echo.result, "POSSIBLE");
    assert.match(echo.reason, /only the answer says so/);
  });
});

test("what a normal order costs stays the same when an admin page that showed it too is closed", async () => {
  const orders: Json[] = [];
  let open = true;
  const pages: Record<string, Page> = {
    "GET /orders": () => orders,
    "GET /admin/export": () => (open ? orders.map((o) => ({ ...o, shop_total: 1 })) : null),
    "POST /orders": () => (orders.push({ id: orders.length + 1, total: 900, status: "open" }), { ok: true }),
  };
  await inShop(pages, { "POST /orders": { productId: 1 } }, async (world, row) => {
    row("GET /admin/export").level = "admin";
    const before = await normalOrder(world, row("POST /orders"));
    assert.equal(before, '[["total 900"],[["status","open"]]]');
    open = false;
    assert.equal(await normalOrder(world, row("POST /orders")), before);
  });
});

test("a page that makes an order paid by itself is a question for a person; no price is NOT CHECKED", async () => {
  const orders: Json[] = [{ id: 1, status: "unpaid", total: 900 }, { id: 2, status: "unpaid", total: 900 }];
  const pages: Record<string, Page> = {
    "GET /orders": () => orders,
    "GET /orders/:id": (_, id) => orders.find((o) => o.id === Number(id)) ?? null,
    "POST /orders/:id/confirm": (_, id) => ((orders.find((o) => o.id === Number(id))!.status = "paid"), { ok: true }),
    "POST /tickets": () => ({ ok: true }),
  };
  await inShop(pages, { "POST /tickets": { seat: "4a" } }, async (world, row) => {
    const paid = await paidStatus.run(world, row("POST /orders/:id/confirm"));
    assert.equal(paid.result, "POSSIBLE");
    assert.match(paid.reason, /after this request alone the order shows status: "paid"/);
    assert.equal((await orderPrice.run(world, row("POST /tickets"))).result, "NOT CHECKED");
  });
});

test("messages are signed the way the providers write it down", () => {
  const by = (sign: WebhookConfig["sign"]) => ({ request: "POST /hook", secret: "", sign, body: {}, shows: "GET /" });
  // The example in GitHub's documentation.
  assert.deepEqual(signed(by("github"), "Hello, World!", "It's a Secret to Everybody"), { "X-Hub-Signature-256": "sha256=757107ea0eb2509fc211221cce984b8a37570b6d7586c22c46f4379c8b043e17" });
  assert.match(signed(by("stripe"), "{}", "whsec_test", 1700000000)["Stripe-Signature"], /^t=1700000000,v1=[0-9a-f]{64}$/);
  assert.match(signed(by("shopify"), "{}", "secret")["X-Shopify-Hmac-Sha256"], /^[A-Za-z0-9+/]{43}=$/);
  assert.match(signed(by({ header: "X-Mine", before: "v0=", encoding: "hex" }), "{}", "secret")["X-Mine"], /^v0=[0-9a-f]{64}$/);
  // The time and the number of the message are part of what is signed.
  const standard = (at: number, id: string) => signed(by("standard"), "{}", "whsec_c2VjcmV0", at, id)["webhook-signature"];
  assert.equal(new Set([standard(1, "a"), standard(2, "a"), standard(1, "b")]).size, 3);
});

test("a payment page that is not in the settings: no check in the code is a question, a check is NOT CHECKED", async () => {
  const code = { "POST /stripe/webhook": "markPaid(req.body.order)", "POST /webhooks/shop": "const e = stripe.webhooks.constructEvent(req.body, sig, secret)" };
  await inShop({ "POST /stripe/webhook": () => ({}), "POST /webhooks/shop": () => ({}) }, {}, async (world, row) => {
    assert.ok(webhookSignature.applies(row("POST /stripe/webhook"), world) && !orderPrice.applies(row("POST /stripe/webhook"), world));
    assert.equal((await webhookSignature.run(world, row("POST /stripe/webhook"))).result, "POSSIBLE");
    assert.equal((await webhookSignature.run(world, row("POST /webhooks/shop"))).result, "NOT CHECKED");
  }, code);
});

test("the secret of a payment page has to be a test one that the app gets too", () => {
  const read = (webhook: string) => readSafeConfig(temp({ "devbuddy.yml": "target:\n  port: 3000\nstart:\n  command: npm start\n", "safebuddy.yml": `database: { inMemory: true }\nenv: { HOOK: made-up }\nwebhooks:\n  - ${webhook}\n` }));
  assert.equal(read("{ request: post /hook, secret: HOOK, sign: stripe, shows: GET /orders }").webhooks[0].secret, "made-up");
  assert.throws(() => read("{ request: POST /hook, secret: whsec_abc, sign: stripe, shows: GET /orders }"), /must be the name of a variable/);
  assert.throws(() => read("{ request: POST /hook, secret: HOOK, sign: paypal, shows: GET /orders }"), /must be one of stripe/);
  assert.throws(() => read("{ request: POST /hook, secret: HOOK, sign: stripe }"), /needs `shows`/);
});

// The test numbers that the card companies publish.
const CARDS = ["4242424242424242", "5555555555554444", "378282246310005"];
const stored = (columns: Column[]): Stored => ({ columns, rows: new Map(columns.map((c) => [c.table, Math.max(c.values.length, 1)])), user: null });
const inColumn = (table: string, column: string, values: string[]) => judgeStored(stored([{ table, column, values }])).findings.map((f) => `${f.result} ${f.page}`);

test("private values are known by their form and the name of their column", () => {
  assert.ok(CARDS.every(isCard) && isCard("4242 4242 4242 4242") && !isCard("4242424242424241"));
  assert.deepEqual(inColumn("cards", "number", CARDS), ["HOLE PROVEN cards.number"]);
  assert.deepEqual(inColumn("payments", "cardNumber", CARDS.map((c) => Buffer.from(c).toString("base64"))), ["HOLE PROVEN payments.cardNumber"]);
  assert.deepEqual(inColumn("cards", "cvv", ["123", "044"]), ["HOLE PROVEN cards.cvv"]);
  assert.deepEqual(inColumn("people", "aadhaar_no", ["2345 6789 0123"]), ["HOLE PROVEN people.aadhaar_no"]);
  assert.deepEqual(inColumn("people", "passport", ["K1234567"]), ["HOLE PROVEN people.passport"]);
  assert.deepEqual(inColumn("payouts", "target", ["DE89 3704 0044 0532 0130 00"]), ["HOLE PROVEN payouts.target"]);
  assert.deepEqual(inColumn("parcels", "tracking", CARDS), ["POSSIBLE parcels.tracking", "SAFE the test database"], "a long number of another kind is not called a card");
  for (const [table, column, values] of [
    ["cards", "last4", ["4242"]],
    ["cards", "number", ["**** 4242"]],
    ["cards", "number", ["q83vEjRWeJCrze8S.c29tZS1ib3g.AAECAwQFBgcICQ"]],
    ["orders", "phone", ["9876543210"]],
    ["orders", "total_cents", ["123456789012"]],
    ["files", "sha", ["a".repeat(64)]],
  ] as const) assert.deepEqual(inColumn(table, column, [...values]), ["SAFE the test database"], `${table}.${column}`);
  assert.deepEqual(readable("cGxhaW4gdGV4dA==").map((r) => r.text), ["cGxhaW4gdGV4dA==", "plain text"]);
});

test("an empty column is said, and passwords and keys are found by their value", () => {
  assert.deepEqual(inColumn("cards", "number", []), ["NOT CHECKED empty private columns", "SAFE the test database"]);
  const look = judgeStored(stored([{ table: "users", column: "secret_word", values: ["asha-test-pass", "x"] }, { table: "users", column: "api_key", values: ["key_8f2b61c09d7e"] }, { table: "sessions", column: "sid", values: ["5b1f0c77aa"] }]), {
    passwords: ["asha-test-pass"],
    keys: [{ value: "key_8f2b61c09d7e", session: false }, { value: "5b1f0c77aa", session: true }],
  });
  assert.deepEqual(look.findings.map((f) => `${f.result} ${f.severity} ${f.page}`), ["HOLE PROVEN high users.secret_word", "HOLE PROVEN medium users.api_key", "POSSIBLE low sessions.sid"]);
  assert.doesNotMatch(JSON.stringify(look.findings), /asha-test-pass|key_8f2b|5b1f0c/);
});

test("after a fix, the old values are looked for everywhere; an empty table proves nothing", () => {
  const before = judgeStored(stored([{ table: "cards", column: "number", values: CARDS }]));
  const after = (columns: Column[], rows?: Array<[string, number]>) => {
    const s = stored(columns);
    if (rows) s.rows = new Map(rows);
    return compareStored("plain-data:cards", before, judgeStored(s, { known: before.values.get("cards") })).map((f) => `${f.result} ${f.page}`);
  };
  assert.deepEqual(after([{ table: "cards", column: "last4", values: ["4242"] }]), ["SAFE cards.number"]);
  assert.deepEqual(after([{ table: "cards", column: "last4", values: ["4242"] }, { table: "logs", column: "text", values: [`paid with ${CARDS[0]}`] }])[0], "HOLE PROVEN logs.text");
  assert.deepEqual(after([{ table: "cards", column: "number", values: [[...CARDS[0]].reverse().join("")] }]), ["HOLE PROVEN cards.number"]);
  assert.deepEqual(after([{ table: "cards", column: "number", values: [] }]), ["NOT CHECKED cards.number"]);
  assert.deepEqual(after([{ table: "users", column: "name", values: ["asha"] }], [["cards", 0], ["users", 1]]), ["NOT CHECKED cards.number"]);
});

test("reports and packets hide card numbers", () => {
  assert.equal(hidePrivate(`{"card":"${CARDS[0]}","order":1234567890123}`), '{"card":"<card number>","order":1234567890123}');
  assert.equal(hidePrivate("order 12 4242 4242 4242 4242, then 3782-822463-10005"), "order 12 <card number>, then <card number>");
});

test("the code's own connections: an administrator, or nobody checks who answers", () => {
  const dir = temp({
    "docker-compose.yml": "environment:\n  DATABASE_URL: postgres://postgres:secret@db:5432/shop\n",
    "db.js": "const pool = new Pool({ user: 'shop', ssl: { rejectUnauthorized: false } });\n",
    "local.js": "connect('postgres://postgres@localhost/shop');\n// user: 'root'\n",
    "test/db.js": "const c = { user: 'root' };\n",
    "users.js": "/** Such as user: 'root' */\nconst user = 'asha'; const role = { user: 'admin' };\n",
  });
  const found = connectionFindings(dir, ["docker-compose.yml", "db.js", "local.js", "test/db.js", "users.js"]);
  assert.deepEqual(found.map((f) => `${f.result} ${f.check} ${f.file}:${f.line}`), ["POSSIBLE database-rights docker-compose.yml:2", "POSSIBLE connection-settings db.js:1"]);
  assert.doesNotMatch(JSON.stringify(found), /secret@/);
});

/** What a PostgreSQL driver would answer. No real server is part of the tests. */
const ANSWERS = [
  ["pg_roles", [["postgres", true, true, true, false]]],
  ["information_schema.columns", [["public", "cards", "number", "text"], ["public", "cards", "made", "date"]]],
  ["COUNT(*)", [[1]]],
  ["CAST", [[CARDS[0]]]],
] as const;

test("a database with an address is read through the app's own driver, for Node and Python", (t) => {
  const node = `const names = { pg_roles: ["name", "rolsuper", "rolcreaterole", "rolcreatedb", "rolbypassrls"], "information_schema.columns": ["s", "t", "c", "d"], "COUNT(*)": ["n"], CAST: ["v"] };
const answers = ${JSON.stringify(ANSWERS)};
exports.Client = class {
  constructor(o) { if (!o.connectionString.includes("shop_test")) throw new Error("wrong address"); }
  async connect() {}
  async end() {}
  async query(sql) { const [k, rows] = answers.find(([k]) => sql.includes(k)); return { rows: rows.map((r) => Object.fromEntries(names[k].map((n, i) => [n, r[i]]))) }; }
};`;
  const python = `import json
ANSWERS = json.loads(r'''${JSON.stringify(ANSWERS)}''')
class Db:
    def cursor(self): return self
    def execute(self, sql): self.rows = next(rows for k, rows in ANSWERS if k in sql)
    def fetchall(self): return self.rows
    def close(self): pass
def connect(url):
    assert "shop_test" in url
    return Db()
`;
  const dir = temp({ "package.json": "{}", "node_modules/pg/index.js": node, "psycopg2.py": python });
  const env = { ...process.env, SAFEBUDDY_DATABASE: "postgres://shop:pw@127.0.0.1/shop_test", PYTHONPATH: dir };
  const expected = { columns: [{ table: "cards", column: "number", values: [CARDS[0]] }], rows: { cards: 1 }, user: { name: "postgres", admin: ["superuser", "may create users", "may create databases"] } };
  const said = (command: string, args: string[], e: NodeJS.ProcessEnv = env) => {
    const out = spawnSync(command, args, { cwd: dir, env: e, encoding: "utf-8" });
    return JSON.parse(out.stdout.split("SAFEBUDDY")[1] ?? "null");
  };
  const ask = path.join(HERE, "data", "ask.js");
  assert.deepEqual(said(process.execPath, [ask]), expected);
  assert.match(said(process.execPath, [ask], { ...env, SAFEBUDDY_DATABASE: "mysql://shop:pw@127.0.0.1/shop_test" }).error, /none of these database drivers: mysql2/);
  const py = process.platform === "win32" ? "python" : "python3";
  if (spawnSync(py, ["--version"]).status !== 0) return t.diagnostic("no Python here");
  assert.deepEqual(said(py, [path.join(HERE, "..", "..", "python-guard", "ask_database.py")]), expected);
});
