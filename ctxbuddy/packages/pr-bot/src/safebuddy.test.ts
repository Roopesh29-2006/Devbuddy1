/** `ctx-pr-bot safebuddy` as GitHub runs it, with a stand-in for GitHub on this computer. No app is attacked here. */
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import type { AddressInfo } from "node:net";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";
import { parseArgs } from "./safebuddy.js";

const CLI = path.join(path.dirname(fileURLToPath(import.meta.url)), "cli.js");
// Made up, and in pieces, so that scanners of public repositories do not take it for a real one.
const KEY = ["sk", "live", "q7Rk2ZtV9mXw4LbN8sYc3DhF"].join("_");
const SETTINGS = { "devbuddy.yml": "target:\n  port: 3000\nstart:\n  command: npm start\n", "safebuddy.yml": "database: { file: shop.db }\nlibraries: false\n" };

const root = fs.mkdtempSync(path.join(os.tmpdir(), "safebuddy-bot-"));
after(() => fs.rmSync(root, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }));

function repo(name: string, files: Record<string, string>, change: Record<string, string>): string {
  const dir = path.join(root, name);
  fs.mkdirSync(dir);
  const git = (...args: string[]) => execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", "-c", "core.autocrlf=false", ...args], { cwd: dir, stdio: "pipe" });
  const commit = (all: Record<string, string>) => {
    for (const [f, text] of Object.entries(all)) fs.writeFileSync(path.join(dir, f), text);
    git("add", "-A");
    git("commit", "-qm", name);
  };
  git("init", "-q", "-b", "main");
  commit({ "app.js": "1;\n", ...files });
  git("checkout", "-q", "-b", "change");
  commit(change);
  return dir;
}

function cli(dir: string, args: string[], env: NodeJS.ProcessEnv = {}): Promise<{ code: number | null; out: string; err: string }> {
  // Tests also run on GitHub: nothing of that run may reach the command.
  const own = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(?:GITHUB_|RUNNER_|PR_)/.test(k)));
  const child = spawn(process.execPath, [CLI, "safebuddy", "--repo", dir, ...args], { env: { ...own, ...env } });
  let [out, err] = ["", ""];
  child.stdout.on("data", (d) => (out += d));
  child.stderr.on("data", (d) => (err += d));
  return new Promise((done) => child.on("close", (code) => done({ code, out, err })));
}

interface Comment {
  id: number;
  body: string;
  user: { type: string };
}

async function gitHub(comments: Comment[], refuses = false) {
  const asked: string[] = [];
  const server = http.createServer((req, res) => {
    let body = "";
    req.on("data", (d) => (body += d));
    req.on("end", () => {
      asked.push(`${req.method} ${req.url?.split("?")[0]}`);
      if (req.method === "GET") return res.end(JSON.stringify(comments));
      if (refuses) return res.writeHead(403).end('{"message":"Resource not accessible by integration"}');
      const text = JSON.parse(body).body as string;
      const old = comments.find((c) => req.url?.endsWith(`/${c.id}`));
      if (old) old.body = text;
      else comments.push({ id: comments.length + 100, body: text, user: { type: "Bot" } });
      res.end(JSON.stringify({ id: 1, html_url: "https://github.example/comment" }));
    });
  });
  await new Promise<void>((done) => server.listen(0, "127.0.0.1", done));
  const env = { GITHUB_ACTIONS: "true", GITHUB_TOKEN: "made-up", GITHUB_REPOSITORY: "me/shop", PR_NUMBER: "7", GITHUB_API_URL: `http://127.0.0.1:${(server.address() as AddressInfo).port}` };
  return { asked, env, comments, close: () => server.close() };
}

