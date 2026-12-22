/**
 * The line that Claude Code shows under its prompt: model, context, cost, plan limits, and what
 * CTXbuddy saved. It runs after every answer, so it is quick, and it never fails: a number that is
 * not known is left out.
 */
import { readSavings } from "./store.js";
import { openWindow, recentUsage, spentSince, startOfToday, WINDOW_MS, type RecentUsage, type Spent } from "./usage.js";

interface Limit {
  used_percentage?: number;
  /** In seconds. */
  resets_at?: number;
}

/** The parts of Claude Code's status JSON that are used here. Every one of them can be missing. */
export interface StatusInput {
  model?: { id?: string; display_name?: string };
  effort?: { level?: string };
  fast_mode?: boolean;
  cost?: { total_cost_usd?: number };
  context_window?: {
    context_window_size?: number;
    used_percentage?: number | null;
    current_usage?: {
      input_tokens?: number;
      cache_creation_input_tokens?: number;
      cache_read_input_tokens?: number;
    } | null;
  };
  /** Only on Claude plans, after the first answer. */
  rate_limits?: { five_hour?: Limit; seven_day?: Limit };
}

export interface StatusOptions {
  show?: string[];
  columns?: number;
  colour?: boolean;
  now?: number;
  home?: string;
}

interface Known {
  now: number;
  /** Null until all logs are read. */
  usage: RecentUsage | null;
  savedToday: number;
}

/** Reading old logs for the first time is spread over several runs. */
const LOG_TIME_MS = 300;
const SEPARATOR = " | ";
/** Claude Code cuts lines that come closer to the edge. */
const MARGIN = 4;
/** About a thousand savings, more than a day has. */
const SAVINGS_BYTES = 128 * 1024;

