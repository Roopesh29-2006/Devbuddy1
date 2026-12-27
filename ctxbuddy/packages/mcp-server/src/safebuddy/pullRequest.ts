/**
 * The check on a pull request: does it open a hole that was not there before? Both versions are attacked in the same
 * way, with the settings of the version before, so a pull request cannot switch its own check off. Code decides.
 */
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import type { ContextCompiler } from "@ctx-compile/compiler";
import type { SecurityFinding, SecurityReport } from "@ctx-compile/contract";
import { copyAt } from "../proofBase.js";
import { withoutNames } from "./access.js";
import { NOT_COVERED, commitOf, runCheck } from "./check.js";
import { hideKeys } from "./code/keys.js";
import { libraryOf, lookAtCode, ofCode, type CodeLook } from "./code/look.js";
import { CONFIG_NAME, mayAskPublicList, readSafeConfig, type SafeConfig } from "./config.js";
import { folderInRepo } from "./sarif.js";

export { mayAttack } from "./approval.js";
export { PULL_MARKER, pullText } from "./pullText.js";
export { folderInRepo, toSarif } from "./sarif.js";

export type PullVerdict = "BLOCKED" | "NO NEW HOLE" | "NOT CHECKED";

export interface Pull {
  repoPath: string;
  /** Where the pull request left the main branch, and what it would bring in. */
  base: string;
  head: string;
  /** Of the version before; absent when that has no safebuddy.yml. */
  cfg?: SafeConfig;
  /** May names of libraries be sent to the public list? */
  libraries: boolean;
  /** Why the app must not or cannot be attacked, although it should be. */
  problem?: string;
  notes: string[];
}

export interface PullCheck {
  verdict: PullVerdict;
  base: string;
  head: string;
  /** False: only keys and libraries were compared. */
  attacked: boolean;
  problem?: string;
  /** Proven on the new version, and not there before. */
  opened: SecurityFinding[];
  /** Proven on the new version; the version before could not be tested for it. */
  maybeOld: SecurityFinding[];
  /** New, and a person has to look at them. */
  possible: SecurityFinding[];
  closed: SecurityFinding[];
  /** Tested on the version before, but not possible any more. */
  lost: SecurityFinding[];
  /** Already open before. Only counted: pull requests are often public. */
  stillOpen: number;
  checks: number;
  notChecked: number;
  notCovered: string[];
  notes: string[];
}

function git(cwd: string, ...args: string[]): string | null {
  const r = spawnSync("git", args, { cwd, encoding: "utf-8", windowsHide: true });
  return r.status === 0 ? r.stdout.trim() : null;
}

export function openPull(repoPath: string, baseRef: string, headRef = "HEAD"): Pull {
  const head = commitOf(repoPath, headRef);
  const base = git(repoPath, "merge-base", commitOf(repoPath, baseRef), head)?.split(/\s+/)[0];
  if (!base) throw new Error(`${headRef} and ${baseRef} have no common commit here. On GitHub, check out the whole history with fetch-depth: 0.`);
  if (base === head) throw new Error(`${headRef} brings nothing new to ${baseRef}.`);
  const changed = new Set((git(repoPath, "-c", "core.quotePath=false", "diff", "--name-only", "--no-renames", base, head) ?? "").split("\n"));
  const folder = folderInRepo(repoPath);
  /** Those of the project's own settings files that the change touches. */
  const touched = (...files: string[]) => files.filter((f) => changed.has(path.posix.normalize(`${folder}${f.replaceAll("\\", "/")}`)));
  const pull: Pull = { repoPath, base, head, libraries: true, notes: [] };
  const copy = copyAt(repoPath, base);
  try {
    pull.libraries = mayAskPublicList(copy.cwd);
    if (fs.existsSync(path.join(copy.cwd, CONFIG_NAME))) {
      const cfg = readSafeConfig(copy.cwd);
      const settings = touched(CONFIG_NAME, path.relative(copy.cwd, cfg.app.file));
      if (settings.length > 0) pull.notes.push(`This pull request changes ${settings.join(" and ")}. The check used the settings from before; a person should look at what the new ones allow.`);
      const here = (p: string) => path.join(repoPath, path.relative(copy.cwd, p));
      pull.cfg = { ...cfg, file: here(cfg.file), app: { ...cfg.app, file: here(cfg.app.file), appDir: here(cfg.app.appDir) } };
    } else {
      pull.notes.push(`The app itself was not attacked: the version before has no ${CONFIG_NAME}.${touched(CONFIG_NAME).length > 0 ? " This pull request adds it; it counts from the next one on." : ""}`);
    }
  } catch (e) {
    pull.problem = (e as Error).message.replaceAll(copy.cwd + path.sep, "");
  } finally {
    copy.remove();
  }
  return pull;
}

/** The same hole in two versions, also when a parameter got another name or a library moved to another list. */
const sameHole = (f: SecurityFinding): string => `${f.check} ${f.check === "old-library" ? libraryOf(f) : withoutNames(f.page)}`;

export type Compared = Pick<PullCheck, "opened" | "maybeOld" | "possible" | "closed" | "lost" | "stillOpen">;

