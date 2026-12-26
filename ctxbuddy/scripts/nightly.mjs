#!/usr/bin/env node
/**
 * Nightly performance run (Claude Code cloud scheduled task, or any Linux box with Java 21 + Node 22).
 *
 *   node scripts/nightly.mjs [--target <app repo>] [--config <devbuddy.yml>] [--diagnose [--users N]]
 *                            [--prove <ref>@"<METHOD> <path>" [--body '<json>']]... [--publish] [--push]
 *   node scripts/nightly.mjs --publish-last [--push]   (publish the last run's packets again)
 *
 * It talks to the CTX MCP server over stdio exactly like an editor does (diagnose / prove_fix /
 * job_status), so the nightly path and the interactive path are the same code. Then, with
 * --publish, it copies the run's evidence packets into a worktree of the `perf-results` branch
 * (evidence/<file>.json + index.json, which the hosted dashboard reads); --push pushes that branch.
 *
 * Without --target it makes a throwaway git copy of DevBuddy's QuickCart demo (the N+1 version as
 * main, the batch-query fix as fix/batch-query) so the whole loop can be checked end to end.
 * Load only goes to 127.0.0.1 (DevBuddy's rule). The approval it writes covers only this run.
 */
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const CTX = path.resolve(here, "..");
// Next to CTXbuddy, or the parent when CTXbuddy is a folder inside the DevBuddy repo.
const PARENT = path.join(CTX, "..");
const INSIDE = fs.existsSync(path.join(PARENT, "agent/pom.xml"));
const DEVBUDDY = path.resolve(process.env.DEVBUDDY_DIR || (INSIDE ? PARENT : path.join(PARENT, "devbuddy")));
const WORK = path.resolve(process.env.PERF_WORK_DIR || path.join(CTX, ".perf-work"));
const JAR = process.env.DEVBUDDY_JAR || path.join(DEVBUDDY, "agent/target/devbuddy-agent.jar");
const RUNNER = path.join(DEVBUDDY, "runner/target/devbuddy-runner.jar");

function parse(argv) {
  const o = { prove: [], diagnose: false, publish: false, push: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--target") o.target = argv[++i];
    else if (a === "--config") o.config = argv[++i];
    else if (a === "--graph") o.graph = argv[++i];
    else if (a === "--diagnose") o.diagnose = true;
    else if (a === "--users") o.users = Number(argv[++i]);
    else if (a === "--body") {
      if (!o.prove.length) throw new Error("--body goes after the --prove it is for");
      o.prove[o.prove.length - 1].body = argv[++i];
    }
    else if (a === "--publish") o.publish = true;
    else if (a === "--push") o.push = true;
    else if (a === "--publish-last") o.publishLast = true;
    else if (a === "--prove") {
      const v = argv[++i] ?? "";
      const at = v.indexOf("@");
      if (at < 1) throw new Error(`--prove wants <ref>@"<METHOD> <path>", got ${v}`);
      o.prove.push({ ref: v.slice(0, at), endpoint: v.slice(at + 1) });
    } else throw new Error(`unexpected argument ${a}`);
  }
  return o;
}

const log = (...a) => console.log(`[nightly ${new Date().toISOString()}]`, ...a);
const run = (cmd, args, opts = {}) => execFileSync(cmd, args, { stdio: ["ignore", "pipe", "pipe"], encoding: "utf-8", ...opts });
const git = (cwd, ...args) => run("git", args, { cwd }).trim();

