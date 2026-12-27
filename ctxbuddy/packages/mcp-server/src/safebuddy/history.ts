/** What became of each hole over time. A hole keeps its id, so a closed one that opens again is noticed. */
import fs from "node:fs";
import path from "node:path";
import type { FixVerdict, SecurityReport } from "@ctx-compile/contract";
import { ensurePerfDir, PERF_DIR } from "../devbuddy.js";

export interface HoleRecord {
  id: string;
  check: string;
  page: string;
  state: "open" | "closed" | "accepted";
  firstSeen: string;
  lastSeen: string;
  /** How often it was closed and opened again. */
  cameBack: number;
  /** Only a person can accept a hole, and has to say why. */
  acceptedBecause?: string;
}

export interface History {
  holes: HoleRecord[];
  /** Verdicts since the cause was last found open, newest last. */
  tries: Record<string, FixVerdict[]>;
}

export const MAX_TRIES = 3;

const NAME = "history.json";

export function readHistory(repoPath: string): History {
  try {
    const h = JSON.parse(fs.readFileSync(path.join(repoPath, PERF_DIR, "security", NAME), "utf-8")) as Partial<History>;
    return { holes: h.holes ?? [], tries: h.tries ?? {} };
  } catch {
    return { holes: [], tries: {} };
  }
}

export function writeHistory(repoPath: string, h: History): void {
  fs.writeFileSync(path.join(ensurePerfDir(repoPath, "security"), NAME), `${JSON.stringify(h, null, 2)}\n`, "utf-8");
}

/** Adds a full check. A hole that was not tested this time keeps its state. */
export function withReport(old: History, report: SecurityReport): History {
  const holes = new Map(old.holes.map((h) => [h.id, { ...h }]));
  for (const f of report.findings) {
    const known = holes.get(f.id);
    if (f.result === "HOLE PROVEN") {
      if (!known) {
        holes.set(f.id, { id: f.id, check: f.check, page: f.page, state: "open", firstSeen: report.createdAt, lastSeen: report.createdAt, cameBack: 0 });
        continue;
      }
      if (known.state === "closed") {
        known.cameBack++;
        known.state = "open";
      }
      known.lastSeen = report.createdAt;
    } else if (known?.state === "open" && (f.result === "SAFE" || f.result === "DOESN'T APPLY")) known.state = "closed";
  }
  // Keys and libraries are listed only where there is a problem: one that is no longer listed is gone.
  for (const check of ["leaked-key", "old-library"]) {
    const mine = report.findings.filter((f) => f.check === check);
    if (mine.length === 0 || mine.some((f) => f.result === "NOT CHECKED")) continue;
    for (const h of holes.values()) if (h.check === check && h.state === "open" && !mine.some((f) => f.id === h.id)) h.state = "closed";
  }
  return { ...old, holes: [...holes.values()] };
}

export function withTry(old: History, cause: string, verdict: FixVerdict): History {
  return { ...old, tries: { ...old.tries, [cause]: verdict === "CLOSED" ? [] : [...(old.tries[cause] ?? []), verdict] } };
}

/** The person's decision to live with a hole. */
export function accept(repoPath: string, id: string, why: string, report?: SecurityReport | null): HoleRecord {
  if (!why.trim()) throw new Error("Say why this hole is accepted.");
  const h = readHistory(repoPath);
  let hole = h.holes.find((x) => x.id === id);
  const possible = report?.findings.find((f) => f.id === id && f.result === "POSSIBLE");
  if (!hole && possible && report) {
    hole = { id, check: possible.check, page: possible.page, state: "accepted", firstSeen: report.createdAt, lastSeen: report.createdAt, cameBack: 0 };
    h.holes.push(hole);
  }
  if (!hole) throw new Error(`No hole with the id ${id}. Known: ${h.holes.map((x) => x.id).join(", ") || "none"}.`);
  hole.state = "accepted";
  hole.acceptedBecause = why.trim();
  writeHistory(repoPath, h);
  return hole;
}
