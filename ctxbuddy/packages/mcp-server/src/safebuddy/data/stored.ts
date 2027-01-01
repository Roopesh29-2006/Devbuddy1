/** Points 13 and 14: private values that stand readable in the database, and a database user that may do too much. */
import type { SecurityFinding } from "@ctx-compile/contract";
import { projectFinding } from "../checks/check.js";
import type { World } from "../world.js";
import { columnWords, disguises, KINDS, namesPrivate, readable } from "./kinds.js";
import { readStored, type Stored } from "./read.js";

export const isDataCause = (cause: string): boolean => cause.startsWith("plain-data:");

export interface DataLook {
  findings: SecurityFinding[];
  /** The private values that were found in each table. They stay in memory, to look for them after a fix. */
  values: Map<string, string[]>;
  /** Findings that hold a value from before the fix. */
  again: Set<string>;
  rows: Map<string, number>;
  /** Columns with a private name and nothing in them. */
  empty: string[];
}

const nothing = (findings: SecurityFinding[]): DataLook => ({ findings, values: new Map(), again: new Set(), rows: new Map(), empty: [] });

const PLAIN = "14.2.4";
const RIGHTS = "13.2.2";
type Part = Pick<SecurityFinding, "result" | "reason" | "severity">;
const plain = (table: string, place: string, f: Part) => projectFinding({ check: "plain-data", asvs: PLAIN, place, cause: `plain-data:${table}`, ...f });

/** What the app showed user A or gave them at the login: keys and sessions among them are known in plain. */
function* shownKeys(world: World): Generator<{ value: string; session: boolean }> {
  if (!world.has("a")) return;
  const a = world.get("a");
  for (const [name, value] of a.cookies) if (!/csrf|xsrf/i.test(name) && value.length >= 16) yield { value, session: true };
  if (a.token) yield { value: a.token, session: true };
  for (const { who, answer } of world.allSeen()) {
    if (who !== "a") continue;
    for (const [, name, value] of answer.text.matchAll(/"(\w*(?:api_?key|secret|token)\w*)"\s*:\s*"([^"\s]{16,})"/gi)) if (!/csrf|xsrf/i.test(name)) yield { value, session: false };
  }
}

/** `known`: private values that stood in the version before a fix. */
export function judgeStored(stored: Stored, o: { known?: string[]; passwords?: string[]; keys?: Array<{ value: string; session: boolean }> } = {}): DataLook {
  const findings: SecurityFinding[] = [];
  const values = new Map<string, string[]>();
  const keep = (table: string, found: string[]) => values.set(table, [...new Set([...(values.get(table) ?? []), ...found])]);
  const moved = new Set<string>();
  // Short ones, such as the code of a card, are part of many other values.
  const known = (o.known ?? []).filter((v) => v.length >= 8).flatMap(disguises);
  const empty: string[] = [];
  let looked = 0;
  for (const c of stored.columns) {
    const place = `${c.table}.${c.column}`;
    if (c.values.length === 0) {
      if (namesPrivate(c.table, c.column)) empty.push(place);
      continue;
    }
    looked++;
    const say = (f: Part) => findings.push(plain(c.table, place, f));
    if (c.values.some((v) => o.passwords?.includes(v))) {
      say({ result: "HOLE PROVEN", severity: "high", reason: "the password of a test user stands here as plain text" });
      continue;
    }
    const again = c.values.filter((v) => known.some((k) => v.includes(k)));
    if (again.length > 0) {
      moved.add(plain(c.table, place, { result: "HOLE PROVEN", reason: "" }).id);
      say({ result: "HOLE PROVEN", severity: "high", reason: `${again.length} rows hold the same private values as before the fix, still readable by everybody` });
      continue;
    }
    const names = columnWords(`${c.table}_${c.column}`);
    let hit = false;
    for (const kind of KINDS) {
      const found = c.values.flatMap((v) => readable(v).find((r) => kind.value(r.text)) ?? []);
      if (found.length === 0) continue;
      const named = kind.alone || kind.column.test(names);
      // Among many long numbers, some look like a card by chance.
      if (!named && !(kind.what === "card numbers" && found.length >= c.values.length * 0.8)) continue;
      hit = true;
      if (named) keep(c.table, found.map((f) => f.text));
      const reason = `${found.length} of ${c.values.length} rows hold ${kind.what} ${found[0].how}`;
      say(named ? { result: "HOLE PROVEN", severity: kind.severity, reason } : { result: "POSSIBLE", severity: kind.severity, reason: `${c.values.length} rows hold numbers that are built like card numbers. Are they?` });
      break;
    }
    if (hit) continue;
    const key = o.keys?.find((k) => c.values.includes(k.value));
    if (key?.session) say({ result: "POSSIBLE", severity: "low", reason: "logins stand here as they are sent, so whoever reads the database can use them. Many frameworks do this; storing only a hash is safer" });
    else if (key) {
      keep(c.table, [key.value]);
      say({ result: "HOLE PROVEN", severity: "medium", reason: "a key that the app gives to user A stands here as plain text" });
    }
  }
  const total = [...stored.rows.values()].reduce((a, b) => a + b, 0);
  if (total === 0) findings.push(plain("app", "the test database", { result: "NOT CHECKED", reason: "it is empty; let `setup` fill it with invented data" }));
  else if (empty.length > 0) findings.push(plain("app", "empty private columns", { result: "NOT CHECKED", reason: `${empty.slice(0, 5).join(", ")} hold nothing in the test data; let \`setup\` fill them with invented values` }));
  if (total > 0 && !findings.some((f) => f.result === "HOLE PROVEN")) {
    findings.push(plain("app", "the test database", { result: "SAFE", reason: `${looked} filled columns in ${stored.rows.size} tables hold no readable card, bank or ID number, no password of a test user, and no key that the app shows` }));
  }
  return { findings, values, again: moved, rows: stored.rows, empty };
}

