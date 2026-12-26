import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { ContextCompiler } from "@ctx-compile/compiler";
import { parse } from "yaml";
import { appCommand, configForRun, readAppConfig } from "./appConfig.js";
import { appEnv, findJar, installCommand, localScript, runApp } from "./appRun.js";
import { CLI_PATH } from "./devbuddy.js";
import { portFree, runDoctor } from "./doctor.js";
import { configText, detectProject } from "./projectConfig.js";
import { shortPacket } from "./perfTools.js";
import { waitForQuiet } from "./quiet.js";
import { addTrace, findCause, tracePages, type PageTrace } from "./traceRun.js";

const made: string[] = [];
after(() => {
  for (const dir of made) fs.rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
});

function project(files: Record<string, string>): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "ctx perf-")); // a space, as in many real paths
  made.push(dir);
  for (const [f, text] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(dir, f)), { recursive: true });
    fs.writeFileSync(path.join(dir, f), text);
  }
  return dir;
}

/** The same project, opened through a link to its folder. */
function linked(dir: string): string {
  const link = `${dir}-link`;
  fs.symlinkSync(dir, link, "junction");
  made.push(link);
  return link;
}

const detect = (dir: string) => detectProject(dir, new ContextCompiler());

test("setup's config fits Express, FastAPI, Flask in a sub folder, and Spring", async () => {
  const node = project({
    "package.json": JSON.stringify({ scripts: { start: "nodemon server.js", test: "jest" } }),
    "server.js": `const app = require("express")();\napp.get("/healthz", (q, s) => {\n  s.json({});\n});\napp.get("/orders/:id", (q, s) => {\n  s.json({});\n});\napp.post("/orders", (q, s) => {\n  s.json({});\n});\napp.listen(process.env.PORT || 4321);\n`,
  });
  const p = await detect(node);
  assert.ok(p);
  assert.deepEqual([p.start.command, p.port, p.healthPath, p.testCommand], ["node server.js", 4321, "/healthz", "npm test"]);
  const text = configText(p);
  assert.deepEqual(parse(text).pages.include, ["GET /orders/{id}"]);
  assert.match(text, /change data: POST \/orders/);

  const fast = await detect(
    project({
      "requirements.txt": "fastapi\npytest\n",
      "app/main.py": `app = FastAPI()\n\n@app.get("/items")\nasync def items():\n    return []\n`,
    })
  );
  assert.equal(fast?.start.command, "python -m uvicorn app.main:app --port 8000");
  assert.equal(fast?.testCommand, "python -m pytest -q");
  assert.equal(fast?.healthPath, "/items");

  const flask = await detect(
    project({
      "web/package.json": "{}",
      "server/requirements.txt": "flask\n",
      "server/shop.py": `app = Flask(__name__)\n\n@app.route("/")\ndef home():\n    return "hi"\n`,
    })
  );
  assert.deepEqual([flask?.dir, flask?.start.command], ["server", "python -m flask --app shop:app run --port 5000"]);
  assert.equal(parse(configText(flask!)).target.appDir, "server");

  const spring = await detect(
    project({
      "pom.xml": "<artifactId>spring-boot-starter-actuator</artifactId>",
      "src/main/resources/application.properties": "server.port=9090\n",
      "src/main/java/q/C.java": `package q;\n@RestController\nclass C {\n  @GetMapping("/orders")\n  Object all() {\n    return null;\n  }\n}\n`,
    })
  );
  assert.deepEqual([spring?.port, spring?.healthPath, spring?.start.jar], [9090, "/actuator/health", "target/*.jar"]);

  assert.equal(await detect(project({ "package.json": `{"name":"a-library"}`, "index.js": "module.exports = 1;\n" })), null);
});

