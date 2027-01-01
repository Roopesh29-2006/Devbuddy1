/** The audit for the dashboard's server: in a program of its own, because counting takes seconds. */
import { execFile } from "node:child_process";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import type { AuditData, Totals } from "./audit.js";

export type AuditAnswer = Omit<AuditData, "chats"> & { total: Totals };

const CLI = fileURLToPath(new URL("./cli.js", import.meta.url));
const KEPT_MS = 10 * 60_000;
const kept = new Map<string, { at: number; answer: Promise<AuditAnswer> }>();

export function readAudit(repo: string, days: number): Promise<AuditAnswer> {
  const key = `${days} ${repo}`;
  const old = kept.get(key);
  if (old && Date.now() - old.at < KEPT_MS) return old.answer;
  const answer = promisify(execFile)(process.execPath, [CLI, "audit", repo, "--days", String(days), "--json"], { maxBuffer: 1 << 26, timeout: 120_000, windowsHide: true }).then(
    ({ stdout }) => {
      const { chats: _chats, ...rest } = JSON.parse(stdout) as AuditData & { total: Totals };
      return rest;
    }
  );
  answer.catch(() => kept.delete(key));
  kept.set(key, { at: Date.now(), answer });
  return answer;
}
