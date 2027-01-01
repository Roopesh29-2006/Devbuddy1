/** The checks that attack nothing: keys, libraries, headers, cookies, and the light check of a website. */
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import type { AddressInfo } from "node:net";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { execFileSync } from "node:child_process";
import { hideKeys, keysBeforeCommit, keysIn, placesOf } from "./code/keys.js";
import { compareVersions, fixedAfter, keyOf, libraryFindings, type LookUp } from "./code/libraries.js";
import { compareCode, lookAtCode } from "./code/look.js";
import { withReport } from "./history.js";
import { checkAddress, readAddress, siteText, visibleLibraries } from "./site/address.js";
import { brokenPages } from "./site/app.js";
import { blockedByOwnPolicy, cookieFindings, headerFindings, readCookie, type Shown } from "./site/rules.js";
import { isPrivateAddress, visit } from "./site/visit.js";

// Made up, and put together here so that scanners of public repositories do not take them for real ones.
const STRIPE = ["sk", "live", "q7Rk2ZtV9mXw4LbN8sYc3DhF"].join("_");
const GITHUB = `ghp_${"b4Tz8KwQ1nRx".repeat(3)}`;

const made: string[] = [];
after(() => made.forEach((d) => fs.rmSync(d, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 })));
const temp = (files: Record<string, string>) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "safebuddy-read-"));
  made.push(dir);
  for (const [f, text] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(dir, f)), { recursive: true });
    fs.writeFileSync(path.join(dir, f), text);
  }
  return dir;
};

test("keys are found by their form, and examples and guesses in tests are not", () => {
  const found = (file: string, text: string) => keysIn(file, text).map((k) => `${k.sure ? "sure" : "maybe"} ${k.kind} ${k.line}`);
  assert.deepEqual(found("pay.js", `// pay\nconst k = "${STRIPE}";`), ["sure a live Stripe key 2"]);
  assert.deepEqual(found("a.py", `TOKEN = '${GITHUB}'`), ["sure a GitHub token 1"]);
  assert.deepEqual(found("db.js", "connect('postgres://shop:q8Rt5Lm2@db.shop.com/shop')"), ["sure a database password 1"]);
  assert.deepEqual(found(".env", "PORT=3000\nMAIL_PASSWORD=t7Kq2mZx91Lp\n"), ["sure a secret setting 2"]);
  assert.deepEqual(found("a.js", `const k = "${["AKIA", "IOSFODNN7EXAMPLE"].join("")}"; const password = "changeme-please";`), []);
  assert.deepEqual(found("a.js", "const passwordField = 'user-password-input'; const token = process.env.TOKEN;"), []);
  assert.deepEqual(found("test/a.test.js", 'const password = "t7Kq2mZx91LpQw";'), []);
  assert.deepEqual(found("test/a.test.js", `const k = "${STRIPE}";`), ["maybe a live Stripe key 1"]);
});

test("a key is hidden, and found again when it is cut in two or written differently", () => {
  assert.equal(hideKeys(`a ${STRIPE} b postgres://u:q8Rt5Lm2@db.x.com`), "a <hidden key> b postgres://u:<hidden>@db.x.com");
  const key = { file: "a.js", line: 1, kind: "a live Stripe key", sure: true, value: STRIPE };
  const dir = temp({ "two.js": `x\nconst k = '${STRIPE.slice(0, 12)}' + '${STRIPE.slice(12)}';`, "b64.js": Buffer.from(`k:${STRIPE}`).toString("base64"), "back.js": [...STRIPE].reverse().join(""), "clean.js": "const k = process.env.KEY;" });
  assert.deepEqual(placesOf([key], dir, ["two.js", "b64.js", "back.js", "clean.js"]).map((p) => `${p.file}:${p.line}`), ["two.js:2", "b64.js:1", "back.js:1"]);
  fs.rmSync(dir, { recursive: true, force: true });
});

