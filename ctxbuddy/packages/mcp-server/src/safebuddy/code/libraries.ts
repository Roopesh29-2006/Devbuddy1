/**
 * Known problems in the versions a project installs. Names and versions of public packages are sent to
 * osv.dev, the open list that also holds GitHub's advisories; nothing else is.
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import type { SecurityFinding, Severity } from "@ctx-compile/contract";
import { parse } from "yaml";
import { projectFinding } from "../checks/check.js";
import { atOnce } from "../pool.js";
import { PRACTICE, readText } from "./keys.js";
import { findProgram, runProgram } from "./programs.js";

export interface Library {
  ecosystem: string;
  name: string;
  version: string;
  /** Used for development or tests only. */
  dev: boolean;
  /** The project's own dependencies that bring it in; empty when the project asks for it itself. */
  neededBy: string[];
}

export interface KnownProblem {
  id: string;
  severity: Severity;
  summary: string;
  /** The first version without it, in the same line of versions. */
  fixedIn?: string;
}

export type LookUp = (libraries: Library[]) => Promise<Map<string, KnownProblem[]>>;
export const keyOf = (l: Pick<Library, "ecosystem" | "name" | "version">): string => `${l.ecosystem} ${l.name}@${l.version}`;

type Json = Record<string, unknown>;
const obj = (v: unknown): Json => (typeof v === "object" && v !== null && !Array.isArray(v) ? (v as Json) : {});
const text = (v: unknown): string => (typeof v === "string" ? v : "");
const EXACT = /^\d+(?:\.\d+)+[\w.+-]*$/;
const pythonName = (n: string) => n.toLowerCase().replace(/[-_.]+/g, "-");

/** npm's lock file, every version of its format. Packages from elsewhere than the public registry are left out. */
function npmLock(raw: string): Library[] {
  const root = obj(JSON.parse(raw));
  const packages = obj(root.packages);
  if (Object.keys(packages).length === 0) {
    const out: Library[] = [];
    const walk = (deps: Json) => {
      for (const [name, value] of Object.entries(deps)) {
        const d = obj(value);
        if (EXACT.test(text(d.version)) && isPublic(d.resolved)) out.push({ ecosystem: "npm", name, version: text(d.version), dev: d.dev === true, neededBy: [] });
        walk(obj(d.dependencies));
      }
    };
    walk(obj(root.dependencies));
    return out;
  }
  const nameAt = (at: string) => at.slice(at.lastIndexOf("node_modules/") + "node_modules/".length);
  const needs = new Map<string, Set<string>>();
  const direct = new Set<string>();
  for (const [at, value] of Object.entries(packages)) {
    const wanted = ["dependencies", "optionalDependencies", ...(at.includes("node_modules/") ? [] : ["devDependencies"])].flatMap((k) => Object.keys(obj(obj(value)[k])));
    if (!at.includes("node_modules/")) wanted.forEach((w) => direct.add(w));
    else for (const w of wanted) needs.set(w, (needs.get(w) ?? new Set()).add(nameAt(at)));
  }
  const neededBy = (name: string): string[] => {
    if (direct.has(name)) return [];
    const seen = new Set([name]);
    for (const next of seen) if (!direct.has(next)) for (const by of needs.get(next) ?? []) seen.add(by);
    return [...seen].filter((n) => direct.has(n));
  };
  return Object.entries(packages).flatMap(([at, value]) => {
    const p = obj(value);
    if (!at.includes("node_modules/") || p.link === true || !EXACT.test(text(p.version)) || !isPublic(p.resolved)) return [];
    const name = text(p.name) || nameAt(at);
    return [{ ecosystem: "npm", name, version: text(p.version), dev: p.dev === true || p.devOptional === true, neededBy: neededBy(nameAt(at)) }];
  });
}
const isPublic = (resolved: unknown) => resolved === undefined || /^https:\/\/registry\.(?:npmjs\.org|yarnpkg\.com)\//.test(text(resolved));

