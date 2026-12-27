import assert from "node:assert/strict";
import fs from "node:fs/promises";
import http from "node:http";
import type { AddressInfo } from "node:net";
import os from "node:os";
import path from "node:path";
import { describe, it } from "node:test";
import { allowLocalFraming, DevBuddyBridge, injectIntoPage, parsePageLink } from "./devbuddyBridge.js";

/** A stand-in for `devbuddy-agent ui`: same Host and token rules, same strict headers. */
const FAKE = `
const http = require("http");
const port = Number(process.argv[process.argv.indexOf("--port") + 1]);
const token = "T0ken_abcdefghijklmnopqrstuvwxyz";
http.createServer((req, res) => {
  const h = { "Content-Security-Policy": "default-src 'none'; script-src 'self'; frame-ancestors 'none'", "X-Frame-Options": "DENY" };
  if (req.headers.host !== "127.0.0.1:" + port) { res.writeHead(403, h); return res.end("host"); }
  if (req.url === "/") { res.writeHead(200, { ...h, "Content-Type": "text/html" }); return res.end("<html><head><title>DevBuddy</title></head><body>x</body></html>"); }
  if (req.headers["x-devbuddy-token"] !== token) { res.writeHead(403, h); return res.end("token"); }
  res.writeHead(200, { ...h, "Content-Type": "application/json" }); res.end(JSON.stringify({ ok: true, origin: req.headers.origin || null }));
}).listen(port, "127.0.0.1", () => console.log("DevBuddy page: http://127.0.0.1:" + port + "/#" + token));
`;

function get(port: number, p: string, headers: Record<string, string> = {}): Promise<{ status: number; headers: http.IncomingHttpHeaders; body: string }> {
  return new Promise((resolve, reject) => {
    http.get({ host: "127.0.0.1", port, path: p, headers }, (res) => {
      let b = "";
      res.on("data", (c) => (b += c));
      res.on("end", () => resolve({ status: res.statusCode ?? 0, headers: res.headers, body: b }));
    }).on("error", reject);
  });
}

/** Two ports that are free now. Fixed ones may be taken: Linux gives out such numbers to any program. */
async function freePorts(): Promise<[number, number]> {
  const servers = [http.createServer(), http.createServer()];
  const ports = await Promise.all(servers.map((s) => new Promise<number>((r) => s.listen(0, "127.0.0.1", () => r((s.address() as AddressInfo).port)))));
  await Promise.all(servers.map((s) => new Promise((r) => s.close(r))));
  return [ports[0], ports[1]];
}

describe("DevBuddy bridge helpers", () => {
  it("reads the page link and never needs more than the first line", () => {
    assert.deepEqual(parsePageLink("DevBuddy page: http://127.0.0.1:4101/#abcDEF_0123456789-xyz"), { port: 4101, token: "abcDEF_0123456789-xyz" });
    assert.equal(parsePageLink("DevBuddy standalone UI is running"), null);
  });

  it("adds same-origin files (no inline code) and allows framing from localhost only", () => {
    const html = injectIntoPage("<html><head><title>x</title></head></html>");
    assert.match(html, /<head><link rel="stylesheet" href="\/__ctx\/hide-chat.css"><script src="\/__ctx\/token.js"><\/script>/);
    assert.ok(!/<style|<script>/.test(html));
    assert.equal(
      allowLocalFraming("default-src 'none'; frame-ancestors 'none'"),
      "default-src 'none'; frame-ancestors http://localhost:* http://127.0.0.1:*"
    );
  });
});

describe("DevBuddy bridge", () => {
  it("starts DevBuddy, proxies with the token, hides the chat, and stops", async () => {
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-db-"));
    const fake = path.join(dir, "fake.cjs");
    await fs.writeFile(fake, FAKE);
    const [ui, proxy] = await freePorts();
    const bridge = new DevBuddyBridge({
      uiPort: ui, proxyPort: proxy, jar: () => fake, javaCmd: process.execPath, launchArgs: (j) => [j],
    });
    try {
      const st = await bridge.start();
      assert.equal(st.state, "running", st.note);
      assert.equal(st.url, `http://127.0.0.1:${proxy}/`);
      assert.ok(st.lastLines.every((l) => !l.includes("T0ken")), "token must not appear in status");

      const page = await get(proxy, "/", { Host: `127.0.0.1:${proxy}` });
      assert.equal(page.status, 200);
      assert.match(page.body, /hide-chat\.css/);
      assert.equal(page.headers["x-frame-options"], undefined);
      assert.match(String(page.headers["content-security-policy"]), /frame-ancestors http:\/\/localhost:\*/);

      const css = await get(proxy, "/__ctx/hide-chat.css", { Host: `127.0.0.1:${proxy}` });
      assert.match(css.body, /\.pane\.chat \{ display: none/);

      const data = await get(proxy, "/repo/state", { Host: `localhost:${proxy}`, Origin: `http://localhost:${proxy}` });
      assert.equal(data.status, 200, data.body);
      assert.equal(JSON.parse(data.body).origin, `http://127.0.0.1:${ui}`);

      const wrongHost = await get(proxy, "/repo/state", { Host: `evil.example:${proxy}` });
      assert.equal(wrongHost.status, 403);
    } finally {
      const end = await bridge.stop();
      assert.equal(end.state, "stopped");
      await fs.rm(dir, { recursive: true, force: true });
    }
  });

  it("explains a missing jar instead of failing quietly", async () => {
    const st = await new DevBuddyBridge({ jar: () => null }).start();
    assert.equal(st.state, "failed");
    assert.match(st.note ?? "", /not built/);
  });
});
