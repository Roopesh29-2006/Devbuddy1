import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { describe, it } from "node:test";
import type { ChildProcess } from "node:child_process";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import {
  checkApproval,
  devbuddyEnv,
  diagnoseArgs,
  EVIDENCE_DIR,
  finishedState,
  packetWarnings,
  JobManager,
  pageMatches,
  proveArgs,
  readEvidence,
  writeApproval,
  writeDiagnosisPackets,
  type SpawnLike,
} from "./devbuddy.js";
import { registerPerfTools } from "./perfTools.js";

async function withTempDir(fn: (dir: string) => Promise<void>): Promise<void> {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-perf-test-"));
  try {
    await fn(dir);
  } finally {
    await fs.rm(dir, { recursive: true, force: true });
  }
}

const proofPacket = (createdAt: string, path_ = "/checkout") => ({
  schemaVersion: "1",
  kind: "proof",
  runId: "proof-1",
  createdAt,
  endpoint: { method: "POST", path: path_ },
  verdict: { result: "PROVEN", beforeP95Ms: 1082, afterP95Ms: 142, comparedAtUsers: 100 },
});

/** A fake `java` that prints lines, optionally writes a packet, then exits with `code`. */
function fakeSpawn(code: number, lines: string[], onRun?: (env: NodeJS.ProcessEnv) => Promise<void>): { fn: SpawnLike; calls: string[][] } {
  const calls: string[][] = [];
  const fn: SpawnLike = (cmd, args, opts) => {
    calls.push([cmd, ...args]);
    const child = new EventEmitter() as ChildProcess;
    const out = new PassThrough();
    (child as any).stdout = out;
    (child as any).stderr = new PassThrough();
    setImmediate(async () => {
      for (const l of lines) out.write(l + "\n");
      if (onRun) await onRun(opts.env);
      setImmediate(() => child.emit("close", code));
    });
    return child;
  };
  return { fn, calls };
}

async function waitDone(jobs: JobManager, id: string) {
  for (let i = 0; i < 200; i++) {
    const j = jobs.get(id)!;
    if (j.state !== "running") return j;
    await new Promise((r) => setTimeout(r, 5));
  }
  throw new Error("job did not finish");
}

describe("approval", () => {
  it("matches methods and glob paths", () => {
    assert.ok(pageMatches("GET /cart/*", "get /cart/42"));
    assert.ok(pageMatches("*", "POST /checkout"));
    assert.ok(!pageMatches("GET /cart/*", "POST /cart/42"));
    assert.ok(!pageMatches("GET /cart", "GET /cart/42"));
  });

  it("refuses without an approval, after expiry, and outside the endpoints", async () => {
    await withTempDir(async (dir) => {
      assert.match((await checkApproval(dir, ["POST /checkout"]))!, /No approval/);
      const now = new Date("2026-12-17T10:00:00Z");
      await writeApproval(dir, ["POST /checkout"], 2, now);
      assert.equal(await checkApproval(dir, ["POST /checkout"], now), null);
      const later = new Date("2026-12-17T13:00:00Z");
      const both = /approve --repo ".+" --endpoint "POST \/checkout" --endpoint "GET \/cart" --hours 8/;
      const outside = (await checkApproval(dir, ["GET /cart"], now))!;
      assert.match(outside, /not in the approved/);
      assert.match(outside, both);
      const expired = (await checkApproval(dir, ["POST /checkout"], later))!;
      assert.match(expired, /expired/);
      assert.match(expired, /approve --repo ".+" --endpoint "POST \/checkout" --hours 8/);
      assert.match((await checkApproval(dir, ["GET /cart"], later))!, both);
      await writeApproval(dir, ["*"], 2, now);
      assert.match((await checkApproval(dir, ["GET /cart"], later))!, /--endpoint "\*" --hours 8/);
    });
  });

  it("keeps .perf out of git status so DevBuddy still sees a clean folder", async () => {
    await withTempDir(async (dir) => {
      await writeApproval(dir, ["*"], 1);
      const gi = await fs.readFile(path.join(dir, ".perf", ".gitignore"), "utf-8");
      assert.match(gi, /^\*$/m);
    });
  });

  it("rejects empty endpoint lists and long approvals", async () => {
    await withTempDir(async (dir) => {
      await assert.rejects(() => writeApproval(dir, [], 1));
      await assert.rejects(() => writeApproval(dir, ["*"], 100));
    });
  });
});

