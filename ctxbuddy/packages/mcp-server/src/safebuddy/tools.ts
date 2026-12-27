import path from "node:path";
import type { ContextCompiler } from "@ctx-compile/compiler";
import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { isSafeRef, type Job, type JobManager } from "../devbuddy.js";
import { uncommitted } from "../perfTools.js";
import { copyAt } from "../proofBase.js";
import { checkSecurityApproval } from "./approval.js";
import { runCheck, runCodeCheck } from "./check.js";
import { keysBeforeCommit } from "./code/keys.js";
import { mayAskPublicList, readSafeConfig, type SafeConfig } from "./config.js";
import { MAX_TRIES, readHistory, withReport, withTry, writeHistory } from "./history.js";
import { fixPacket, needsPages } from "./packet.js";
import { proveFix } from "./prove.js";
import { latestCheck, proofText, reportText, saveReport } from "./report.js";
import { checkAddress, siteText } from "./site/address.js";
import { findPages } from "./surface.js";
import { TestApp } from "./testApp.js";

type Text = { content: { type: "text"; text: string }[]; isError?: boolean };
const text = (t: string, isError = false): Text => ({ content: [{ type: "text", text: t }], ...(isError ? { isError } : {}) });
const failed = (e: unknown): Text => text((e as Error).message, true);

const WAIT_MS = 45_000;

/** The settings, or the reason why no attack may run. */
function ready(repoPath: string): SafeConfig {
  const cfg = readSafeConfig(repoPath);
  const refusal = checkSecurityApproval(repoPath, cfg);
  if (refusal) throw new Error(refusal);
  return cfg;
}

const notTested = (repoPath: string): string[] =>
  uncommitted(repoPath) ? ["The folder has changes that are not committed; they were only searched for keys."] : [];

/** The check as the CLI and the tool run it: report saved, history kept. `code`: only the part that starts nothing. */
export async function checkAndSave(o: { repoPath: string; compiler: ContextCompiler; say: (line: string) => void; ref?: string; part?: "all" | "code" }) {
  const report = o.part === "code" ? await runCodeCheck({ ...o, askPublicList: mayAskPublicList(o.repoPath) }) : await runCheck({ ...o, cfg: ready(o.repoPath) });
  if (!o.ref) report.findings.push(...(await keysBeforeCommit(o.repoPath)));
  report.notes.push(...notTested(o.repoPath));
  const file = saveReport(o.repoPath, report);
  // Only the version people work on has a history; a look at another branch is not "closed" or "came back".
  const history = o.ref ? readHistory(o.repoPath) : withReport(readHistory(o.repoPath), report);
  if (!o.ref) writeHistory(o.repoPath, history);
  return { report, file, text: reportText(report, history) };
}

const repoPathArg = z.string().describe("Absolute path to the project (where safebuddy.yml is)");

