/**
 * People's own output filters: `~/.ctx-compile/filters.yml`, and `.ctxfilters.yml` in a project once
 * the user has trusted exactly that text. Something wrong in a file only switches that filter off;
 * `ctx-compile filters` and `doctor` say what it is.
 */
import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { BUILT_IN_FILTERS, type OutputFilter } from "@ctx-compile/compiler/output";
import { storeDir, writeWhole } from "./store.js";

export const PROJECT_FILE = ".ctxfilters.yml";
export const userFile = () => path.join(storeDir(), "filters.yml");
const trustFile = () => path.join(storeDir(), "trusted.json");

export interface FilterFile {
  file: string;
  /** The project's file, which came with somebody's code; the other one is the user's own. */
  project: boolean;
  trusted: boolean;
  text: string;
}

export interface ParsedFilters {
  filters: OutputFilter[];
  /** One sentence for each thing that is wrong. */
  problems: string[];
}

const require = createRequire(import.meta.url);
/** Loaded only when there is a file, because the hooks ask for filters before and after every command. */
const hash = (text: string) => (require("node:crypto") as typeof import("node:crypto")).createHash("sha256").update(text).digest("hex");

function readJson(file: string): Record<string, unknown> {
  try {
    return (JSON.parse(fs.readFileSync(file, "utf-8")) as Record<string, unknown>) ?? {};
  } catch {
    return {}; // not there yet, or damaged
  }
}

/** The nearest one from `dir` up to the top of its repository. */
function findProjectFile(dir: string): string | null {
  for (let at = path.resolve(dir); ; at = path.dirname(at)) {
    const file = path.join(at, PROJECT_FILE);
    if (fs.existsSync(file)) return file;
    if (at === path.dirname(at) || fs.existsSync(path.join(at, ".git"))) return null;
  }
}

/** The files that apply in `dir`. The project's comes first: it knows its own commands best. */
export function filterFiles(dir: string): FilterFile[] {
  const found: FilterFile[] = [];
  const project = findProjectFile(dir);
  if (project) {
    const text = fs.readFileSync(project, "utf-8");
    found.push({ file: project, project: true, trusted: readJson(trustFile())[fs.realpathSync.native(project)] === hash(text), text });
  }
  if (fs.existsSync(userFile())) {
    found.push({ file: userFile(), project: false, trusted: true, text: fs.readFileSync(userFile(), "utf-8") });
  }
  return found;
}

/** Trust covers this text only: after any change the file is off again until the user looks at it. */
export async function setTrust({ file, text }: FilterFile, trusted: boolean): Promise<void> {
  const { [fs.realpathSync.native(file)]: _, ...others } = readJson(trustFile());
  await writeWhole(trustFile(), JSON.stringify(trusted ? { ...others, [fs.realpathSync.native(file)]: hash(text) } : others, null, 2));
}

/** Loading the YAML parser takes as long as the rest of the hook, so its result is kept. */
async function parseYaml({ file, text }: FilterFile): Promise<unknown> {
  const kept = path.join(storeDir(), "cache", `${hash(file).slice(0, 16)}.json`);
  const key = hash(text);
  const last = readJson(kept);
  if (last.key === key) return last.data;
  const { parse } = await import("yaml");
  const data: unknown = parse(text, { logLevel: "error" }) ?? null;
  await writeWhole(kept, JSON.stringify({ key, data })).catch(() => undefined);
  return data;
}

function pattern(value: unknown, flags = ""): RegExp {
  if (typeof value !== "string" || value === "") throw new Error("must be a pattern");
  // eslint-disable-next-line no-control-regex
  if (/[\u0000-\u0008\u000b-\u001f]/.test(value)) throw new Error("must be in single quotes: within double quotes YAML changes \\b and the like");
  const anyCase = /^\/([^]+)\/i$/.exec(value);
  return anyCase ? new RegExp(anyCase[1], `${flags}i`) : new RegExp(value, flags);
}

const listOf = <T>(one: (value: unknown) => T) => (value: unknown): T[] => (Array.isArray(value) ? value : [value]).map((v) => one(v));

function text(value: unknown): string {
  if (typeof value !== "string") throw new Error("must be text");
  return value;
}

