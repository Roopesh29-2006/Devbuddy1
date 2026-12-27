/**
 * Where the tokens of real chats went, and what CTXbuddy would have taken out of them. It replays
 * the logs that Claude Code keeps on this computer: the size of every request is the exact number
 * from the log, and every tool result goes through the same code that the hook runs.
 */
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import readline from "node:readline";
import { lineKeys } from "@ctx-compile/compiler/repeats";
import { ChatMemory } from "./chatMemory.js";
import { ownFilters } from "./filters.js";
import { loadPrices, requestCost, type Price, type Usage } from "./prices.js";
import { claudeLogDir } from "./report.js";
import { advise, Startup, usedPart, type Advised, type Attachment } from "./startup.js";
import { callKey, callLabel, tidyFile, tidyText } from "./tidyResult.js";

const DAY_MS = 86_400_000;
/** Claude Code keeps what it sent for an hour; after that the whole chat is paid for as new. */
const CACHE_MS = 55 * 60_000;
const REBUILD_TOKENS = 20_000;

interface Block {
  type?: string;
  id?: string;
  name?: string;
  input?: Record<string, unknown>;
  tool_use_id?: string;
  content?: string | Array<{ type?: string; text?: string }>;
  text?: string;
}

interface Entry {
  type?: string;
  subtype?: string;
  uuid?: string;
  timestamp?: string;
  attachment?: Attachment;
  message?: { id?: string; model?: string; usage?: Usage; content?: string | Block[] };
  toolUseResult?: unknown;
}

/** Tokens per part of the chats; `startup` is what `slim` would switch off. */
export interface Removed {
  startup: number;
  /** Tools of Claude itself that the project never used: only with `slim --more`. */
  startupMore: number;
  /** Rules for tests, builds, searches and so on. */
  rules: number;
  /** Text that the chat showed already. */
  repeats: number;
}

export interface ChatAudit {
  file: string;
  requests: number;
  /** Exact, from the log: everything sent to the model, over all requests. */
  sent: number;
  output: number;
  cost: number | null;
  /** Exact size of the first request. */
  first: number;
  removed: Removed;
  /** At API list prices; null when a model has no price. */
  savedCost: number | null;
  /** What the sent text was made of. */
  made: { startup: number; loaded: number; results: number; other: number };
  /** When its first request was sent. */
  started: number;
  rebuilds: { idle: number; switched: number; tokens: number; cost: number };
}

export interface AuditData {
  root: string;
  days: number;
  chats: ChatAudit[];
  parts: Advised[];
  /** Tokens of the newest chat's first request, and how many real tokens one counted token is. */
  newestFirst: number;
  newestStarted: number;
  scale: number;
}

const zero = (): Removed => ({ startup: 0, startupMore: 0, rules: 0, repeats: 0 });
const KEYS = ["startup", "startupMore", "rules", "repeats"] as const;
const sum = (r: Removed) => r.startup + r.startupMore + r.rules + r.repeats;

export async function chatFiles(dir: string, since: number): Promise<string[]> {
  const found: string[] = [];
  for (const e of await fsp.readdir(dir, { withFileTypes: true, recursive: true }).catch(() => [])) {
    if (!e.isFile() || !e.name.endsWith(".jsonl")) continue;
    const file = path.join(e.parentPath ?? (e as { path?: string }).path ?? dir, e.name);
    if ((await fsp.stat(file)).mtimeMs >= since) found.push(file);
  }
  return found;
}

async function* entries(file: string): AsyncGenerator<Entry> {
  const seen = new Set<string>();
  for await (const line of readline.createInterface({ input: fs.createReadStream(file), crlfDelay: Infinity })) {
    let e: Entry;
    try {
      e = JSON.parse(line) as Entry;
    } catch {
      continue; // half-written
    }
    if (e.uuid) {
      if (seen.has(e.uuid)) continue;
      seen.add(e.uuid);
    }
    yield e;
  }
}

const blocksOf = (e: Entry): Block[] => (Array.isArray(e.message?.content) ? e.message.content : []);
const textOf = (b: Block): string => (typeof b.content === "string" ? b.content : (b.content ?? []).map((c) => c.text ?? "").join("\n"));

