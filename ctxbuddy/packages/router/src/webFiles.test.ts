import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import fs from "node:fs/promises";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { it } from "node:test";
import { createRouterServer } from "./server.js";

/** `fetch` does not allow a Host header of our own. */
function get(port: number, pathname: string, headers: Record<string, string> = {}): Promise<{ status: number; body: string; headers: http.IncomingHttpHeaders }> {
  return new Promise((resolve, reject) => {
    http
      .get({ host: "127.0.0.1", port, path: pathname, headers }, (res) => {
        let body = "";
        res.on("data", (d) => (body += d));
        res.on("end", () => resolve({ status: res.statusCode ?? 0, body, headers: res.headers }));
      })
      .on("error", reject);
  });
}

it("serves the dashboard, keeps files outside its folder private, and gives savings to this machine only", async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-web-"));
  const web = path.join(dir, "web");
  await fs.mkdir(web);
  await fs.writeFile(path.join(web, "index.html"), "<html><head></head></html>");
  await fs.writeFile(path.join(web, "app.js"), "1");
  await fs.writeFile(path.join(dir, "secret.json"), "{}");
  // The savings come from the logs in the home folder; this one has none.
  const saved = { home: process.env.USERPROFILE, HOME: process.env.HOME, store: process.env.CTX_COMPILE_HOME };
  process.env.USERPROFILE = process.env.HOME = process.env.CTX_COMPILE_HOME = dir;
  const handle = createRouterServer({ webDir: web, config: { defaultRepoPath: dir } });
  const { port } = await handle.start(0, "127.0.0.1");
  try {
    const page = await get(port, "/");
    const script = /<script>(.*?)<\/script>/.exec(page.body)?.[1] ?? "";
    assert.match(script, /__CTX_API__=location\.origin/);
    const policy = String(page.headers["content-security-policy"]);
    assert.ok(policy.includes(`'sha256-${createHash("sha256").update(script).digest("base64")}'`), "the page's own script may run");
    assert.match(policy, /script-src 'self' 'sha256-[^;]*; .*frame-ancestors 'none'/);
    for (const p of ["/", "/app.js", "/health", "/nothing"]) assert.equal((await get(port, p)).headers["x-content-type-options"], "nosniff", p);
    assert.equal((await get(port, "/app.js")).body, "1");
    assert.equal((await get(port, "/..%2Fsecret.json")).status, 404);
    assert.equal((await get(port, "/%")).status, 404);
    const own = await get(port, "/api/savings?days=1", { origin: "http://localhost:5173" });
    assert.equal(own.status, 200);
    assert.deepEqual([JSON.parse(own.body).days, JSON.parse(own.body).sessions], [1, []]);
    assert.deepEqual(JSON.parse(own.body).recent, {
      today: { requests: 0, cost: 0, exact: true },
      lastHour: { requests: 0, cost: 0, exact: true },
      window: null,
      complete: true,
    });
    assert.equal((await get(port, "/api/savings", { origin: "https://example.com" })).status, 403);
    assert.equal((await get(port, "/api/savings", { host: "evil.example" })).status, 401);
  } finally {
    await handle.stop();
    for (const [name, value] of [["USERPROFILE", saved.home], ["HOME", saved.HOME], ["CTX_COMPILE_HOME", saved.store]]) {
      if (value === undefined) delete process.env[name as string];
      else process.env[name as string] = value;
    }
    await fs.rm(dir, { recursive: true, force: true });
  }
});
