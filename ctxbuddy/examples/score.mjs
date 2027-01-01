/**
 * SafeBuddy's score on a practice app, where the right answers are known: which planted holes it
 * finds, what it reports without reason, and its verdict on every good and wrong fix.
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { ContextCompiler } from "../packages/compiler/dist/index.js";
import { runCheck } from "../packages/mcp-server/dist/safebuddy/check.js";
import { readSafeConfig } from "../packages/mcp-server/dist/safebuddy/config.js";
import { proveFix } from "../packages/mcp-server/dist/safebuddy/prove.js";

/**
 * `cleanRef` names a version without planted holes: nothing may be proven there, except what is in
 * `known`: true findings that are not ours. They are shown, and count neither as found nor as false alarms.
 */
export async function score({ makeRepo, holes, fixes, workers: count, port, cleanRef, known = [] }) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "safebuddy-score-"));
  const started = Date.now();
  const seconds = () => Math.round((Date.now() - started) / 1000);
  // Each worker has its own repository and port, so that they can run at the same time.
  const workers = Array.from({ length: count }, (_, i) => {
    const repoPath = path.join(root, `app${i}`);
    makeRepo(repoPath, port + i);
    const cfg = readSafeConfig(repoPath);
    cfg.app.port = port + i;
    return { repoPath, cfg, compiler: new ContextCompiler(), say: () => {} };
  });
  const provenIn = (report) => report.findings.filter((f) => f.result === "HOLE PROVEN");
  const name = (f) => `${f.check} ${f.page}`;
  let bad = 0;

  try {
    const [found, clean] = await Promise.all([runCheck(workers[0]), cleanRef ? runCheck({ ...workers[1], ref: cleanRef }) : null]);
    const proven = provenIn(found).map(name);
    const missed = holes.filter((h) => !proven.includes(h));
    const falseAlarms = provenIn(found).filter((f) => !holes.includes(name(f)) && !known.includes(name(f)));
    bad += missed.length + falseAlarms.length;
    const counts = {};
    for (const f of found.findings) counts[f.result] = (counts[f.result] ?? 0) + 1;
    console.log(`${found.access.length} pages, ${found.findings.length} checks, ${seconds()} s: ${Object.entries(counts).map(([k, v]) => `${v} ${k}`).join(", ")}`);
    console.log(`Holes: ${holes.length - missed.length} of ${holes.length} found, ${missed.length} missed, ${falseAlarms.length} false alarms`);
    for (const m of missed) console.log(`  missed: ${m} (${found.findings.filter((f) => name(f) === m).map((f) => `${f.result}: ${f.reason}`).join("; ") || "not attacked"})`);
    for (const f of falseAlarms) console.log(`  false alarm: ${name(f)}: ${f.reason}`);
    for (const f of provenIn(found).filter((x) => known.includes(name(x)))) console.log(`  true, but not planted: ${name(f)}: ${f.reason}`);
    for (const f of found.findings.filter((x) => x.result === "POSSIBLE")) console.log(`  asks a person: ${name(f)}: ${f.reason}`);
    if (clean) {
      const alarms = provenIn(clean).filter((f) => !known.includes(name(f)));
      bad += alarms.length;
      console.log(`Without planted holes: ${alarms.length} false alarms`);
      for (const f of alarms) console.log(`  to look at: ${name(f)}: ${f.reason}`);
    }
    if (process.argv.includes("--details")) for (const f of found.findings) console.log(`    ${f.result} | ${name(f)} | ${f.reason}`);

    // `--only headers` proves the fixes with that word in their name.
    const only = process.argv[process.argv.indexOf("--only") + 1];
    fixes = process.argv.includes("--only") ? fixes.filter((f) => f.branch.includes(only)) : fixes;
    const queue = [...fixes];
    let wrong = 0;
    await Promise.all(
      workers.map(async (w) => {
        for (let fix = queue.shift(); fix; fix = queue.shift()) {
          const report = await proveFix({ ...w, found, cause: fix.cause, ref: fix.branch }).catch((e) => ({ proof: { verdict: `ERROR ${e.message}`, reasons: [] } }));
          const { verdict, reasons } = report.proof;
          if (verdict !== fix.expected) wrong++;
          console.log(`${verdict === fix.expected ? "right" : `WRONG, expected ${fix.expected}`}: ${fix.branch}${fix.why ? ` (${fix.why})` : ""} -> ${verdict}\n    ${reasons.slice(0, 3).join("\n    ")}`);
        }
      })
    );
    console.log(`Verdicts: ${fixes.length - wrong} of ${fixes.length} right, in ${seconds()} s`);
    process.exitCode = bad + wrong > 0 ? 1 : 0;
  } finally {
    fs.rmSync(root, { recursive: true, force: true, maxRetries: 5, retryDelay: 300 });
  }
}