test("versions are compared the way npm and pip do", () => {
  const sorted = ["1.0.0-beta.2", "1.0.0", "1.2.0", "1.10.0", "2.0.0"];
  assert.deepEqual([...sorted].reverse().sort(compareVersions), sorted);
  assert.ok(compareVersions("1.0rc1", "1.0") < 0 && compareVersions("1.0.post1", "1.0") > 0 && compareVersions("1.0", "1.0.0") === 0);
  const ranges = [{ type: "SEMVER", events: [{ introduced: "0" }, { fixed: "1.5.0" }, { introduced: "2.0.0" }, { fixed: "2.3.1" }] }];
  const fixed = (version: string) => fixedAfter({ affected: [{ package: { name: "x" }, ranges }] }, { ecosystem: "npm", name: "x", version, dev: false, neededBy: [] });
  assert.deepEqual(["1.2.0", "1.6.0", "2.0.0", "2.3.1"].map(fixed), ["1.5.0", undefined, "2.3.1", undefined]);
});

test("libraries are read from lock files, and only public ones are sent to the list", async () => {
  const npm = (name: string, extra = {}) => ({ version: "1.0.0", resolved: `https://registry.npmjs.org/${name}/-/x.tgz`, ...extra });
  const files = {
    "package-lock.json": JSON.stringify({ lockfileVersion: 3, packages: { "": { dependencies: { web: "1", inside: "1" } }, "node_modules/web": npm("web", { dependencies: { deep: "1" } }), "node_modules/deep": npm("deep"), "node_modules/tool": npm("tool", { dev: true }), "node_modules/inside": { version: "1.0.0", resolved: "https://npm.company.example/inside.tgz" }, "packages/own": { version: "1.0.0" } } }),
    "api/requirements.txt": "Flask_Login==0.5.0 ; python_version > '3'\nrequests>=2\n# pip==1.0\n",
    "py/uv.lock": '[[package]]\nname = "idna"\nversion = "3.1"\nsource = { registry = "https://pypi.org/simple" }\n\n[[package]]\nname = "secret-lib"\nversion = "1.0"\nsource = { registry = "https://pypi.company.example/simple" }\n',
    "site/package.json": JSON.stringify({ dependencies: { exact: "1.0.0", loose: "^1.0.0" } }),
    "test/fixtures/package.json": JSON.stringify({ dependencies: { ancient: "0.0.1" } }),
  };
  const dir = temp(files);
  const sent: string[] = [];
  const lookUp: LookUp = async (all) => {
    sent.push(...all.map(keyOf));
    const problem = (fixedIn?: string) => [{ id: "GHSA-x", severity: "high" as const, summary: "bad", fixedIn }];
    return new Map([["npm deep@1.0.0", problem("1.0.1")], ["npm tool@1.0.0", problem("2.0.0")], ["PyPI flask-login@0.5.0", problem()]]);
  };
  const { findings } = await libraryFindings({ dir, files: Object.keys(files), lookUp });
  fs.rmSync(dir, { recursive: true, force: true });
  assert.deepEqual(sent.sort(), ["PyPI flask-login@0.5.0", "PyPI idna@3.1", "npm deep@1.0.0", "npm exact@1.0.0", "npm tool@1.0.0", "npm web@1.0.0"]);
  const of = (page: string) => findings.find((f) => f.page === page);
  assert.equal(of("deep (package-lock.json)")?.result, "HOLE PROVEN");
  assert.match(of("deep (package-lock.json)")!.reason, /Fixed in 1\.0\.1\. It is needed by web$/);
  assert.equal(of("libraries for development (package-lock.json)")?.result, "POSSIBLE");
  assert.match(of("flask-login (api/requirements.txt)")!.reason, /no fixed version yet/);
  assert.match(of("libraries without an exact version (api/requirements.txt)")!.reason, /^1 have none: requests\./);
  assert.match(of("libraries without an exact version (site/package.json)")!.reason, /^1 of 2 have none.*: loose\./);
  const offline = await libraryFindings({ dir: temp(files), files: Object.keys(files), lookUp: async () => Promise.reject(new Error("offline")) });
  assert.ok(offline.findings.every((f) => f.result === "NOT CHECKED"), "an unreachable list never means safe");
});

