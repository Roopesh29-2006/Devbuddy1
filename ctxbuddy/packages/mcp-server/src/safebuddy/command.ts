/** `ctx-compile safebuddy`: the same check without Claude, and the two things only a person may do. */
import fs from "node:fs";
import path from "node:path";
import { createInterface } from "node:readline/promises";
import { ContextCompiler } from "@ctx-compile/compiler";
import { SECURITY_APPROVAL_FILE, writeSecurityApproval } from "./approval.js";
import { accessTable } from "./access.js";
import { readSafeConfig, type SafeConfig } from "./config.js";
import { accept } from "./history.js";
import { latestCheck } from "./report.js";
import { reportSarif } from "./sarif.js";
import { checkAddress, siteText } from "./site/address.js";
import { findPages } from "./surface.js";
import { TestApp } from "./testApp.js";
import { checkAndSave } from "./tools.js";

/** An AI runs commands without a keyboard, so it cannot answer this. */
async function askPerson(question: string): Promise<boolean> {
  if (!process.stdin.isTTY) throw new Error("Only a person can do this: run it in your own terminal.");
  const lines = createInterface({ input: process.stdin, output: process.stdout });
  const answer = await lines.question(`${question} Type yes: `);
  lines.close();
  return answer.trim().toLowerCase() === "yes";
}

/** Everything a person allows with `approve`, in words. */
function whatRuns(cfg: SafeConfig): string[] {
  const db = cfg.database;
  return [
    `Starts a temporary copy of the project with: ${cfg.app.command}`,
    ...(cfg.setup ? [`Fills the test database first with: ${cfg.setup}`] : []),
    ...(cfg.app.testCommand ? [`Runs the project's tests with: ${cfg.app.testCommand}`] : []),
    `Test database: ${db.kind === "file" ? `${db.file}, a new file in the copy` : db.kind === "memory" ? "none, the app keeps its data in memory" : `${new URL(db.url).pathname.slice(1)} on this computer; attacks change and delete what is in it`}`,
    ...(cfg.libraries ? ["Sends names and versions of the project's public libraries to osv.dev, to look for known problems. Turn it off with `libraries: false`."] : []),
    `Attacks http://127.0.0.1:${cfg.app.port} only. The app cannot reach other computers while it runs.`,
  ];
}

export async function safebuddyCommand(argv: string[]): Promise<number> {
  const verbs = ["map", "approve", "accept", "code", "site", "sarif"];
  const verb = verbs.includes(argv[0]) ? argv[0] : "check";
  const rest = verb === "check" ? argv : argv.slice(1);
  const options: Record<string, string> = {};
  const plain: string[] = [];
  for (let i = 0; i < rest.length; i++) {
    if (["--ref", "--hours", "--because", "--out"].includes(rest[i]) && rest[i + 1]) options[rest[i].slice(2)] = rest[++i];
    else if (rest[i].startsWith("-")) throw new Error(`safebuddy: unexpected argument ${rest[i]}`);
    else plain.push(rest[i]);
  }
  const hole = verb === "accept" ? plain.shift() : undefined;
  if (verb === "site") {
    if (!plain[0]) throw new Error("safebuddy site <address of the website>");
    const report = await checkAddress(plain[0], { say: (l) => console.error(`[safebuddy] ${l}`) });
    console.log(siteText(report));
    return report.findings.some((f) => f.result === "HOLE PROVEN") ? 1 : 0;
  }
  const repoPath = path.resolve(plain[0] ?? ".");

  if (verb === "accept") {
    if (!hole || !options.because) throw new Error('safebuddy accept <hole id> --because "<reason>"');
    if (!(await askPerson(`Accept hole ${hole} and leave it open?`))) return 1;
    const h = accept(repoPath, hole, options.because, latestCheck(repoPath));
    console.log(`Accepted: ${h.page}, ${h.check}. Later reports still show it, with your reason.`);
    return 0;
  }
  if (verb === "sarif") {
    const last = latestCheck(repoPath);
    if (!last) throw new Error("This project has no security check yet. Run one first.");
    const text = `${JSON.stringify(reportSarif(repoPath, last), null, 2)}\n`;
    if (options.out) fs.writeFileSync(options.out, text, "utf-8");
    else process.stdout.write(text);
    return 0;
  }
  const compiler = new ContextCompiler();
  const check = async (part: "all" | "code") => {
    const done = await checkAndSave({ repoPath, compiler, say: (l) => console.error(`[safebuddy] ${l}`), ref: options.ref, part });
    console.log(`${done.text}\n\nSaved in ${done.file}`);
    return done.report.findings.some((f) => f.result === "HOLE PROVEN") ? 1 : 0;
  };
  if (verb === "code") return check("code");
  const cfg = readSafeConfig(repoPath);
  if (verb === "approve") {
    const hours = Number(options.hours ?? 8);
    console.log([`SafeBuddy will attack a copy of ${repoPath}:`, ...whatRuns(cfg).map((l) => `  ${l}`)].join("\n"));
    if (!(await askPerson(`Allow this for ${hours} hours?`))) return 1;
    const until = writeSecurityApproval(repoPath, cfg, hours);
    console.log([`Allowed until ${until}.`, `Saved in ${SECURITY_APPROVAL_FILE}; delete that file to take it back.`].join("\n"));
    return 0;
  }
  if (verb === "map") {
    const env = TestApp.readOnly(cfg, cfg.app.appDir).env();
    const { pages, notes } = await findPages(compiler, cfg, cfg.app.appDir, repoPath, env);
    for (const r of accessTable(cfg, pages)) console.log(`${r.sure ? " " : "?"} ${r.level.padEnd(6)} ${r.page.id}  (${r.why})`);
    console.log('\nRows with "?" are not clear from the code. Write who may use them under `access` in safebuddy.yml.');
    for (const n of notes) console.log(n);
    return 0;
  }
  return check("all");
}
