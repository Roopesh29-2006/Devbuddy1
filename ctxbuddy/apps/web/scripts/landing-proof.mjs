// Records src/landing/proof.json, the DevBuddy story on the landing page.
//   node apps/web/scripts/landing-proof.mjs <folder of the demo shop>
// The shop has three versions of GET /api/orders: the slow one and two fixes. For each version this sends real
// requests to a copy on this machine and notes when every database call started and ended, and what came back.
// The load results and verdicts are DevBuddy's own evidence files; nothing here recalculates them.
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const shop = resolve(process.argv[2] ?? "");
const git = (...args) => execFileSync("git", ["-C", shop, ...args], { encoding: "utf8" });
const evidence = readdirSync(join(shop, ".perf/evidence")).map((f) => JSON.parse(readFileSync(join(shop, ".perf/evidence", f), "utf8")));
const proofOf = (branch) => evidence.filter((e) => e.kind === "proof" && e.repo.branch === branch).sort((a, b) => a.createdAt.localeCompare(b.createdAt)).at(-1);
const diagnosis = evidence.find((e) => e.kind === "diagnosis" && e.endpoint.path === "/api/orders");
const REQUESTS = 9;

async function record(ref) {
  const dir = mkdtempSync(join(tmpdir(), "landing-proof-"));
  try {
    for (const file of ["server.js", "db.js"]) writeFileSync(join(dir, file), git("show", `${ref}:${file}`));
    const load = createRequire(join(dir, "server.js"));
    const db = load("./db.js");
    let t0 = 0;
    let calls = [];
    for (const [name, fn] of Object.entries(db)) {
      db[name] = async (...args) => {
        const start = performance.now() - t0;
        const rows = await fn(...args);
        calls.push([name, start, performance.now() - t0]);
        return rows;
      };
    }
    const server = await new Promise((ok) => {
      const s = load("./server.js").listen(0, "127.0.0.1", () => ok(s));
    });
    const url = `http://127.0.0.1:${server.address().port}/api/orders`;
    const runs = [];
    for (let i = 0; i <= REQUESTS; i++) {
      calls = [];
      t0 = performance.now();
      const body = await (await fetch(url)).json();
      // The first request also loads code, so it is not counted.
      if (i > 0) runs.push({ ms: performance.now() - t0, calls, items: body.map((o) => o.items.length) });
    }
    server.closeAllConnections();
    server.close();
    const middle = runs.sort((a, b) => a.ms - b.ms)[Math.floor(REQUESTS / 2)];
    const round = (v) => Math.round(v * 10) / 10;
    return { ms: round(middle.ms), calls: middle.calls.map(([name, a, b]) => [name, round(a), round(b)]), items: middle.items };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

function fix(branch) {
  const p = proofOf(branch);
  return {
    branch,
    p95: p.levels.find((l) => l.users === p.verdict.comparedAtUsers).p95Ms,
    verdict: p.verdict.result,
    testsPassed: p.tests.after.startsWith("passed"),
    sameAnswers: p.correctness.same,
  };
}

const good = proofOf("fix/orders");
process.env.NODE_PATH = join(shop, "node_modules");
createRequire(import.meta.url)("node:module").Module._initPaths();
const out = {
  goalMs: diagnosis.targetP95Ms,
  users: good.verdict.comparedAtUsers,
  beforeP95: good.verdict.beforeP95Ms,
  slow: await record("a353cb2"),
  fixes: [
    { ...fix("demo/wrong-fix"), ...(await record("demo/wrong-fix")) },
    { ...fix("fix/orders"), ...(await record("fix/orders")) },
  ],
};
const file = join(dirname(fileURLToPath(import.meta.url)), "../src/landing/proof.json");
writeFileSync(file, JSON.stringify(out) + "\n");
for (const v of [out.slow, ...out.fixes]) console.log(v.branch ?? "slow", v.ms, "ms", v.calls.length, "calls", v.items.reduce((a, b) => a + b, 0), "items", v.p95 ?? "", v.verdict ?? "");