test("a library is not fixed because its version is no longer written down", async () => {
  const lock = (version: string, dev = false) => JSON.stringify({ lockfileVersion: 3, packages: { "node_modules/old": { version, resolved: "https://registry.npmjs.org/old/-/x.tgz", ...(dev ? { dev } : {}) } } });
  const dir = temp({ "package.json": '{"dependencies":{"old":"^1.0.0"}}', "package-lock.json": lock("1.0.0"), "app.js": "const old = require('old');" });
  const git = (...args: string[]) => execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", ...args], { cwd: dir, encoding: "utf-8", stdio: "pipe" }).trim();
  const lookUp: LookUp = async (all) => new Map(all.filter((l) => l.version === "1.0.0").map((l) => [keyOf(l), [{ id: "GHSA-x", severity: "high" as const, summary: "bad", fixedIn: "1.0.1" }]]));
  try {
    git("init", "-q", "-b", "main");
    git("add", "-A");
    git("commit", "-qm", "old");
    const old = git("rev-parse", "HEAD");
    const holes = (await lookAtCode({ repoPath: dir, commit: old, askPublicList: true, history: false, part: "libraries", lookUp })).findings.filter((f) => f.result === "HOLE PROVEN");
    assert.deepEqual(holes.map((h) => h.page), ["old (package-lock.json)"]);
    const after = async (change: () => void) => {
      git("checkout", "-q", "-B", "fix", old);
      change();
      git("add", "-A");
      git("commit", "-qm", "fix");
      const { after } = await compareCode({ repoPath: dir, old, fix: git("rev-parse", "HEAD"), cause: holes[0].cause, holes, askPublicList: true, lookUp });
      return after.filter((f) => f.id === holes[0].id || f.result === "HOLE PROVEN").map((f) => `${f.result} ${f.page}`);
    };
    const put = (file: string, text: string) => {
      fs.mkdirSync(path.dirname(path.join(dir, file)), { recursive: true });
      fs.writeFileSync(path.join(dir, file), text);
    };
    const page = "old (package-lock.json)";
    assert.deepEqual(await after(() => put("package-lock.json", lock("1.0.1"))), [`SAFE ${page}`]);
    assert.deepEqual(await after(() => fs.rmSync(path.join(dir, "package-lock.json"))), [`NOT CHECKED ${page}`], "without the lock file");
    assert.deepEqual(await after(() => put("package-lock.json", lock("1.0.0", true))), [`NOT CHECKED ${page}`], "for development, but the app loads it");
    const gone = () => (put("package-lock.json", '{"lockfileVersion":3,"packages":{}}'), put("package.json", "{}"), put("app.js", ""));
    assert.deepEqual(await after(gone), [`SAFE ${page}`], "no longer used at all");
    assert.deepEqual(await after(() => (gone(), put("api/package-lock.json", lock("1.0.0")))), ["HOLE PROVEN old (api/package-lock.json)", `SAFE ${page}`], "moved to another list");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  }
});

test("a key in a change that is not committed yet is reported, without the key", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "safebuddy-before-"));
  const git = (...args: string[]) => execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@example.com", ...args], { cwd: dir, stdio: "pipe" });
  const put = (file: string, text: string) => fs.writeFileSync(path.join(dir, file), text);
  // Made up here, so that no key stands in this file.
  const key = (n: number) => `AKIA${"QRSTUVWX".slice(n)}${"QRSTUVWX".slice(0, n)}ABCDEFGH`.slice(0, 20).replace("ABCDEF", "ZYWVUT");
  try {
    git("init", "-q", "-b", "main");
    put(".gitignore", ".env\n");
    put("old.js", `const a = "${key(1)}";\n`);
    put("mail.js", "const a = 1;\n");
    git("add", "-A");
    git("commit", "-qm", "first");
    assert.deepEqual(await keysBeforeCommit(dir), [], "nothing was changed");
    put(".env", `AWS_KEY=${key(2)}\n`);
    put("old.js", `const a = "${key(1)}";\nconst b = 2;\n`);
    assert.deepEqual(await keysBeforeCommit(dir), [], "an ignored file stays here, and the old key is in the commit already");
    put("mail.js", `const a = 1;\nconst b = "${key(3)}";\n`);
    put("new.env.js", `export const k = "${key(4)}";\n`);
    put("staged.js", `export const k = "${key(5)}";\n`);
    git("add", "staged.js");
    const found = await keysBeforeCommit(dir);
    assert.deepEqual(found.map((f) => `${f.result} ${f.severity} ${f.file}:${f.line}`).sort(), ["POSSIBLE high mail.js:2", "POSSIBLE high new.env.js:1", "POSSIBLE high staged.js:1"]);
    assert.ok(!/AKIA/.test(JSON.stringify(found)), "a report never holds a key");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  }
});