function flag(value: unknown): boolean {
  if (typeof value !== "boolean") throw new Error("must be true or false");
  return value;
}

function count(value: unknown): number {
  if (!Number.isInteger(value) || (value as number) < 1) throw new Error("must be a whole number above 0");
  return value as number;
}

/** Reads an entry like `{ pattern: ..., show: ... }`. */
function entry<T>(names: string[], read: (fields: Record<string, unknown>) => T): (value: unknown) => T {
  return (value) => {
    const fields = typeof value === "object" && value !== null ? (value as Record<string, unknown>) : {};
    const other = Object.keys(fields).find((k) => !names.includes(k));
    if (other || !(names[0] in fields)) throw new Error(`needs entries with ${names.join(", ")}${other ? `, not "${other}"` : ""}`);
    return read(fields);
  };
}

/** The fields of a filter as people write them. */
const FIELDS: Record<string, [keyof OutputFilter, (value: unknown) => unknown]> = {
  command: ["command", pattern],
  except: ["except", pattern],
  raw: ["raw", flag],
  instead: [
    "instead",
    listOf(entry(["pattern", "show", "unless"], (f) => ({ pattern: pattern(f.pattern), show: text(f.show), ...("unless" in f ? { unless: pattern(f.unless) } : {}) }))),
  ],
  drop: ["drop", listOf(pattern)],
  keep: ["keep", listOf(pattern)],
  headings: ["headings", listOf(pattern)],
  replace: ["replace", listOf(entry(["pattern", "with"], (f) => ({ pattern: pattern(f.pattern, "g"), with: text(f.with) })))],
  max_line: ["maxLine", count],
  head: ["head", count],
  tail: ["tail", count],
  empty: ["empty", text],
  anywhere: ["anywhere", flag],
  quiet: ["quiet", flag],
  wrap: ["wrap", flag],
  tests: ["tests", listOf(entry(["input", "expect"], (f) => ({ input: text(f.input), expect: text(f.expect) })))],
};

/** A filter with the name of a built-in one changes only the fields it gives. */
function readFilter(name: string, given: unknown, project: boolean): OutputFilter {
  if (typeof given !== "object" || given === null || Array.isArray(given)) throw new Error("needs fields such as command and drop");
  const filter: Record<string, unknown> = { ...BUILT_IN_FILTERS.find((f) => f.name === name), name, tests: undefined };
  for (const [field, value] of Object.entries(given)) {
    if (!Object.hasOwn(FIELDS, field)) throw new Error(`"${field}" is not a field; there are ${Object.keys(FIELDS).join(", ")}`);
    // Otherwise a cloned repository could choose what `ctx-compile run` accepts.
    if (field === "wrap" && project) throw new Error(`wrap is only for your own file, ${userFile()}`);
    const [key, read] = FIELDS[field];
    try {
      filter[key] = read(value);
    } catch (err) {
      throw new Error(`${field}: ${(err as Error).message}`);
    }
  }
  if (!filter.command) throw new Error("needs a command pattern");
  return filter as unknown as OutputFilter;
}

export async function parseFilters(source: FilterFile): Promise<ParsedFilters> {
  const result: ParsedFilters = { filters: [], problems: [] };
  let all: unknown;
  try {
    all = ((await parseYaml(source)) as { filters?: unknown } | null)?.filters;
  } catch (err) {
    result.problems.push((err as Error).message.split("\n")[0]);
    return result;
  }
  if (typeof all !== "object" || all === null || Array.isArray(all)) {
    result.problems.push('has no "filters:" with a name for each filter');
    return result;
  }
  for (const [name, given] of Object.entries(all)) {
    try {
      result.filters.push(readFilter(name, given, source.project));
    } catch (err) {
      result.problems.push(`${name}: ${(err as Error).message}`);
    }
  }
  return result;
}

/**
 * The filters that apply in `dir`, from files the user wrote or trusts. The first one for a command
 * shortens its output; `raw` and `wrap` count in all of them, each for its own command pattern.
 */
export async function ownFilters(dir: string): Promise<OutputFilter[]> {
  const parsed = await Promise.all(filterFiles(dir).filter((f) => f.trusted).map(parseFilters));
  return parsed.flatMap((p) => p.filters);
}
