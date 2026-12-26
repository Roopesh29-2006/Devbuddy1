/**
 * What a proof compares the fix with. DevBuddy takes the folder's open commit as "before", which is
 * wrong when the fix branch itself is open: then there is nothing to compare. In that case the proof
 * runs from a temporary copy at the commit where the fix left the main branch. The person's folder
 * and branches are never changed.
 */

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { isSafeRef } from "./devbuddy.js";

export interface ProofBase {
  commit: string;
  /** For people: which commit "before" is, and why. */
  label: string;
}

const COPY_PREFIX = "ctx-base-";
/** A proof takes minutes; an older copy was left by a chat that closed during one. */
const STALE_MS = 6 * 3600_000;

function git(cwd: string, ...args: string[]): string | null {
  const r = spawnSync("git", args, { cwd, encoding: "utf-8", windowsHide: true });
  return r.status === 0 ? r.stdout.trim() : null;
}

function commitOf(cwd: string, ref: string): string | null {
  return git(cwd, "rev-parse", "--verify", "--quiet", "--end-of-options", `${ref}^{commit}`) || null;
}

/** The main branch under its usual names, the project's own setting first. */
function mainBranches(cwd: string): string[] {
  const remote = git(cwd, "symbolic-ref", "--quiet", "--short", "refs/remotes/origin/HEAD");
  const names = ["main", "master", "origin/main", "origin/master"];
  return remote ? [...new Set([remote.replace(/^origin\//, ""), remote, ...names])] : names;
}

/**
 * The commit to use as "before", or null when the open commit is the right one (and when git cannot
 * tell: DevBuddy then says what is wrong). Throws, with a message to show, when there is nothing to
 * compare with.
 */
export function proofBase(repoPath: string, ref: string, base?: string): ProofBase | null {
  if (!isSafeRef(ref)) return null; // proveArgs refuses it
  const open = commitOf(repoPath, "HEAD");
  const fix = commitOf(repoPath, ref);
  if (base !== undefined) {
    const chosen = isSafeRef(base) ? commitOf(repoPath, base) : null;
    if (!chosen) throw new Error(`base: cannot find the branch or commit "${base}" in this repository.`);
    if (chosen === fix) throw new Error(`base: "${base}" is the same commit as ${ref}; there is nothing to compare.`);
    return chosen === open ? null : { commit: chosen, label: `${chosen.slice(0, 7)} (${base})` };
  }
  if (!open || !fix) return null;
  // Without the fix in the open commit, the open commit is a true "before".
  if (git(repoPath, "merge-base", "--is-ancestor", fix, open) === null) return null;
  for (const name of mainBranches(repoPath)) {
    const left: string | null | undefined = commitOf(repoPath, name) && git(repoPath, "merge-base", fix, name)?.split(/\s+/)[0];
    if (left && left !== fix) return { commit: left, label: `${left.slice(0, 7)} (where ${ref} left ${name})` };
  }
  throw new Error(
    `The open commit already contains ${ref}, and so does the main branch, so there is no version without the fix to compare with. ` +
      "Pass `base`: the commit before the fix."
  );
}

/** Removes copies that a closed chat left behind; only ones this file made, and not a running proof's. */
function removeStaleCopies(repoPath: string): void {
  for (const line of (git(repoPath, "worktree", "list", "--porcelain") ?? "").split(/\r?\n/)) {
    if (!line.startsWith("worktree ")) continue;
    const dir = path.resolve(line.slice("worktree ".length));
    const parent = path.dirname(dir);
    if (!path.basename(parent).startsWith(COPY_PREFIX)) continue;
    const made = fs.statSync(parent, { throwIfNoEntry: false })?.birthtimeMs;
    if (made !== undefined && Date.now() - made > STALE_MS) removeCopy(repoPath, parent, dir);
  }
}

function removeCopy(repoPath: string, parent: string, dir: string): void {
  git(repoPath, "worktree", "remove", "--force", dir);
  try {
    fs.rmSync(parent, { recursive: true, force: true });
  } catch {
    // a program still has a file open; the next proof tries again
  }
  git(repoPath, "worktree", "prune");
}

/** A temporary copy of the project at `commit`; `cwd` is the folder in it that matches `repoPath`. */
export function copyAt(repoPath: string, commit: string): { cwd: string; remove: () => void } {
  removeStaleCopies(repoPath);
  const parent = fs.mkdtempSync(path.join(os.tmpdir(), COPY_PREFIX));
  const dir = path.join(parent, "app");
  const remove = () => removeCopy(repoPath, parent, dir);
  // A hooks folder that does not exist: the project's git hooks must not run for this copy.
  const hooks = `core.hooksPath=${path.join(parent, "no-hooks")}`;
  const made = git(repoPath, "-c", hooks, "worktree", "add", "--detach", dir, commit);
  const cwd = path.join(dir, git(repoPath, "rev-parse", "--show-prefix") ?? "");
  if (made === null || !fs.existsSync(cwd)) {
    remove();
    throw new Error(`Could not make a copy of commit ${commit.slice(0, 7)} to compare with.`);
  }
  return { cwd, remove };
}
