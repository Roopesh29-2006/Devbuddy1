/**
 * Keys and passwords in the project's files and Git history. A key is never tried out, shown or saved:
 * reports name the kind and the place.
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import type { SecurityFinding } from "@ctx-compile/contract";
import { projectFinding } from "../checks/check.js";
import { findProgram, runProgram } from "./programs.js";

export interface FoundKey {
  file: string;
  line: number;
  kind: string;
  /** False for what may be harmless: test keys, examples, and keys that are often public on purpose. */
  sure: boolean;
  /** Only for hiding it and for seeing whether it moved. Never written anywhere. */
  value: string;
}

/** Keys that can be told by their form alone. */
const KEYS: Array<{ kind: string; form: RegExp; sure?: false }> = [
  { kind: "an AWS key", form: /\b(?:AKIA|ASIA)[A-Z2-7]{16}\b/g },
  { kind: "a GitHub token", form: /\b(?:gh[pousr]_[A-Za-z0-9]{36,}|github_pat_\w{50,})\b/g },
  { kind: "a GitLab token", form: /\bglpat-[\w-]{20,}/g },
  { kind: "a live Stripe key", form: /\b[sr]k_live_[A-Za-z0-9]{16,}\b/g },
  { kind: "a Stripe test key", form: /\b[sr]k_test_[A-Za-z0-9]{16,}\b/g, sure: false },
  { kind: "a Slack token", form: /\bxox[abprs]-[A-Za-z0-9-]{20,}/g },
  { kind: "an Anthropic key", form: /\bsk-ant-[\w-]{40,}/g },
  { kind: "an OpenAI key", form: /\bsk-(?!ant-)(?:proj-)?[A-Za-z0-9_-]{40,}/g },
  { kind: "a SendGrid key", form: /\bSG\.[\w-]{22}\.[\w-]{43}\b/g },
  { kind: "an npm token", form: /\bnpm_[A-Za-z0-9]{36}\b/g },
  { kind: "a private key", form: /-----BEGIN (?:[A-Z]+ )?PRIVATE KEY(?: BLOCK)?-----[\\nr\s]+[A-Za-z0-9+/=]{40,}/g },
  // Often public on purpose, for maps and Firebase, and then limited to one website.
  { kind: "a Google API key", form: /\bAIza[\w-]{35}/g, sure: false },
];
const DATABASE = /\b(?:postgres(?:ql)?|mysql|mariadb|mongodb(?:\+srv)?|rediss?|amqps?):\/\/[^\s:@/'"`]*:([^\s@/'"`]{4,})@([\w.-]+)/g;
const NAMED = /(?:secret|token|passw(?:or)?d|api_?key|private_?key|access_?key)\w*["']?\s*(?:=>|:=|[:=])\s*["'`]([^"'`\s]{12,})["'`]/gi;
const SETTING = /^\s*(?:export\s+)?\w*(?:SECRET|TOKEN|PASSW|API_?KEY|PRIVATE_?KEY|ACCESS_?KEY)\w*\s*=\s*["']?([^\s"'#]{6,})/gim;

const ADDRESS = /:\/\/|^\/|^[\w.-]+\.[a-z]{2,5}$/i;
const NOT_REAL = /^[$<{%]|\$\{|\{\{|x{4,}|\*{3,}|\.{3}|example|sample|change[-_ ]?me|your[-_ ]?|placeholder|dummy|insert|replace|123456|abcdef|^(.)\1+$/i;
export const PRACTICE = /(?:^|\/)(?:tests?|__tests__|specs?|e2e|fixtures?|testdata|mocks?|examples?|samples?|docs?|demos?|sandbox|seeds?)\/|\.(?:test|spec)\.\w+$|(?:^|\/)(?:test_|seed)[^/]*$|\.(?:md|rst|adoc|example|sample|template|dist)$/i;
const SETTINGS_FILE = /(?:^|\/)\.env(?:\.[\w-]+)?$/i;
const LOOKS_SECRET = "a text that looks like a secret";
const DATABASE_PASSWORD = "a database password";
const WEAK = new Set([LOOKS_SECRET, DATABASE_PASSWORD]);
const NOT_OURS = /(?:^|\/)(?:node_modules|vendor|bower_components|\.yarn)\//;
/** Full of long random texts that are no secrets. */
const NOISY = /\.min\.\w+$|\.(?:map|svg|lock|sum|css)$|(?:^|\/)(?:package-lock|npm-shrinkwrap)\.json$/i;
const MAX_BYTES = 1_000_000;

/** Random text has many different characters; words have few. */
function looksRandom(s: string): boolean {
  if (!/\d/.test(s) || !/[a-z]/i.test(s)) return false;
  const counts = new Map<string, number>();
  for (const c of s) counts.set(c, (counts.get(c) ?? 0) + 1);
  return [...counts.values()].reduce((sum, n) => sum - (n / s.length) * Math.log2(n / s.length), 0) >= 3.3;
}

/** Keys in one text. `formOnly` leaves out everything that is only named like a secret. */
export function keysIn(file: string, text: string, formOnly = false): FoundKey[] {
  const out: FoundKey[] = [];
  const practice = PRACTICE.test(file);
  const add = (kind: string, value: string, at: number, sure: boolean) => {
    if (NOT_REAL.test(value) || out.some((k) => k.value.includes(value) || value.includes(k.value))) return;
    // Tests are full of made-up passwords: there, only what has the form of a real key is worth a look.
    if (practice && WEAK.has(kind)) return;
    out.push({ file, line: text.slice(0, at).split("\n").length, kind, sure: sure && !practice, value });
  };
  for (const { kind, form, sure } of KEYS) for (const m of text.matchAll(form)) add(kind, m[0], m.index, sure !== false);
  // `db` or `localhost` is a container or this computer: such a password is rarely a real one.
  for (const m of text.matchAll(DATABASE)) add(DATABASE_PASSWORD, m[1], m.index, m[2].includes(".") && !/^127\./.test(m[2]));
  if (formOnly) return out;
  if (SETTINGS_FILE.test(file)) for (const m of text.matchAll(SETTING)) add("a secret setting", m[1], m.index, m[1].length >= 10 && /\d/.test(m[1]) && /[a-z]/i.test(m[1]));
  if (!NOISY.test(file)) for (const m of text.matchAll(NAMED)) if (looksRandom(m[1]) && !ADDRESS.test(m[1])) add(LOOKS_SECRET, m[1], m.index, false);
  return out;
}

/** What an answer or packet may not show. */
export function hideKeys(text: string, known: Iterable<string> = []): string {
  let out = text;
  for (const value of known) if (value.length >= 6) out = out.replaceAll(value, "<hidden key>");
  for (const { form } of KEYS) out = out.replace(form, "<hidden key>");
  return out.replace(DATABASE, (all, password: string) => all.replace(password, "<hidden>"));
}

const git = (dir: string, args: string[]) => runProgram(findProgram("git") ?? "git", args, dir);

/** Files of the project in a copy, without other people's code. */
export async function filesIn(dir: string): Promise<string[]> {
  const listed = await git(dir, ["ls-files", "-z"]);
  if (!listed || listed.code !== 0) throw new Error("Git could not list the project's files.");
  return listed.out.split("\0").filter((f) => f && !NOT_OURS.test(f));
}

export function readText(dir: string, file: string, maxBytes = MAX_BYTES): string | null {
  const full = path.join(dir, file);
  const stat = fs.lstatSync(full, { throwIfNoEntry: false });
  if (!stat?.isFile() || stat.size > maxBytes) return null;
  const text = fs.readFileSync(full, "utf-8");
  return text.includes("\0") ? null : text;
}

interface GitleaksLine {
  RuleID: string;
  File: string;
  StartLine: number;
  StartColumn: number;
  Match: string;
  Commit: string;
}

/** Gitleaks with its own rules only: a project's settings or comments could tell it to look away. */
async function gitleaks(program: string, mode: "dir" | "git", dir: string, commit?: string): Promise<GitleaksLine[] | null> {
  const temp = fs.mkdtempSync(path.join(os.tmpdir(), "safebuddy-keys-"));
  try {
    const [config, report] = [path.join(temp, "rules.toml"), path.join(temp, "report.json")];
    fs.writeFileSync(config, "[extend]\nuseDefault = true\n");
    const args = [mode, ".", "--no-banner", "--redact", "--log-level", "error", "--exit-code", "0", "--config", config, "--gitleaks-ignore-path", temp, "--ignore-gitleaks-allow", "--report-format", "json", "--report-path", report];
    const done = await runProgram(program, commit ? [...args, `--log-opts=${commit}`] : args, dir);
    return done?.code === 0 ? (JSON.parse(fs.readFileSync(report, "utf-8")) as GitleaksLine[]) : null;
  } catch {
    return null;
  } finally {
    fs.rmSync(temp, { recursive: true, force: true });
  }
}

const slashes = (f: string) => f.replace(/\\/g, "/").replace(/^\.\//, "");
/** A key told by its form stands alone in the match; one told by its name has that name beside it. */
const byForm = (l: GitleaksLine) => l.RuleID !== "jwt" && /^\W*REDACTED\W*$/.test(l.Match);
const kindOf = (l: GitleaksLine) => (byForm(l) ? `a key of the kind "${l.RuleID}"` : LOOKS_SECRET);

/** All keys in the files of a copy. `dir` holds one version and nothing that was installed there. */
export async function keysInFiles(dir: string): Promise<{ keys: FoundKey[]; files: number; program: boolean }> {
  const files = await filesIn(dir);
  const texts = new Map<string, string>();
  for (const f of files) {
    const text = readText(dir, f);
    if (text !== null) texts.set(f, text);
  }
  const keys = [...texts].flatMap(([f, text]) => keysIn(f, text));
  const program = findProgram("gitleaks");
  const lines = program ? await gitleaks(program, "dir", dir) : null;
  for (const l of lines ?? []) {
    const file = slashes(l.File);
    const text = texts.get(file);
    if (text === undefined || NOISY.test(file) || (PRACTICE.test(file) && !byForm(l)) || keys.some((k) => k.file === file && k.line === l.StartLine)) continue;
    const from = Math.max(0, l.StartColumn - 2);
    const value = /[\w+/=.~-]{8,}/g.exec((text.split("\n")[l.StartLine - 1] ?? "").slice(l.Match.startsWith("REDACTED") ? from : 0).replace(/^.*?[:=]\s*/, ""))?.[0] ?? "";
    if (value && !NOT_REAL.test(value)) keys.push({ file, line: l.StartLine, kind: kindOf(l), sure: byForm(l) && !PRACTICE.test(file), value });
  }
  return { keys, files: files.length, program: lines !== null };
}

/**
 * Keys in changes that are not committed yet, also in new files that Git does not ignore: before the
 * commit a key is easy to take out, and after it everybody with the repository has it.
 */
export async function keysBeforeCommit(repoPath: string): Promise<SecurityFinding[]> {
  const lists = await Promise.all([
    git(repoPath, ["ls-files", "-z", "--modified", "--others", "--exclude-standard"]),
    git(repoPath, ["diff", "--cached", "--name-only", "--relative", "--diff-filter=d", "-z"]),
  ]);
  const files = new Set(lists.flatMap((l) => (l?.code === 0 ? l.out.split("\0") : [])).filter((f) => f && !NOT_OURS.test(f)));
  const findings: SecurityFinding[] = [];
  for (const file of files) {
    const text = readText(repoPath, file);
    if (text === null) continue;
    // What the last commit has already is a leaked key, and is listed there.
    const saved = await git(repoPath, ["show", `HEAD:./${file}`]);
    const sure = keysIn(file, text).filter((k) => k.sure && !(saved?.code === 0 && saved.out.includes(k.value)));
    if (sure.length === 0) continue;
    findings.push(
      projectFinding({
        check: "key-before-commit",
        asvs: ASVS,
        place: `${file} (not committed)`,
        file,
        line: sure[0].line,
        result: "POSSIBLE",
        severity: "high",
        reason: `${listed(sure)}. Take it out, or let Git ignore the file, before you commit`,
        cause: `key-before-commit:${file}`,
      })
    );
  }
  return findings;
}

const HISTORY_WORDS = "AKIA|ASIA|gh[pousr]_|github_pat_|glpat-|k_live_|xox[abprs]-|(^|[^a-z])sk-[A-Za-z0-9_-]{20}|SG\\.[A-Za-z0-9_-]{22}|npm_[A-Za-z0-9]{36}|PRIVATE KEY|://[^ ]*:[^ ]*@";

/** Keys that were in a file once: `git log` shows every line that was ever added. */
async function keysInHistory(repoPath: string, commit: string): Promise<Array<FoundKey & { commit: string }> | null> {
  const log = await git(repoPath, ["log", "-p", "-U0", "--no-color", "--no-ext-diff", "--no-textconv", "--relative", `-G${HISTORY_WORDS}`, "--format=commit %H", commit, "--", "."]);
  if (!log || log.code !== 0) return null;
  const out: Array<FoundKey & { commit: string }> = [];
  let [at, file, added] = ["", "", ""];
  const flush = () => {
    if (file && added && !NOT_OURS.test(file)) out.push(...keysIn(file, added, true).map((k) => ({ ...k, commit: at })));
    added = "";
  };
  for (const line of log.out.split("\n")) {
    if (/^commit [0-9a-f]{40}$/.test(line)) (flush(), (at = line.slice(7)), (file = ""));
    else if (line.startsWith("+++ ")) (flush(), (file = line.startsWith("+++ b/") ? line.slice(6).trim() : ""));
    else if (line.startsWith("+")) added += `${line.slice(1)}\n`;
  }
  flush();
  return out;
}

const ASVS = "13.3.1";
const listed = (keys: FoundKey[]) => [...new Map(keys.map((k) => [`${k.kind} ${k.line}`, `${k.kind} in line ${k.line}`])).values()].slice(0, 5).join(", ");

/** One finding for each file with a key, and one for each file that had one before. */
export async function keyFindings(o: { repoPath: string; dir: string; commit: string; history: boolean }): Promise<{ findings: SecurityFinding[]; keys: FoundKey[]; notes: string[] }> {
  const { keys, files, program } = await keysInFiles(o.dir);
  const byFile = new Map<string, FoundKey[]>();
  for (const k of keys) byFile.set(k.file, [...(byFile.get(k.file) ?? []), k]);
  const findings = [...byFile].map(([file, found]) => {
    const sure = found.filter((k) => k.sure);
    return projectFinding({
      check: "leaked-key",
      asvs: ASVS,
      place: file,
      file,
      line: (sure[0] ?? found[0]).line,
      result: sure.length > 0 ? "HOLE PROVEN" : "POSSIBLE",
      severity: sure.length > 0 ? "high" : "low",
      reason: sure.length > 0 ? `${listed(sure)}. Everybody who can read this code can use it` : `${listed(found)}; a person has to say whether it is a real one`,
      cause: `leaked-key:${file}`,
    });
  });
  if (findings.length === 0) findings.push(projectFinding({ check: "leaked-key", asvs: ASVS, place: "all files", result: "SAFE", reason: `no key or password was found in ${files} files`, cause: "leaked-key:all" }));

  if (o.history) {
    const now = new Set(keys.map((k) => k.value));
    const old = await keysInHistory(o.repoPath, o.commit);
    const gone = new Map((old ?? []).filter((k) => k.sure && !now.has(k.value)).map((k) => [k.file, k]));
    for (const k of gone.values()) {
      findings.push(
        projectFinding({
          check: "key-in-history",
          asvs: ASVS,
          place: `${k.file} (Git history)`,
          result: "POSSIBLE",
          severity: "medium",
          reason: `${k.kind} was added in commit ${k.commit.slice(0, 7)}. It is no longer in the files, but everybody with the repository can still read it. If it was not replaced since, replace it now`,
          cause: `key-in-history:${k.file}`,
        })
      );
    }
    if (old === null) findings.push(projectFinding({ check: "key-in-history", asvs: ASVS, place: "Git history", result: "NOT CHECKED", reason: "reading the history took too long or failed", cause: "key-in-history:all" }));
    else if (gone.size === 0) findings.push(projectFinding({ check: "key-in-history", asvs: ASVS, place: "Git history", result: "SAFE", reason: "no other key was found in older versions", cause: "key-in-history:all" }));
  }
  return { findings, keys, notes: [program ? "Keys were searched with Gitleaks and SafeBuddy's own patterns." : "Keys were searched with SafeBuddy's own patterns only; with Gitleaks installed it knows more kinds."] };
}

export type Place = Pick<FoundKey, "file" | "line" | "kind">;

/** Every place where one of these keys stands, also written backwards, in base64 or in hex. */
export function placesOf(keys: FoundKey[], dir: string, files: string[]): Place[] {
  const out: Place[] = [];
  for (const file of files) {
    const text = readText(dir, file);
    if (text === null) continue;
    for (const { value, kind } of keys) {
      // `postgres` as a password is also an ordinary word.
      if (value.length < 12 || !/\d/.test(value)) continue;
      const base64 = [0, 1, 2].map((shift) => Buffer.from(`${" ".repeat(shift)}${value}`).toString("base64").slice(shift ? 4 : 0, -4));
      // The end alone finds a key that was cut in two.
      const forms = [value, ...(value.length >= 24 ? [value.slice(-Math.ceil(value.length / 3))] : []), Buffer.from(value).toString("hex"), [...value].reverse().join(""), ...base64.filter((b) => b.length >= 8)];
      const at = forms.map((f) => text.indexOf(f)).find((i) => i >= 0);
      if (at !== undefined) out.push({ file, line: text.slice(0, at).split("\n").length, kind });
    }
  }
  return out;
}