/** `before` is null when that version could not be tested. */
export function compareFindings(before: SecurityFinding[] | null, after: SecurityFinding[]): Compared {
  const out: Compared = { opened: [], maybeOld: [], possible: [], closed: [], lost: [], stillOpen: 0 };
  const results = (all: SecurityFinding[]) => {
    const by = new Map<string, Set<string>>();
    for (const f of all) by.set(sameHole(f), (by.get(sameHole(f)) ?? new Set()).add(f.result));
    return by;
  };
  const [old, now] = [results(before ?? []), results(after)];
  for (const f of after) {
    const was = old.get(sameHole(f));
    if (f.result === "HOLE PROVEN") {
      if (was?.has("HOLE PROVEN")) out.stillOpen++;
      else if (before === null || was?.has("NOT CHECKED")) out.maybeOld.push(f);
      else out.opened.push(f);
    } else if (f.result === "POSSIBLE") {
      if (before !== null && !was?.has("POSSIBLE") && !was?.has("HOLE PROVEN")) out.possible.push(f);
    } else if (f.result === "NOT CHECKED" && (was?.has("SAFE") || was?.has("HOLE PROVEN"))) out.lost.push(f);
  }
  // A list of libraries that nobody can read any more closes nothing.
  const unread = after.some((f) => f.check === "old-library" && f.result === "NOT CHECKED");
  for (const f of before ?? []) {
    if (f.result !== "HOLE PROVEN" || (f.check === "old-library" && unread)) continue;
    const is = now.get(sameHole(f));
    if (!is || (!is.has("HOLE PROVEN") && !is.has("NOT CHECKED") && !is.has("POSSIBLE"))) out.closed.push(f);
  }
  return out;
}

/** A key counts by its value: one more in a file that already had one is new, and one that only moved is not. */
export function compareKeys(before: CodeLook, after: CodeLook): Compared {
  const isKey = (f: SecurityFinding) => f.check === "leaked-key";
  const known = new Set(before.keys.map((k) => k.value));
  const out = compareFindings(before.findings.filter((f) => isKey(f) && f.result !== "HOLE PROVEN"), after.findings.filter((f) => isKey(f) && f.result !== "HOLE PROVEN"));
  for (const f of after.findings.filter((x) => isKey(x) && x.result === "HOLE PROVEN")) {
    const [fresh] = after.keys.filter((k) => k.file === f.file && k.sure && !known.has(k.value));
    if (fresh) out.opened.push({ ...f, line: fresh.line, reason: `${fresh.kind} in line ${fresh.line} is new. Everybody who can read this code can use it` });
    else out.stillOpen++;
  }
  const now = new Set(after.keys.map((k) => k.value));
  out.closed.push(...before.findings.filter((f) => isKey(f) && f.result === "HOLE PROVEN" && before.keys.filter((k) => k.file === f.file && k.sure).every((k) => !now.has(k.value))));
  return out;
}

/** Attacks both versions, unless `pull.problem` says why not. Whoever calls this has asked `mayAttack` first. */
export async function checkPull(pull: Pull, o: { compiler: ContextCompiler; say: (line: string) => void }): Promise<PullCheck> {
  const { repoPath, cfg } = pull;
  o.say("Looking for new keys and libraries");
  const look = (commit: string) => lookAtCode({ repoPath, commit, askPublicList: pull.libraries, history: true });
  const [codeBefore, codeAfter] = await Promise.all([look(pull.base), look(pull.head)]);

  let problem = pull.problem;
  const notes = [...pull.notes];
  let before: SecurityReport | null = null;
  let after: SecurityReport | null = null;
  if (cfg && !problem) {
    // Everybody can read the log of a public repository, so it does not say where the old holes are.
    const said = (which: string) => (l: string) => o.say(`${which}: ${l.replace(/, \d+ proven holes$/, "")}`);
    const run = { repoPath, cfg, compiler: o.compiler };
    before = await runCheck({ ...run, ref: pull.base, code: codeBefore, say: said("Before") }).catch((e: Error) => {
      notes.push(`The version before could not be tested, so nobody knows whether its holes are new: ${hideKeys(e.message)}`);
      return null;
    });
    after = await runCheck({ ...run, ref: pull.head, code: codeAfter, access: before?.access, say: said("New") }).catch((e: Error) => {
      problem = `the new version could not be tested: ${hideKeys(e.message)}`;
      return null;
    });
  }

  const running = after ? compareFindings(before ? before.findings.filter((f) => !ofCode(f)) : null, after.findings.filter((f) => !ofCode(f))) : null;
  const others = (l: CodeLook) => l.findings.filter((f) => ofCode(f) && f.check !== "leaked-key");
  const parts = [...(running ? [running] : []), compareKeys(codeBefore, codeAfter), compareFindings(others(codeBefore), others(codeAfter))];
  const all = <K extends "opened" | "maybeOld" | "possible" | "closed" | "lost">(k: K) => parts.flatMap((p) => p[k]);
  const findings = after?.findings ?? codeAfter.findings;
  const [opened, maybeOld] = [all("opened"), all("maybeOld")];
  return {
    // A hole is a hole, also when the rest could not be tested.
    verdict: opened.length + maybeOld.length > 0 ? "BLOCKED" : problem ? "NOT CHECKED" : "NO NEW HOLE",
    base: pull.base,
    head: pull.head,
    attacked: after !== null,
    ...(problem ? { problem } : {}),
    opened,
    maybeOld,
    possible: all("possible"),
    closed: all("closed"),
    lost: all("lost"),
    stillOpen: parts.reduce((n, p) => n + p.stillOpen, 0),
    checks: findings.length,
    notChecked: findings.filter((f) => f.result === "NOT CHECKED").length,
    notCovered: NOT_COVERED,
    notes,
  };
}
