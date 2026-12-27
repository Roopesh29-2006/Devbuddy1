import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import type { AddressInfo } from "node:net";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import type { SecurityFinding, SecurityReport } from "@ctx-compile/contract";
import { ContextCompiler } from "@ctx-compile/compiler";
import { accessTable } from "./access.js";
import { hidePrivate, turnedAway, worked } from "./answers.js";
import { checkSecurityApproval, writeSecurityApproval } from "./approval.js";
import { Visitor, type Answer } from "./client.js";
import { readSafeConfig } from "./config.js";
import { fillForm } from "./forms.js";
import { accept, readHistory, withReport, withTry, writeHistory } from "./history.js";
import { compareUse, type Use } from "./prove.js";
import { reportText } from "./report.js";
import { findPages } from "./surface.js";
import { TestApp } from "./testApp.js";
import { decideAction, decideFix, decideItemChange, decideRead } from "./verdict.js";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const made: string[] = [];
after(() => made.forEach((d) => fs.rmSync(d, { recursive: true, force: true })));

function project(safebuddy: string, devbuddy = "target:\n  port: 3000\nstart:\n  command: npm start\n"): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "safebuddy-"));
  made.push(dir);
  fs.writeFileSync(path.join(dir, "devbuddy.yml"), devbuddy);
  fs.writeFileSync(path.join(dir, "safebuddy.yml"), safebuddy);
  return dir;
}

const answer = (status: number, body: unknown = {}, headers: http.IncomingHttpHeaders = {}): Answer =>
  typeof body === "string"
    ? { status, type: "text/html", text: body, headers }
    : { status, type: "application/json", text: JSON.stringify(body), json: body, headers };

const names = { attacker: "user B", rightUser: "user A" };

test("no attack without a test database, with a live key, or on an app that runs elsewhere", () => {
  const refuses = (yml: string, why: RegExp, dev?: string) => assert.throws(() => readSafeConfig(project(yml, dev)), why);
  refuses("users: {}\n", /needs a test database/);
  refuses("database: { file: ../real/shop.db }\n", /inside the project/);
  for (const file of ["C:/data/shop.db", "C:shop.db", "/data/shop.db", "'..\\real\\shop.db'", "'\\\\server\\shop.db'", "data/../../shop.db"]) refuses(`database: { file: ${file} }\n`, /inside the project/);
  assert.deepEqual(readSafeConfig(project("database: { file: data/shop..db }\n")).database, { kind: "file", file: path.join("data", "shop..db") });
  refuses("database: { variable: DATABASE_URL, url: 'postgres://db.example.com/shop_test' }\n", /on this computer/);
  refuses("database: { variable: DATABASE_URL, url: 'postgres://localhost/shop' }\n", /"test" or "safebuddy"/);
  refuses(`database: { inMemory: true }\nenv: { STRIPE_KEY: ${"sk_" + "live_abc123"} }\n`, /live key/);
  refuses("database: { inMemory: true }\nattack: everything\n", /unknown section attack/);
  refuses("database: { inMemory: true }\n", /starts itself on this computer/, "target:\n  mode: remote\nstart:\n  command: npm start\n");
  assert.equal(readSafeConfig(project("database: { variable: DATABASE_URL, url: 'postgres://localhost:5433/shop_test' }\n")).database.kind, "url");
});

test("a person's approval ends by itself, and with a changed start command or database", () => {
  const dir = project("database: { file: shop.db }\n");
  const now = new Date("2026-12-26T10:00:00Z");
  assert.match(checkSecurityApproval(dir, readSafeConfig(dir), now) ?? "", /person has to allow/);
  writeSecurityApproval(dir, readSafeConfig(dir), 2, now);
  assert.equal(checkSecurityApproval(dir, readSafeConfig(dir), now), null);
  assert.match(checkSecurityApproval(dir, readSafeConfig(dir), new Date("2026-12-26T12:00:01Z")) ?? "", /expired/);
  fs.writeFileSync(path.join(dir, "safebuddy.yml"), "database: { file: other.db }\n");
  assert.match(checkSecurityApproval(dir, readSafeConfig(dir), now) ?? "", /changed since/);
  assert.throws(() => writeSecurityApproval(dir, readSafeConfig(dir), 1000), /at most 72/);
});