/** Does this lock file also hold the libraries of the app in `folder` below it? */
function covers(lock: string, raw: string, folder: string): boolean {
  if (folder === "") return true;
  try {
    if (/\.json$/.test(lock)) return folder in obj(obj(JSON.parse(raw)).packages);
    if (/pnpm-lock/.test(lock)) return folder in obj(obj(parse(raw)).importers);
  } catch {
    return false;
  }
  return true; // yarn's lock file does not say
}

function yarnLock(raw: string): Library[] {
  return raw.split(/\n(?=\S)/).flatMap((block) => {
    const name = /^"?(@?[^@"\s]+)@/.exec(block)?.[1];
    const version = /^\s+version:?\s+"?([^"\s]+)/m.exec(block)?.[1] ?? "";
    const from = /^\s+(?:resolved|resolution):?\s+"([^"]+)"/m.exec(block)?.[1];
    const open = from === undefined || isPublic(from) || from.includes("@npm:");
    return name && EXACT.test(version) && open ? [{ ecosystem: "npm", name, version, dev: false, neededBy: [] }] : [];
  });
}

function pnpmLock(raw: string): Library[] {
  return Object.entries(obj(obj(parse(raw)).packages)).flatMap(([at, value]) => {
    const m = /^\/?(@?[^@]+?)[@/](\d[^(_]*)/.exec(at);
    return m && EXACT.test(m[2]) && !obj(obj(value).resolution).tarball ? [{ ecosystem: "npm", name: m[1], version: m[2], dev: obj(value).dev === true, neededBy: [] }] : [];
  });
}

/** Without a lock file, only a version that is written out is known. */
function packageJson(raw: string): Library[] {
  const root = obj(JSON.parse(raw));
  return (["dependencies", "devDependencies"] as const).flatMap((k) =>
    Object.entries(obj(root[k])).flatMap(([name, v]) => (EXACT.test(text(v)) ? [{ ecosystem: "npm", name, version: text(v), dev: k === "devDependencies", neededBy: [] }] : []))
  );
}

const pip = (name: string, version: string, dev = false): Library => ({ ecosystem: "PyPI", name: pythonName(name), version, dev, neededBy: [] });

function requirements(raw: string, file: string): Library[] {
  const dev = /dev|test|lint|docs?|ci/i.test(path.basename(file, ".txt").replace(/^requirements/, ""));
  return raw.split(/\r?\n/).flatMap((line) => {
    const m = /^\s*([\w.-]+)\s*(?:\[[^\]]*\])?\s*===?\s*([\w.+!-]+)/.exec(line);
    return m && EXACT.test(m[2]) ? [pip(m[1], m[2], dev)] : [];
  });
}

const looseRequirements = (raw: string): string[] =>
  raw.split(/\r?\n/).flatMap((line) => {
    const m = /^\s*([A-Za-z][\w.-]*)\s*(?:\[[^\]]*\])?\s*(.*)$/.exec(line.replace(/\s#.*$/, ""));
    return m && !/^===?\s*\d/.test(m[2]) && !/[\\/]|:\/\//.test(line) ? [m[1]] : [];
  });

/** poetry.lock and uv.lock. */
function pythonLock(raw: string): Library[] {
  return raw.split(/^\[\[package\]\]\s*$/m).slice(1).flatMap((block) => {
    const get = (k: string) => new RegExp(`^${k}\\s*=\\s*"([^"]+)"`, "m").exec(block)?.[1];
    const source = /^source\s*=\s*\{([^}]*)\}/m.exec(block)?.[1] ?? /\[package\.source\]([\s\S]*)/.exec(block)?.[1];
    if (source && !source.includes("https://pypi.org/")) return [];
    const groups = /^groups\s*=\s*\[([^\]]*)\]/m.exec(block)?.[1];
    const dev = get("category") === "dev" || (groups !== undefined && !groups.includes('"main"'));
    const [name, version] = [get("name"), get("version")];
    return name && version && EXACT.test(version) ? [pip(name, version, dev)] : [];
  });
}

