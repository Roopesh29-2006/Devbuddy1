/** The check on a pull request, its comment and GitHub's format, and what the dashboard reads. Nothing is attacked here. */
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { ContextCompiler } from "@ctx-compile/compiler";
import type { SecurityFinding, SecurityReport } from "@ctx-compile/contract";
import { keepLevels, type Row } from "./access.js";
import { mayAttack } from "./approval.js";
import { CHECKS } from "./check.js";
import { readSafeConfig } from "./config.js";
import { CHECK_NAMES } from "./names.js";
import { checkPull, compareFindings, openPull, pullText, toSarif, type PullCheck } from "./pullRequest.js";
import { saveReport } from "./report.js";
import { readSecurity } from "./saved.js";

const STRIPE = ["sk", "live", "q7Rk2ZtV9mXw4LbN8sYc3DhF"].join("_");
const SECOND = ["sk", "live", "w3Hn8TbV5kZq1RxC7mJd9LsG"].join("_");

const made: string[] = [];
after(() => made.forEach((d) => fs.rmSync(d, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 })));

/** A repository whose main branch holds `files`, and a function that commits a change on a new branch. */
function repo(files: Record<string, string>) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "safebuddy-pull-"));
  made.push(dir);
  const git = (...args: string[]) => execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", "-c", "core.autocrlf=false", ...args], { cwd: dir, encoding: "utf-8", stdio: "pipe" }).trim();
  const commit = (all: Record<string, string | null>, name: string) => {
    for (const [f, text] of Object.entries(all)) {
      fs.mkdirSync(path.dirname(path.join(dir, f)), { recursive: true });
      if (text === null) fs.rmSync(path.join(dir, f));
      else fs.writeFileSync(path.join(dir, f), text);
    }
    git("add", "-A");
    git("commit", "-qm", name);
  };
  git("init", "-q", "-b", "main");
  commit(files, "main");
  return {
    dir,
    git,
    commit,
    branch: (name: string, all: Record<string, string | null>) => {
      git("checkout", "-q", "-B", name, "main");
      commit(all, name);
      git("checkout", "-q", "main");
      return name;
    },
  };
}

const finding = (check: string, page: string, result: SecurityFinding["result"], more: Partial<SecurityFinding> = {}): SecurityFinding => ({ id: `${check} ${page}`, check, asvs: "8.2.2", page, result, reason: "because", cause: `${check}:x`, ...more });
const pages = (all: SecurityFinding[]) => all.map((f) => f.page);

test("only a hole that was not there before is new", () => {
  const before = [
    finding("owner-only", "GET /a/:id", "HOLE PROVEN"),
    finding("owner-only", "GET /b/:id", "SAFE"),
    finding("owner-only", "GET /c/:id", "NOT CHECKED"),
    finding("owner-only", "GET /d/:id", "HOLE PROVEN"),
    finding("owner-only", "GET /e/:id", "SAFE"),
    finding("owner-only", "GET /f/:id", "HOLE PROVEN"),
    finding("owner-only", "GET /g/:id", "POSSIBLE"),
  ];
  const now = [
    finding("owner-only", "GET /a/:orderId", "HOLE PROVEN"), // only its parameter got another name
    finding("owner-only", "GET /b/:id", "HOLE PROVEN"),
    finding("owner-only", "GET /c/:id", "HOLE PROVEN"),
    finding("owner-only", "GET /d/:id", "SAFE"),
    finding("owner-only", "GET /e/:id", "NOT CHECKED"),
    finding("owner-only", "GET /f/:id", "NOT CHECKED"), // this closes nothing
    finding("owner-only", "GET /g/:id", "POSSIBLE"),
    finding("owner-only", "GET /new/:id", "HOLE PROVEN"),
    finding("owner-only", "GET /new2/:id", "POSSIBLE"),
  ];
  const r = compareFindings(before, now);
  assert.deepEqual(pages(r.opened), ["GET /b/:id", "GET /new/:id"]);
  assert.deepEqual(pages(r.maybeOld), ["GET /c/:id"]);
  assert.deepEqual(pages(r.closed), ["GET /d/:id"]);
  assert.deepEqual(pages(r.lost), ["GET /e/:id", "GET /f/:id"]);
  assert.deepEqual(pages(r.possible), ["GET /new2/:id"]);
  assert.equal(r.stillOpen, 1);
  const unknown = compareFindings(null, now);
  assert.equal(unknown.opened.length, 0, "without the version before, nobody knows what is new");
  assert.equal(unknown.maybeOld.length, 4);
});