/** Claude Code logs its tools only after the first request, which they were a part of. */
async function firstTools(file: string): Promise<Attachment | null> {
  for await (const line of readline.createInterface({ input: fs.createReadStream(file), crlfDelay: Infinity })) {
    if (!line.includes('"prompt_snapshot"')) continue;
    try {
      const a = (JSON.parse(line) as Entry).attachment;
      if (a?.type === "prompt_snapshot" && a.tools?.length) return a;
    } catch {
      // half-written
    }
  }
  return null;
}

/** How often each part was used, over all chats of the project. */
async function countUses(files: string[]): Promise<Map<string, number>> {
  const uses = new Map<string, number>();
  for (const file of files) {
    for await (const line of readline.createInterface({ input: fs.createReadStream(file), crlfDelay: Infinity })) {
      if (!line.includes('"tool_use"') || !line.includes('"assistant"')) continue;
      try {
        for (const b of blocksOf(JSON.parse(line) as Entry)) {
          if (b.type !== "tool_use" || !b.name) continue;
          const part = usedPart(b.name, b.input ?? {});
          uses.set(part, (uses.get(part) ?? 0) + 1);
        }
      } catch {
        // half-written
      }
    }
  }
  return uses;
}

interface Tools {
  count: (text: string) => number;
  prices: Record<string, Price>;
  filters: Awaited<ReturnType<typeof ownFilters>>;
  uses: ReadonlyMap<string, number>;
}

/** The price of text that is new, and of text that was sent before, in dollars per token. */
function rates(model: string, usage: Usage, prices: Record<string, Price>): { fresh: number; again: number } | null {
  const size = 1_000_000;
  const kind = (usage.cache_creation?.ephemeral_1h_input_tokens ?? 0) > 0 ? { cache_creation: { ephemeral_1h_input_tokens: size } } : {};
  // Long prompts have prices of their own, so both are asked for a prompt of this length.
  const long = (usage.input_tokens ?? 0) + (usage.cache_read_input_tokens ?? 0) + (usage.cache_creation_input_tokens ?? 0) > 100_000;
  const n = long ? size : 1000;
  const fresh = requestCost(model, { cache_creation_input_tokens: n, ...(kind.cache_creation ? { cache_creation: { ephemeral_1h_input_tokens: n } } : {}) }, prices);
  const again = requestCost(model, { cache_read_input_tokens: n }, prices);
  return fresh === null || again === null ? null : { fresh: fresh / n, again: again / n };
}

