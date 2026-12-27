#!/usr/bin/env node
/**
 * What Claude Code really sends, with and without CTXbuddy, for the same steps.
 *
 *   node benchmarks/requests.mjs [--claude <claude executable>] [--rtk <rtk executable>] [--out file.json] [--keep <folder>]
 * `--keep` saves the first and the last request of each run, to look at what was sent.
 *
 * Runs the real Claude Code against a stand-in for the API on this computer, which saves every
 * request and answers with the next step from requests-steps.json. So the steps are the same each
 * time, no account is needed, and nothing costs money. Tokens are counted with one tokenizer
 * (cl100k_base); Claude's own is not public and gives higher numbers, so compare the shares.
 *
 * It does not show whether Claude would choose other steps; `ctx-compile prove` does.
 */
import { execFileSync, spawn } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { countTokens } from "../packages/compiler/dist/tokenizer.js";

const REPO = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const CLI = path.join(REPO, "packages/mcp-server/dist/cli.js");
/** The project in the test: this repository, always at the same commit. */
const COMMIT = "44afc52";
const arg = (name) => {
  const i = process.argv.indexOf(`--${name}`);
  return i > 0 ? process.argv[i + 1] : undefined;
};
const claude = arg("claude") ?? "claude";
const rtk = arg("rtk") && path.resolve(arg("rtk"));
const steps = JSON.parse(fs.readFileSync(path.join(REPO, "benchmarks/requests-steps.json"), "utf-8"));
const work = fs.mkdtempSync(path.join(os.tmpdir(), "ctx-requests-"));

function makeProject(name) {
  const dir = path.join(work, name);
  execFileSync("git", ["clone", "-q", "--no-hardlinks", REPO, dir]);
  execFileSync("git", ["-C", dir, "-c", "advice.detachedHead=false", "checkout", "-q", COMMIT]);
  fs.symlinkSync(path.join(REPO, "node_modules"), path.join(dir, "node_modules"), "junction");
  for (const p of ["contract", "compiler"]) fs.cpSync(path.join(REPO, "packages", p, "dist"), path.join(dir, "packages", p, "dist"), { recursive: true });
  fs.appendFileSync(path.join(dir, ".git/info/exclude"), "node_modules\n");
  return dir;
}

/** Answers the main chat with the steps, one for each request, and everything else with "done". */
function standIn(dir, seen) {
  const fill = (v) => JSON.parse(JSON.stringify(v).replaceAll("{project}", dir.replace(/\\/g, "/")));
  return http.createServer((req, res) => {
    let body = "";
    req.on("data", (d) => (body += d));
    req.on("end", () => {
      if (!/\/messages(?:\?|$)/.test(req.url)) {
        res.setHeader("content-type", "application/json");
        return res.end('{"input_tokens":1}');
      }
      const r = JSON.parse(body);
      const main = (r.tools ?? []).length > 0;
      const step = main ? steps[seen.length] : undefined;
      if (main) seen.push(r);
      const id = `${seen.length}_${Date.now()}`;
      const block = step ? { type: "tool_use", id: `toolu_${id}`, name: step.name, input: {} } : { type: "text", text: "" };
      const delta = step ? { type: "input_json_delta", partial_json: JSON.stringify(fill(step.input)) } : { type: "text_delta", text: "Done." };
      const send = (type, data) => res.write(`event: ${type}\ndata: ${JSON.stringify({ type, ...data })}\n\n`);
      res.writeHead(200, { "content-type": "text/event-stream" });
      send("message_start", { message: { id: `msg_${id}`, type: "message", role: "assistant", model: r.model, content: [], stop_reason: null, usage: { input_tokens: 10, output_tokens: 1 } } });
      send("content_block_start", { index: 0, content_block: block });
      send("content_block_delta", { index: 0, delta });
      send("content_block_stop", { index: 0 });
      send("message_delta", { delta: { stop_reason: step ? "tool_use" : "end_turn" }, usage: { output_tokens: 5 } });
      send("message_stop", {});
      res.end();
    });
  });
}