export function registerSecurityTools(server: McpServer, jobs: JobManager, compiler: ContextCompiler): void {
  const results = new Map<string, string>();
  const busy = () => jobs.list().find((j) => j.state === "running");
  const started = (job: Job) => text(`Started ${job.id}. Read the result with security_status.`);

  server.tool(
    "security_check",
    "SafeBuddy: attack the project's own app and report proven security holes. Starts a temporary copy of the committed code on this computer, cut off from the network, with the test users and test database of safebuddy.yml; the user's folder and database are never touched. Code decides every result, not the AI: HOLE PROVEN, POSSIBLE, SAFE, NOT CHECKED or DOESN'T APPLY. It checks who may open, change and delete what (login, owner, admin, own role), keys in the code and Git history, old libraries, headers, cookies, what other websites may read, files that are given out, and secrets in the log, and lists what it does not cover. Needs a person's approval, which you cannot give; part \"code\" (keys and libraries) starts nothing and needs none, and no safebuddy.yml. Library names and versions go to osv.dev unless safebuddy.yml says libraries: false. Background job: read it with security_status.",
    {
      repoPath: repoPathArg,
      ref: z.string().optional().describe("Check this branch or commit instead of the open one, such as a branch with all fixes"),
      part: z.enum(["all", "code"]).optional().describe("code: only keys and libraries, for any language, without starting the app"),
    },
    async ({ repoPath, ref, part }) => {
      try {
        if (ref !== undefined && !isSafeRef(ref)) return text(`"${ref}" is not a branch or commit name.`, true);
        if (part !== "code") ready(repoPath);
        const other = part === "code" ? undefined : busy();
        if (other) return text(`${other.id} is still running, and both would use the same port. Wait for it.`, true);
        const job = jobs.run("security_check", repoPath, `security check${ref ? ` of ${ref}` : ""}`, async (say) => {
          const done = await checkAndSave({ repoPath, compiler, say, ref, part });
          results.set(job.id, done.text);
          return [done.file];
        });
        return started(job);
      } catch (e) {
        return failed(e);
      }
    }
  );

  server.tool(
    "security_status",
    "SafeBuddy: the result of a security job, or its progress; waits up to 45 seconds. Without a jobId: the last full check of the project.",
    { repoPath: repoPathArg, jobId: z.string().optional() },
    async ({ repoPath, jobId }) => {
      if (!jobId) {
        const last = latestCheck(repoPath);
        return last ? text(reportText(last, readHistory(repoPath))) : text("This project has no security check yet. Start one with security_check.");
      }
      const job = jobs.get(jobId);
      if (!job) return text(`No job ${jobId} in this chat.`, true);
      for (const until = Date.now() + WAIT_MS; job.state === "running" && Date.now() < until; ) await new Promise((r) => setTimeout(r, 300));
      if (job.state === "running") return text(`Still running. ${job.lines.slice(-3).join("\n")}`);
      if (job.state === "failed") return text(`No result: ${job.note}`, true);
      return text(`${results.get(jobId) ?? ""}\n\nSaved in ${job.evidence.join(", ")}`);
    }
  );

  server.tool(
    "security_fix_packet",
    "SafeBuddy: everything needed to fix one cause that security_check proved: the rule, the exact request and answer, the code, a page of the same project that does it right, and what must stay true. Fix it on a new branch safebuddy/<name>, commit, then call prove_security_fix.",
    { repoPath: repoPathArg, cause: z.string().describe('A cause from the check, like "owner-only:routes/orders.js"') },
    async ({ repoPath, cause }) => {
      const report = latestCheck(repoPath, cause);
      if (!report) return text("No security check of this project looked for that yet. Start one with security_check.", true);
      let copy: { cwd: string; remove: () => void } | undefined;
      try {
        // The code that was attacked, which may not be what is open in the folder now.
        copy = copyAt(repoPath, report.commit);
        if (!needsPages(cause)) return text(await fixPacket({ repoDir: copy.cwd, report, cause, pages: [], compiler }));
        const cfg = readSafeConfig(repoPath);
        const dir = path.join(copy.cwd, path.relative(repoPath, cfg.app.appDir));
        const { pages, codeRoot } = await findPages(compiler, cfg, dir, copy.cwd, TestApp.readOnly(cfg, dir).env());
        return text(await fixPacket({ repoDir: codeRoot, report, cause, pages, compiler }));
      } catch (e) {
        return failed(e);
      } finally {
        copy?.remove();
      }
    }
  );

  server.tool(
    "security_check_site",
    "SafeBuddy: a light look at a website when there is only its address: encryption, headers, cookies, what other websites may read, keys in public files, and old libraries it shows. A few normal page visits, never an attack; there is no way to attack a website. With the code of the app, use security_check instead.",
    { address: z.string().describe("The website the user named, like https://example.com") },
    async ({ address }) => {
      try {
        return text(siteText(await checkAddress(address)));
      } catch (e) {
        return text(`${address} could not be checked: ${(e as Error).message}`, true);
      }
    }
  );

  server.tool(
    "prove_security_fix",
    "SafeBuddy: prove a security fix. Runs the same attack, plus variations you were not shown, on the version before and after the fix, runs the project's tests and compares what normal users get. Code decides: CLOSED, STILL OPEN, BROKE SOMETHING or NOT PROVEN. Only CLOSED means fixed. Needs the fix committed on a branch, and a person's approval. Background job: read it with security_status.",
    {
      repoPath: repoPathArg,
      cause: z.string().describe("The cause that was fixed, as in the fix packet"),
      ref: z.string().describe("Branch or commit with the fix, like safebuddy/order-owner"),
      base: z.string().optional().describe("Version to compare with; only needed when the default is not the one you want"),
    },
    async ({ repoPath, cause, ref, base }) => {
      try {
        if (!isSafeRef(ref)) return text(`"${ref}" is not a branch or commit name.`, true);
        const cfg = ready(repoPath);
        const found = latestCheck(repoPath, cause);
        if (!found) return text("No security check of this project looked for that yet. Start one with security_check.", true);
        const other = busy();
        if (other) return text(`${other.id} is still running, and both would use the same port. Wait for it.`, true);
        const job = jobs.run("prove_security_fix", repoPath, `prove ${ref}`, async (say) => {
          const report = await proveFix({ repoPath, cfg, compiler, say, found, cause, ref, base });
          const history = withTry(readHistory(repoPath), cause, report.proof!.verdict);
          writeHistory(repoPath, history);
          results.set(job.id, proofText(report, history.tries[cause].length, MAX_TRIES));
          return [saveReport(repoPath, report)];
        });
        return started(job);
      } catch (e) {
        return failed(e);
      }
    }
  );
}