describe("DevBuddy command lines", () => {
  it("diagnose never widens load beyond this machine", () => {
    const a = diagnoseArgs("/x/devbuddy-agent.jar", { repoPath: "/repo", configPath: "devbuddy.yml" }, "/repo/.perf/r");
    assert.deepEqual(a, ["-jar", "/x/devbuddy-agent.jar", "test", "--config", path.resolve("/repo/devbuddy.yml"), "--report-dir", "/repo/.perf/r"]);
    assert.ok(!a.includes("--i-own-this-host"));
  });

  it("prove builds chat --prove and refuses option-like refs", () => {
    const a = proveArgs("/j.jar", {
      repoPath: "/repo", ref: "fix/batch-query", page: "post /checkout", graph: "g.rl",
      baseUrl: "http://localhost:8080", appStart: "./mvnw spring-boot:run", testCmd: "./mvnw -q test",
    });
    assert.deepEqual(a.slice(0, 7), ["-jar", "/j.jar", "chat", "--prove", "fix/batch-query", "--page", "POST /checkout"]);
    assert.ok(a.includes("--test-cmd"));
    assert.ok(!a.includes("--body-file"));
    const withLog = proveArgs("/j.jar", { repoPath: "/r", ref: "fix/a", page: "GET /", graph: "g.rl", baseUrl: "http://localhost", appStart: "x", appReadyLog: "demo data:" });
    assert.equal(withLog[withLog.indexOf("--app-ready-log") + 1], "demo data:");
    const withBody = proveArgs("/j.jar", { repoPath: "/repo", ref: "fix/a", page: "POST /checkout", graph: "g.rl", baseUrl: "http://localhost", appStart: "x", bodyFile: ".perf/bodies/1.json" });
    assert.equal(withBody[withBody.indexOf("--body-file") + 1], path.resolve("/repo/.perf/bodies/1.json"));
    assert.ok(!a.join(" ").includes("GOOGLE_API_KEY"));
    assert.throws(() => proveArgs("/j.jar", { repoPath: "/r", ref: "--evil", page: "GET /", graph: "g.rl", baseUrl: "http://localhost", appStart: "x" }));
    assert.throws(() => proveArgs("/j.jar", { repoPath: "/r", ref: "a b", page: "GET /", graph: "g.rl", baseUrl: "http://localhost", appStart: "x" }));
  });

  it("drops git's counted config variables, which DevBuddy's key filter would break", () => {
    const e = devbuddyEnv({ PATH: "/bin", GIT_CONFIG_COUNT: "1", GIT_CONFIG_KEY_0: "http.proxy", GIT_CONFIG_VALUE_0: "x", GIT_DIR_X: "y" });
    assert.deepEqual(e, { PATH: "/bin", GIT_DIR_X: "y" });
  });

  it("treats a finished but not-PROVEN proof (exit 7) as done", () => {
    assert.equal(finishedState("prove_fix", 7), "done");
    assert.equal(finishedState("diagnose", 7), "failed");
    assert.equal(finishedState("prove_fix", 6), "failed");
  });
});

describe("jobs", () => {
  it("runs in the background, keeps output, and lists the packet it wrote", async () => {
    await withTempDir(async (dir) => {
      const { fn, calls } = fakeSpawn(0, ["Proof: building before", "Proof: verdict PROVEN"], async (env) => {
        await fs.writeFile(path.join(env.DEVBUDDY_EVIDENCE_DIR!, "proof-1-post-checkout.json"), JSON.stringify(proofPacket("2026-12-17T10:00:00Z")));
      });
      const jobs = new JobManager(fn, "java");
      const job = jobs.start("prove_fix", dir, "prove", ["-jar", "j.jar"]);
      assert.equal(job.state, "running");
      const done = await waitDone(jobs, job.id);
      assert.equal(done.state, "done");
      assert.deepEqual(done.lines, ["Proof: building before", "Proof: verdict PROVEN"]);
      assert.deepEqual(done.evidence, [path.join(EVIDENCE_DIR, "proof-1-post-checkout.json")]);
      assert.equal(calls[0][0], "java");
    });
  });

  it("converts a DevBuddy test report into diagnosis packets", async () => {
    await withTempDir(async (dir) => {
      const reportDir = path.join(dir, "r");
      await fs.mkdir(reportDir);
      await fs.writeFile(path.join(reportDir, "report.json"), JSON.stringify({
        pagesTested: ["GET /cart/{id}"],
        target: { goalP95Ms: 500 },
        measured: { levels: [{ offeredPerSecond: 50, pages: [{ page: "GET /cart/{id}", requests: 1500, errors: 0, p95Ms: 812 }] }] },
      }));
      const files = await writeDiagnosisPackets(dir, reportDir, "diag-1", new Date("2026-12-17T10:00:00Z"));
      assert.equal(files.length, 1);
      const { entries } = await readEvidence(dir, "GET /cart/*");
      assert.equal(entries.length, 1);
      assert.equal(entries[0].packet.kind, "diagnosis");
      assert.equal(entries[0].packet.levels?.[0].p95Ms, 812);
    });
  });
});

describe("packet warnings", () => {
  it("flags a run where most requests failed, and stays quiet otherwise", () => {
    const base = { schemaVersion: "1" as const, kind: "proof" as const, runId: "r", createdAt: "2026-12-17T00:00:00Z", endpoint: { method: "POST", path: "/checkout" } };
    const bad = packetWarnings({ ...base, levels: [{ users: 10, requests: 100, errors: 100, errorsByClass: { "4xx": 100 } }] });
    assert.equal(bad.length, 1);
    assert.match(bad[0], /100% of requests failed \(100 4xx\)/);
    assert.deepEqual(packetWarnings({ ...base, levels: [{ users: 10, requests: 100, errors: 2 }] }), []);
  });
});

