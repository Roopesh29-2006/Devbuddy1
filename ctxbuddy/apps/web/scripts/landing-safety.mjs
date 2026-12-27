// Records src/landing/safety.json, the SafeBuddy story on the landing page.
//   node apps/web/scripts/landing-safety.mjs <folder of the practice shop>
// The shop (examples/leaky-shop) was checked, and two fixes for its order pages were tested. These are SafeBuddy's own
// saved results; nothing here attacks or recalculates anything.
import { readdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const dir = join(resolve(process.argv[2] ?? ""), ".perf/security");
const saved = readdirSync(dir).filter((n) => /^(check|proof)-/.test(n)).sort().map((n) => JSON.parse(readFileSync(join(dir, n), "utf8")));
const check = saved.filter((r) => r.kind === "check").at(-1);
const CAUSE = "owner-only:routes/orders.js";
const PAGES = ["GET /api/orders/:id", "DELETE /api/orders/:id"];

/** Who tried to open which page, in the order of the report, and whether they got in. Open pages have nothing to break into. */
const tries = check.findings
  .filter((f) => ["login-required", "owner-only", "admin-only"].includes(f.check) && ["SAFE", "HOLE PROVEN"].includes(f.result))
  .map((f) => ({ page: f.page, as: f.proof.as, status: f.proof.status, in: f.result === "HOLE PROVEN" }));
const attack = (report) => PAGES.map((page) => {
  const f = report.findings.find((x) => x.page === page && x.check === "owner-only");
  return { page, request: f.proof.request, status: f.proof.status, answer: f.proof.answer, in: f.result === "HOLE PROVEN" };
});
const fixes = saved
  .filter((r) => r.kind === "proof" && r.proof.cause === CAUSE)
  .map((r) => ({ ref: r.proof.ref, verdict: r.proof.verdict, tests: r.proof.tests, attack: attack(r) }));

const out = join(dirname(fileURLToPath(import.meta.url)), "../src/landing/safety.json");
writeFileSync(out, JSON.stringify({ holes: check.findings.filter((f) => f.result === "HOLE PROVEN").length, tries, attack: attack(check), fixes }, null, 1) + "\n");
console.log(`${tries.length} tries, ${tries.filter((t) => t.in).length} got in; fixes: ${fixes.map((f) => f.verdict).join(", ")}`);
