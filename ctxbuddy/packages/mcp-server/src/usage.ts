/**
 * What Claude Code used in the last two days, in all projects, from its own logs. They grow to
 * hundreds of megabytes, so each call reads only what was added since the one before.
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { loadPrices, requestCost, type Price, type Usage } from "./prices.js";
import { storeDir, writeWhole } from "./store.js";

const HOUR_MS = 3_600_000;
export const WINDOW_MS = 5 * HOUR_MS;
const KEPT_MS = 48 * HOUR_MS;
const CHUNK_BYTES = 4 * 1024 * 1024;
const NEW_LINE = 10;

/** Dollars at API list prices, or null when the price of the model is not known. */
type Request = [at: number, cost: number | null];

interface Kept {
  /** The costs below are right for these prices only. */
  prices: string;
  /** How many bytes of each log are read. */
  read: Record<string, number>;
  requests: Record<string, Request>;
}

export interface RecentUsage {
  /** Ordered by time. */
  requests: Request[];
  /** False when there was no time to read all logs. */
  complete: boolean;
}

export interface Spent {
  requests: number;
  cost: number;
  /** False when the price of a model is not known, so the real sum is higher. */
  exact: boolean;
}

/**
 * Claude plans count their limit in windows of five hours: one opens on the hour of the first
 * request, the next one with the first request after it. Returns the start of the window of `at`.
 */
export const windowStart = (at: number, previous: number): number =>
  at < previous + WINDOW_MS ? previous : Math.floor(at / HOUR_MS) * HOUR_MS;

/** The start of the window that is open now, or null. */
export function openWindow(requests: Request[], now: number): number | null {
  const start = requests.reduce((last, [at]) => windowStart(at, last), -Infinity);
  return now < start + WINDOW_MS ? start : null;
}

export function spentSince(requests: Request[], from: number): Spent {
  const sum: Spent = { requests: 0, cost: 0, exact: true };
  for (const [at, cost] of requests) {
    if (at < from) continue;
    sum.requests++;
    if (cost === null) sum.exact = false;
    else sum.cost += cost;
  }
  return sum;
}

export function startOfToday(now: number): number {
  return new Date(now).setHours(0, 0, 0, 0);
}

/** One line of a log, if it says what a request used. A request is logged several times; the last entry counts. */
function readEntry(line: string, prices: Record<string, Price>): [id: string, request: Request] | null {
  try {
    const { timestamp, message } = JSON.parse(line) as {
      timestamp?: string;
      message?: { id?: string; model?: string; usage?: Usage };
    };
    const at = Date.parse(timestamp ?? "");
    if (!message?.id || !message.usage || !message.model || message.model === "<synthetic>" || Number.isNaN(at)) return null;
    return [message.id.slice(-16), [at, requestCost(message.model, message.usage, prices)]];
  } catch {
    return null;
  }
}

/** Hands over every complete line with a usage entry, and returns how far it came and whether time ran out. */
function readNew(file: string, from: number, size: number, stopAt: number, onLine: (line: string) => void): { at: number; stopped: boolean } {
  const fd = fs.openSync(file, "r");
  const buffer = Buffer.allocUnsafe(Math.min(CHUNK_BYTES, size - from));
  try {
    let at = from;
    while (at < size) {
      if (performance.now() > stopAt) return { at, stopped: true };
      const n = fs.readSync(fd, buffer, 0, buffer.length, at);
      const last = n > 0 ? buffer.lastIndexOf(NEW_LINE, n - 1) : -1;
      if (last < 0) {
        if (n < CHUNK_BYTES) break; // the last line is still being written
        at += n; // an image or the like; no usage entry is this long
        continue;
      }
      const lines = buffer.subarray(0, last + 1);
      // Most of a log is the output of tools, so searching the bytes is much faster than reading every line.
      for (let hit = lines.indexOf('"usage"'); hit >= 0; ) {
        const end = lines.indexOf(NEW_LINE, hit);
        onLine(lines.toString("utf-8", lines.lastIndexOf(NEW_LINE, hit) + 1, end));
        hit = lines.indexOf('"usage"', end);
      }
      at += last + 1;
    }
    return { at, stopped: false };
  } finally {
    fs.closeSync(fd);
  }
}

function readKept(file: string, prices: string): Kept {
  try {
    const kept = JSON.parse(fs.readFileSync(file, "utf-8")) as Kept;
    if (kept.prices === prices && kept.read && kept.requests) return kept;
  } catch {
    // the first time, or damaged: read the logs again
  }
  return { prices, read: {}, requests: {} };
}

/** `timeLimit` in milliseconds; what is left then is read by the next call. */
export async function recentUsage(options: { now?: number; home?: string; timeLimit?: number } = {}): Promise<RecentUsage> {
  const since = (options.now ?? Date.now()) - KEPT_MS;
  const stopAt = performance.now() + (options.timeLimit ?? Infinity);
  const prices = loadPrices();
  const keptFile = path.join(storeDir(), "cache", "usage.json");
  const kept = readKept(keptFile, JSON.stringify(prices));

  const root = path.join(options.home ?? os.homedir(), ".claude", "projects");
  const read: Kept["read"] = {};
  let complete = true;
  let changed = false;
  for (const entry of fs.existsSync(root) ? fs.readdirSync(root, { withFileTypes: true, recursive: true }) : []) {
    if (!entry.isFile() || !entry.name.endsWith(".jsonl")) continue;
    // `parentPath` came with Node 20.12.
    const file = path.join(entry.parentPath ?? (entry as { path?: string }).path ?? root, entry.name);
    const name = path.relative(root, file);
    if (name in kept.read) read[name] = kept.read[name];
    try {
      const { size, mtimeMs } = fs.statSync(file);
      const from = (read[name] ?? 0) <= size ? read[name] ?? 0 : 0; // a shorter file was written anew
      if (mtimeMs < since || from === size) continue;
      const { at, stopped } = readNew(file, from, size, stopAt, (line) => {
        const found = readEntry(line, prices);
        if (found && found[1][0] >= since) kept.requests[found[0]] = found[1];
      });
      read[name] = at;
      changed ||= at !== from;
      if (stopped) complete = false;
    } catch {
      // deleted or locked right now
    }
  }
  const recent = Object.entries(kept.requests).filter(([, [at]]) => at >= since);
  if (changed) {
    await writeWhole(keptFile, JSON.stringify({ ...kept, read, requests: Object.fromEntries(recent) })).catch(() => undefined);
  }
  return { requests: recent.map(([, r]) => r).sort((a, b) => a[0] - b[0]), complete };
}