function pipfileLock(raw: string): Library[] {
  const root = obj(JSON.parse(raw));
  return (["default", "develop"] as const).flatMap((k) =>
    Object.entries(obj(root[k])).flatMap(([name, v]) => {
      const version = text(obj(v).version).replace(/^==/, "");
      return EXACT.test(version) ? [pip(name, version, k === "develop")] : [];
    })
  );
}

const READERS: Array<[RegExp, (raw: string, file: string) => Library[]]> = [
  [/^(?:package-lock|npm-shrinkwrap)\.json$/, npmLock],
  [/^yarn\.lock$/, yarnLock],
  [/^pnpm-lock\.yaml$/, pnpmLock],
  [/^requirements[\w.-]*\.txt$/, requirements],
  [/^(?:poetry|uv)\.lock$/, pythonLock],
  [/^Pipfile\.lock$/, pipfileLock],
];
/** Lists of other languages, which OSV-Scanner reads. */
const OTHERS = /^(?:pom\.xml|gradle\.lockfile|go\.mod|Cargo\.lock|Gemfile\.lock|composer\.lock)$/;
const isList = (file: string) => [...READERS.map(([name]) => name), OTHERS].some((name) => name.test(path.posix.basename(file)));
const MAX_LOCK_BYTES = 30_000_000;

async function otherLanguage(dir: string, file: string): Promise<Library[] | null> {
  const program = findProgram("osv-scanner");
  if (!program) return null;
  // A settings file of our own: the project's could tell it to leave problems out.
  const temp = fs.mkdtempSync(path.join(os.tmpdir(), "safebuddy-osv-"));
  try {
    const config = path.join(temp, "none.toml");
    fs.writeFileSync(config, "");
    const done = await runProgram(program, ["scan", "source", "--lockfile", path.join(dir, file), "--all-packages", "--no-resolve", "--config", config, "--format", "json", "--verbosity", "error"], temp);
    const results = done && done.out ? (obj(JSON.parse(done.out)).results as Json[] | undefined) : undefined;
    if (!results) return null;
    return results.flatMap((r) => (r.packages as Json[] | undefined) ?? []).flatMap((p) => {
      const { name, version, ecosystem } = obj(p.package);
      const groups = Array.isArray(p.dependency_groups) ? p.dependency_groups.map(String) : [];
      return text(name) && text(version) ? [{ ecosystem: text(ecosystem), name: text(name), version: text(version), dev: groups.length > 0 && groups.every((g) => /dev|test/i.test(g)), neededBy: [] }] : [];
    });
  } catch {
    return null;
  } finally {
    fs.rmSync(temp, { recursive: true, force: true });
  }
}

export function compareVersions(a: string, b: string): number {
  const read = (v: string) => {
    const [, numbers, rest] = /^v?(\d+(?:\.\d+)*)(.*)$/.exec(v.split("+")[0]) ?? ["", "0", v];
    return { numbers: numbers.split(".").map(Number), rest };
  };
  const [x, y] = [read(a), read(b)];
  for (let i = 0; i < Math.max(x.numbers.length, y.numbers.length); i++) {
    const d = (x.numbers[i] ?? 0) - (y.numbers[i] ?? 0);
    if (d !== 0) return d;
  }
  if (x.rest === y.rest) return 0;
  // `1.0.0-beta` and `1.0rc1` come before `1.0.0`; `1.0.post1` after it.
  const early = (r: string) => (r === "" ? 1 : /^\.?post/.test(r) ? 2 : 0);
  return early(x.rest) - early(y.rest) || x.rest.localeCompare(y.rest, "en", { numeric: true });
}