/** The holes of one cause after a fix. `known` of the second look were the values of that cause's table. */
export function compareStored(cause: string, before: DataLook, after: DataLook): SecurityFinding[] {
  const table = cause.slice(cause.indexOf(":") + 1);
  const had = new Set(before.findings.filter((f) => f.result === "HOLE PROVEN").map((f) => f.id));
  // The same values in another place were only moved there.
  const out = after.findings.filter((f) => f.cause === cause || (after.again.has(f.id) && !had.has(f.id)));
  const failed = after.findings.find((f) => f.result === "NOT CHECKED" && f.page === "the test database");
  for (const h of before.findings.filter((f) => f.cause === cause && f.result === "HOLE PROVEN" && !out.some((o) => o.id === f.id))) {
    const why = failed?.reason ?? (after.empty.includes(h.page) ? `${h.page} is empty now, so nothing can be seen in it` : after.rows.get(table) === 0 ? `the table ${table} is empty now, so nothing can be seen in it` : undefined);
    out.push(why ? { ...h, result: "NOT CHECKED", reason: why } : { ...h, result: "SAFE", reason: "the values from before stand nowhere in the test database any more, also not backwards, in base64 or in hex" });
  }
  return out;
}

function rightsFinding(world: World, stored: Stored): SecurityFinding {
  const say = (f: Part) => projectFinding({ check: "database-rights", asvs: RIGHTS, place: "the app's database user", cause: "database-rights:app", ...f });
  if (world.cfg.database.kind === "file" || !stored.user) return say({ result: "DOESN'T APPLY", reason: "an SQLite file has no users; who may read the file decides" });
  const { name, admin } = stored.user;
  if (admin.length === 0) return say({ result: "SAFE", reason: `the test user "${name}" is no administrator. Give the real one the same rights` });
  return say({ result: "POSSIBLE", severity: "medium", reason: `the test user "${name}" is an administrator of the database (${admin.join(", ")}). If the real app uses such a user too, one hole in the app opens every database on that server. Give it a user of its own that may only read and write the app's tables` });
}

/** Changes nothing. `known`: see `judgeStored`. */
export async function dataFindings(world: World, known?: string[]): Promise<DataLook> {
  const { cfg, app } = world;
  if (cfg.database.kind === "memory") {
    return nothing([plain("app", "the test database", { result: "DOESN'T APPLY", reason: "the app keeps its data in memory" })]);
  }
  try {
    const stored = await readStored(app);
    const passwords = Object.values(cfg.users).flatMap((u) => Object.entries(u ?? {}).filter(([k, v]) => /pass|pwd/i.test(k) && v.length >= 6).map(([, v]) => v));
    const look = judgeStored(stored, { known, passwords, keys: [...shownKeys(world)] });
    return { ...look, findings: [...look.findings, rightsFinding(world, stored)] };
  } catch (e) {
    const reason = (e as Error).message;
    return nothing([
      plain("app", "the test database", { result: "NOT CHECKED", reason }),
      projectFinding({ check: "database-rights", asvs: RIGHTS, place: "the app's database user", cause: "database-rights:app", result: "NOT CHECKED", reason }),
    ]);
  }
}