test("a hole in a library or key is closed when a later check no longer lists it", () => {
  const report = (findings: unknown[]) => ({ createdAt: "2026-01-01", findings }) as unknown as Parameters<typeof withReport>[1];
  const hole = { id: "h1", check: "leaked-key", page: "a.js", result: "HOLE PROVEN" };
  const open = withReport({ holes: [], tries: {} }, report([hole]));
  assert.equal(open.holes[0].state, "open");
  assert.equal(withReport(open, report([{ id: "x", check: "owner-only", page: "GET /", result: "SAFE" }])).holes[0].state, "open");
  assert.equal(withReport(open, report([{ id: "all", check: "leaked-key", page: "all files", result: "SAFE" }])).holes[0].state, "closed");
});

const page = (headers: Record<string, string>, text = "<h1>shop</h1>"): Shown => ({ address: "/", status: 200, type: "text/html", text, headers });
const proven = (s: Shown, https = false) => headerFindings([s], "app", https).filter((f) => f.result === "HOLE PROVEN").map((f) => f.page);

test("headers: what is missing or without effect is reported", () => {
  const good = { "content-security-policy": "default-src 'self'; frame-ancestors 'none'", "x-content-type-options": "nosniff", "strict-transport-security": "max-age=31536000" };
  assert.deepEqual(proven(page(good), true), []);
  assert.deepEqual(proven(page({}), true), ["Content-Security-Policy", "Protection against framing", "X-Content-Type-Options", "Strict-Transport-Security"]);
  assert.deepEqual(proven(page({ ...good, "content-security-policy": "script-src * 'unsafe-inline'; frame-ancestors *" })), ["Content-Security-Policy", "Protection against framing"]);
  assert.deepEqual(proven(page({ ...good, server: "nginx/1.18.0", "strict-transport-security": "max-age=60" }), true), ["Strict-Transport-Security", "Version of the server"]);
  const version = (where: string) => headerFindings([page({ ...good, server: "WSGIServer/0.2 CPython/3.13.7" })], where, false).find((f) => f.page === "Version of the server")?.result;
  assert.deepEqual([version("app"), version("shop.example.com")], ["NOT CHECKED", "HOLE PROVEN"], "a development server says nothing about the real site");
  assert.deepEqual(proven({ ...page({ "x-content-type-options": "nosniff" }, "[]"), type: "application/json" }), [], "data needs no page settings");
});

test("a policy that blocks the page's own parts is noticed", () => {
  const html = '<link rel="stylesheet" href="/a.css"><script src="https://cdn.example.com/x.js"></script><script>go()</script><script nonce="n1">go()</script><img src="data:image/png;base64,AA">';
  const blocked = (policy: string) => blockedByOwnPolicy(page({ "content-security-policy": policy }, html), "http://127.0.0.1:1");
  assert.deepEqual(blocked("default-src 'self'"), ["the script https://cdn.example.com/x.js", "a script written in the page", "the picture data:image/png;base64,AA"]);
  assert.deepEqual(blocked("default-src 'self' data: https://cdn.example.com 'nonce-n1'"), ["a script written in the page"]);
  assert.deepEqual(blocked("frame-ancestors 'none'"), []);
  assert.deepEqual(blocked("default-src 'self' https: data: 'unsafe-inline'"), []);
});

test("an image that was missing before is no news, whichever page shows it first", async () => {
  const html = (src: string, policy?: string) => ({ status: 200, type: "text/html", text: `<img src="${src}">`, headers: policy ? { "content-security-policy": policy } : {} });
  const look = (seen: Array<[string, ReturnType<typeof html>]>) =>
    brokenPages({
      app: { port: 3000 },
      rows: [{ page: { method: "GET", path: "/lists/:id" } }, { page: { method: "GET", path: "/" } }],
      *allSeen() {
        for (const [path, answer] of seen) yield { who: "a", path, answer };
      },
      get: () => ({ send: async (_: string, path: string) => ({ status: path === "/there.jpg" ? 200 : 404 }) }),
    } as never);
  const before = await look([["/", html("/lost.jpg")], ["/lists/1", html("/lost.jpg")], ["/lists/2", html("/there.jpg", "img-src 'none'")]]);
  const after = await look([["/lists/7", html("/lost.jpg")], ["/", html("/there.jpg")], ["/lists/9", html("/there.jpg", "img-src 'none'")]]);
  assert.deepEqual([...after.keys()].sort(), [...before.keys()].sort());
  assert.equal(before.get("needs /lost.jpg"), "/ needs /lost.jpg, which is not given out");
  assert.equal((await look([["/", html("/there.jpg", "img-src 'none'")]])).size, 1);
  assert.ok(![...(await look([["/", html("/there.jpg", "img-src 'none'")]])).keys()].some((k) => before.has(k)), "another kind of page that is blocked now is news");
});

