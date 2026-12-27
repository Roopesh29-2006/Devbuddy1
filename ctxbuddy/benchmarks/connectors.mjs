#!/usr/bin/env node
/**
 * Does `slim` also switch off connectors that an app adds to Claude Code itself?
 *
 *   node benchmarks/connectors.mjs [--claude <claude executable>]
 *
 * An app like Claude's desktop app starts Claude Code with `--input-format stream-json` and adds the
 * connectors through that channel, not through a file. This program does the same with two made-up
 * connectors of 40 tools each, and a stand-in for the API saves what is sent. `slim` switches one off.
 */
import { spawn } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { countTokens } from "../packages/compiler/dist/tokenizer.js";
import { switchOff } from "../packages/mcp-server/dist/startup.js";

const at = process.argv.indexOf("--claude");
const claude = at > 0 ? process.argv[at + 1] : "claude";
const work = fs.mkdtempSync(path.join(os.tmpdir(), "ctx-connectors-"));
const UNUSED = "aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa";
const USED = "bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb";

function connector(name, message) {
  if (message.method === "initialize") {
    const instructions = `HOW-TO-USE-${name} ${"use it well. ".repeat(60)}`;
    return { protocolVersion: message.params.protocolVersion, capabilities: { tools: {} }, serverInfo: { name, version: "1" }, instructions };
  }
  const tool = (_, i) => ({ name: `tool_${i}`, description: `Does thing ${i}`, inputSchema: { type: "object", properties: {} } });
  return message.method === "tools/list" ? { tools: Array.from({ length: 40 }, tool) } : {};
}

const listen = async (answer) => {
  const server = http.createServer((req, res) => {
    let body = "";
    req.on("data", (d) => (body += d));
    req.on("end", () => answer(req, res, body));
  });
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  return { url: `http://127.0.0.1:${server.address().port}`, close: () => server.close() };
};

/** The first request of a chat. `way`: how the app adds the connectors. */
async function firstRequest(way, slim) {
  const [project, home] = ["project", "home"].map((d) => path.join(work, `${way}-${slim}`, d));
  fs.mkdirSync(project, { recursive: true });
  fs.mkdirSync(path.join(home, ".claude"), { recursive: true });
  if (slim) await switchOff(project, [{ id: `server:${UNUSED}`, kind: "connector", name: "Unused", tokens: 0, tools: 40 }], home);

  let first;
  const api = await listen((req, res, body) => {
    if (!/\/messages(?:\?|$)/.test(req.url)) return res.end('{"input_tokens":1}');
    const r = JSON.parse(body);
    if (r.tools?.length) first ??= JSON.stringify([r.system, r.tools, r.messages]);
    const send = (type, data) => res.write(`event: ${type}\ndata: ${JSON.stringify({ type, ...data })}\n\n`);
    res.writeHead(200, { "content-type": "text/event-stream" });
    send("message_start", { message: { id: "msg_1", type: "message", role: "assistant", model: r.model, content: [], stop_reason: null, usage: { input_tokens: 1, output_tokens: 1 } } });
    send("content_block_start", { index: 0, content_block: { type: "text", text: "" } });
    send("content_block_delta", { index: 0, delta: { type: "text_delta", text: "Done." } });
    send("content_block_stop", { index: 0 });
    send("message_delta", { delta: { stop_reason: "end_turn" }, usage: { output_tokens: 1 } });
    send("message_stop", {});
    res.end();
  });
  const web = await listen((req, res, body) => {
    if (req.method !== "POST") return res.writeHead(405).end();
    const message = JSON.parse(body);
    if (message.id === undefined) return res.writeHead(202).end();
    res.setHeader("content-type", "application/json");
    res.end(JSON.stringify({ jsonrpc: "2.0", id: message.id, result: connector(req.url.slice(1), message) }));
  });

  const keep = ["SYSTEMROOT", "SystemRoot", "PATH", "PATHEXT", "TEMP", "TMP", "APPDATA", "LOCALAPPDATA", "ComSpec", "CLAUDE_CODE_GIT_BASH_PATH"];
  const env = {
    ...Object.fromEntries(keep.filter((k) => process.env[k]).map((k) => [k, process.env[k]])),
    HOME: home,
    USERPROFILE: home,
    CLAUDE_CONFIG_DIR: path.join(home, ".claude"),
    ANTHROPIC_BASE_URL: api.url,
    ANTHROPIC_API_KEY: "not-a-real-key",
    ENABLE_TOOL_SEARCH: "true",
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
  };
  const p = spawn(claude, ["--input-format", "stream-json", "--output-format", "stream-json", "--verbose", "--model", "claude-opus-5-6", "--setting-sources", "user,project,local"], { cwd: project, env, stdio: ["pipe", "pipe", "ignore"], windowsHide: true });
  const say = (o) => p.stdin.write(`${JSON.stringify(o)}\n`);
  const waiting = new Map();
  const ask = (request) => new Promise((r) => (waiting.set(String(waiting.size + 1), r), say({ type: "control_request", request_id: String(waiting.size), request })));
  const ended = new Promise((resolve) => {
    p.on("close", resolve);
    p.on("error", resolve);
    let rest = "";
    p.stdout.on("data", (d) => {
      const lines = (rest + d).split("\n");
      rest = lines.pop();
      for (const line of lines.filter((l) => l.startsWith("{"))) {
        const m = JSON.parse(line);
        if (m.type === "result") resolve();
        if (m.type === "control_response") waiting.get(m.response.request_id)?.();
        if (m.type !== "control_request" || m.request.subtype !== "mcp_message") continue;
        const { server_name, message } = m.request;
        say({ type: "control_response", response: { subtype: "success", request_id: m.request_id, response: { mcp_response: { jsonrpc: "2.0", id: message.id ?? 0, result: connector(server_name, message) } } } });
      }
    });
  });
  const inTime = (step) => Promise.race([step, ended, new Promise((r) => setTimeout(r, 25_000).unref())]);
  await inTime(ask({ subtype: "initialize", ...(way === "app" ? { sdkMcpServers: [UNUSED, USED] } : {}) }));
  if (way === "web") await inTime(ask({ subtype: "mcp_set_servers", servers: Object.fromEntries([UNUSED, USED].map((n) => [n, { type: "http", url: `${web.url}/${n}` }])) }));
  await new Promise((r) => setTimeout(r, 1500)); // the connectors answer in the background
  say({ type: "user", session_id: "", message: { role: "user", content: "hello" }, parent_tool_use_id: null });
  await inTime(ended);
  p.kill();
  api.close();
  web.close();
  if (!first) throw new Error(`Claude Code sent nothing (${way}). Name it with --claude <path>.`);
  const count = (what) => first.split(what).length - 1;
  return { tokens: countTokens(first), names: count(`mcp__${UNUSED}__`), text: count(`HOW-TO-USE-${UNUSED}`), others: count(`mcp__${USED}__`) };
}

try {
  console.log("| The app passes the connector on as | | Tokens | Tool names of the unused one | Its instructions | Tool names of the used one |\n|---|---|---:|---:|---:|---:|");
  for (const [way, name] of [["app", "a program of its own"], ["web", "a web address"]]) {
    for (const slim of [false, true]) {
      const r = await firstRequest(way, slim);
      console.log(`| ${name} | ${slim ? "after `slim`" : "before"} | ${r.tokens.toLocaleString("en-US")} | ${r.names} | ${r.text ? "sent" : "gone"} | ${r.others} |`);
    }
  }
} finally {
  fs.rmSync(work, { recursive: true, force: true, maxRetries: 10, retryDelay: 300 });
}
process.exit(0);
