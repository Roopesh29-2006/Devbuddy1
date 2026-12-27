import fs from "node:fs";
import path from "node:path";
import { cliCommand, ensurePerfDir, PERF_DIR } from "../devbuddy.js";
import { approvalKey, type SafeConfig } from "./config.js";

/** Not the load-test approval: being allowed to measure an app is not being allowed to attack it. */
export const SECURITY_APPROVAL_FILE = path.join(PERF_DIR, "security-approval.json");
const MAX_HOURS = 72;

export function askForSecurityApproval(repoPath: string): string {
  return `Ask the person to run this in their own terminal: \`${cliCommand(`safebuddy approve "${path.resolve(repoPath)}"`)}\``;
}

/** Null when a person allowed this run; otherwise why not, and what they have to run. */
export function checkSecurityApproval(repoPath: string, cfg: SafeConfig, now = new Date()): string | null {
  const ask = askForSecurityApproval(repoPath);
  let saved: { key?: unknown; expiresAt?: unknown };
  try {
    saved = JSON.parse(fs.readFileSync(path.join(repoPath, SECURITY_APPROVAL_FILE), "utf-8")) ?? {};
  } catch {
    return `A person has to allow attacks on this app first. ${ask}`;
  }
  // An unreadable date is NaN, and every comparison with NaN is false: ask again.
  if (!(Date.parse(String(saved.expiresAt)) > now.getTime())) return `The approval has expired. ${ask}`;
  if (saved.key !== approvalKey(cfg)) return `The start command, test database or environment changed since the approval. ${ask}`;
  return null;
}

/**
 * The same question for a pull request. GitHub's computers are made new for each run and thrown away afterwards, and
 * nobody is there to answer, so a person allows it once, in the safebuddy.yml of the main branch.
 */
export function mayAttack(repoPath: string, cfg: SafeConfig, env: NodeJS.ProcessEnv = process.env): string | null {
  if (env.GITHUB_ACTIONS !== "true") return checkSecurityApproval(repoPath, cfg);
  if (env.RUNNER_ENVIRONMENT !== "github-hosted") return "On GitHub, SafeBuddy attacks only on the computers that GitHub provides, never on your own runner.";
  return cfg.onGitHub ? null : "Nobody allowed the attacks on GitHub yet. A person can do that with `onGitHub: true` in the safebuddy.yml of the main branch.";
}

export function writeSecurityApproval(repoPath: string, cfg: SafeConfig, hours: number, now = new Date()): string {
  if (!(hours > 0 && hours <= MAX_HOURS)) throw new Error(`hours must be more than 0 and at most ${MAX_HOURS}`);
  const expiresAt = new Date(now.getTime() + hours * 3600_000).toISOString();
  ensurePerfDir(repoPath);
  fs.writeFileSync(
    path.join(repoPath, SECURITY_APPROVAL_FILE),
    `${JSON.stringify({ key: approvalKey(cfg), expiresAt, createdAt: now.toISOString() }, null, 2)}\n`,
    "utf-8"
  );
  return expiresAt;
}