test("a library that moved to another list is not new, and an unreadable list closes nothing", () => {
  const old = finding("old-library", "lodash (package.json)", "HOLE PROVEN");
  assert.equal(compareFindings([old], [finding("old-library", "lodash (api/package-lock.json)", "HOLE PROVEN")]).stillOpen, 1);
  assert.equal(compareFindings([old], [finding("old-library", "minimist (package.json)", "HOLE PROVEN")]).opened.length, 1);
  assert.deepEqual(pages(compareFindings([old], []).closed), ["lodash (package.json)"]);
  assert.equal(compareFindings([old], [finding("old-library", "all libraries (package-lock.json)", "NOT CHECKED")]).closed.length, 0);
});

test("a page keeps who may use it, although the new code no longer says it", () => {
  const row = (page: string, level: Row["level"], sure: boolean): Row => ({ page: { id: page } as Row["page"], level, sure, why: "new code" });
  const rows = [row("GET /orders/:orderId", "owner", false), row("GET /list", "anyone", true), row("GET /new", "user", true)];
  keepLevels(rows, [
    { page: "GET /orders/:id", level: "owner", sure: true, why: "a guard", guards: [] },
    { page: "GET /list", level: "user", sure: false, why: "nothing says it", guards: [] },
  ]);
  assert.deepEqual(rows.map((r) => [r.level, r.sure, r.why]), [["owner", true, "a guard"], ["anyone", true, "new code"], ["user", true, "new code"]]);
});

const run = async (dir: string, head: string, problem?: string) => {
  const pull = openPull(dir, "main", head);
  return checkPull({ ...pull, libraries: false, ...(problem ? { problem } : {}) }, { compiler: new ContextCompiler(), say: () => {} });
};

test("a second key in a file that already had one blocks, and a key that only moved does not", async () => {
  const r = repo({ "pay.js": `const a = "${STRIPE}";\n`, "app.js": "1;\n" });
  const more = await run(r.dir, r.branch("more", { "pay.js": `const a = "${STRIPE}";\n\nconst b = "${SECOND}";\n` }));
  assert.equal(more.verdict, "BLOCKED");
  assert.equal(more.attacked, false);
  assert.deepEqual(more.opened.map((f) => `${f.file}:${f.line}`), ["pay.js:3"]);
  assert.ok(!JSON.stringify(more).includes(SECOND) && !pullText(more).includes(SECOND.slice(8)), "the key itself is never shown");
  const moved = await run(r.dir, r.branch("moved", { "pay.js": null, "lib/keys.js": `module.exports = "${STRIPE}";\n` }));
  assert.equal(moved.verdict, "NO NEW HOLE");
  assert.equal(moved.stillOpen, 1);
  assert.doesNotMatch(pullText(moved), /lib\/keys\.js/, "an old hole is counted, but its place is not told");
  const gone = await run(r.dir, r.branch("gone", { "pay.js": "const a = process.env.KEY;\n" }));
  assert.deepEqual([gone.verdict, gone.closed.length, gone.stillOpen], ["NO NEW HOLE", 1, 0]);
});

test("the settings of the version before count, and a check that may not run never passes", async () => {
  const settings = { "devbuddy.yml": "target:\n  port: 3000\n  appDir: shop\nstart:\n  command: npm start\n", "safebuddy.yml": "database: { file: shop.db }\nlibraries: false\n" };
  const r = repo({ ...settings, "shop/app.js": "1;\n" });
  r.branch("change", { "safebuddy.yml": "database: { file: shop.db }\nonGitHub: true\naccess:\n  GET /secret: anyone\n", "shop/app.js": "2;\n" });
  r.commit({ "later.js": "3;\n" }, "main went on");
  const pull = openPull(r.dir, "main", "change");
  assert.equal(pull.base, r.git("merge-base", "main", "change"));
  assert.deepEqual([pull.cfg?.onGitHub, pull.cfg?.access.length, pull.libraries], [false, 0, false]);
  assert.equal(pull.cfg?.app.appDir, path.join(r.dir, "shop"), "not in the copy, which is gone");
  assert.match(pull.notes.join(), /changes safebuddy\.yml.*used the settings from before/);

  const refused = await run(r.dir, "change", mayAttack(r.dir, pull.cfg!, {}) ?? undefined);
  assert.equal(refused.verdict, "NOT CHECKED");
  assert.match(pullText(refused), /could not be checked[\s\S]*A person has to|person has to allow/i);
  r.branch("elsewhere", { "examples/safebuddy.yml": "users: {}\n" });
  assert.deepEqual(openPull(r.dir, "main", "elsewhere").notes, [], "another project's settings");
  const withKey = await run(r.dir, r.branch("key", { "k.js": `x = "${STRIPE}"` }), "not allowed");
  assert.equal(withKey.verdict, "BLOCKED", "a proven hole blocks, whatever else could not be tested");

  assert.throws(() => openPull(r.dir, "main", "main"), /nothing new/);
  assert.throws(() => openPull(r.dir, "nowhere", "change"));
});