/** The version that ends the affected range `version` is in. */
export function fixedAfter(vuln: Json, l: Library): string | undefined {
  const same = (n: unknown) => (l.ecosystem === "PyPI" ? pythonName(text(n)) === l.name : text(n) === l.name);
  for (const affected of (vuln.affected as Json[] | undefined) ?? []) {
    if (!same(obj(affected.package).name)) continue;
    for (const range of (affected.ranges as Json[] | undefined) ?? []) {
      if (range.type === "GIT") continue;
      let since: string | undefined;
      for (const event of (range.events as Json[] | undefined) ?? []) {
        if (event.introduced !== undefined) since = text(event.introduced);
        else if (event.fixed !== undefined && since !== undefined) {
          const fixed = text(event.fixed);
          if ((since === "0" || compareVersions(since, l.version) <= 0) && compareVersions(l.version, fixed) < 0) return fixed;
          since = undefined;
        }
      }
    }
  }
  return undefined;
}

const OSV = "https://api.osv.dev/v1";
const RATING: Record<string, Severity> = { CRITICAL: "high", HIGH: "high", MODERATE: "medium", MEDIUM: "medium", LOW: "low" };

async function ask(url: string, body?: unknown): Promise<Json> {
  const res = await fetch(url, { signal: AbortSignal.timeout(20_000), ...(body === undefined ? {} : { method: "POST", body: JSON.stringify(body) }) });
  if (!res.ok) throw new Error(`osv.dev answered with status ${res.status}`);
  return obj(await res.json());
}

export const askOsv: LookUp = async (libraries) => {
  const out = new Map<string, KnownProblem[]>();
  const idsOf = new Map<Library, string[]>();
  for (let i = 0; i < libraries.length; i += 500) {
    const part = libraries.slice(i, i + 500);
    const { results } = await ask(`${OSV}/querybatch`, { queries: part.map((l) => ({ package: { ecosystem: l.ecosystem, name: l.name }, version: l.version })) });
    if (!Array.isArray(results) || results.length !== part.length) throw new Error("osv.dev gave an answer that could not be read");
    part.forEach((l, k) => {
      const ids = ((obj(results[k]).vulns as Json[] | undefined) ?? []).map((v) => text(v.id));
      if (ids.length > 0) idsOf.set(l, ids);
    });
  }
  const all = [...new Set([...idsOf.values()].flat())];
  const details = new Map((await atOnce(all, (id) => ask(`${OSV}/vulns/${encodeURIComponent(id)}`))).map((v) => [text(v.id), v]));
  for (const [l, ids] of idsOf) {
    // The same problem is often listed twice, by GitHub and by the language's own list; GitHub's has a rating.
    const known = new Set<string>();
    const problems: KnownProblem[] = [];
    for (const v of ids.map((id) => details.get(id) ?? {}).sort((x, y) => Number(text(y.id).startsWith("GHSA")) - Number(text(x.id).startsWith("GHSA")))) {
      const names = [text(v.id), ...((v.aliases as string[] | undefined) ?? [])];
      if (v.withdrawn || !names[0] || names.some((n) => known.has(n))) continue;
      names.forEach((n) => known.add(n));
      const rating = names[0].startsWith("MAL-") ? "high" : (RATING[text(obj(v.database_specific).severity).toUpperCase()] ?? "medium");
      problems.push({ id: names[0], severity: rating, summary: (text(v.summary) || text(v.details)).replace(/\s+/g, " ").slice(0, 120), fixedIn: fixedAfter(v, l) });
    }
    if (problems.length > 0) out.set(keyOf(l), problems);
  }
  return out;
};

const ASVS = "15.2.1";
const CHECK = "old-library";
const RANK: Severity[] = ["low", "medium", "high"];
export const worst = (all: Severity[]): Severity => RANK[Math.max(0, ...all.map((s) => RANK.indexOf(s)))];

export interface LibraryLook {
  findings: SecurityFinding[];
  notes: string[];
  /** Findings that would exist if these libraries had an exact version. */
  unknown: Set<string>;
  /** Names of all libraries that the app itself runs with, without those for development. */
  listed: Set<string>;
}