/** A throwaway git repo of the QuickCart demo with the N+1 restored on main and the fix on fix/batch-query. */
function demoTarget() {
  const src = path.join(DEVBUDDY, "demo/quickcart-demo");
  const dst = path.join(WORK, "quickcart");
  fs.rmSync(dst, { recursive: true, force: true });
  fs.cpSync(src, dst, { recursive: true, filter: (p) => !p.includes(`${path.sep}target`) });
  const f = path.join(dst, "src/main/java/com/quickcart/demo/CheckoutService.java");
  const fixed = fs.readFileSync(f, "utf-8");
  const batch = /        \/\/ All the cart's items in one query[\s\S]*?\n        }\n/;
  if (!batch.test(fixed)) throw new Error("QuickCart's CheckoutService changed; update demoTarget()");
  const nPlusOne =
    "        // ANGIO-SLOW (N+1): one database round trip per item. Fix: cartItems.findAllById(ids).\n" +
    "        for (Long id : ids) {\n" +
    "            CartItem item = cartItems.findById(id).orElseThrow();\n" +
    "            total += item.getUnitPriceCents() * item.getQuantity();\n" +
    "        }\n";
  fs.writeFileSync(f, fixed.replace(batch, nPlusOne));
  // DevBuddy's test waits for a page that answers 2xx; the demo has none ("/" is 404), so the
  // throwaway copy gets one. DevBuddy's own demo is not changed.
  fs.writeFileSync(
    path.join(path.dirname(f), "HealthController.java"),
    "package com.quickcart.demo;\n\n" +
      "import org.springframework.web.bind.annotation.GetMapping;\n" +
      "import org.springframework.web.bind.annotation.RestController;\n\n" +
      "@RestController\nclass HealthController {\n    @GetMapping(\"/health\")\n    String health() {\n        return \"ok\";\n    }\n}\n"
  );
  fs.writeFileSync(path.join(dst, ".gitignore"), "target/\n.perf/\n", { flag: "a" });
  const g = (...a) => git(dst, "-c", "user.name=nightly", "-c", "user.email=nightly@localhost", ...a);
  g("init", "-q", "-b", "main");
  g("add", "-A");
  g("commit", "-qm", "QuickCart with the N+1");
  g("checkout", "-qb", "fix/batch-query");
  fs.writeFileSync(f, fixed);
  g("commit", "-qam", "Load the cart's items in one query");
  g("checkout", "-q", "main");
  fs.chmodSync(path.join(dst, "mvnw"), 0o755);
  return dst;
}