async function run(name, prepare, onPath) {
  const dir = makeProject(name);
  const home = path.join(work, `home-${name}`);
  fs.mkdirSync(path.join(home, ".claude"), { recursive: true });
  await prepare?.(dir, home);
  // Committed for every tool, so that its own files do not show up in the project's `git diff`.
  execFileSync("git", ["-C", dir, "-c", "core.safecrlf=false", "add", "-A"]);
  execFileSync("git", ["-C", dir, "-c", "user.name=bench", "-c", "user.email=bench@example.com", "commit", "-q", "--allow-empty", "-m", "Set up"]);
  const seen = [];
  const server = standIn(dir, seen);
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const keep = ["SYSTEMROOT", "SystemRoot", "PATHEXT", "TEMP", "TMP", "APPDATA", "LOCALAPPDATA", "ComSpec", "CLAUDE_CODE_GIT_BASH_PATH"];
  const env = {
    ...Object.fromEntries(keep.filter((k) => process.env[k]).map((k) => [k, process.env[k]])),
    HOME: home,
    USERPROFILE: home,
    CLAUDE_CONFIG_DIR: path.join(home, ".claude"),
    CTX_COMPILE_HOME: path.join(home, "ctx"),
    ANTHROPIC_BASE_URL: `http://127.0.0.1:${server.address().port}`,
    ANTHROPIC_API_KEY: "not-a-real-key",
    ENABLE_TOOL_SEARCH: "true",
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
  };
  env.PATH = [onPath, process.env.PATH].filter(Boolean).join(path.delimiter);
  const args = ["-p", "Let the doctor command say how many tokens were saved.", "--model", "claude-opus-5-6", "--output-format", "json", "--allowedTools", "Bash", "Read", "Edit", "Glob", "Grep", "--settings", '{"enableAllProjectMcpServers":true}'];
  const out = await new Promise((resolve) => {
    const p = spawn(claude, args, { cwd: dir, env, stdio: ["ignore", "pipe", "pipe"], windowsHide: true });
    let text = "";
    p.stdout.on("data", (d) => (text += d));
    p.stderr.on("data", (d) => (text += d));
    p.on("error", (e) => resolve(String(e)));
    p.on("close", () => resolve(text));
  });
  server.close();
  if (seen.length !== steps.length + 1) throw new Error(`${name}: ${seen.length} requests instead of ${steps.length + 1}\n${out.slice(0, 800)}`);
  if (arg("keep")) {
    fs.mkdirSync(arg("keep"), { recursive: true });
    for (const [what, r] of [["first", seen[0]], ["last", seen.at(-1)]]) fs.writeFileSync(path.join(arg("keep"), `${name}-${what}.json`), JSON.stringify({ system: r.system, tools: r.tools, messages: r.messages }, null, 1));
  }
  const sizes = seen.map((r) => countTokens(JSON.stringify([r.system, r.tools, r.messages])));
  const last = seen.at(-1).messages.flatMap((m) => (Array.isArray(m.content) ? m.content : [])).filter((b) => b.type === "tool_result");
  const text = (b) => (typeof b.content === "string" ? b.content : (b.content ?? []).map((c) => c.text ?? "").join("\n"));
  return { name, first: sizes[0], last: sizes.at(-1), all: sizes.reduce((a, b) => a + b, 0), results: last.map((b) => countTokens(text(b))), texts: last.map(text) };
}

/** `slim --more` decides from the logs of earlier chats, which a new home does not have; the steps use none of these. */
const { OPTIONAL_TOOLS, switchOff } = await import("../packages/mcp-server/dist/startup.js");
const slim = async (dir, home) => {
  setup(dir);
  await switchOff(dir, [...OPTIONAL_TOOLS].map((name) => ({ id: `tool:${name}`, kind: "tool", name, tokens: 0, tools: 1 })), home);
};
const setup = (dir) => execFileSync(process.execPath, [CLI, "setup", dir, "--no-panel", "--no-statusline"], { stdio: "ignore" });
/** Where `rtk init -g` puts it; rtk looks there and complains when it is missing. */
const rtkHook = (_dir, home) => {
  const hooks = { PreToolUse: [{ matcher: "Bash", hooks: [{ type: "command", command: `"${rtk.replace(/\\/g, "/")}" hook claude` }] }] };
  fs.writeFileSync(path.join(home, ".claude/settings.json"), JSON.stringify({ hooks }));
};

try {
  const arms = await Promise.all([run("Claude Code alone"), run("CTXbuddy", setup), run("CTXbuddy + slim", slim), ...(rtk ? [run("rtk", rtkHook, path.dirname(rtk))] : [])]);
  const plain = arms[0];
  const change = (a, b) => `${a > b ? "+" : "−"}${Math.abs((100 * (a - b)) / b).toFixed(1)}%`;
  console.log(`${steps.length} steps, ${steps.length + 1} requests, the same steps for each.\n`);
  console.log(`| Tokens | ${arms.map((a) => a.name).join(" | ")} |\n| --- | ${arms.map(() => "---:").join(" | ")} |`);
  const row = (what, get) => console.log(`| ${what} | ${arms.map((a) => `${get(a).toLocaleString("en-US")}${a === plain ? "" : ` (${change(get(a), get(plain))})`}`).join(" | ")} |`);
  const total = (a) => a.results.reduce((x, y) => x + y, 0);
  row("First request (start-up text)", (a) => a.first);
  row("Results of the steps, together", total);
  row("Last request", (a) => a.last);
  row("All requests together", (a) => a.all);
  console.log(`\n| Step | ${arms.map((a) => a.name).join(" | ")} |\n| --- | ${arms.map(() => "---:").join(" | ")} |`);
  steps.forEach((s, i) => console.log(`| ${s.name}: \`${(s.input.command ?? s.input.file_path ?? s.input.pattern).replace("{project}/", "").replaceAll("|", "\\|").slice(0, 70)}\` | ${arms.map((a) => a.results[i]).join(" | ")} |`));
  if (arg("out")) fs.writeFileSync(arg("out"), JSON.stringify(arms, null, 1));
} finally {
  // The link goes first, so that nothing behind it can be deleted.
  for (const e of fs.readdirSync(work)) if (fs.existsSync(path.join(work, e, "node_modules"))) fs.unlinkSync(path.join(work, e, "node_modules"));
  fs.rmSync(work, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
}