test("an AI without a keyboard cannot approve or accept", () => {
  const dir = project("database: { file: shop.db }\n");
  for (const args of [["approve", dir], ["accept", "abc", "--because", "fine", dir]]) {
    const r = spawnSync(process.execPath, [path.join(HERE, "..", "cli.js"), "safebuddy", ...args], { encoding: "utf-8", input: "yes\n" });
    assert.notEqual(r.status, 0);
    assert.match(r.stdout + r.stderr, /Only a person/);
  }
  assert.equal(fs.existsSync(path.join(dir, ".perf", "security-approval.json")), false);
});

test("requests stay on this computer: redirects to other sites are answers, not followed", async () => {
  let hits = 0;
  const server = http.createServer((_, res) => {
    hits++;
    res.writeHead(302, { location: "https://example.com/" }).end();
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  const visitor = new Visitor("nobody", (server.address() as AddressInfo).port);
  try {
    assert.equal((await visitor.send("GET", "/x")).status, 302);
    assert.equal(hits, 1);
    // Even an address that looks like another site is a path on this one.
    assert.equal((await visitor.send("GET", "//example.com/x")).status, 302);
    await assert.rejects(() => visitor.send("GET", "https://example.com/"), /must start with/);
  } finally {
    server.close();
  }
});

test("the attacked app can reach neither other computers nor a real database here", () => {
  const env = { ...process.env, SAFEBUDDY_PORTS: "3000", SAFEBUDDY_GUARD_FILE: "" };
  const guard = pathToFileURL(path.join(HERE, "netGuard.js")).href;
  const node = spawnSync(
    process.execPath,
    [
      `--import=${guard}`,
      "-e",
      `const net=require("net"),dns=require("dns"),http=require("http");
       const go=(o)=>new Promise(r=>net.connect(o).on("error",e=>r(e.message)).on("connect",()=>r("CONNECTED")));
       (async()=>{
         console.log(await go({host:"192.0.2.1",port:443}));
         console.log(await go({host:"example.com",port:443}));
         console.log(await go({host:"127.0.0.1",port:5432}));
         console.log(await fetch("https://example.com").then(()=>"CONNECTED",e=>e.cause?.message));
         const s=http.createServer((q,a)=>a.end("hi")).listen(0,"0.0.0.0",async()=>{
           console.log(s.address().address, await fetch("http://127.0.0.1:"+s.address().port).then(r=>r.text())); s.close();
         });
       })()`,
    ],
    { env, encoding: "utf-8" }
  );
  const lines = node.stdout.trim().split(/\r?\n/);
  assert.equal(lines.length, 5, node.stderr);
  for (const l of lines.slice(0, 4)) assert.match(l, /SafeBuddy blocked/);
  assert.equal(lines[4], "127.0.0.1 hi");
});

test("the same for Python", (t) => {
  const python = process.platform === "win32" ? "python" : "python3";
  if (spawnSync(python, ["--version"]).status !== 0) return t.skip("no Python here");
  const r = spawnSync(
    python,
    [
      "-c",
      `import socket, asyncio, urllib.request
def go(host, port):
    try:
        socket.create_connection((host, port), 2); print("CONNECTED")
    except OSError as e: print(e)
go("192.0.2.1", 443); go("example.com", 443); go("127.0.0.1", 5432)
try: urllib.request.urlopen("http://example.com"); print("CONNECTED")
except OSError as e: print(e)
s = socket.socket(); s.bind(("0.0.0.0", 0)); print(s.getsockname()[0])
asyncio.run(asyncio.sleep(0)); print("asyncio works")`,
    ],
    { env: { ...process.env, PYTHONPATH: path.join(HERE, "..", "..", "python-guard"), SAFEBUDDY_PORTS: "3000", SAFEBUDDY_GUARD_FILE: "" }, encoding: "utf-8" }
  );
  const lines = r.stdout.trim().split(/\r?\n/);
  for (const l of lines.slice(0, 4)) assert.match(l, /SafeBuddy blocked/, r.stderr);
  assert.deepEqual(lines.slice(4), ["127.0.0.1", "asyncio works"]);
});

test("Django tells its pages, methods and who may use them, and the project's folder stays as it was", async (t) => {
  // SAFEBUDDY_TEST_PYTHON: a Python that has Django, when the usual one has not.
  const python = process.env.SAFEBUDDY_TEST_PYTHON ?? (process.platform === "win32" ? "python" : "python3");
  if (spawnSync(python, ["-c", "import django"]).status !== 0) return t.skip("no Django here");
  const dir = project(
    'database: { file: db.sqlite }\naccess: { "GET /open/": anyone }\n',
    `target: { port: 3000 }\nstart: { command: '"${python.replace(/\\/g, "/")}" manage.py runserver 3000 --noreload' }\n`
  );
  const files: Record<string, string> = {
    "manage.py": 'import os\nos.environ.setdefault("DJANGO_SETTINGS_MODULE", "conf")\n',
    "conf.py": 'SECRET_KEY = "test"\nROOT_URLCONF = "urls"\nINSTALLED_APPS = ["django.contrib.auth", "django.contrib.contenttypes"]\n',
    "urls.py": `from django.contrib.admin.views.decorators import staff_member_required
from django.contrib.auth.decorators import login_required, permission_required
from django.contrib.auth.mixins import LoginRequiredMixin
from django.http import HttpResponse
from django.urls import include, path, re_path
from django.views import View

def open_page(request):
    return HttpResponse("hi")

@login_required
def order(request, pk):
    if request.method == "POST":
        pass
    return HttpResponse("order")

@staff_member_required
def report(request):
    return HttpResponse("report")

@permission_required("shop.sell")
def sell(request):
    return HttpResponse("sell")

class Address(LoginRequiredMixin, View):
    def get(self, request, pk): ...
    def delete(self, request, pk): ...

urlpatterns = [
    path("open/", open_page),
    path("shop/", include([path("orders/<int:pk>/", order), re_path(r"^address/(?P<pk>\\d+)/$", Address.as_view())])),
    path("report/", report),
    path("sell/", sell),
    re_path(r"^odd/(a|b)/$", open_page),
]
`,
  };
  for (const [name, text] of Object.entries(files)) fs.writeFileSync(path.join(dir, name), text);
  const before = fs.readdirSync(dir).sort();
  const cfg = readSafeConfig(dir);
  const { pages, notes } = await findPages(new ContextCompiler(), cfg, dir, dir, TestApp.readOnly(cfg, dir).env());
  assert.deepEqual(
    accessTable(cfg, pages).map((r) => `${r.page.id} ${r.level} ${r.sure}`),
    ["GET /open/ anyone true", "GET /shop/orders/:pk/ owner true", "POST /shop/orders/:pk/ owner true", "GET /shop/address/:pk/ owner true", "DELETE /shop/address/:pk/ owner true", "GET /report/ admin true", "GET /sell/ admin true"]
  );
  assert.match(notes.join(), /\^odd/);
  assert.deepEqual(fs.readdirSync(dir).sort(), before);
});

test("forms are filled in the way a visitor does it", () => {
  const html = `<form method="get" action="/search"><input name="q"></form>
    <form method="post" action="/address/1/">
      <input type="hidden" name="csrfmiddlewaretoken" value="x"><input name="line1" value="1 Road"><input name="postcode" value="781039">
      <input type="checkbox" name="main"><input type="checkbox" name="gift" checked value="yes">
      <select name="country"><option value="">-</option><option value="IN" selected>India</option></select><textarea name="notes">old</textarea>
    </form>`;
  assert.deepEqual(fillForm(html, "/address/1/", false, "sbx"), { line1: "sbx", postcode: "781039", gift: "yes", country: "IN", notes: "sbx" });
  assert.equal(fillForm(html, "/address/2/", false, "sbx"), undefined);
});

test("answers: refused is more than a status code, and success is too", () => {
  assert.equal(turnedAway(answer(302, "", { location: "/accounts/login/?next=/orders/" })), true);
  assert.equal(turnedAway(answer(302, "", { location: "/orders/5" })), false);
  assert.equal(turnedAway(answer(200, '<form><input type="password" name="p"></form>')), true);
  assert.equal(turnedAway(answer(200, '<a href="/logout/">Log out</a><form><input type="password" name="new"></form>')), false);
  assert.equal(worked(answer(200, { status: "fail", message: "Invalid token" })), false);
  assert.equal(worked(answer(200, { error: "no" })), false);
  assert.equal(worked(answer(200, [{ id: 1 }])), true);
  assert.equal(
    hidePrivate('{"email":"a.b@shop.test","password":"hunter22","t":"eyJhbGciOi.eyJzdWIi.c2ln"}'),
    '{"email":"<email>","password":"<hidden>","t":"<token>"}'
  );
});

test("SAFE needs a refusal and a right user for whom it still worked", () => {
  const right = answer(200, { note: "for asha" });
  const read = (got: Answer, r = right, leaked: string[] = [], sure = true) => decideRead({ ...names, got, right: r, leaked, sure }).result;
  assert.equal(read(answer(404)), "SAFE");
  assert.equal(read(answer(404), answer(404)), "NOT CHECKED");
  assert.equal(read(answer(500)), "NOT CHECKED");
  assert.equal(read(answer(200, { note: "for asha", x: 1 }), right, ["for asha"]), "HOLE PROVEN");
  assert.equal(read(right), "HOLE PROVEN");
  assert.equal(decideRead({ ...names, got: right, right, leaked: [], sure: true, sameIsEnough: false }).result, "SAFE");
  assert.equal(read(answer(200, { note: "for bilal" })), "SAFE");
  assert.equal(read(right, right, [], false), "DOESN'T APPLY");

  const change = (got: Answer, r: Answer, before: string | null, now: string | null, last: string | null) =>
    decideItemChange({ ...names, got, right: r, before, after: now, afterRight: last }).result;
  assert.equal(change(answer(200), answer(404), "old", null, null), "HOLE PROVEN");
  assert.equal(change(answer(404), answer(200), "old", "old", "new"), "SAFE");
  assert.equal(change(answer(404), answer(404), "old", "old", "old"), "NOT CHECKED");
  assert.equal(change(answer(403), answer(400), "old", "old", "old"), "SAFE");
  assert.equal(change(answer(403), answer(403), "old", "old", "old"), "NOT CHECKED");
  assert.equal(change(answer(404), answer(200), "at 2026-01-01T10:00:00Z", "at 2026-01-01T10:00:05Z", "new"), "SAFE");

  const act = (got: Answer, r: Answer, seen: boolean) => decideAction({ ...names, got, right: r, seen }).result;
  assert.equal(act(answer(201), answer(201), true), "HOLE PROVEN");
  assert.equal(act(answer(201), answer(201), false), "POSSIBLE");
  assert.equal(act(answer(403), answer(201), false), "SAFE");
  assert.equal(act(answer(400), answer(400), false), "NOT CHECKED");
});

const finding = (result: SecurityFinding["result"], page = "GET /orders/:id"): SecurityFinding => ({
  id: page,
  check: "owner-only",
  asvs: "8.2.2",
  page,
  result,
  reason: "r",
  cause: "owner-only:orders.js",
});

test("a fix is CLOSED only when nothing is open, unknown or broken", () => {
  const fix = (o: Partial<Parameters<typeof decideFix>[0]>) =>
    decideFix({ before: [finding("HOLE PROVEN")], after: [finding("SAFE")], broken: [], testsBroke: false, ...o }).verdict;
  assert.equal(fix({}), "CLOSED");
  assert.equal(fix({ after: [finding("HOLE PROVEN")] }), "STILL OPEN");
  assert.equal(fix({ after: [finding("HOLE PROVEN")], broken: ["x"] }), "STILL OPEN");
  assert.equal(fix({ broken: ["user A can no longer use it"] }), "BROKE SOMETHING");
  assert.equal(fix({ testsBroke: true }), "BROKE SOMETHING");
  assert.equal(fix({ after: [finding("NOT CHECKED")] }), "NOT PROVEN");
  assert.equal(fix({ after: [finding("POSSIBLE")] }), "NOT PROVEN");
  assert.equal(fix({ after: [] }), "NOT PROVEN");
  assert.equal(fix({ before: [finding("SAFE")] }), "NOT PROVEN");
});

test("normal use: lost pages, other answers and new visitors count, a page that always changes does not", () => {
  const page = (id: string) => ({ id, method: "GET", path: id.split(" ")[1], guards: [], code: "" });
  const rows = [
    { page: page("GET /mine"), level: "user" as const, sure: true, why: "" },
    { page: page("GET /stats"), level: "admin" as const, sure: true, why: "" },
  ];
  const use = (ok: boolean, text = ""): Use => ({ ok, status: ok ? 200 : 403, text });
  const before = new Map([["a GET /mine", use(true, "x")], ["b GET /mine", use(true, "x1")], ["b GET /stats", use(false)], ["admin GET /stats", use(true, "5")]]);
  const again = new Map([...before, ["b GET /mine", use(true, "x2")]]);
  assert.deepEqual(compareUse(rows, before, [again], new Map([...before, ["b GET /mine", use(true, "x3")]])), []);
  assert.deepEqual(compareUse(rows, before, [again], new Map([["a GET /mine", use(true, "y")], ["b GET /mine", use(true)], ["b GET /stats", use(true)], ["admin GET /stats", use(false)]])), [
    "user A gets a different answer from GET /mine",
    "user B can now open GET /stats, which was refused before",
    "the admin can no longer use GET /stats (status 200 before, 403 now)",
  ]);
});

test("a hole keeps its history: closed, came back, accepted by a person, tries counted", () => {
  const report = (result: SecurityFinding["result"], at: string): SecurityReport => ({
    schemaVersion: "1",
    kind: "check",
    runId: at,
    createdAt: at,
    commit: "abc",
    access: [],
    findings: [finding(result)],
    notCovered: [],
    notes: [],
  });
  let h = withReport({ holes: [], tries: {} }, report("HOLE PROVEN", "1"));
  h = withReport(h, report("NOT CHECKED", "2"));
  assert.equal(h.holes[0].state, "open");
  h = withReport(h, report("SAFE", "3"));
  assert.equal(h.holes[0].state, "closed");
  h = withReport(h, report("HOLE PROVEN", "4"));
  assert.deepEqual([h.holes[0].state, h.holes[0].cameBack, h.holes[0].firstSeen], ["open", 1, "1"]);

  h = withTry(withTry(h, "c", "STILL OPEN"), "c", "BROKE SOMETHING");
  assert.equal(h.tries.c.length, 2);
  assert.equal(withTry(h, "c", "CLOSED").tries.c.length, 0);

  const dir = project("database: { file: shop.db }\n");
  writeHistory(dir, h);
  assert.throws(() => accept(dir, h.holes[0].id, " "), /Say why/);
  accept(dir, h.holes[0].id, "only used inside the office");
  assert.equal(withReport(readHistory(dir), report("HOLE PROVEN", "5")).holes[0].state, "accepted");
});

test("a report of a large app stays short, and still says how much was not checked", () => {
  const many = Array.from({ length: 200 }, (_, i) => ({ ...finding("NOT CHECKED", `GET /page${i}`), reason: "no item was found" }));
  const text = reportText({ schemaVersion: "1", kind: "check", runId: "r", createdAt: "t", commit: "abcdef0", access: [], findings: many, notCovered: ["SQL injection"], notes: [] });
  assert.match(text, /- 200 x no item was found: GET \/page0 \(owner-only\), .* and 195 more/);
  assert.match(text, /does not mean that the app is safe/);
  assert.ok(text.length < 1500);
});