async function auditChat(file: string, tools: Tools): Promise<{ chat: ChatAudit; startup: Startup; scale: number } | null> {
  const { count, prices, filters, uses } = tools;
  const startup = new Startup(count);
  const memory = new ChatMemory();
  const calls = new Map<string, Block>();
  const chat: ChatAudit = {
    file, requests: 0, sent: 0, output: 0, cost: 0, first: 0, removed: zero(), savedCost: 0,
    made: { startup: 0, loaded: 0, results: 0, other: 0 }, started: 0, rebuilds: { idle: 0, switched: 0, tokens: 0, cost: 0 },
  };
  const tools1 = await firstTools(file);
  if (tools1) startup.read(tools1);
  let start = { all: 0, off: 0, more: 0 };
  let startChanged = true;
  let results = 0;
  let loaded = 0;
  let other = 0;
  let old = zero();
  let fresh = zero();
  let newText = 0;
  let scale = 0;
  let last = { id: "", at: 0, model: "" };
  let compacted = false;

  for await (const e of entries(file)) {
    if (e.type === "system" && e.subtype === "compact_boundary") {
      startup.restart();
      memory.clear();
      results = loaded = other = newText = 0;
      old = zero();
      fresh = zero();
      startChanged = compacted = true;
      continue;
    }
    if (e.attachment) {
      if (startup.read(e.attachment)) startChanged = true;
      else if (e.attachment.type !== "hook_success") {
        const n = count(JSON.stringify(e.attachment.content ?? e.attachment));
        if (/^(?:invoked_skills|deferred_tools_record)$/.test(e.attachment.type ?? "")) loaded += n;
        else other += n;
        newText += n;
      }
      continue;
    }
    const m = e.message;
    // A "system" message is the lists above once more, as they were sent.
    if (!m || (e.type !== "user" && e.type !== "assistant")) continue;

    if (m.usage && m.id && m.model && m.model !== "<synthetic>") {
      const at = Date.parse(e.timestamp ?? "") || last.at;
      if (m.id !== last.id) {
        const u = m.usage;
        const written = u.cache_creation_input_tokens ?? 0;
        const sent = (u.input_tokens ?? 0) + (u.cache_read_input_tokens ?? 0) + written;
        if (startChanged) {
          const parts = advise(startup.list(), uses);
          const size = (which: (p: Advised) => boolean) => parts.filter(which).reduce((n, p) => n + p.tokens, 0);
          start = { all: size(() => true), off: size((p) => p.advice === "off"), more: size((p) => p.advice === "off-too") };
          startChanged = false;
        }
        const counted = start.all + loaded + results + other;
        if (chat.requests === 0) {
          chat.first = sent;
          chat.started = at;
          // Claude's own tokenizer is not public; the first request shows how far off ours is.
          scale = counted > 5_000 ? Math.min(1.5, Math.max(1, sent / counted)) : 1.2;
        }
        // More would mean that our picture of this chat is wrong: then count less.
        const fit = Math.min(scale, sent / Math.max(1, counted));
        const isNew = chat.requests === 0;
        const removed: Removed = { startup: start.off, startupMore: start.more, rules: old.rules + fresh.rules, repeats: old.repeats + fresh.repeats };
        for (const k of KEYS) chat.removed[k] += removed[k] * fit;
        chat.requests++;
        chat.sent += sent;
        chat.made.startup += start.all * fit;
        chat.made.results += results * fit;
        chat.made.loaded += loaded * fit;
        chat.made.other += sent - (start.all + loaded + results) * fit;

        const cost = requestCost(m.model, u, prices);
        chat.cost = cost === null || chat.cost === null ? null : chat.cost + cost;
        const price = rates(m.model, u, prices);
        const rebuilt = !isNew && !compacted && written > REBUILD_TOKENS + newText * fit * 1.5;
        if (rebuilt && price) {
          const why = last.model !== m.model ? "switched" : at - last.at > CACHE_MS ? "idle" : null;
          if (why) {
            chat.rebuilds[why]++;
            chat.rebuilds.tokens += written;
            chat.rebuilds.cost += written * (price.fresh - price.again);
          }
        }
        if (!price) chat.savedCost = null;
        else if (chat.savedCost !== null) {
          const now = sum(fresh) * fit;
          const before = (sum(removed) - sum(fresh)) * fit;
          // A first or rebuilt request may still find its beginning in the cache.
          const kept = rebuilt || isNew ? price.again + ((price.fresh - price.again) * (written + (u.input_tokens ?? 0))) / sent : price.again;
          chat.savedCost += now * price.fresh + before * kept;
        }
        for (const k of KEYS) old[k] += fresh[k];
        fresh = zero();
        newText = 0;
        compacted = false;
        chat.output += u.output_tokens ?? 0;
      }
      last = { id: m.id, at, model: m.model };
    }

    if (typeof m.content === "string") {
      const n = count(m.content);
      other += n;
      newText += n;
      continue;
    }
    for (const b of blocksOf(e)) {
      if (b.type === "tool_use" && b.id) {
        calls.set(b.id, b);
        const n = count(JSON.stringify(b.input ?? {}));
        other += n;
        newText += n;
      } else if (b.type === "text") {
        const n = count(b.text ?? "");
        other += n;
        newText += n;
      } else if (b.type === "tool_result" && b.tool_use_id) {
        const call = calls.get(b.tool_use_id);
        const raw = textOf(b);
        const before = count(raw);
        results += before;
        newText += before;
        if (!call?.name || !raw || raw.startsWith("<persisted-output>")) continue;
        const input = call.input ?? {};
        const { ruled, text } = replay(call.name, input, raw, memory, filters);
        const afterRules = ruled === raw ? before : count(ruled);
        const after = text === ruled ? afterRules : count(text);
        fresh.rules += before - afterRules;
        fresh.repeats += afterRules - after;
        const typed = typeof input.command === "string" && input.command.length > 600 ? `${input.command}\n` : "";
        const shown = typed + text;
        memory.add(shown.length, lineKeys(shown), callLabel(call.name, input));
      }
    }
  }
  return chat.requests > 0 ? { chat, startup, scale } : null;
}