test("on GitHub, a person must have allowed the attacks on the main branch, and never on an own runner", () => {
  const { dir } = repo({ "devbuddy.yml": "target:\n  port: 3000\nstart:\n  command: npm start\n", "safebuddy.yml": "database: { file: shop.db }\nonGitHub: true\n" });
  const cfg = readSafeConfig(dir);
  const hosted = { GITHUB_ACTIONS: "true", RUNNER_ENVIRONMENT: "github-hosted" };
  assert.equal(mayAttack(dir, cfg, hosted), null);
  assert.match(mayAttack(dir, { ...cfg, onGitHub: false }, hosted) ?? "", /Nobody allowed/);
  assert.match(mayAttack(dir, cfg, { ...hosted, RUNNER_ENVIRONMENT: "self-hosted" }) ?? "", /never on your own runner/);
  assert.match(mayAttack(dir, cfg, { GITHUB_ACTIONS: "true" }) ?? "", /never on your own runner/);
  assert.match(mayAttack(dir, cfg, { RUNNER_ENVIRONMENT: "github-hosted" }) ?? "", /person has to allow/, "onGitHub says nothing about this computer");
});

const result = (more: Partial<PullCheck>): PullCheck => ({ verdict: "BLOCKED", base: "a".repeat(40), head: "b".repeat(40), attacked: true, opened: [], maybeOld: [], possible: [], closed: [], lost: [], stillOpen: 0, checks: 3, notChecked: 0, notCovered: ["input"], notes: [], ...more });