test("a run uses its own copy of the config, with absolute paths and a start that works in a copy", () => {
  const dir = project({
    "devbuddy.yml": "target: {mode: local, appDir: api, port: 3100}\nstart: {command: npm start}\nready: {healthUrl: /up}\nload: {targetUsers: 100}\npages:\n  bodies: {'POST /orders': bodies/o.json}\n",
  });
  const file = path.join(dir, "devbuddy.yml");
  const cfg = readAppConfig(file);
  assert.equal(cfg.baseUrl, "http://localhost:3100");
  assert.equal(cfg.bodies["POST /orders"], path.join(dir, "bodies", "o.json"));
  const run = parse(configForRun(file, "C:\\my tools\\cli.js", 25));
  assert.equal(run.target.appDir, path.join(dir, "api"));
  assert.equal(run.load.targetUsers, 25);
  assert.equal(run.start.command, appCommand("C:/my tools/cli.js", "start-app", file));
  assert.match(run.start.command, /^node "C:\/my tools\/cli\.js" start-app --config "/);
  assert.equal(readAppConfig(file).command, "npm start", "the user's file is not changed");
  assert.throws(() => readAppConfig(path.join(dir, "none.yml")), /setup/);
});

test("a copy installs its own packages, and secrets reach the app only when named", async () => {
  const deps = JSON.stringify({ dependencies: { a: "1" } });
  assert.match(installCommand(project({ "package.json": deps, "package-lock.json": "{}" })) ?? "", /^npm ci /);
  assert.match(installCommand(project({ "package.json": deps, "pnpm-lock.yaml": "" })) ?? "", /^pnpm install --frozen/);
  assert.match(installCommand(project({ "package.json": deps })) ?? "", /--no-package-lock/);
  assert.equal(installCommand(project({ "package.json": deps, "node_modules/a/index.js": "" })), null);
  assert.equal(installCommand(project({ "package.json": "{}" })), null);

  const dir = project({ "devbuddy.yml": "start: {command: node s.js, passEnv: [DB_PASSWORD]}\ntest: {command: node t.js}\n", "s.js": "process.exit(3)", "t.js": "process.exit(4)" });
  const cfg = readAppConfig(path.join(dir, "devbuddy.yml"));
  const env = appEnv(cfg, { DB_PASSWORD: "x", API_KEY: "y", HOME: "h" });
  assert.deepEqual([env.DB_PASSWORD, env.API_KEY, env.HOME], ["x", undefined, "h"]);
  assert.equal(await runApp("test-app", cfg, dir), 4);
  assert.equal(await runApp("start-app", cfg, dir), 3);

  const java = project({ "mvnw.cmd": "", "target/a-plain.jar": "", "target/a.jar": "" });
  assert.equal(localScript("./mvnw -q test", java, true), ".\\mvnw.cmd -q test");
  assert.equal(localScript("npm test", java, true), "npm test");
  assert.equal(findJar(java, "target/*.jar"), path.join(java, "target", "a.jar"));
});

const freePort = async () => {
  for (let p = 4870; ; p++) if (await portFree(p)) return p;
};

test("a traced request names the function that runs in a loop, for CommonJS and ES modules", async () => {
  const store = `const wait = () => new Promise((r) => setTimeout(r, 4));\n`;
  const server = (imports: string) =>
    `${imports}\nhttp.createServer(async (req, res) => {\n  if (req.url === "/orders") for (let i = 0; i < 20; i++) await findItems(i);\n  res.end("[]");\n}).listen(Number(process.env.PORT));\n`;
  const variants: Array<Record<string, string>> = [
    {
      "package.json": "{}",
      "store.js": `${store}async function findItems(id) { await wait(); return [id]; }\nmodule.exports = { findItems };\n`,
      "server.js": server(`const http = require("node:http");\nconst { findItems } = require("./store");`),
    },
    {
      "package.json": `{"type":"module"}`,
      "store.js": `${store}export async function findItems(id) { await wait(); return [id]; }\n`,
      "server.js": server(`import http from "node:http";\nimport { findItems } from "./store.js";`),
    },
  ];
  for (const [i, files] of variants.entries()) {
    const port = await freePort();
    const real = project({
      ...files,
      "devbuddy.yml": `target: {port: ${port}}\nstart: {command: node server.js}\nready: {healthUrl: /health, timeoutSeconds: 20}\n`,
    });
    const dir = i === 0 ? linked(real) : real;
    process.env.PORT = String(port);
    try {
      const traces = await tracePages(readAppConfig(path.join(dir, "devbuddy.yml")), dir, ["GET /orders", "POST /x"], "t1");
      const trace = traces.get("GET /orders");
      assert.ok(trace, `no trace for variant ${i}`);
      assert.equal(traces.size, 1);
      assert.equal(await portFree(port), true, "the traced app is stopped");
      const cause = findCause(trace, [{ call: "findItems", name: "findItems", line: 5, filePath: "server.js" }]);
      assert.equal(cause?.rule, "repeated-call");
      assert.deepEqual(cause?.symbols, [{ file: "store.js", symbol: "findItems" }]);
      assert.match(cause?.text ?? "", i === 0 ? /ran 20 times in one request, one after another, \d+ ms of the/ : /count is measured, its time is not/);
    } finally {
      delete process.env.PORT;
    }
  }
});

const PYTHON_READY =
  spawnSync("python", ["-c", "import sys, flask, fastapi, uvicorn; sys.exit(sys.version_info < (3, 12))"], { windowsHide: true }).status === 0;

test("Flask and FastAPI requests are traced too", { skip: PYTHON_READY ? false : "needs Python 3.12 with flask, fastapi and uvicorn" }, async () => {
  const flask = `import sqlite3
from flask import Flask, jsonify
app = Flask(__name__)

@app.get("/health")
def health():
    return "ok"

@app.get("/orders")
def orders():
    con = sqlite3.connect(":memory:")
    con.create_function("slow", 0, lambda: __import__("time").sleep(0.004))
    return jsonify([con.execute(f"select slow(), {i}, 'secret'").fetchall() for i in range(20)])
`;
  const fast = `import asyncio
from fastapi import FastAPI
from store import Store
app = FastAPI()

@app.get("/health")
def health():
    return "ok"

@app.get("/orders")
async def orders():
    store = Store()
    return [await store.find_items(i) for i in range(20)]
`;
  const variants: Array<[Record<string, string>, (port: number) => string, RegExp, object]> = [
    [
      { "app.py": flask },
      (p) => `python -m flask --app app:app run --port ${p}`,
      /^sqlite: select slow\(\), \?, \? ran 20 times in one request, one after another, \d+ ms of the \d+ ms, from orders \(app\.py\)/,
      { file: "app.py", symbol: "orders" },
    ],
    [
      { "main.py": fast, "store.py": "import asyncio\nclass Store:\n    async def find_items(self, i):\n        await asyncio.sleep(0.004)\n        return [i]\n" },
      (p) => `python -m uvicorn main:app --port ${p}`,
      /^Store\.find_items \(store\.py\) ran 20 times in one request, one after another, \d+ ms of the \d+ ms, called in the loop at main\.py:13/,
      { file: "store.py", symbol: "Store.find_items" },
    ],
  ];
  for (const [files, command, text, symbol] of variants) {
    const port = await freePort();
    const real = project({
      ...files,
      "devbuddy.yml": `target: {port: ${port}}\nstart: {command: ${command(port)}}\nready: {healthUrl: /health, timeoutSeconds: 30}\n`,
    });
    const dir = files["app.py"] ? linked(real) : real;
    const traces = await tracePages(readAppConfig(path.join(dir, "devbuddy.yml")), dir, ["GET /orders"], "t1");
    const cause = findCause(traces.get("GET /orders"), [{ call: "store.find_items", name: "find_items", line: 13, filePath: "main.py" }]);
    assert.match(cause?.text ?? "", text);
    assert.deepEqual(cause?.symbols, [symbol]);
    assert.equal(await portFree(port), true, "the traced app is stopped");
  }
});

test("a load test waits for a quiet computer, and says so when it stays busy", async () => {
  const said: string[] = [];
  const say = (l: string) => void said.push(l);
  const uses = [0.9, 0.8, 0.2];
  assert.equal(await waitForQuiet(say, { use: async () => uses.shift() ?? 1, names: () => "chrome" }), null);
  assert.match(said[0], /90% of the processor \(most by chrome\); waiting up to 60 s/);
  assert.match((await waitForQuiet(say, { maxWaitMs: 0, use: async () => 0.75, names: () => "" })) ?? "", /used 75% .* times can be too high/);
  assert.equal(await waitForQuiet(say, { use: async () => 0.3 }), null);
  assert.equal(said.length, 2);
});

test("a cause read from the code is marked as not measured, and the load result is kept", () => {
  const packet = {
    schemaVersion: "1" as const,
    kind: "diagnosis" as const,
    runId: "r",
    createdAt: "2026-12-21T00:00:00Z",
    endpoint: { method: "GET", path: "/a" },
    suspectedCause: { text: "No (MEASURED): too slow." },
  };
  const looped = [{ call: "db.fetch_one", name: "fetch_one", line: 9, filePath: "main.py" }];
  const next = addTrace(packet, undefined, looped);
  assert.equal(next.suspectedCause?.rule, "loop-in-code");
  assert.match(next.suspectedCause?.text ?? "", /not measured: db\.fetch_one .* main\.py:9\. Load test: No \(MEASURED\)/);
  assert.deepEqual(addTrace(packet, undefined, []), packet);

  const quick = { ...packet, targetP95Ms: 300, levels: [{ ratePerSecond: 25, requests: 50, p95Ms: 32.4, errors: 0 }] };
  assert.deepEqual(addTrace(quick, undefined, looped).suspectedCause, { rule: "within-goal", text: "Within the goal: p95 at most 32 ms." });
  const failing = { ...quick, levels: [{ ...quick.levels[0], errors: 4 }] };
  assert.notEqual(addTrace(failing, undefined, looped).suspectedCause?.rule, "within-goal");
  const short = shortPacket(failing);
  assert.deepEqual(short.load, ["25/s: p95 32.4 ms, 4 of 50 failed"]);
  assert.equal("schemaVersion" in short, false);
  const fast: PageTrace = { status: 200, ms: 100, calls: [], steps: [{ name: "render", file: "a.js", count: 1, totalMs: 80, maxActive: 1 }] };
  assert.equal(findCause(fast, [])?.rule, "slow-function");

  const step = (name: string, count: number, totalMs: number) => ({ name, file: "db.js", count, totalMs, maxActive: 1 });
  const helper: PageTrace = { status: 200, ms: 810, calls: [], steps: [step("orders", 1, 805), step("query", 51, 802), step("findItems", 50, 793), step("log", 50, 2)] };
  assert.match(findCause(helper, [])?.text ?? "", /^findItems \(db\.js\) ran 50 times/, "not the shared helper inside it");
});

test("doctor names what is missing and how to fix it", async () => {
  const dir = project({ "package.json": JSON.stringify({ dependencies: { express: "5" } }), "devbuddy.yml": "start: {command: node a.js}\ntarget: {port: 4999}\n" });
  const checks = new Map((await runDoctor(dir)).map((c) => [c.name, c]));
  assert.equal(checks.get("Node")?.state, "ok");
  assert.equal(checks.get("MCP server")?.state, "fail");
  assert.ok(checks.get("MCP server")?.fix?.includes(CLI_PATH));
  assert.match(checks.get("Packages")?.fix ?? "", /^npm install/);
  assert.equal(checks.get("Tests")?.state, "warn");
});

