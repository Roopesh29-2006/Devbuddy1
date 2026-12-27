import fs from "node:fs";
import path from "node:path";
import { SECURITY_RESULTS, SEVERITIES, type SecurityFinding, type SecurityReport } from "@ctx-compile/contract";
import { ensurePerfDir } from "../devbuddy.js";
import type { History } from "./history.js";
import { savedReports } from "./saved.js";

export function saveReport(repoPath: string, report: SecurityReport): string {
  const file = path.join(ensurePerfDir(repoPath, "security"), `${report.runId}.json`);
  fs.writeFileSync(file, `${JSON.stringify(report, null, 2)}\n`, "utf-8");
  return path.relative(repoPath, file);
}

/** The newest check, or null. With a cause: the newest one that looked for holes of that kind. */
export function latestCheck(repoPath: string, cause?: string): SecurityReport | null {
  const kind = cause?.split(":")[0];
  for (const r of savedReports(repoPath, ["check", "code"])) {
    if (!kind || r.findings.some((x) => x.cause.split(":")[0] === kind)) return r;
  }
  return null;
}

const RANK = { high: 0, medium: 1, low: 2 };
const rank = (f: SecurityFinding) => RANK[f.severity ?? "high"];
const label = (f: SecurityFinding) => `[${f.severity ?? "high"}]`;

/** A missing header must not look like stolen data, so the number is split up. */
function bySeverity(findings: SecurityFinding[]): string {
  const holes = findings.filter((f) => f.result === "HOLE PROVEN");
  const parts = SEVERITIES.map((s) => [holes.filter((f) => (f.severity ?? "high") === s).length, s] as const).filter(([n]) => n > 0);
  return parts.length > 0 ? ` (${parts.map(([n, s]) => `${n} ${s}`).join(", ")})` : "";
}

/** Proven holes by cause: the worst first, then those with the most pages. */
export function causesOf(findings: SecurityFinding[]): Array<{ cause: string; holes: SecurityFinding[] }> {
  const by = new Map<string, SecurityFinding[]>();
  for (const f of findings) if (f.result === "HOLE PROVEN") by.set(f.cause, [...(by.get(f.cause) ?? []), f]);
  return [...by].map(([cause, holes]) => ({ cause, holes: holes.sort((a, b) => rank(a) - rank(b)) })).sort((a, b) => rank(a.holes[0]) - rank(b.holes[0]) || b.holes.length - a.holes.length);
}

const place = (f: SecurityFinding) => (f.file && f.line ? ` (${f.file}:${f.line})` : "");
/** Findings about one page have the method in front: `GET /orders`. */
const isPage = (f: SecurityFinding) => /^[A-Z]+ \//.test(f.page);

const SHOWN = 5;
const some = (items: string[]) => (items.length > SHOWN ? `${items.slice(0, SHOWN).join(", ")} and ${items.length - SHOWN} more` : items.join(", "));

/** One line for each reason with its pages. A large app has hundreds; the saved report has them all. */
function byReason(findings: SecurityFinding[]): string[] {
  const by = new Map<string, string[]>();
  for (const f of findings) by.set(f.reason, [...(by.get(f.reason) ?? []), `${f.page} (${f.check})`]);
  return [...by].sort((a, b) => b[1].length - a[1].length).map(([reason, pages]) => `- ${pages.length} x ${reason}: ${some(pages)}`);
}

export function reportText(report: SecurityReport, history?: History): string {
  const { findings } = report;
  const lines = [
    `SafeBuddy checked commit ${report.commit.slice(0, 7)}: ${report.access.length} pages, ${findings.length} checks.`,
    SECURITY_RESULTS.map((r) => `${r}: ${findings.filter((f) => f.result === r).length}${r === "HOLE PROVEN" ? bySeverity(findings) : ""}`).join(" | "),
  ];
  const causes = causesOf(findings);
  if (causes.length > 0) {
    lines.push("", `Proven holes, by cause. Get the fix packet of one with security_fix_packet:`);
    for (const { cause, holes } of causes) {
      lines.push(`- ${cause}`);
      for (const f of holes) {
        const h = history?.holes.find((x) => x.id === f.id);
        const past = h?.state === "accepted" ? ` [accepted: ${h.acceptedBecause}]` : h && h.cameBack > 0 ? " [CAME BACK after it was closed]" : "";
        lines.push(`    ${label(f)} ${f.page}${place(f)}: ${f.reason}. Hole ${f.id}${past}`);
      }
    }
  } else lines.push("", "No hole was proven. That covers only the checks below; it does not mean that the app is safe.");
  const list = (result: SecurityFinding["result"], title: string) => {
    const mine = findings.filter((f) => f.result === result);
    const past = (f: SecurityFinding) => {
      const h = history?.holes.find((x) => x.id === f.id);
      return h?.state === "accepted" ? ` [accepted: ${h.acceptedBecause}]` : "";
    };
    const shown = mine.sort((a, b) => rank(a) - rank(b));
    if (mine.length > 0) lines.push("", title, ...shown.map((f) => `- ${f.severity ? `${label(f)} ` : ""}${f.page}, ${f.check}: ${f.reason}. Id ${f.id}${past(f)}`));
  };
  list("POSSIBLE", "Possible holes, for a person to judge:");
  const fine = findings.filter((f) => f.result === "SAFE" && !isPage(f));
  if (fine.length > 0) lines.push("", "Fine, for the project as a whole:", ...fine.map((f) => `- ${f.page}, ${f.check}: ${f.reason}`));
  const open = findings.filter((f) => f.result === "NOT CHECKED");
  if (open.length > 0) lines.push("", "Not checked (every page is in the saved report):", ...byReason(open));
  const unclear = report.access.filter((a) => !a.sure);
  if (unclear.length > 0) lines.push("", "Ask the person who may use these pages (the code does not say):", `- ${some(unclear.map((a) => a.page))}`);
  lines.push("", "Not covered by this version yet:", ...report.notCovered.map((n) => `- ${n}`));
  if (report.notes.length > 0) lines.push("", ...report.notes);
  return lines.join("\n");
}

export function proofText(report: SecurityReport, tries: number, max: number): string {
  const p = report.proof;
  if (!p) return "This report holds no proof.";
  const next = {
    CLOSED: "Run security_check on the fixed version when all causes are done: a fix can open a new hole.",
    "STILL OPEN": "Fix the cause, not the one request that was shown.",
    "BROKE SOMETHING": "Keep the hole closed, and give normal users back what they had.",
    "NOT PROVEN": "Read the reason; do not call this fixed.",
  }[p.verdict];
  const stop = p.verdict !== "CLOSED" && tries >= max ? `This was try ${tries} of ${max}. Stop here and show the person what was tried.` : next;
  return [`${p.verdict}: ${p.ref}, ${p.cause}`, ...p.reasons.map((r) => `- ${r}`), `Project tests: ${p.tests}`, ...report.notes, "", stop].join("\n");
}