const CODES = { green: 32, yellow: 33, red: 31 };
const paint = (text: string, colour: keyof typeof CODES) => `\u001b[${CODES[colour]}m${text}\u001b[0m`;
// eslint-disable-next-line no-control-regex
const plain = (text: string) => text.replace(/\u001b\[\d+m/g, "");

const percent = (used: number) => paint(`${Math.round(used)}%`, used >= 80 ? "red" : used >= 50 ? "yellow" : "green");
const tokens = (n: number) => (n >= 1e6 ? `${(n / 1e6).toFixed(1)}M` : n >= 1000 ? `${Math.round(n / 1000)}k` : `${Math.round(n)}`);
const dollars = ({ cost, exact }: Pick<Spent, "cost" | "exact">) => `$${cost.toFixed(cost >= 100 ? 0 : 2)}${exact ? "" : "+"}`;
const clock = (at: number) => new Date(at).toTimeString().slice(0, 5);
const day = (at: number) => new Date(at).toLocaleDateString("en-US", { weekday: "short" });

/** Old numbers from before the last reset say nothing. */
const current = (limit: Limit | undefined, now: number) => (limit?.resets_at && limit.resets_at * 1000 > now ? limit : undefined);

/** When the limit is used up if it goes on like this, or null when it lasts until the reset. */
function fullAt(used: number, start: number, now: number): number | null {
  if (used < 10 || now - start < 20 * 60_000) return null; // too early to tell
  const at = start + ((now - start) * 100) / used;
  return at < start + WINDOW_MS ? Math.max(at, now) : null;
}

const spent = (label: string, sum: Spent) => (sum.requests > 0 ? `${label} ${dollars(sum)}` : null);

/**
 * In the order of their importance. A part can have a shorter form for a narrow window; one that
 * does not fit at all is left out, and a shorter one after it can still be shown.
 */
const PARTS: Record<string, (s: StatusInput, known: Known) => string | string[] | null> = {
  model: ({ model, effort, fast_mode }) => [model?.display_name ?? model?.id, effort?.level, fast_mode && "fast"].filter(Boolean).join(" "),

  context: ({ context_window: c }) => {
    const u = c?.current_usage;
    const n = u ? (u.input_tokens ?? 0) + (u.cache_creation_input_tokens ?? 0) + (u.cache_read_input_tokens ?? 0) : 0;
    const used = c?.used_percentage ?? (n && c?.context_window_size ? (n / c.context_window_size) * 100 : null);
    if (used === null) return null;
    return n ? [`context ${tokens(n)} (${percent(used)})`, `context ${percent(used)}`] : `context ${percent(used)}`;
  },

  chat: ({ cost }) => (cost?.total_cost_usd ? `chat ${dollars({ cost: cost.total_cost_usd, exact: true })}` : null),

  window: ({ rate_limits }, { now, usage }) => {
    const limit = current(rate_limits?.five_hour, now);
    const start = limit?.resets_at ? limit.resets_at * 1000 - WINDOW_MS : usage && openWindow(usage.requests, now);
    if (start === null) return null;
    const sum = usage && spentSince(usage.requests, start);
    const used = limit?.used_percentage;
    const full = used === undefined ? null : fullAt(used, start, now);
    const cost = sum?.requests ? dollars(sum) : "";
    const warning = full === null ? "" : paint(full > now ? `full about ${clock(full)}` : "full", "red");
    const resets = `resets ${clock(start + WINDOW_MS)}`;
    const line = (...facts: string[]) => `5h ${facts.filter(Boolean).join(", ")}`;
    return used === undefined ? line(cost, resets) : [line(cost, `${percent(used)} used`, warning, resets), line(percent(used), warning || resets)];
  },

  week: ({ rate_limits }, { now }) => {
    const limit = current(rate_limits?.seven_day, now);
    if (limit?.used_percentage === undefined || !limit.resets_at) return null;
    const short = `week ${percent(limit.used_percentage)}`;
    const resets = limit.resets_at * 1000;
    return limit.used_percentage >= 80 ? [`${short}, resets ${day(resets)} ${clock(resets)}`, short] : short;
  },

  today: (_, { now, usage }) => usage && spent("today", spentSince(usage.requests, startOfToday(now))),
  hour: (_, { now, usage }) => usage && spent("last hour", spentSince(usage.requests, now - 3_600_000)),
  saved: (_, { savedToday }) => (savedToday >= 1000 ? `saved ${tokens(savedToday)}` : null),
};

export const STATUS_PARTS = Object.keys(PARTS);

export async function statusLine(input: StatusInput, options: StatusOptions = {}): Promise<string> {
  const show = options.show ?? STATUS_PARTS;
  const unknown = show.find((p) => !Object.hasOwn(PARTS, p));
  if (unknown !== undefined) return `ctx-compile statusline: no part "${unknown}"; there are ${STATUS_PARTS.join(", ")}`;

  const now = options.now ?? Date.now();
  const today = startOfToday(now);
  const [usage, savings] = await Promise.all([
    recentUsage({ now, home: options.home, timeLimit: LOG_TIME_MS }).catch(() => null),
    show.includes("saved") ? readSavings(SAVINGS_BYTES).catch(() => []) : [],
  ]);
  const known: Known = {
    now,
    usage: usage?.complete ? usage : null,
    savedToday: savings.reduce((n, s) => (Date.parse(s.at) >= today ? n + s.before - s.after : n), 0),
  };
  const parts: string[] = [];
  let left = (options.columns || Infinity) - MARGIN;
  for (const name of show) {
    let forms: string | string[] | null;
    try {
      forms = PARTS[name](input, known);
    } catch {
      continue; // a field of another type than documented
    }
    const width = (form: string) => plain(form).length + (parts.length > 0 ? SEPARATOR.length : 0);
    const all = [forms ?? ""].flat().filter(Boolean);
    // The first part is shown in any case, as short as it gets.
    const part = all.find((form) => width(form) <= left) ?? (parts.length === 0 ? all.at(-1) : undefined);
    if (!part) continue;
    left -= width(part);
    parts.push(options.colour === false ? plain(part) : part);
  }
  return parts.join(SEPARATOR);
}

/** `ctx-compile statusline`: called by Claude Code with its status as JSON on standard input. */
export async function runStatusLine(argv: string[]): Promise<void> {
  if (process.stdin.isTTY) {
    console.log(`Claude Code calls this and sends its status in; \`setup\` adds it to a project. Parts, for --show: ${STATUS_PARTS.join(",")}`);
    return;
  }
  setTimeout(() => process.exit(0), 5_000).unref();
  const chunks: Buffer[] = [];
  for await (const chunk of process.stdin) chunks.push(chunk as Buffer);
  let input: StatusInput = {};
  try {
    input = (JSON.parse(Buffer.concat(chunks).toString("utf-8").replace(/^\ufeff/, "")) as StatusInput) ?? {};
  } catch {
    // the numbers from the logs are still right
  }
  const [flag, parts] = argv;
  if (flag !== undefined && (flag !== "--show" || !parts)) {
    console.log(`ctx-compile statusline: only "--show" with parts is known; there are ${STATUS_PARTS.join(",")}`);
    return;
  }
  const show = parts?.split(",").map((p) => p.trim());
  console.log(await statusLine(input, { show, columns: Number(process.env.COLUMNS) || undefined, colour: !process.env.NO_COLOR }));
}