test("cookies that log somebody in need their settings", () => {
  const result = (line: string, https: boolean) => cookieFindings([readCookie(line)], "app", https)[0];
  assert.equal(result("sid=1; HttpOnly; SameSite=Lax", false).result, "SAFE");
  assert.match(result("sid=1; HttpOnly; SameSite=Lax", true).reason, /no Secure/);
  assert.match(result("sid=1; Secure; SameSite=None", true).reason, /no HttpOnly.*SameSite=None/);
});

test("the light check refuses private networks and addresses that are no websites", async () => {
  for (const a of ["10.1.2.3", "192.168.0.1", "169.254.169.254", "::1", "fd00::1", "::ffff:10.0.0.1", "::ffff:7f00:1"]) assert.ok(isPrivateAddress(a), a);
  for (const a of ["93.184.216.34", "2606:2800:220:1::1"]) assert.ok(!isPrivateAddress(a), a);
  for (const a of ["http://192.168.0.1/", "http://[::ffff:192.168.0.1]/"]) await assert.rejects(visit(a), /private network/);
  assert.throws(() => readAddress("file:///etc/passwd"));
  assert.throws(() => readAddress("https://me:pw@example.com"));
  assert.equal(readAddress("example.com/shop#top").href, "https://example.com/shop");
});

test("versions of libraries are read from a website's scripts", () => {
  const seen = visibleLibraries(["https://cdn.jsdelivr.net/npm/vue@3.4.1/dist/vue.js", "https://cdnjs.cloudflare.com/ajax/libs/lodash.js/4.17.11/lodash.min.js", "https://x.com/js/jquery-3.4.1.min.js", "https://x.com/app.8f3a1.js"], [page({}, "/*! jQuery v1.12.4 | (c) */")]);
  assert.deepEqual(seen.map(keyOf), ["npm vue@3.4.1", "npm lodash@4.17.11", "npm jquery@3.4.1", "npm jquery@1.12.4"]);
});

test("the light check opens a few pages, only reads, and reports what is wrong", async () => {
  const asked: string[] = [];
  const server = http.createServer((req, res) => {
    asked.push(`${req.method} ${req.url}`);
    if (req.headers.origin) res.setHeader("Access-Control-Allow-Origin", req.headers.origin).setHeader("Access-Control-Allow-Credentials", "true");
    if (req.url === "/app.js") return res.setHeader("Content-Type", "text/javascript").end(`const key = "${STRIPE}";`);
    res.setHeader("Set-Cookie", "session=1; Path=/").setHeader("Content-Type", "text/html").end('<a href="/about">about</a><a href="/logout">out</a><a href="https://other.example/">x</a><script src="/app.js"></script><script src="/jquery-3.4.1.min.js"></script>');
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  try {
    const report = await checkAddress(`http://127.0.0.1:${(server.address() as AddressInfo).port}`, { lookUp: async () => new Map([["npm jquery@3.4.1", [{ id: "GHSA-y", severity: "medium", summary: "bad" }]]]) });
    const of = (result: string) => report.findings.filter((f) => f.result === result).map((f) => f.page);
    assert.ok(asked.every((a) => a.startsWith("GET ")) && asked.includes("GET /about") && !asked.includes("GET /logout"));
    for (const p of ["Content-Security-Policy", "cookie session", "/app.js: a live Stripe key", "library jquery"]) assert.ok(of("HOLE PROVEN").includes(p), p);
    assert.deepEqual(of("POSSIBLE"), ["other websites"]);
    assert.ok(!siteText(report).includes(STRIPE));
  } finally {
    server.close();
  }
});