/** What the hook would have answered for this call. */
function replay(tool: string, input: Record<string, unknown>, raw: string, memory: ChatMemory, filters: Tools["filters"]): { ruled: string; text: string } {
  if (tool === "Read") {
    const numbered = /^\s*(\d+)\t/;
    const lines = raw.split("\n");
    const from = Number(numbered.exec(lines[0])?.[1] ?? 0);
    if (!from) return { ruled: raw, text: raw };
    const file = String(input.file_path ?? "");
    const part = tidyFile(file, lines.map((l) => l.replace(numbered, "")).join("\n"), from, memory);
    if (!part) return { ruled: raw, text: raw };
    memory.markShortened(callKey("Read", { file_path: file }));
    const content = part.content.split("\n").map((l, i) => `${part.startLine + i}\t${l}`).join("\n");
    return { ruled: raw, text: `${content}\n${part.note}` };
  }
  if (!/^(?:Bash|PowerShell|Grep|Glob|mcp__.*)$/.test(tool)) return { ruled: raw, text: raw };
  const r = tidyText(tool, input, raw, memory, filters);
  const text = r.complete ? r.text : `${r.text}\n[ctx-compile: shortened; full output in ~/.ctx-compile/output/abcdefgh-abc.txt]`;
  if (r.kind === null || text.length >= raw.length) return { ruled: raw, text: raw };
  if (r.folded) memory.markShortened(callKey(tool, input));
  return { ruled: r.ruled.length < raw.length ? r.ruled : raw, text };
}

export async function audit(repo: string, days: number, options: { home?: string; now?: number } = {}): Promise<AuditData> {
  const root = path.resolve(repo);
  const home = options.home ?? os.homedir();
  const files = await chatFiles(claudeLogDir(root, home), (options.now ?? Date.now()) - days * DAY_MS);
  const { countTokens } = await import("@ctx-compile/compiler/tokens");
  const sizes = new Map<string, number>();
  const count = (text: string) => {
    if (text.length > 400) return countTokens(text);
    let n = sizes.get(text);
    if (n === undefined) sizes.set(text, (n = countTokens(text)));
    return n;
  };
  const tools: Tools = { count, prices: loadPrices(), filters: await ownFilters(root).catch(() => []), uses: await countUses(files) };
  const chats: ChatAudit[] = [];
  let newest = { at: -1, parts: [] as Advised[], first: 0, started: 0, scale: 1.2 };
  for (const file of files) {
    const done = await auditChat(file, tools);
    if (!done) continue;
    chats.push(done.chat);
    const at = /[\\/]subagents[\\/]/.test(file) ? 0 : (await fsp.stat(file)).mtimeMs;
    const parts = done.startup.list();
    if (at > newest.at && parts.length > 0) newest = { at, parts: advise(parts, tools.uses), first: done.chat.first, started: done.chat.started, scale: done.scale };
  }
  return { root, days, chats, parts: newest.parts, newestFirst: newest.first, newestStarted: newest.started, scale: newest.scale };
}

const n = (v: number) => Math.round(v).toLocaleString("en-US");
const usd = (v: number | null) => (v === null ? "price not known" : `$${v.toFixed(2)}`);
const pct = (part: number, all: number) => `${all > 0 ? ((100 * part) / all).toFixed(1) : "0.0"}%`;

export interface Totals {
  chats: number;
  requests: number;
  sent: number;
  cost: number | null;
  removed: Removed;
  savedCost: number | null;
  made: ChatAudit["made"];
  rebuilds: ChatAudit["rebuilds"];
}

export function totals(chats: ChatAudit[]): Totals {
  const t: Totals = {
    chats: chats.length, requests: 0, sent: 0, cost: 0, removed: zero(), savedCost: 0,
    made: { startup: 0, loaded: 0, results: 0, other: 0 }, rebuilds: { idle: 0, switched: 0, tokens: 0, cost: 0 },
  };
  for (const c of chats) {
    t.requests += c.requests;
    t.sent += c.sent;
    t.cost = t.cost === null || c.cost === null ? null : t.cost + c.cost;
    t.savedCost = t.savedCost === null || c.savedCost === null ? null : t.savedCost + c.savedCost;
    for (const k of KEYS) t.removed[k] += c.removed[k];
    for (const k of ["startup", "loaded", "results", "other"] as const) t.made[k] += c.made[k];
    for (const k of ["idle", "switched", "tokens", "cost"] as const) t.rebuilds[k] += c.rebuilds[k];
  }
  return t;
}