test("a pull request with a new key is blocked, with a comment, a summary and a file for GitHub", async () => {
  const dir = repo("blocked", {}, { "pay.js": `// ::error::\nconst k = "${KEY}";\n` });
  const marker = "<!-- safebuddy-pull-request -->";
  const hub = await gitHub([
    { id: 1, body: "<!-- ctx-compile-pr-bot -->\nthe other bot", user: { type: "Bot" } },
    { id: 2, body: `${marker} somebody's own`, user: { type: "User" } },
  ]);
  const [summary, sarif, out] = ["summary.md", "out/result.sarif", "result.md"].map((f) => path.join(root, f));
  try {
    const args = ["--base", "main", "--post-github", "--sarif", sarif, "--out", out];
    const first = await cli(dir, args, { ...hub.env, GITHUB_STEP_SUMMARY: summary });
    assert.equal(first.code, 1, first.err);
    assert.match(hub.comments[2].body, /^<!-- safebuddy-pull-request -->[\s\S]*BLOCKED[\s\S]*`pay\.js`, line 2/);
    assert.deepEqual(hub.comments.slice(0, 2).map((c) => c.body), ["<!-- ctx-compile-pr-bot -->\nthe other bot", `${marker} somebody's own`], "other comments stay");
    const [result] = JSON.parse(fs.readFileSync(sarif, "utf-8")).runs[0].results;
    assert.deepEqual([result.ruleId, result.locations[0].physicalLocation.artifactLocation.uri], ["leaked-key/high", "pay.js"]);
    assert.equal(fs.readFileSync(summary, "utf-8"), fs.readFileSync(out, "utf-8"));
    assert.ok(![first.out, first.err, JSON.stringify(hub.comments), fs.readFileSync(sarif, "utf-8")].join().includes(KEY.slice(8)), "the key is shown nowhere");
    // GitHub reads orders in the output; they are off while anything of the project is printed.
    const lines = first.out.trim().split(/\r?\n/);
    assert.match(lines[0], /^::stop-commands::[\w-]{30,}$/);
    assert.equal(lines.at(-1), `::${lines[0].slice(17)}::`);

    const again = await cli(dir, args, hub.env);
    assert.equal(again.code, 1);
    assert.equal(hub.comments.length, 3, "the second run changes its comment");
    assert.match(hub.asked.at(-1)!, /^PATCH .*\/102$/);
  } finally {
    hub.close();
  }
});

test("without news there is no comment, and a refused comment does not hide the result", async () => {
  const quiet = await gitHub([]);
  const fork = await gitHub([], true);
  try {
    const fine = repo("fine", {}, { "app.js": "2;\n" });
    const [ok, blocked] = await Promise.all([
      cli(fine, ["--base", "main", "--post-github"], quiet.env),
      cli(repo("fork", {}, { "pay.js": `const k = "${KEY}";\n` }), ["--base", "main", "--post-github"], fork.env),
    ]);
    assert.equal(ok.code, 0, ok.err);
    assert.match(ok.out, /no new hole was proven[\s\S]*has no safebuddy\.yml/);
    assert.equal(quiet.comments.length, 0);
    assert.equal(blocked.code, 1);
    assert.match(blocked.err, /comment could not be written/);
    assert.match(blocked.out, /BLOCKED/);
  } finally {
    quiet.close();
    fork.close();
  }
});

test("without a person's yes the app is not attacked, and that is no pass", async () => {
  const dir = repo("not-allowed", SETTINGS, { "app.js": "2;\n", "safebuddy.yml": `${SETTINGS["safebuddy.yml"]}onGitHub: true\n` });
  const [here, there, nothing] = await Promise.all([
    cli(dir, ["--base", "main"]),
    cli(dir, ["--base", "main"], { GITHUB_ACTIONS: "true", RUNNER_ENVIRONMENT: "github-hosted" }),
    cli(dir, ["--base", "change"]),
  ]);
  assert.equal(here.code, 2);
  assert.match(here.out, /person has to allow/);
  assert.equal(there.code, 2, "the pull request cannot allow it by itself");
  assert.match(there.out, /Nobody allowed the attacks on GitHub yet/);
  assert.equal(nothing.code, 2, "an error is not a proven hole");
  assert.match(nothing.err, /nothing new/);
});

test("a misspelt option stops the check", () => {
  assert.throws(() => parseArgs(["--base", "main", "--sarfi", "x"]), /unexpected argument --sarfi/);
  assert.throws(() => parseArgs(["--base", "--post-github"]), /unexpected argument --base/);
  assert.deepEqual(parseArgs(["--base", "main", "--post-github"]), { base: "main", "post-github": true });
});
