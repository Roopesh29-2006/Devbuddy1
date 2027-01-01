import assert from "node:assert/strict";
import fs from "node:fs/promises";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { after, before, describe, it } from "node:test";
import { readAccessRules, sharedRepo } from "./access.js";
import { createRouterServer, type RouterServerHandle } from "./server.js";

const TOKEN = "test-admin-token-0123456789";
const SECRET_CODE = "launchCodeAlpha";
const EVIL = "https://evil.example";
const HOSTED = "ctx.example.com"; // a Host other than localhost: the request came from another computer

interface Answer { status: number; headers: http.IncomingHttpHeaders; body: string }

/** fetch() cannot set Host, so the plain client is used. */
function ask(port: number, method: string, url: string, headers: Record<string, string> = {}, body?: unknown): Promise<Answer> {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: "127.0.0.1", port, method, path: url, headers: { "Content-Type": "application/json", ...headers } }, (res) => {
      let text = "";
      res.setEncoding("utf8").on("data", (d) => (text += d)).on("end", () => resolve({ status: res.statusCode ?? 0, headers: res.headers, body: text }));
    });
    req.on("error", reject);
    req.end(body === undefined ? undefined : JSON.stringify(body));
  });
}

describe("Who may use the server", () => {
  let dir: string;
  let other: string;
  let handle: RouterServerHandle;
  let port: number;

  before(async () => {
    dir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-access-"));
    const repo = path.join(dir, "repo");
    other = path.join(dir, "other");
    for (const [folder, name] of [[repo, "publicThing"], [other, SECRET_CODE]] as const) {
      await fs.mkdir(folder, { recursive: true });
      await fs.writeFile(path.join(folder, "a.ts"), `export function ${name}(): number {\n  return 42;\n}\n`);
    }
    handle = createRouterServer({
      adminToken: TOKEN,
      allowedOrigins: ["https://dashboard.example.com/"],
      config: { defaultRepoPath: repo, dbFilePath: ":memory:" },
    });
    port = (await handle.start(0, "127.0.0.1")).port;
  });
  after(async () => {
    await handle.stop();
    await fs.rm(dir, { recursive: true, force: true });
  });

  const compile = (headers: Record<string, string>) => ask(port, "POST", "/api/compile", headers, { task: `what does ${SECRET_CODE} do`, repoPath: other });

  it("lets this computer's programs and dashboards read code", async () => {
    for (const headers of [{}, { Origin: "http://localhost:5173" }, { Origin: "http://127.0.0.1:4100" }] as Record<string, string>[]) {
      const r = await compile(headers);
      assert.equal(r.status, 200, r.body);
      assert.ok(r.body.includes(SECRET_CODE));
      assert.equal(r.headers["access-control-allow-origin"], headers.Origin);
    }
  });

  it("refuses every route to a page of another website", async () => {
    const routes: [string, string][] = [
      ["POST", "/api/compile"], ["POST", "/api/expand"], ["POST", "/api/compare"], ["GET", "/api/config"], ["POST", "/api/config"],
      ["GET", "/api/workspaces"], ["POST", "/api/workspaces/ws_default/keys"], ["GET", "/api/telemetry"], ["GET", "/api/watch"],
      ["GET", "/api/perf/evidence"], ["GET", "/api/savings"], ["GET", "/api/audit"], ["GET", "/api/security"], ["POST", "/api/devbuddy/start"], ["POST", "/v1/chat/completions"],
    ];
    for (const origin of [EVIL, "null", "http://localhost.evil.example", "https://evil.example/http://localhost"]) {
      for (const [method, url] of routes) {
        const r = await ask(port, method, url, { Origin: origin }, method === "POST" ? {} : undefined);
        assert.equal(r.status, 403, `${method} ${url} from ${origin}`);
        assert.equal(r.headers["access-control-allow-origin"], undefined);
      }
    }
    const withToken = await compile({ Origin: EVIL, "X-Ctx-Admin-Token": TOKEN });
    assert.equal(withToken.status, 403);
    assert.ok(!withToken.body.includes(SECRET_CODE));
    const preflight = await ask(port, "OPTIONS", "/api/compile", { Origin: EVIL });
    assert.equal(preflight.headers["access-control-allow-origin"], undefined);
  });

  it("refuses a website whose name was pointed at this computer", async () => {
    const r = await compile({ Host: "evil.example", Origin: "http://evil.example" });
    assert.equal(r.status, 401);
    assert.ok(!r.body.includes(SECRET_CODE));
  });

  it("asks other computers for the admin token", async () => {
    assert.equal((await compile({ Host: HOSTED })).status, 401);
    assert.equal((await compile({ Host: HOSTED, "X-Ctx-Admin-Token": "wrong-token-0123456789" })).status, 401);
    assert.equal((await ask(port, "POST", "/api/workspaces/ws_default/keys", { Host: HOSTED }, { name: "mine" })).status, 401);
    const ok = await compile({ Host: HOSTED, Origin: "https://dashboard.example.com", "X-Ctx-Admin-Token": TOKEN });
    assert.equal(ok.status, 200);
    assert.equal(ok.headers["access-control-allow-origin"], "https://dashboard.example.com");
  });

  it("keeps DevBuddy's start, the chat savings and the security holes for this computer, even with the token", async () => {
    const h = { Host: HOSTED, "X-Ctx-Admin-Token": TOKEN };
    assert.equal((await ask(port, "GET", "/api/savings", h)).status, 403);
    assert.equal((await ask(port, "GET", "/api/security", h)).status, 403);
    assert.equal((await ask(port, "POST", "/api/devbuddy/start", h)).status, 403);
  });

  it("tells strangers that it is running, but not which folder it serves", async () => {
    const stranger = await ask(port, "GET", "/health", { Host: HOSTED });
    assert.equal(stranger.status, 200);
    assert.ok(!stranger.body.includes("watcher"));
    assert.ok((await ask(port, "GET", "/health")).body.includes("watcher"));
  });

  it("limits a workspace key on another computer to the served project", async () => {
    const made = await ask(port, "POST", "/api/workspaces/ws_default/keys", {}, { name: "laptop" });
    const { secret } = JSON.parse(made.body) as { secret: string };
    const chat = (headers: Record<string, string>, repoPath?: string) => ask(port, "POST", "/v1/chat/completions", { Host: HOSTED, ...headers }, {
      messages: [{ role: "user", content: "explain publicThing" }], ctx_compile: { dryRun: true, ...(repoPath ? { repoPath } : {}) },
    });
    const key = { Authorization: `Bearer ${secret}` };
    assert.equal((await chat({})).status, 401);
    assert.equal((await chat(key)).status, 200);
    assert.equal((await chat(key, other)).status, 403);
  });

  it("listens on this computer only unless told otherwise", async () => {
    const saved = process.env.HOST;
    delete process.env.HOST;
    const h = createRouterServer({ config: { defaultRepoPath: dir, dbFilePath: ":memory:" } });
    try {
      assert.equal((await h.start(0)).host, "127.0.0.1");
    } finally {
      await h.stop();
      if (saved !== undefined) process.env.HOST = saved;
    }
  });

  it("refuses unsafe settings", () => {
    assert.throws(() => readAccessRules("short", undefined), /too short/);
    assert.throws(() => readAccessRules(undefined, "https://a.example,*"), /cannot be \*/);
    assert.deepEqual(readAccessRules(undefined, " https://A.example/ , "), { adminToken: undefined, allowedOrigins: ["https://a.example"] });
    assert.equal(sharedRepo(path.join(dir, "repo", "..", "other"), path.join(dir, "repo")), false);
    assert.equal(sharedRepo(path.join(os.tmpdir(), "ctx-compile-repos", "a__b"), dir), true);
    assert.equal(sharedRepo(path.join(os.tmpdir(), "ctx-compile-repos", ".."), dir), false);
  });
});