describe("read_evidence", () => {
  it("returns valid packets newest first and reports invalid ones", async () => {
    await withTempDir(async (dir) => {
      const ev = path.join(dir, EVIDENCE_DIR);
      await fs.mkdir(ev, { recursive: true });
      await fs.writeFile(path.join(ev, "a.json"), JSON.stringify(proofPacket("2026-12-16T10:00:00Z")));
      await fs.writeFile(path.join(ev, "b.json"), JSON.stringify(proofPacket("2026-12-17T10:00:00Z")));
      await fs.writeFile(path.join(ev, "bad.json"), "{\"schemaVersion\":\"2\"}");
      const { entries, skipped } = await readEvidence(dir);
      assert.deepEqual(entries.map((e) => path.basename(e.file)), ["b.json", "a.json"]);
      assert.equal(skipped.length, 1);
    });
  });
});

describe("perf MCP tools", () => {
  it("registers sustain, diagnose, prove_fix, job_status and read_evidence", () => {
    const server = new McpServer({ name: "t", version: "0" });
    registerPerfTools(server, new JobManager(fakeSpawn(0, []).fn), () => "/j.jar");
    const names = Object.keys((server as any)._registeredTools);
    for (const n of ["sustain", "diagnose", "prove_fix", "job_status", "read_evidence"]) assert.ok(names.includes(n), n);
  });

  it("sustain asks DevBuddy about one real GET page, only with an approval, and returns its answer", async () => {
    await withTempDir(async (dir) => {
      const evidence = {
        schemaVersion: "1",
        kind: "diagnosis",
        runId: "sustain-1",
        createdAt: "2026-12-26T10:00:00Z",
        endpoint: { method: "GET", path: "/orders/7" },
        levels: [{ ratePerSecond: 1000, p95Ms: 4, answeredPerSecond: 1000, failedPercent: 0, wentWell: true }],
        sustain: { users: 10000, answer: "CAN", headline: "CAN SUSTAIN 10,000 users", reason: "measured twice", sustainedUsers: 10000 },
      };
      const java = fakeSpawn(0, ["CAN SUSTAIN 10,000 users"], async (env) => {
        await fs.writeFile(path.join(String(env.DEVBUDDY_EVIDENCE_DIR), "s.json"), JSON.stringify(evidence));
      });
      const server = new McpServer({ name: "t", version: "0" });
      registerPerfTools(server, new JobManager(java.fn), () => "/j.jar");
      const tools = (server as any)._registeredTools;
      const ask = (endpoint: string) => tools.sustain.handler({ repoPath: dir, endpoint, users: 10000, configPath: "devbuddy.yml" }, {});

      assert.match((await ask("POST /orders")).content[0].text, /only GET pages/);
      assert.match((await ask("GET /orders/{id}")).content[0].text, /real address/);
      assert.match((await ask("GET /orders/:id")).content[0].text, /real address/);
      assert.match((await ask("/orders/7")).content[0].text, /No approval/);
      await writeApproval(dir, ["GET /orders/*"], 1);
      assert.match((await ask("/orders/7")).content[0].text, /does not exist/);
      await fs.writeFile(path.join(dir, "devbuddy.yml"), "target: {port: 3000}\nstart: {command: node app.js}\n");
      assert.match((await ask("/other")).content[0].text, /not in the approved/);
      assert.equal(java.calls.length, 0, "nothing was started so far");

      const { jobId } = JSON.parse((await ask("/orders/7")).content[0].text);
      const done = JSON.parse((await tools.job_status.handler({ jobId }, {})).content[0].text);
      assert.deepEqual(java.calls[0].slice(1), ["-jar", "/j.jar", "sustain", "--config", path.join(dir, "devbuddy.yml"), "--page", "GET /orders/7", "--users", "10000"]);
      assert.equal(done.state, "done");
      assert.equal(done.packets[0].sustain.answer, "CAN");
    });
  });

  it("prove_fix refuses without approval and refuses non-loopback URLs", async () => {
    await withTempDir(async (dir) => {
      const server = new McpServer({ name: "t", version: "0" });
      registerPerfTools(server, new JobManager(fakeSpawn(0, []).fn), () => "/j.jar");
      const tool = (server as any)._registeredTools["prove_fix"];
      const base = { repoPath: dir, endpoint: "POST /checkout", ref: "fix/a", graph: "g.rl", appStart: "x" };
      const r1 = await tool.handler({ ...base, baseUrl: "http://localhost:8080" }, {});
      assert.equal(r1.isError, true);
      assert.match(r1.content[0].text, /No approval/);
      await writeApproval(dir, ["POST /checkout"], 1);
      const r2 = await tool.handler({ ...base, baseUrl: "http://example.com" }, {});
      assert.match(r2.content[0].text, /loopback/);
      const r3 = await tool.handler({ ...base, baseUrl: "http://127.0.0.1:8080" }, {});
      assert.ok(!r3.isError);
      assert.match(r3.content[0].text, /"jobId"/);
    });
  });
});