export function formatAudit(d: AuditData): string {
  const t = totals(d.chats);
  if (t.requests === 0) return `No Claude Code chats of ${d.root} in the last ${d.days} days.`;
  const line = (name: string, v: number) => `  ${name.padEnd(46)} ${n(v).padStart(14)}  ${pct(v, t.sent).padStart(6)}`;
  const all = sum(t.removed);
  return [
    `Token audit of ${d.root}`,
    `Last ${d.days} days: ${t.chats} chats and helper agents, ${n(t.requests)} requests to the model.`,
    "",
    `Sent to the model: ${n(t.sent)} tokens, ${n(t.sent / t.requests)} for each request (exact, from Claude Code's own log).`,
    `At API list prices: ${usd(t.cost)}.`,
    "",
    "What was sent:",
    line("Start-up text, sent again with every request", t.made.startup),
    line("Skills and tools loaded on the way", t.made.loaded),
    line("Results of commands, files and searches", t.made.results),
    line("Everything else (talk, code written, thinking)", t.made.other),
    "",
    "What CTXbuddy would have taken out, had Claude made the same steps:",
    line("Connectors and plugins never used here", t.removed.startup),
    line("Claude's own tools never used here (--more)", t.removed.startupMore),
    line("Noise in command output", t.removed.rules),
    line("Text the chat already showed", t.removed.repeats),
    line("Together", all),
    `  ${"At API list prices".padEnd(46)} ${usd(t.savedCost).padStart(14)}  ${t.cost && t.savedCost !== null ? pct(t.savedCost, t.cost).padStart(6) : ""}`,
    ...(t.rebuilds.idle + t.rebuilds.switched > 0
      ? [
          "",
          `Paid twice: ${n(t.rebuilds.tokens)} tokens were sent as new again, ${t.rebuilds.idle} time(s) after a break of an hour and ${t.rebuilds.switched} time(s) after a change of model (${usd(t.rebuilds.cost)}). Use /compact before a long break.`,
        ]
      : []),
    "",
    ...(t.made.loaded > t.sent * 0.05 ? ["A skill, once used, is sent with every request until the chat ends. Start a new chat for a new job.", ""] : []),
    "The sizes of the requests are exact. How they split up is counted with another tokenizer and scaled to the exact size of each chat's first request.",
  ].join("\n");
}

export function formatParts(d: AuditData): string {
  if (d.parts.length === 0) return `No Claude Code chat of ${d.root} to look at yet. Send one message in this folder, then run this again.`;
  const real = (v: number) => v * d.scale;
  const total = d.parts.reduce((s, p) => s + p.tokens, 0);
  const group = (advice: Advised["advice"]) => d.parts.filter((p) => p.advice === advice);
  const rows = (parts: Advised[]) => parts.map((p) => `  ${n(real(p.tokens)).padStart(8)}  ${p.name.slice(0, 34).padEnd(34)}  ${p.kind.padEnd(9)}  ${p.why}`);
  const size = (parts: Advised[]) => real(parts.reduce((s, p) => s + p.tokens, 0));
  const keep = group("keep");
  return [
    `Start-up text of ${d.root}: about ${n(real(total))} tokens, sent with every request.`,
    `The first request of the newest chat was ${n(d.newestFirst)} tokens (exact, from Claude Code's log).`,
    "",
    `Never used here, or there twice: ${n(size(group("off")))} tokens in every request`,
    ...rows(group("off")),
    "",
    `Claude's own extras, never used here (switched off only with --more): ${n(size(group("off-too")))} tokens`,
    ...rows(group("off-too")),
    "",
    `Kept: ${n(size(keep))} tokens`,
    ...rows(keep.slice(0, 12)),
    ...(keep.length > 12 ? [`  and ${keep.length - 12} more`] : []),
  ].join("\n");
}
