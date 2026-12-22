import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { compressOutput, type OutputFilter } from "@ctx-compile/compiler/output";
import { ownFilters } from "./filters.js";
import { loadPrices, PRICES_AS_OF, pricesFile, requestCost, type Usage } from "./prices.js";
import { readJsonLines, readSavings } from "./store.js";
import { openWindow, recentUsage, spentSince, startOfToday, WINDOW_MS, windowStart, type Spent } from "./usage.js";
import { wrapScript } from "./wrapScript.js";

const DAY_MS = 86_400_000;
/** Shorter results are not worth a line in the report. */
const LARGE_TOKENS = 1500;
const MAX_ROWS = 6;

interface Block {
  type?: string;
  id?: string;
  name?: string;
  input?: Record<string, unknown>;
  tool_use_id?: string;
  content?: string | Array<{ type?: string; text?: string }>;
  text?: string;
}

interface LogEntry {
  timestamp?: string;
  requestId?: string;
  sessionId?: string;
  isSidechain?: boolean;
  message?: { id?: string; role?: string; model?: string; usage?: Usage; content?: string | Block[] };
}

export interface Tally {
  requests: number;
  newInput: number;
  cachedInput: number;
  output: number;
  /** US dollars at API list prices; null when a model's price is not known. */
  cost: number | null;
}

export type Period = "day" | "week" | "month";

export interface UsageRow extends Tally {
  /** The day, the Monday of the week, or the month (2026-12). */
  day: string;
  model: string;
}

export interface SessionRow {
  id: string;
  startedAt: string;
  /** The first thing the user asked. */
  title: string;
  main: Tally;
  helpers: Tally;
}

export interface SavingRow {
  kind: string;
  runs: number;
  before: number;
  after: number;
}

export interface ReportData {
  repoPath: string;
  days: number;
  savings: SavingRow[];
  usage: UsageRow[];
  sessions: SessionRow[];
  total: Tally;
  helpers: Tally;
  /** Outputs that CTXbuddy could have shortened but did not. `after` is an estimate. */
  missed: SavingRow[];
  /** The largest results that were read in full, by tool or command. */
  large: Array<{ what: string; count: number; tokens: number }>;
  pricesAsOf: string;
  pricesFile: string;
}

function startOf(timestamp: string, by: Period): string {
  if (by === "month") return timestamp.slice(0, 7);
  const day = new Date(`${timestamp.slice(0, 10)}T00:00:00Z`);
  if (by === "week") day.setUTCDate(day.getUTCDate() - ((day.getUTCDay() + 6) % 7));
  return day.toISOString().slice(0, 10);
}

const zero = (): Tally => ({ requests: 0, newInput: 0, cachedInput: 0, output: 0, cost: 0 });

function addTo(t: Tally, u: Usage, cost: number | null): void {
  t.requests++;
  t.newInput += (u.input_tokens ?? 0) + (u.cache_creation_input_tokens ?? 0);
  t.cachedInput += u.cache_read_input_tokens ?? 0;
  t.output += u.output_tokens ?? 0;
  t.cost = t.cost === null || cost === null ? null : t.cost + cost;
}

export function claudeLogDir(repo: string, home = os.homedir()): string {
  const name = path.resolve(repo).replace(/[^a-zA-Z0-9]/g, "-");
  return path.join(home, ".claude", "projects", name);
}

async function logFiles(dir: string, since: number): Promise<string[]> {
  const entries = await fs
    .readdir(dir, { withFileTypes: true, recursive: true })
    .catch(() => []);
  const files: string[] = [];
  for (const e of entries) {
    if (!e.isFile() || !e.name.endsWith(".jsonl")) continue;
    // `parentPath` came with Node 20.12.
    const file = path.join(e.parentPath ?? (e as { path?: string }).path ?? dir, e.name);
    if ((await fs.stat(file)).mtimeMs >= since) files.push(file);
  }
  return files;
}

const blocks = (e: LogEntry): Block[] => (Array.isArray(e.message?.content) ? e.message.content : []);

const resultText = (b: Block): string =>
  typeof b.content === "string" ? b.content : (b.content ?? []).map((c) => c.text ?? "").join("\n");