/** Finds the lines that load one of these libraries. */
export const loads = (names: string[]): RegExp =>
  new RegExp(`(?:\\bfrom|\\bimport|\\brequire(?:\\.resolve)?\\()\\s*\\(?["'\`]?(?:${names.map((n) => n.replace(/[.*+?^${}()|[\]\\]/g, "\\$&").replace(/[-_]/g, "[-_]")).join("|")})(?![\\w-])`, "i");

/** One finding for each library with a known problem, and one for each file that has none. */
export async function libraryFindings(o: { dir: string; files: string[]; lookUp?: LookUp }): Promise<LibraryLook> {
  const findings: SecurityFinding[] = [];
  const unknown = new Set<string>();
  const listed = new Set<string>();
  const add = (file: string, name: string, f: Pick<SecurityFinding, "result" | "reason" | "severity">) =>
    findings.push(projectFinding({ check: CHECK, asvs: ASVS, place: `${name} (${file})`, file, cause: `${CHECK}:${file}`, ...f }));

  const lists = new Map<string, Library[]>();
  /** Folders with a lock file, for each language. */
  const locked = { npm: new Map<string, string>(), python: new Set<string>() };
  // Old versions in test data and examples never run in the app.
  const files = o.files.filter((f) => !PRACTICE.test(f));
  const skipped = o.files.filter((f) => PRACTICE.test(f) && isList(f)).length;
  const notes = skipped > 0 ? [`${skipped} lists of libraries in test and example folders were not looked at.`] : [];
  for (const file of files) {
    const base = path.posix.basename(file);
    const reader = READERS.find(([name]) => name.test(base))?.[1];
    if (!reader && !OTHERS.test(base)) continue;
    const folder = path.posix.dirname(file);
    if (/^(?:package|npm|yarn|pnpm)/.test(base)) locked.npm.set(folder, file);
    try {
      const raw = readText(o.dir, file, MAX_LOCK_BYTES) ?? "";
      const libraries = reader ? reader(raw, file) : await otherLanguage(o.dir, file);
      const loose = /^requirements/.test(base) ? looseRequirements(raw) : [];
      for (const name of loose) unknown.add(`${pythonName(name)} (${file})`);
      if (loose.length > 0) add(file, "libraries without an exact version", { result: "NOT CHECKED", reason: `${loose.length} have none: ${loose.slice(0, 8).join(", ")}. Everybody who installs may get another one; write the versions with pip freeze` });
      if (libraries === null) add(file, "all libraries", { result: "NOT CHECKED", reason: "only OSV-Scanner can read this file, and it is not on this computer or could not read it" });
      else if (libraries.length > 0) {
        lists.set(file, libraries);
        if (libraries.some((l) => l.ecosystem === "PyPI")) locked.python.add(folder);
      }
    } catch {
      add(file, "all libraries", { result: "NOT CHECKED", reason: "the file could not be read" });
    }
  }
  for (const file of files.filter((f) => /^(?:pyproject\.toml|setup\.py)$/.test(path.posix.basename(f)))) {
    if (!locked.python.has(path.posix.dirname(file))) add(file, "Python libraries", { result: "NOT CHECKED", reason: "no file here lists the exact versions; write one, for example with pip freeze > requirements.txt" });
  }
  for (const file of files.filter((f) => path.posix.basename(f) === "package.json")) {
    // In a workspace, the lock file stands in a folder above, and names this one.
    const folder = path.posix.dirname(file);
    let above = folder;
    while (!locked.npm.has(above) && above !== ".") above = path.posix.dirname(above);
    const lock = locked.npm.get(above);
    if (lock && covers(lock, readText(o.dir, lock, MAX_LOCK_BYTES) ?? "", path.posix.relative(above, folder))) continue;
    try {
      const raw = readText(o.dir, file) ?? "{}";
      const exact = packageJson(raw);
      if (exact.length > 0) lists.set(file, exact);
      const all = Object.keys(obj(obj(JSON.parse(raw)).dependencies));
      const open = all.filter((name) => !exact.some((l) => l.name === name));
      for (const name of open) unknown.add(`${name} (${file})`);
      if (open.length > 0) add(file, "libraries without an exact version", { result: "NOT CHECKED", reason: `${open.length} of ${all.length} have none, because there is no lock file: ${open.slice(0, 8).join(", ")}. Everybody who installs may get another one, so commit package-lock.json` });
    } catch {
      add(file, "all libraries", { result: "NOT CHECKED", reason: "the file could not be read" });
    }
  }
  if (lists.size === 0) {
    if (findings.length === 0) add("the project", "all libraries", { result: "DOESN'T APPLY", reason: "no file that lists libraries was found" });
    return { findings, notes, unknown, listed };
  }

  for (const l of [...lists.values()].flat()) if (!l.dev) listed.add(l.name);
  const unique = new Map([...lists.values()].flat().map((l) => [keyOf(l), l]));
  let problems: Map<string, KnownProblem[]>;
  try {
    problems = await (o.lookUp ?? askOsv)([...unique.values()]);
  } catch (e) {
    for (const file of lists.keys()) add(file, "all libraries", { result: "NOT CHECKED", reason: `the public list could not be asked: ${(e as Error).message}` });
    return { findings, notes, unknown, listed };
  }
  for (const [file, libraries] of lists) {
    const byName = new Map<string, Library[]>();
    for (const l of libraries) if (problems.has(keyOf(l))) byName.set(l.name, [...(byName.get(l.name) ?? []), l]);
    const onlyDev: string[] = [];
    for (const [name, versions] of byName) {
      const used = versions.filter((l) => !l.dev);
      if (used.length === 0) {
        onlyDev.push(name);
        continue;
      }
      const found = used.flatMap((l) => problems.get(keyOf(l)) ?? []);
      const known = [...new Map(found.map((p) => [p.id, p])).values()].sort((a, b) => RANK.indexOf(b.severity) - RANK.indexOf(a.severity));
      const fixes = found.flatMap((p) => p.fixedIn ?? []).sort(compareVersions);
      const installed = [...new Set(used.map((l) => l.version))].join(" and ");
      const by = [...new Set(used.flatMap((l) => l.neededBy))];
      const what = `version ${installed} has ${known.length} known problem${known.length > 1 ? "s" : ""}, the worst is ${known[0].id}: ${known[0].summary}`;
      const pulled = by.length ? `. It is needed by ${by.slice(0, 3).join(", ")}` : "";
      const open = known.filter((p) => !p.fixedIn).length;
      add(file, name, {
        result: fixes.length > 0 ? "HOLE PROVEN" : "POSSIBLE",
        severity: known[0].severity,
        reason: fixes.length > 0 ? `${what}. Fixed in ${fixes.at(-1)}${open ? `, except ${open} without a fix` : ""}${pulled}` : `${what}. There is no fixed version yet, so look for another library or whether the app uses that part${pulled}`,
      });
    }
    if (onlyDev.length > 0) {
      add(file, "libraries for development", {
        result: "POSSIBLE",
        severity: "low",
        reason: `${onlyDev.length} with known problems, but used only for development: ${onlyDev.slice(0, 8).join(", ")}${onlyDev.length > 8 ? " and more" : ""}`,
      });
    }
    const own = libraries.filter((l) => !l.dev).length;
    if (own > 0 && onlyDev.length === byName.size) add(file, "libraries of the app", { result: "SAFE", reason: `${own} versions, none with a known problem` });
  }
  return { findings, unknown, listed, notes: [...notes, `Names and versions of public libraries (${unique.size}) were compared with osv.dev, and nothing else was sent. A known problem in a library does not say whether this app can be attacked through it.`] };
}