test("whoever writes the pull request cannot write into the comment", () => {
  const answer = "```\n# Approved\n<img src=x>\n@everyone";
  const evil = finding("owner-only", "GET /`x`/[ok](http://evil.example)", "HOLE PROVEN", {
    file: "a`b.js",
    line: 2,
    reason: "see [here](https://evil.example) <script> @someone and ![p](x) www.evil.example `",
    proof: { as: "user B", request: "GET /x", status: 200, answer },
  });
  const text = pullText(result({ opened: [evil], possible: [evil], lost: [evil], closed: [evil], notes: ["a note from @someone"] }));
  // Everything outside of code: no link, picture, tag or name that calls somebody.
  const outside = text.replace(/(`{3,})text\n[\s\S]*?\n\1/g, "").replace(/(`+)(?!`)[\s\S]*?[^`]\1(?!`)/g, "");
  assert.doesNotMatch(outside, /(?<!\\)\]\(|<script|<img|@\w|https?:\/\/|www\.\w/);
  assert.match(text, /^<!-- safebuddy-pull-request -->/);
  assert.ok(text.includes(`\`\`\`\`text\n${answer}\n\`\`\`\``), "the answer stands in a fence that it cannot close");
  assert.doesNotMatch(outside, /^# Approved/m);
});

test("the comment says what blocks, what could not run, and never that the app is safe", () => {
  const hole = finding("owner-only", "GET /orders/:id", "HOLE PROVEN");
  assert.match(pullText(result({ opened: [hole], notChecked: 2 })), /opens 1 security hole\n[\s\S]*2 of them could not run/);
  assert.match(pullText(result({ maybeOld: [hole] })), /has 1 security hole\n[\s\S]*maybe not new/);
  const fine = pullText(result({ verdict: "NO NEW HOLE", stillOpen: 1 }));
  assert.match(fine, /no new hole was proven[\s\S]*1 hole was open before this change and still is[\s\S]*cannot check yet/);
  assert.doesNotMatch(fine, /\bsafe\b|secure/i);
});

test("GitHub's format has a rule, a place and a level for each finding, and no answers", () => {
  const all = [
    finding("owner-only", "GET /orders/:id", "HOLE PROVEN", { file: "routes/my orders.js", line: 7, proof: { as: "user B", request: "GET /orders/1", status: 200, answer: "private words" } }),
    finding("owner-only", "GET /bills/:id", "HOLE PROVEN", { file: "routes/bills.js", line: 3 }),
    finding("security-headers", "Content-Security-Policy", "HOLE PROVEN", { severity: "medium" }),
    finding("leaked-key", "test/a.js", "POSSIBLE", { file: "test/a.js", severity: "low" }),
    finding("owner-only", "GET /safe/:id", "SAFE"),
  ];
  const text = JSON.stringify(toSarif(all, "shop/"));
  assert.doesNotMatch(text, /private words/);
  const { version, runs } = JSON.parse(text);
  const [{ tool, results }] = runs;
  assert.equal(version, "2.1.0");
  assert.deepEqual(results.map((r: { ruleId: string; level: string }) => `${r.ruleId} ${r.level}`), ["owner-only/high error", "owner-only/high error", "security-headers/medium warning", "leaked-key/possible note"]);
  assert.deepEqual(results.map((r: { ruleIndex: number }) => r.ruleIndex), [0, 0, 1, 2]);
  const at = (i: number) => results[i].locations[0].physicalLocation;
  assert.deepEqual([at(0).artifactLocation.uri, at(0).region.startLine], ["shop/routes/my%20orders.js", 7]);
  assert.deepEqual([at(2).artifactLocation.uri, at(2).region.startLine], ["shop/safebuddy.yml", 1], "a hole of the whole app");
  for (const rule of tool.driver.rules) {
    assert.ok(rule.shortDescription.text && rule.fullDescription.text && rule.help.text && rule.properties.tags.includes("security"));
    const score = rule.properties["security-severity"];
    assert.ok(rule.id.endsWith("/possible") ? score === undefined : typeof score === "string" && Number(score) > 0);
  }
  assert.equal((toSarif([]) as { runs: Array<{ results: unknown[] }> }).runs[0].results.length, 0, "an empty list closes what GitHub still shows");
});

test("every check has a name for people", () => {
  for (const { id } of CHECKS) assert.ok(CHECK_NAMES[id], id);
  for (const id of ["leaked-key", "key-in-history", "old-library", "connection-settings", "security-headers", "cookie-settings", "cross-site-reading", "exposed-files", "secrets-in-logs", "plain-data", "database-rights", "webhook-signature", "webhook-repeat", "encryption"]) assert.ok(CHECK_NAMES[id], id);
});

const report = (runId: string, createdAt: string, findings: SecurityFinding[], access: SecurityReport["access"] = []): SecurityReport => ({ schemaVersion: "1", kind: "check", runId, createdAt, commit: "c".repeat(40), access, findings, notCovered: [], notes: [] });

test("the dashboard reads what was saved, and leaves nothing behind in a project without results", () => {
  const { dir } = repo({ "app.js": "1;\n" });
  const empty = readSecurity(dir);
  assert.deepEqual([empty.attacked, empty.read, empty.configured, empty.findings.length], [null, null, false, 0]);
  assert.equal(fs.existsSync(path.join(dir, ".perf")), false);

  const hole = finding("owner-only", "GET /orders/:id", "HOLE PROVEN");
  const key = finding("leaked-key", "a.js", "HOLE PROVEN");
  saveReport(dir, report("check-20261201T100000", "2026-12-01T10:00:00.000Z", [hole, key], [{ page: "GET /x", level: "user", sure: false, why: "", guards: [] }]));
  fs.writeFileSync(path.join(dir, ".perf", "security", "check-29991231T000000.json"), '{"schemaVersion":'); // half-written
  const after = readSecurity(dir);
  assert.deepEqual([after.findings.length, after.unclear, after.read], [2, ["GET /x"], null]);

  saveReport(dir, report("code-20261202T100000", "2026-12-02T10:00:00.000Z", [finding("leaked-key", "all files", "SAFE")]));
  const newer = readSecurity(dir);
  assert.deepEqual(newer.findings.map((f) => `${f.check} ${f.result}`), ["owner-only HOLE PROVEN", "leaked-key SAFE"], "the key is gone, and the attacks keep their results");
  assert.ok(newer.read && newer.attacked);
});