/** What the user typed, without the notes the app puts around it. */
function userText(e: LogEntry): string {
  if (e.message?.role !== "user") return "";
  const c = e.message.content;
  const text = typeof c === "string" ? c : blocks(e).map((b) => (b.type === "text" ? b.text ?? "" : "")).join(" ");
  return text.replace(/<([\w-]+)[^>]*>[\s\S]*?<\/\1>/g, " ").replace(/\s+/g, " ").trim();
}

/** "npm test" for a shell command ("ls + more" for several), else the tool's own name. */
function label(tool: string, input: Record<string, unknown>): string {
  if (typeof input.command !== "string") return tool.replace(/^mcp__(.+)__/, "$1: ");
  const parts = input.command
    .split(/&&|;|\n/)
    .map((p) => p.split("|")[0].trim())
    .filter((p) => p && !/^(?:cd|export|echo)\b|^#|^\w+=/.test(p));
  const first = parts[0];
  const words = (first ?? input.command).trim().split(/\s+/);
  const pair = /^(?:git|npm|npx|pnpm|yarn|docker|kubectl|gh|python3?|node|cargo|go|make)$/.test(words[0]) && /^[\w-]+$/.test(words[1] ?? "");
  return words.slice(0, pair ? 2 : 1).join(" ").slice(0, 40) + (parts.length > 1 ? " + more" : "");
}

/** The shorter version CTXbuddy would show for this command's output, or null. */
function shorter(command: string, text: string, filters: readonly OutputFilter[]): { kind: string; text: string } | null {
  const own = compressOutput(command, text, filters);
  if (own.changed && own.kind) return { kind: own.kind, text: own.text };
  if (own.kind || !wrapScript(command, "x", filters)) return null;
  const inside = compressOutput("npm test", text); // a test or build run within a longer script
  return inside.changed ? { kind: "test", text: inside.text } : null;
}

export async function readReport(
  repo: string,
  days: number,
  options: { logDir?: string; now?: number; by?: Period } = {}
): Promise<ReportData> {
  const root = path.resolve(repo);
  const since = (options.now ?? Date.now()) - days * DAY_MS;
  const prices = loadPrices();
  const filters = await ownFilters(root).catch(() => []);
  const { countTokens } = await import("@ctx-compile/compiler/tokens");

  // One request is logged once per content block; the last entry has the final counts.
  const requests = new Map<string, { at: string; session: string; helper: boolean; model: string; usage: Usage }>();
  const sessions = new Map<string, SessionRow>();
  const missed = new Map<string, SavingRow>();
  const large = new Map<string, { what: string; count: number; tokens: number }>();
  const seenResults = new Set<string>();
  const logDir = options.logDir ?? claudeLogDir(root);
  for (const file of await logFiles(logDir, since)) {
    const helperFile = /[\\/]subagents[\\/]/.test(file);
    const parent = path.relative(logDir, file).split(/[\\/]/)[0].replace(/\.jsonl$/, "");
    const calls = new Map<string, { tool: string; input: Record<string, unknown> }>();
    for (const e of await readJsonLines<LogEntry>(file)) {
      const at = Date.parse(e.timestamp ?? "");
      if (!(at >= since)) continue;
      const helper = helperFile || e.isSidechain === true;
      const id = helperFile ? parent : e.sessionId ?? parent;
      let s = sessions.get(id);
      if (!s) sessions.set(id, (s = { id, startedAt: e.timestamp as string, title: "", main: zero(), helpers: zero() }));
      if ((e.timestamp as string) < s.startedAt) s.startedAt = e.timestamp as string;
      if (!s.title && !helper) s.title = userText(e).slice(0, 80);

      const { id: messageId, model, usage } = e.message ?? {};
      if (usage && messageId && model && model !== "<synthetic>") {
        requests.set(`${messageId}:${e.requestId ?? ""}`, { at: e.timestamp as string, session: id, helper, model, usage });
      }
      for (const b of blocks(e)) {
        if (b.type === "tool_use" && b.id && b.name) calls.set(b.id, { tool: b.name, input: b.input ?? {} });
        if (b.type !== "tool_result" || !b.tool_use_id || seenResults.has(b.tool_use_id)) continue;
        seenResults.add(b.tool_use_id);
        const call = calls.get(b.tool_use_id);
        const text = resultText(b);
        if (!call || text.length < 1200 || text.includes("[ctx-compile: shortened;")) continue;
        const command = call.input.command;
        const less = typeof command === "string" ? shorter(command, text, filters) : null;
        if (!less && text.length < LARGE_TOKENS * 2) continue; // cannot be large
        const tokens = countTokens(text);
        if (less) {
          const row = missed.get(less.kind) ?? { kind: less.kind, runs: 0, before: 0, after: 0 };
          row.runs++;
          row.before += tokens;
          row.after += countTokens(less.text);
          missed.set(less.kind, row);
        } else if (tokens >= LARGE_TOKENS) {
          const what = label(call.tool, call.input);
          const row = large.get(what) ?? { what, count: 0, tokens: 0 };
          row.count++;
          row.tokens += tokens;
          large.set(what, row);
        }
      }
    }
  }

  const rows = new Map<string, UsageRow>();
  const total = zero();
  const helpers = zero();
  for (const r of requests.values()) {
    const cost = requestCost(r.model, r.usage, prices);
    const day = startOf(r.at, options.by ?? "day");
    const key = `${day} ${r.model}`;
    const row = rows.get(key) ?? { day, model: r.model, ...zero() };
    rows.set(key, row);
    const s = sessions.get(r.session);
    for (const t of [row, total, ...(r.helper ? [helpers] : []), ...(s ? [r.helper ? s.helpers : s.main] : [])]) {
      addTo(t, r.usage, cost);
    }
  }

  const savings = new Map<string, SavingRow>();
  for (const s of await readSavings()) {
    if (!(Date.parse(s.at) >= since) || !isInside(root, s.cwd)) continue;
    const row = savings.get(s.kind) ?? { kind: s.kind, runs: 0, before: 0, after: 0 };
    row.runs++;
    row.before += s.before;
    row.after += s.after;
    savings.set(s.kind, row);
  }

  const bySaved = (a: SavingRow, b: SavingRow) => b.before - b.after - (a.before - a.after);
  return {
    repoPath: root,
    days,
    savings: Array.from(savings.values()).sort(bySaved),
    usage: Array.from(rows.values()).sort((a, b) => a.day.localeCompare(b.day) || a.model.localeCompare(b.model)),
    sessions: Array.from(sessions.values())
      .filter((s) => s.main.requests + s.helpers.requests > 0)
      .sort((a, b) => b.startedAt.localeCompare(a.startedAt)),
    total,
    helpers,
    missed: Array.from(missed.values()).sort(bySaved),
    large: Array.from(large.values()).sort((a, b) => b.tokens - a.tokens).slice(0, MAX_ROWS),
    pricesAsOf: PRICES_AS_OF,
    pricesFile: pricesFile(),
  };
}

function isInside(root: string, dir: string): boolean {
  const rel = path.relative(root, dir);
  return !rel.startsWith("..") && !path.isAbsolute(rel);
}

const n = (v: number) => Math.round(v).toLocaleString("en-US");
const usd = (v: number | null) => (v === null ? "price not known" : `$${v.toFixed(2)}`);
const savingLine = (r: SavingRow) =>
  `  ${r.kind}: ${r.runs} run(s), ${n(r.before)} -> ${n(r.after)} tokens (-${Math.round((1 - r.after / r.before) * 100)}%)`;

export interface WindowRow extends Tally {
  startedAt: string;
  endsAt: string;
}

/**
 * Use in windows of five hours, which is how Claude plans count their limit. All projects.
 */
export async function readWindows(
  days: number,
  options: { home?: string; now?: number } = {}
): Promise<WindowRow[]> {
  const since = (options.now ?? Date.now()) - days * DAY_MS;
  const prices = loadPrices();
  const requests = new Map<string, { at: number; model: string; usage: Usage }>();
  for (const file of await logFiles(path.join(options.home ?? os.homedir(), ".claude", "projects"), since)) {
    for (const line of (await fs.readFile(file, "utf-8")).split("\n")) {
      if (!line.includes('"usage"')) continue;
      let e: LogEntry;
      try {
        e = JSON.parse(line) as LogEntry;
      } catch {
        continue; // half-written
      }
      const at = Date.parse(e.timestamp ?? "");
      const { id, model, usage } = e.message ?? {};
      if (at >= since && id && model && model !== "<synthetic>" && usage) requests.set(`${id}:${e.requestId ?? ""}`, { at, model, usage });
    }
  }
  const windows: WindowRow[] = [];
  let last = -Infinity;
  for (const r of Array.from(requests.values()).sort((a, b) => a.at - b.at)) {
    const start = windowStart(r.at, last);
    if (start !== last) {
      windows.push({ startedAt: new Date(start).toISOString(), endsAt: new Date(start + WINDOW_MS).toISOString(), ...zero() });
      last = start;
    }
    addTo(windows[windows.length - 1], r.usage, requestCost(r.model, r.usage, prices));
  }
  return windows;
}

export interface RecentSpend {
  /** All projects: since midnight here, in the last hour, and in the 5-hour window open now. */
  today: Spent;
  lastHour: Spent;
  window: (Spent & { startedAt: string; endsAt: string }) | null;
  /** False while older logs are still being read. */
  complete: boolean;
}

/** What the status line shows, for the dashboard. */
export async function readRecent(options: { home?: string; now?: number } = {}): Promise<RecentSpend> {
  const now = options.now ?? Date.now();
  const { requests, complete } = await recentUsage({ ...options, now, timeLimit: 5_000 });
  const start = openWindow(requests, now);
  return {
    today: spentSince(requests, startOfToday(now)),
    lastHour: spentSince(requests, now - 3_600_000),
    window: start === null ? null : { ...spentSince(requests, start), startedAt: new Date(start).toISOString(), endsAt: new Date(start + WINDOW_MS).toISOString() },
    complete,
  };
}

export function formatWindows(windows: WindowRow[], now = Date.now()): string {
  const local = (iso: string) => new Date(iso).toLocaleString("sv-SE").slice(0, 16);
  const out = ["Claude Code use in 5-hour windows, all projects (from its own logs):"];
  for (const w of windows) {
    const left = Math.round((Date.parse(w.endsAt) - now) / 60_000);
    out.push(
      `  ${local(w.startedAt)} - ${local(w.endsAt).slice(11)}: ${n(w.requests)} requests, new input ${n(w.newInput)}, cached input ${n(w.cachedInput)}, output ${n(w.output)}, ${usd(w.cost)}` +
        (left > 0 ? ` (now; ${Math.floor(left / 60)}h ${left % 60}m left)` : "")
    );
  }
  if (windows.length === 0) out.push("  no sessions found");
  out.push("", `API list prices of ${PRICES_AS_OF}. The logs do not say what a plan's limit is, or what was used outside Claude Code.`);
  return out.join("\n");
}

export async function formatReport(repo: string, days: number, home?: string, by?: Period): Promise<string> {
  const d = await readReport(repo, days, { by, ...(home ? { logDir: claudeLogDir(repo, home) } : {}) });
  const out = [`Last ${days} day(s), ${d.repoPath}`, "", "Command output shortened by CTXbuddy:"];
  out.push(...(d.savings.length ? d.savings.map(savingLine) : ["  nothing yet"]));
  if (d.missed.length) {
    out.push("", "Could have been shortened but was not (check with `doctor`; runs from before setup count too):");
    out.push(...d.missed.map(savingLine));
  }
  if (d.large.length) {
    out.push("", "Largest results read in full:");
    out.push(...d.large.map((l) => `  ${l.what}: ${l.count} time(s), ${n(l.tokens)} tokens`));
  }
  out.push("", "Tokens used by Claude Code in this project (from its own logs):");
  if (d.usage.length === 0) out.push("  no sessions found");
  for (const r of d.usage) {
    out.push(
      `  ${r.day} ${r.model}: ${n(r.requests)} requests, new input ${n(r.newInput)}, cached input ${n(r.cachedInput)}, output ${n(r.output)}, ${usd(r.cost)}`
    );
  }
  if (d.sessions.length) {
    out.push("", "By chat (main chat + helper agents):");
    for (const s of d.sessions.slice(0, 10)) {
      out.push(
        `  ${s.startedAt.slice(0, 16).replace("T", " ")} ${usd(s.main.cost)} + ${usd(s.helpers.cost)}  ${s.title || s.id.slice(0, 8)}`
      );
    }
    out.push(
      "",
      `Total ${usd(d.total.cost)}, of which helper agents ${usd(d.helpers.cost)}. API list prices of ${d.pricesAsOf}; a Claude plan is billed differently. Own prices: ${d.pricesFile}`
    );
  }
  return out.join("\n");
}
