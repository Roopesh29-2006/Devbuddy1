import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import type { ChildProcess } from "node:child_process";
import { EventEmitter } from "node:events";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { describe, it } from "node:test";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { JobManager, writeApproval, type SpawnLike } from "./devbuddy.js";
import { registerPerfTools } from "./perfTools.js";
import { copyAt, proofBase } from "./proofBase.js";

/** main: slow -> (fix/orders: fast) ; then main moves on with a commit of its own. */
async function withRepo(fn: (r: { dir: string; git: (...a: string[]) => string; slow: string; fast: string }) => Promise<void> | void) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "ctx-base-test-repo-"));
  const git = (...a: string[]) =>
    execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", ...a], { cwd: dir, encoding: "utf-8", stdio: ["ignore", "pipe", "ignore"] }).trim();
  const commit = (code: string, msg: string) => {
    fs.mkdirSync(path.join(dir, "app"), { recursive: true });
    fs.writeFileSync(path.join(dir, "app", "server.js"), code);
    git("add", ".");
    git("commit", "-q", "-m", msg);
    return git("rev-parse", "HEAD");
  };
  try {
    git("init", "-q", "-b", "main");
    const slow = commit("slow\n", "slow");
    git("switch", "-q", "-c", "fix/orders");
    const fast = commit("fast\n", "fast");
    await fn({ dir, git, slow, fast });
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

describe("what a proof compares with", () => {
  it("uses the open commit while it does not contain the fix", () =>
    withRepo(({ dir, git }) => {
      git("switch", "-q", "main");
      assert.equal(proofBase(dir, "fix/orders"), null);
    }));

  it("uses the commit where the fix left main when the fix branch is open", () =>
    withRepo(({ dir, git, slow, fast }) => {
      assert.deepEqual(proofBase(dir, "fix/orders"), { commit: slow, label: `${slow.slice(0, 7)} (where fix/orders left main)` });
      assert.equal(proofBase(dir, fast)?.commit, slow);
      // Also when main has moved on, or the open branch has more commits after the fix.
      git("switch", "-q", "main");
      git("commit", "-q", "--allow-empty", "-m", "other work");
      git("switch", "-q", "fix/orders");
      git("commit", "-q", "--allow-empty", "-m", "after the fix");
      assert.equal(proofBase(dir, "fix/orders")?.commit, slow);
      assert.equal(proofBase(dir, fast)?.commit, slow);
    }));

  it("takes `base` when given, and says when there is nothing to compare with", () =>
    withRepo(({ dir, git, slow }) => {
      assert.equal(proofBase(dir, "fix/orders", "main")?.commit, slow);
      assert.throws(() => proofBase(dir, "fix/orders", "nope"), /cannot find the branch or commit "nope"/);
      assert.throws(() => proofBase(dir, "fix/orders", "--output=x"), /cannot find/);
      assert.throws(() => proofBase(dir, "fix/orders", "HEAD"), /nothing to compare/);
      git("switch", "-q", "main");
      assert.equal(proofBase(dir, "fix/orders", "main"), null);
      git("merge", "-q", "fix/orders");
      assert.throws(() => proofBase(dir, "fix/orders"), /Pass `base`/);
      assert.equal(proofBase(dir, "fix/orders", slow)?.commit, slow);
    }));

  it("makes a clean copy at that commit without running git hooks, and removes it", () =>
    withRepo(({ dir, git, slow }) => {
      const hook = path.join(dir, ".git", "hooks", "post-checkout");
      fs.mkdirSync(path.dirname(hook), { recursive: true });
      fs.writeFileSync(hook, `#!/bin/sh\necho ran > "${dir.replace(/\\/g, "/")}/.git/hook-ran"\n`, { mode: 0o755 });
      const copy = copyAt(path.join(dir, "app"), slow);
      assert.equal(path.basename(copy.cwd), "app");
      assert.equal(fs.readFileSync(path.join(copy.cwd, "server.js"), "utf-8").trim(), "slow");
      assert.ok(!fs.existsSync(path.join(dir, ".git", "hook-ran")));
      copy.remove();
      assert.ok(!fs.existsSync(copy.cwd));
      assert.equal(git("worktree", "list").split("\n").length, 1);
      assert.equal(git("branch", "--show-current"), "fix/orders");
      assert.throws(() => copyAt(dir, "0".repeat(40)), /Could not make a copy/);
    }));

  it("prove_fix runs from the copy when the fix is open, and the copy is gone afterwards, also after a failure", () =>
    withRepo(async ({ dir, git, slow }) => {
      for (const code of [0, 6]) {
        const seen: { cwd: string; commit: string }[] = [];
        const java: SpawnLike = (_cmd, _args, opts) => {
          seen.push({ cwd: opts.cwd, commit: execFileSync("git", ["rev-parse", "HEAD"], { cwd: opts.cwd, encoding: "utf-8" }).trim() });
          const child = Object.assign(new EventEmitter(), { stdout: new PassThrough(), stderr: new PassThrough() }) as unknown as ChildProcess;
          setImmediate(() => child.emit("close", code));
          return child;
        };
        const jobs = new JobManager(java, "java");
        const server = new McpServer({ name: "t", version: "0" });
        registerPerfTools(server, jobs, () => "/j.jar");
        await writeApproval(dir, ["*"], 1);
        const input = { repoPath: dir, endpoint: "GET /orders", ref: "fix/orders", graph: "g.rl", appStart: "x", baseUrl: "http://localhost:3000" };
        const reply = JSON.parse((await (server as any)._registeredTools["prove_fix"].handler(input, {})).content[0].text);
        assert.match(reply.before, /where fix\/orders left main/);
        while (jobs.get(reply.jobId)!.state === "running") await new Promise((r) => setTimeout(r, 5));
        assert.equal(jobs.get(reply.jobId)!.state, code === 0 ? "done" : "failed");
        assert.equal(seen[0].commit, slow);
        assert.ok(!fs.existsSync(seen[0].cwd));
        assert.equal(git("worktree", "list").split("\n").length, 1);
      }
    }));
});
