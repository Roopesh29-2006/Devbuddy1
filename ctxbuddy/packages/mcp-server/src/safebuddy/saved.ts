/** What the dashboard shows of a project: the saved results. This only reads: no folder is made and nothing is started. */
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { securityReportSchema, type SecurityFinding, type SecurityReport } from "@ctx-compile/contract";
import { cliCommand, PERF_DIR } from "../devbuddy.js";
import { ofCode } from "./code/look.js";
import { CONFIG_NAME } from "./config.js";
import { readHistory, type HoleRecord } from "./history.js";
import { CHECK_NAMES } from "./names.js";

type When = Pick<SecurityReport, "createdAt" | "commit">;

export interface SecurityOverview {
  repoPath: string;
  /** How SafeBuddy is started in a terminal of this computer. */
  command: string;
  /** False: there is no safebuddy.yml yet, so the app cannot be attacked. */
  configured: boolean;
  /** The version that is open in the folder now. The last check can be of an older one. */
  openCommit: string | null;
  /** The last full check, which attacked the app. */
  attacked: (When & { pages: number }) | null;
  /** The last look at only the code, when nothing newer looked at it. */
  read: When | null;
  /** The newest result of everything. */
  findings: SecurityFinding[];
  /** Pages where the code does not say who may use them. */
  unclear: string[];
  notCovered: string[];
  notes: string[];
  holes: HoleRecord[];
  /** Newest first. */
  fixes: Array<NonNullable<SecurityReport["proof"]> & When & { notes: string[] }>;
  names: typeof CHECK_NAMES;
}

const MAX_FIXES = 50;
const MAX_BYTES = 20 * 1024 * 1024;

/** `check-20261226T101500.json`: the time in the name puts them in order. */
const timeIn = (name: string) => name.replace(/^\w+-/, "");

function read(file: string): SecurityReport | null {
  try {
    if (fs.statSync(file).size > MAX_BYTES) return null;
    const r = securityReportSchema.safeParse(JSON.parse(fs.readFileSync(file, "utf-8")));
    return r.success ? r.data : null;
  } catch {
    return null; // half-written, or edited by hand
  }
}

/** The saved reports of these kinds, newest first. Each is read only when somebody asks for it. */
export function* savedReports(repoPath: string, kinds: Array<"check" | "code" | "proof">): Generator<SecurityReport> {
  const dir = path.join(repoPath, PERF_DIR, "security");
  let names: string[];
  try {
    names = fs.readdirSync(dir).filter((n) => n.endsWith(".json") && kinds.some((k) => n.startsWith(`${k}-`)));
  } catch {
    return; // nothing was ever saved here
  }
  for (const name of names.sort((a, b) => timeIn(b).localeCompare(timeIn(a)))) {
    const report = read(path.join(dir, name));
    if (report) yield report;
  }
}

const when = ({ createdAt, commit }: When): When => ({ createdAt, commit });

export function readSecurity(repoPath: string): SecurityOverview {
  const first = (kind: "check" | "code"): SecurityReport | null => {
    for (const r of savedReports(repoPath, [kind])) return r;
    return null;
  };
  const full = first("check");
  const code = first("code");
  const newer = code && (!full || code.createdAt > full.createdAt) ? code : null;
  const fixes: SecurityOverview["fixes"] = [];
  for (const r of savedReports(repoPath, ["proof"])) {
    if (r.proof) fixes.push({ ...r.proof, ...when(r), notes: r.notes });
    if (fixes.length === MAX_FIXES) break;
  }
  const git = spawnSync("git", ["rev-parse", "--verify", "--quiet", "HEAD"], { cwd: repoPath, encoding: "utf-8", windowsHide: true });
  return {
    repoPath,
    command: cliCommand("safebuddy"),
    configured: fs.existsSync(path.join(repoPath, CONFIG_NAME)),
    openCommit: git.status === 0 ? git.stdout.trim() : null,
    attacked: full ? { ...when(full), pages: full.access.length } : null,
    read: newer ? when(newer) : null,
    // For what is read from the code, a look at only the code has the newer answer.
    findings: [...(full?.findings ?? []).filter((f) => !newer || !ofCode(f)), ...(newer?.findings ?? [])],
    unclear: (full?.access ?? []).filter((a) => !a.sure).map((a) => a.page),
    notCovered: (full ?? newer)?.notCovered ?? [],
    notes: [...new Set([...(full?.notes ?? []), ...(newer?.notes ?? [])])],
    holes: readHistory(repoPath).holes,
    fixes,
    names: CHECK_NAMES,
  };
}
