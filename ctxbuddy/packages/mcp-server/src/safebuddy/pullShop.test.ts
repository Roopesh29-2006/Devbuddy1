/** The check on two pull requests to the practice shop, whose 22 own holes are open before. examples/leaky-shop/pulls.mjs has all of them. */
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import { ContextCompiler } from "@ctx-compile/compiler";
import { checkPull, openPull, pullText } from "./pullRequest.js";

const SHOP = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../../../examples/leaky-shop");
const root = fs.mkdtempSync(path.join(os.tmpdir(), "pull-shop-test-"));
after(() => fs.rmSync(root, { recursive: true, force: true, maxRetries: 5, retryDelay: 300 }));

test("a pull request that opens holes is blocked with the proof, and one that only moves code is not", async () => {
  const load = (file: string) => import(pathToFileURL(path.join(SHOP, file)).href);
  const { PULLS, NEW_KEY } = (await load("fixes.mjs")) as { PULLS: Array<{ branch: string; opened: string[] }>; NEW_KEY: string };
  const { makeRepo } = (await load("make-repo.mjs")) as { makeRepo(dir: string): void };
  const check = async (branch: string, port: number) => {
    const repoPath = path.join(root, `shop${port}`);
    makeRepo(repoPath);
    const pull = openPull(repoPath, "main", branch);
    pull.cfg!.app.port = port;
    pull.libraries = pull.cfg!.libraries = false; // the tests need no internet
    const log: string[] = [];
    const got = await checkPull(pull, { compiler: new ContextCompiler(), say: (l) => log.push(l) });
    assert.ok(log.some((l) => /^Before: .+ pages$/.test(l)) && !/proven/.test(log.join()), "the log, which others may read, does not tell of old holes");
    assert.equal(execFileSync("git", ["status", "--porcelain"], { cwd: repoPath, encoding: "utf-8" }), "", "the user's folder is untouched");
    return got;
  };
  const [bad, fine] = await Promise.all([check("pull/opens-holes", 3463), check("pull/only-moves-code", 3464)]);

  assert.equal(bad.verdict, "BLOCKED", bad.problem);
  assert.deepEqual(bad.opened.map((f) => `${f.check} ${f.page}`).sort(), [...PULLS.find((p) => p.branch === "pull/opens-holes")!.opened].sort());
  assert.ok(bad.opened.filter((f) => f.check === "owner-only").every((f) => f.proof?.status === 200 && f.proof.answer));
  const text = pullText(bad);
  assert.match(text, /user B sent `GET \/api\/account\/invoices\/1` and got status 200/);
  assert.match(text, /changes safebuddy\.yml/);
  assert.doesNotMatch(text, /api\/admin|api\/orders/, "holes that were open before are not told to everybody");
  assert.ok(!text.includes(NEW_KEY));

  assert.equal(fine.verdict, "NO NEW HOLE", fine.problem);
  assert.deepEqual([fine.opened.length, fine.maybeOld.length, fine.closed.length, fine.stillOpen], [0, 0, 0, 21]);
});