function demoConfig(target) {
  const cfg = path.join(WORK, "quickcart-devbuddy.yml");
  // pages.bodies takes a body file, not inline JSON.
  const body = path.join(WORK, "quickcart-checkout-body.json");
  fs.writeFileSync(body, '{"cartId":1}\n');
  run("java", ["-jar", JAR, "init", target, "--out", cfg, "--force"]);
  let y = fs.readFileSync(cfg, "utf-8");
  // POST /checkout writes an order, so it must be allowed explicitly, with a body.
  y = y.replace(/allowWrite: \[\]/, "allowWrite: ['POST /checkout']")
    .replace(/bodies: \{\}/, `bodies:\n    'POST /checkout': '${body}'`)
    .replace(/targetP95Ms: \d+/, "targetP95Ms: 500")
    .replace(/healthUrl: '\/'/, "healthUrl: '/health'")
    .replace(/exclude: \[\]/, "exclude: ['GET /health']")
    .replace(/# logLine: 'Started '/, "logLine: 'demo data:'")
    .replace(/maxTotalMinutes: \d+/, "maxTotalMinutes: 8");
  fs.writeFileSync(cfg, y);
  return cfg;
}

async function mcp() {
  const sdk = path.join(CTX, "node_modules/@modelcontextprotocol/sdk/dist/esm");
  const { Client } = await import(pathToFileURL(path.join(sdk, "client/index.js")).href);
  const { StdioClientTransport } = await import(pathToFileURL(path.join(sdk, "client/stdio.js")).href);
  const t = new StdioClientTransport({
    command: process.execPath,
    args: [path.join(CTX, "packages/mcp-server/dist/index.js")],
    env: { ...process.env, DEVBUDDY_JAR: JAR },
    stderr: "inherit",
  });
  const c = new Client({ name: "ctx-nightly", version: "1" });
  await c.connect(t);
  const call = async (name, args) => {
    const r = await c.callTool({ name, arguments: args });
    const text = r.content?.[0]?.text ?? "";
    if (r.isError) throw new Error(`${name}: ${text}`);
    return JSON.parse(text);
  };
  return { call, close: () => c.close() };
}

async function waitJob(call, jobId, maxMinutes) {
  const t0 = Date.now();
  for (;;) {
    await new Promise((r) => setTimeout(r, 15000));
    const s = await call("job_status", { jobId, tail: 30 });
    const last = s.progress?.at(-1) ?? s.lastLines?.at(-1) ?? "";
    log(`${jobId} ${s.state} ${last}`);
    if (s.state !== "running") return s;
    if (Date.now() - t0 > maxMinutes * 60000) throw new Error(`${jobId} still running after ${maxMinutes} min`);
  }
}

function publish(evidenceFiles, push) {
  const results = path.join(WORK, "perf-results");
  fs.rmSync(results, { recursive: true, force: true });
  try { git(CTX, "worktree", "prune"); } catch { /* none */ }
  let exists = false;
  try {
    git(CTX, "fetch", "-q", "--depth=1", "origin", "perf-results:refs/remotes/origin/perf-results");
    exists = true;
  } catch { /* first run */ }
  let local = false;
  try {
    git(CTX, "rev-parse", "--verify", "--quiet", "refs/heads/perf-results");
    local = true;
  } catch { /* no local branch */ }
  if (exists) git(CTX, "worktree", "add", "-q", "-B", "perf-results", results, "origin/perf-results");
  else if (local) git(CTX, "worktree", "add", "-q", results, "perf-results");
  else {
    git(CTX, "worktree", "add", "-q", "--detach", results);
    git(results, "checkout", "-q", "--orphan", "perf-results");
    git(results, "rm", "-rqf", ".");
  }
  const evDir = path.join(results, "evidence");
  fs.mkdirSync(evDir, { recursive: true });
  for (const f of evidenceFiles) fs.copyFileSync(f, path.join(evDir, path.basename(f)));
  const all = fs.readdirSync(evDir).filter((f) => f.endsWith(".json")).sort().map((f) => `evidence/${f}`);
  fs.writeFileSync(path.join(results, "index.json"), JSON.stringify({ updatedAt: new Date().toISOString(), packets: all }, null, 2) + "\n");
  fs.writeFileSync(path.join(results, "README.md"),
    "# perf-results\n\nEvidence packets from the nightly run (contract v1). Written by `scripts/nightly.mjs`; read by the dashboard's Cloud source.\n");
  git(results, "add", "-A");
  const g = (...a) => git(results, "-c", "user.name=ctx-nightly", "-c", "user.email=nightly@localhost", ...a);
  try {
    g("commit", "-qm", `Nightly evidence ${new Date().toISOString().slice(0, 10)} (${evidenceFiles.length} packet(s))`);
  } catch {
    log("perf-results: nothing new to commit");
  }
  if (push) {
    git(results, "push", "-u", "origin", "perf-results");
    log("pushed perf-results");
  } else log(`perf-results committed locally in ${results} (not pushed; pass --push)`);
}

async function main() {
  const o = parse(process.argv.slice(2));
  if (o.publishLast) {
    const last = JSON.parse(fs.readFileSync(path.join(WORK, "last-run.json"), "utf-8"));
    publish(last.files.filter((f) => fs.existsSync(f)), o.push);
    return;
  }
  if (!fs.existsSync(JAR)) throw new Error(`DevBuddy jar not found at ${JAR}; run scripts/cloud-setup.sh first`);
  fs.mkdirSync(WORK, { recursive: true });
  const usingDemo = !o.target;
  const target = usingDemo ? demoTarget() : path.resolve(o.target);
  if (usingDemo && o.prove.length === 0 && !o.diagnose) {
    o.diagnose = true;
    o.prove.push({ ref: "fix/batch-query", endpoint: "POST /checkout", body: '{"cartId":1}' });
  }
  const config = o.config ? path.resolve(o.config) : usingDemo ? demoConfig(target) : null;
  const graph = o.graph ? path.resolve(o.graph) : path.join(WORK, `${path.basename(target)}.rl`);
  if (!o.graph && o.prove.length) run("java", ["-jar", RUNNER, "scan", target, "--graph", graph]);

  // This run's own approval: exactly the endpoints it will load, for 3 hours.
  const endpoints = [...(o.diagnose ? ["*"] : []), ...o.prove.map((p) => p.endpoint)];
  run(process.execPath, [path.join(CTX, "packages/mcp-server/dist/cli.js"), "approve", "--repo", target,
    ...endpoints.flatMap((e) => ["--endpoint", e]), "--hours", "3"]);

  const { call, close } = await mcp();
  const written = [];
  const summary = [];
  let failed = 0;
  try {
    if (o.diagnose) {
      if (!config) throw new Error("--diagnose needs --config <devbuddy.yml> for your own app");
      const { jobId } = await call("diagnose", { repoPath: target, configPath: config, ...(o.users ? { users: o.users } : {}) });
      const s = await waitJob(call, jobId, 30);
      if (s.state !== "done") failed++;
      summary.push(`diagnose: ${s.state}${s.note ? ` (${s.note})` : ""}, ${s.evidence.length} packet(s)`);
      written.push(...s.evidence);
    }
    for (const p of o.prove) {
      // DevBuddy runs these without a shell. On Windows, cmd needs ".\" because the
      // current folder may be left out of the search path (NoDefaultCurrentDirectoryInExePath).
      const win = process.platform === "win32";
      const startCmd = win
        ? 'cmd /c ".\\mvnw.cmd -q -B -DskipTests package && for %j in (target\\*.jar) do java -jar %j"'
        : 'sh -c "./mvnw -q -B -DskipTests package && exec java -jar target/*.jar"';
      const testCmd = win ? 'cmd /c ".\\mvnw.cmd -q -B test"' : "./mvnw -q -B test";
      const { jobId } = await call("prove_fix", {
        repoPath: target, endpoint: p.endpoint, ref: p.ref, graph,
        baseUrl: "http://127.0.0.1:8080", appStart: process.env.PERF_APP_START || startCmd,
        testCmd: process.env.PERF_TEST_CMD || testCmd,
        ...(usingDemo || process.env.PERF_TARGET_P95_MS ? { targetP95Ms: Number(process.env.PERF_TARGET_P95_MS || 500) } : {}),
        ...(p.body ? { body: p.body } : {}),
        // QuickCart answers "/" before it has seeded its carts; wait for its "demo data:" line.
        ...(process.env.PERF_READY_LOG || usingDemo ? { appReadyLog: process.env.PERF_READY_LOG || "demo data:" } : {}),
      });
      const s = await waitJob(call, jobId, 40);
      const verdict = s.packets?.[0]?.verdict?.result ?? "no verdict";
      if (s.state !== "done" || s.warnings) failed++;
      summary.push(`prove ${p.ref} ${p.endpoint}: ${s.state}, ${verdict}${s.warnings ? ` WARNING ${s.warnings.join("; ")}` : ""}`);
      written.push(...s.evidence);
    }
  } finally {
    await close();
  }
  const files = written.map((f) => path.join(target, f)).filter((f) => fs.existsSync(f));
  fs.writeFileSync(path.join(WORK, "last-run.json"), JSON.stringify({ at: new Date().toISOString(), target, summary, files }, null, 2));
  log("summary:\n  " + summary.join("\n  "));
  if (o.publish) publish(files, o.push);
  if (failed) {
    console.error(`[nightly] ${failed} step(s) failed or measured errors; see the summary above`);
    process.exitCode = 1;
  }
}

main().catch((e) => {
  console.error(`[nightly] failed: ${e.message}`);
  process.exit(1);
});
