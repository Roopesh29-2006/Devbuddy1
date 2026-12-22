/**
 * Shrinks command output before a model reads it.
 *
 * Rules: only known kinds of command are touched, only known noise is dropped (passing tests,
 * progress bars, library stack frames, repeated paths), errors are always kept, and the result
 * is never longer than the input. In a script of several commands, only lines that certainly come
 * from one of them are rewritten, so source code it prints stays exact. Anything else is returned
 * unchanged. The user's own filters come before these rules.
 */
import { compactGit, compactGitDiff, compactGitLog, compactGitStatus, GIT, PASSED_HOOK, tidyGit } from "./gitOutput.js";
import { compactGitHub, compactJson, plainCiLog } from "./githubOutput.js";
import { BUILT_IN_FILTERS, filterLines, matchesCommand, type OutputFilter } from "./outputFilters.js";
import { capLines, cleanLines, collapseRepeats, foldPaths, onRuns, plainLines } from "./outputLines.js";
import { printedCommands, type PrintedScript } from "./shellScript.js";

export { BUILT_IN_FILTERS, failedTests, filterLines, matchesCommand } from "./outputFilters.js";
export type { FilterTest, OutputFilter } from "./outputFilters.js";
export { printedCommands, splitScript, UnsupportedScript } from "./shellScript.js";
export type { Segment } from "./shellScript.js";

export type OutputKind =
  | "test"
  | "build"
  | "install"
  | "git"
  | "git-status"
  | "git-log"
  | "git-diff"
  | "github"
  | "json"
  | "search"
  | "list"
  | "table"
  | "logs"
  | "mixed";

export interface CompressedOutput {
  /** One of `OutputKind`, or the name of the filter that did it. */
  kind: string | null;
  text: string;
  /** False when the original text is returned as it was. */
  changed: boolean;
  /** True when only layout and hints were dropped, so nobody needs the original. */
  complete: boolean;
}

/** Shorter output stays as it is; the second number is for changes that lose nothing. */
const MIN_CHARS = 300;
const MIN_LAYOUT_CHARS = 150;

const GIT_WORK =
  "add|am|apply|bisect|blame|branch|checkout|cherry-pick|clean|clone|commit|fetch|gc|init|maintenance|merge|mv|pull|push|rebase|remote|reset|restore|revert|rm|stash|submodule|switch|tag|worktree";
/** Prints the names of files, or a whole old file. */
const GIT_NAMES = String.raw`(?:ls-files|ls-tree\b.* --name-only|diff\b.* --name-only|tag(?: (?:-l|--list))?(?: [^-]\S*)?$)`;
const GIT_FILE = String.raw`show\b.*\s[^\s:]+:[^\s]`;

const KIND_PATTERNS: Array<[OutputKind, RegExp]> = [
  ["list", new RegExp(`^${GIT} ${GIT_NAMES}`)],
  ["git-status", new RegExp(`^${GIT} status\\b`)],
  ["git-log", new RegExp(`^${GIT} log\\b`)],
  ["git-diff", new RegExp(`^(?:${GIT} (?:diff|(?!${GIT_FILE})show|stash show)|gh pr diff|glab mr diff)\\b`)],
  ["git", new RegExp(`^(?:${GIT} (?:${GIT_WORK})|gt \\w+|gh (?:pr checkout|repo (?:clone|sync)))\\b`)],
  [
    "install",
    /^(?:npm (?:i|install|ci|add)|pnpm (?:i|install|add)|yarn(?: install| add)?|(?:python -m )?pip3? install|uv (?:sync|add|pip install))(?:\s|$)/,
  ],
  [
    "test",
    /^(?:npm (?:run )?t(?:est)?(?:[:\s]|$)|(?:pnpm|yarn) (?:run )?test|(?:npx )?(?:vitest|jest|mocha|playwright test)\b|node --test|(?:python3? -m )?pytest\b|go test|cargo (?:nextest|test)|dotnet test|make (?:test|check)$|(?:bundle exec )?rspec\b|(?:npx )?(?:turbo|nx)(?: run)? test\b|(?:\.?[/\\])?(?:mvnw?|gradlew?)(?:\.cmd|\.bat)?\b.*\b(?:test|verify)\b)/,
  ],
  [
    "build",
    new RegExp(
      "^(?:" +
        [
          String.raw`(?:npm|pnpm|yarn|bun) run (?:build|lint|typecheck|type-check|check)`,
          String.raw`(?:npx )?(?:tsc|vue-tsc|eslint|oxlint|stylelint|markdownlint(?:-cli2)?|vite build|next build|webpack|rollup|tsup|esbuild|biome)\b`,
          String.raw`(?:npx )?(?:prettier\b.* (?:--check|-c)|(?:turbo|nx)(?: run)? (?:build|lint|typecheck))\b`,
          String.raw`(?:python3? -m )?(?:ruff check|mypy|flake8|pylint|basedpyright|pyright)\b|ty check\b|(?:uvx?|poetry) run (?:ruff check|mypy|pyright)\b`,
          String.raw`golangci-lint run|(?:bundle exec )?rubocop\b|dotnet build|terraform (?:plan|validate)\b|docker (?:compose )?build\b`,
          String.raw`(?:shellcheck|hadolint|yamllint|actionlint|tflint|ktlint|detekt|swiftlint(?: lint)?|pre-commit run)\b`,
          String.raw`make(?: (?:build|lint|all))?$|cargo (?:build|check|clippy)|go (?:build|vet)`,
          String.raw`(?:\.?[/\\])?(?:mvnw?|gradlew?)(?:\.cmd|\.bat)?\b`,
        ].join("|") +
        ")"
    ),
  ],
  ["search", new RegExp(`^(?:rg|grep|${GIT} grep)\\b`)],
  ["list", /^(?:ls|find|tree|fd)\b(?!.*\s-(?:exec|delete|ok|print0|printf)\b)/],
  ["table", /^(?:docker (?:ps|images|(?:container|image|volume|network) ls|compose ps)|kubectl get)\b(?!.*(?:-o|--output|--format)\b)/],
  [
    "logs",
    /^(?:docker (?:compose )?logs|kubectl logs|journalctl|gh run view\b.*--log(?:-failed)?|glab ci trace|(?:cat|tail|head)\b(?: -(?:n ?)?\d+)? \S+\.log)(?:\s|$)/,
  ],
  [
    "github",
    /^(?:gh (?:(?:pr|issue|release|repo|run) view|pr checks|run watch)|glab (?:mr|issue|release|repo) view)\b(?!.* (?:--json|--web|-w|--jq|-q|--template|-t)\b)/,
  ],
  [
    "json",
    /^(?:(?:gh|glab) api|gh\b.* --json|docker(?: \w+)? inspect|kubectl\b.* (?:-o|--output)[ =]?json|aws|az|gcloud\b.* --format[ =]json|npm\b.* --json)\b/,
  ],
];

/** What `tail` leaves of these is short already; a longer tail goes through `ctx-compile run`. */
const RUN_KINDS = new Set<OutputKind | null>(["test", "build", "install"]);

function kindOf({ commands, whole }: PrintedScript): OutputKind | null {
  if (!whole || commands.length === 0) return null;
  const kinds = commands.map(({ text, cut }) => {
    const kind = KIND_PATTERNS.find(([, re]) => re.test(text))?.[0] ?? null;
    return cut && RUN_KINDS.has(kind) ? null : kind;
  });
  if (kinds.includes(null)) return null;
  if (kinds.every((k) => k === kinds[0])) return kinds[0];
  // "build && test" prints both; the test rules cover build noise as well.
  return kinds.every((k) => RUN_KINDS.has(k)) ? "test" : null;
}

/** The kind of output a shell command prints, or null when it should be left alone. */
export function classifyCommand(command: string): OutputKind | null {
  return kindOf(printedCommands(command));
}

/** Library and runtime frames: the reader needs the frames in their own code. */
const FOREIGN_FRAME =
  /^\s*at .*(?:node:internal|node_modules|\(node:|java\.base|org\.junit|org\.apache\.maven|jdk\.internal|org\.springframework)|^\s+at (?:node:|async Promise\.all)|^\s+(?:async )?[\w$<][\w$.<>[\] ]* \((?:node:[a-z]|[^()]*[\\/]node_modules[\\/])/;

const NPM_BANNER = /^> \S+(?:@\S+)? (?!.*\bFAILED$)\S+|^npm notice/;

const PASSING_TEST =
  /^\s*(?:✔|✓|√|☑)\s|^\s*ok \d+\b|^\s*PASS\b|^\s*--- PASS|^\s*=== (?:RUN|PAUSE|CONT)|\bPASSED\b(?!.*FAILED)|^test .* \.\.\. ok$|^\[INFO\]\s*(?:$|-+|Tests run:.*Failures: 0, Errors: 0.*-- in|Running )|^\s*# Subtest:|^\s*1\.\.\d+$|^ {2,}(?:duration_ms|type): /;

/** What Node's TAP report says about every failure or every run. */
const TAP_NOISE =
  /^TAP version \d+$|^(?:#|ℹ) (?:suites|cancelled|skipped|todo) 0$|^\s+(?:failureType: 'testCodeFailure'|code: 'ERR_ASSERTION'|name: 'AssertionError')$/;

const PYTEST_START = /^=+ test session starts =+$/;
const PYTEST_HEADER =
  /^(?:=+ test session starts =+|platform \S+ -- Python .*|(?:cachedir|rootdir|configfile|testpaths|plugins|asyncio): .*|(?:collecting \.\.\. ?)?(?:collected \d+ items?)?)$/;
/** Dots and letters per file; every failing test is named again further down. */
const PYTEST_PROGRESS = /^(?:\S+\.py )?[.FEsxX]+\s+\[\s*\d+%\]$/;
/** cargo's own bookkeeping. Failing tests are listed again under "failures:", with their panics. */
const CARGO_NOISE =
  /^\s*(?:Finished `\w+` profile .*|Running (?:unittests )?\S+ \(.*|Doc-tests \S+|Compiling \S+ v.*)$|^running \d+ tests?$|^test \S+(?: - should panic)? \.\.\. (?:ok|FAILED)$|^test result: ok\. 0 passed; 0 failed; 0 ignored;|^note: run with `RUST_BACKTRACE/;

/** "======= FAILURES =======" */
const RULER = /^([=_])\1{3,} (.+?) \1{3,}$/;

function compactTests(all: string[]): string[] {
  const pytest = all.some((l) => PYTEST_START.test(l));
  const cargo = all.some((l) => l.startsWith("test result: "));
  const lines = all
    .filter(
      (l) =>
        !TAP_NOISE.test(l) &&
        !PYTEST_PROGRESS.test(l) &&
        !(pytest && PYTEST_HEADER.test(l)) &&
        !(cargo && CARGO_NOISE.test(l))
    )
    .map((l) =>
      l.startsWith("test result: ")
        ? l.replace(/; 0 (?:ignored|measured|filtered out)/g, "")
        : l.replace(RULER, "$1$1$1 $2 $1$1$1")
    );
  const out: string[] = [];
  let skippingYaml = false;
  let lastWasPassing = false;
  for (const line of lines) {
    // TAP prints a "---" ... "..." block after each result; drop it for passing tests only.
    if (skippingYaml) {
      if (/^\s*\.\.\.$/.test(line)) skippingYaml = false;
      continue;
    }
    if (lastWasPassing && /^\s*---$/.test(line)) {
      skippingYaml = true;
      continue;
    }
    lastWasPassing = /^\s*ok \d+\b/.test(line);
    if (PASSING_TEST.test(line) || FOREIGN_FRAME.test(line) || NPM_BANNER.test(line)) {
      continue;
    }
    if (line !== "" || (out.length > 0 && out[out.length - 1] !== "")) out.push(line);
  }
  return out;
}

/** Groups `file(line,col): message` and `file:line:col: message` under one heading per file. */
function groupByFile(lines: string[]): string[] {
  const re = /^(\S[^():]*?(?:\.\w+))(?:\((\d+),(\d+)\)|:(\d+)(?::(\d+))?)\s*[:-]\s?(.*)$/;
  const groups = new Map<string, string[]>();
  const order: Array<string | { file: string }> = [];
  for (const line of lines) {
    const m = re.exec(line);
    if (!m) {
      order.push(line);
      continue;
    }
    const at = m[2] ? `${m[2]}:${m[3]}` : m[5] ? `${m[4]}:${m[5]}` : m[4];
    let rows = groups.get(m[1]);
    if (!rows) {
      groups.set(m[1], (rows = []));
      order.push({ file: m[1] });
    }
    const row = `  ${at} ${m[6].trim()}`;
    if (!rows.includes(row)) rows.push(row); // dotnet prints every error twice
  }
  return order.flatMap((o) =>
    typeof o === "string" ? [o] : [o.file, ...(groups.get(o.file) ?? [])]
  );
}

const BUILD_NOISE =
  /^\s*(?:transforming|rendering chunks|computing gzip size|Download(?:ing|ed)?\b|Progress|(?:Compiling|Checking|Fresh) \S+ v|Updating \S+ index|Blocking waiting for file lock|go: downloading |Determining projects to restore|Restored \S+\.csproj|All projects are up-to-date for restore|#\d+ (?:sha256:|extracting|transferring|DONE|CACHED|\.\.\.)|=> => |\S+: (?:Refreshing state|Reading|Read complete)|\[INFO\]\s*(?:$|-+))/;

function compactBuild(lines: string[]): string[] {
  return groupByFile(
    lines.filter((l) => !BUILD_NOISE.test(l) && !NPM_BANNER.test(l) && !FOREIGN_FRAME.test(l) && !PASSED_HOOK.test(l))
  );
}

function compactInstall(lines: string[]): string[] {
  return lines.filter(
    (l) =>
      l !== "" &&
      !NPM_BANNER.test(l) &&
      !/^\s*(?:Collecting|Downloading|Using cached|Requirement already satisfied|Progress|Preparing|Resolving|━)|looking for funding|npm fund|^\s*\d+ packages are looking/.test(l)
  );
}

const SKIP_INSIDE = /(?:^|\/)(node_modules|\.git|\.venv|venv|__pycache__|\.next|\.gradle)\//;
const MAX_LISTED = 400;

const fileSize = (bytes: number) =>
  bytes < 1024 ? `${bytes}` : bytes < 1048576 ? `${Math.round(bytes / 1024)}K` : `${(bytes / 1048576).toFixed(1)}M`;

/** `ls -R` as plain paths, or null when this is some other listing. */
function pathsOfFolders(lines: string[]): string[] | null {
  if (!lines.some((l) => l.endsWith(":")) || !lines.every((l) => /^[^\s:*]*:?$/.test(l))) return null;
  let dir = "";
  return lines.flatMap((l) => {
    if (!l.endsWith(":")) return l ? [dir + l] : [];
    dir = `${l.slice(0, -1).replace(/\/$/, "")}/`;
    return [];
  });
}

const LS_ROW = /^([dlcbps-])[rwxsStT-]{9}[.+@]?\s+\d+\s+\S+\s+\S+\s+(\d+)\s+\S+\s+\d+\s+[\d:]+\s(.+)$/;

/** Rows of `ls -l` as name and size; every other line stays. */
function compactRows(lines: string[]): string[] {
  return lines.flatMap((l, i) => {
    if (/^total \d+/.test(l) && (LS_ROW.test(lines[i + 1] ?? "") || lines.length === 1)) return [];
    const m = LS_ROW.exec(l);
    if (!m) return [l];
    if (/^\.\.?\/?$/.test(m[3])) return [];
    return [m[1] === "d" ? `${m[3].replace(/\/$/, "")}/` : `${m[3]} ${fileSize(Number(m[2]))}`];
  });
}

/** What the tool says about its work, between the names. */
const LIST_MESSAGE = /^(?:warning|error|fatal|hint|find|ls|fd|tree|\[fd error\]): /;

/** `ls -l` without rights, owner and date; long path lists grouped by folder. Every name is kept. */
function compactList(command: string, all: string[]): string[] {
  const messages = all.filter((l) => LIST_MESSAGE.test(l));
  const printed = all.filter((l) => !LIST_MESSAGE.test(l));
  const lines = pathsOfFolders(printed) ?? printed;
  if (lines.some((l) => LS_ROW.test(l))) return compactRows(all);
  if (lines.some((l) => l !== "" && !/^[\w@./][^\s:*]*\/|^\.?[\w.@-]+$/.test(l))) return all; // not a plain path list
  const hidden = new Map<string, number>();
  const names = lines.filter((l) => {
    const generated = SKIP_INSIDE.exec(l);
    if (!generated) return l !== "";
    const at = l.slice(0, generated.index + generated[0].length);
    hidden.set(at, (hidden.get(at) ?? 0) + 1);
    return false;
  });
  const out = [...tidyGit(command, messages), ...foldPaths(names.slice(0, MAX_LISTED))];
  for (const [dir, n] of hidden) out.push(`${dir}: ${n} entries`);
  if (names.length > MAX_LISTED) out.push(`(${names.length - MAX_LISTED} more)`);
  return out;
}

/** Columns that say nothing about the state of a container. */
const DROPPED_COLUMNS = new Set(["COMMAND", "CREATED"]);

/** Fixed-width tables: single spacing, without the columns nobody asked about. */
function compactTable(lines: string[]): string[] {
  const header = lines[0] ?? "";
  const heads = Array.from(header.matchAll(/\S+(?: \S+)*/g), (m) => ({ name: m[0], at: m.index }));
  if (heads.length < 2 || header !== header.toUpperCase()) return lines;
  return lines.map((l) =>
    heads
      .map((h, i) => (DROPPED_COLUMNS.has(h.name) ? null : l.slice(h.at, heads[i + 1]?.at).trim() || "-"))
      .filter((c) => c !== null)
      .join("  ")
  );
}

/** What two log lines have in common: times, ids and measured values replaced. Short numbers stay (status codes). */
const logShape = (line: string) =>
  line
    .replace(/\d{4}-\d\d-\d\d[T ]\d\d:\d\d:\d\d\S*|\b\d\d:\d\d:\d\d(?:[.,]\d+)?/g, "#")
    .replace(/\b(?:[0-9a-f]{8,}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})\b/gi, "#")
    .replace(/\b\d+(?:\.\d+)?\s?(?:ms|s|us|kB|KB|MB|B)\b|\b\d+\.\d+\b|\b\d{4,}\b/g, "#");

const LOG_WINDOW = 12;

/** Repeated log lines are shown once with a count; lines that differ in more than times and ids all stay. */
function compactLogs(lines: string[]): string[] {
  const out: Array<{ line: string; n: number }> = [];
  const recent = new Map<string, { line: string; n: number }>();
  for (const line of lines) {
    const shape = logShape(line);
    const seen = line === "" ? undefined : recent.get(shape);
    if (seen) {
      seen.n++;
      recent.delete(shape); // back to the end: it is the most recent again
      recent.set(shape, seen);
      continue;
    }
    const entry = { line, n: 1 };
    out.push(entry);
    recent.set(shape, entry);
    if (recent.size > LOG_WINDOW) recent.delete(recent.keys().next().value as string);
  }
  return out.map(({ line, n }) => (n > 1 ? `${line} (x${n} alike)` : line));
}

/** `path:12:text`, as grep prints it. */
const MATCH = /^((?:[A-Za-z]:)?(?=[^:]*[./])[^\s:*?"<>|]+):(\d+:[^]*)$/;

/** Matches that follow each other in one file, under one heading. */
function groupMatches(lines: string[]): string[] {
  const out: string[] = [];
  const rows = lines.map((l) => MATCH.exec(l));
  rows.forEach((m, i) => {
    if (!m) return out.push(lines[i]);
    const again = rows[i - 1]?.[1] === m[1];
    if (!again && rows[i + 1]?.[1] !== m[1]) return out.push(lines[i]);
    if (!again) out.push(m[1]);
    out.push(` ${m[2]}`);
  });
  return out;
}

const LONG_LINE = 1000;

/** The start and the end of a line that no person would read: data, minified code, a PATH. */
function cutLongLine(line: string): string {
  if (line.length <= LONG_LINE || (line.match(/ /g)?.length ?? 0) / line.length > 0.12) return line;
  return `${line.slice(0, 400)} [... ${line.length - 550} characters ...] ${line.slice(-150)}`;
}

/** A path on a line of its own; not a bare name that only ends in a slash, like `ls -F` writes. */
const PATH_ROW = /^(?=\S*\/[^\s/])((?:[A-Za-z]:\/|~?\/|(?:\.\.?\/)+)?[\w@.([+-][^\s:*?"'<>|`,;={}]*)$/;
const LISTS_PATHS = new RegExp(
  `\\b(?:find|fd|${GIT} ls-(?:files|tree))\\s|\\b(?:rg|grep)\\b.*\\s(?:-\\w*l\\w*|--files\\S*)\\s|--name-only\\b`
);

interface Step {
  lines: string[];
  complete: boolean;
}

/** Output of several commands, or of a pipe: only lines whose origin is certain change. */
function compactMixed(command: string, printed: string[]): Step {
  let lines = printed;
  if (/\b(?:git|yadm)\s/.test(command)) lines = tidyGit(command, lines);
  if (/\bgh run view\b.*--log/.test(command)) lines = plainCiLog(lines);
  // Before the matches: their headings are paths as well.
  if (LISTS_PATHS.test(command)) {
    lines = onRuns(lines, PATH_ROW, (rows) => foldPaths(rows.map((r) => r[1]), { keepOrder: true }), 3);
  }
  if (/\b(?:grep|rg)\b/.test(command)) lines = groupMatches(lines);
  const grouped = lines.length;
  if (/\bls\s+-\w*l/.test(command)) lines = compactRows(lines);
  const cut = lines.map(cutLongLine);
  return { lines: cut, complete: lines.length === grouped && cut.every((l, i) => l === lines[i]) };
}

/** Rules that say so when they leave something out. */
const LAYOUT_KINDS = new Set<OutputKind>(["git", "git-status", "git-log", "git-diff", "search", "list"]);
const LEFT_OUT = /^\(\d+ (?:more|lines? (?:of a generated file )?left out)\)$|: \d+ entries$/;

/** Output of one kind of command, from the lines as printed. */
function compactKind(kind: OutputKind, command: string, printed: string[]): Step {
  if (kind === "json") {
    const json = compactJson(command, printed.join("\n"));
    return json ? { lines: [json.text], complete: json.complete } : { lines: printed, complete: true };
  }
  const exact = () => printed.flatMap(plainLines);
  const clean = () => cleanLines(printed.join("\n"));
  const rules: Record<Exclude<OutputKind, "mixed" | "json">, () => string[]> = {
    test: () => capLines(collapseRepeats(compactTests(clean()))),
    build: () => capLines(collapseRepeats(compactBuild(clean()))),
    install: () => capLines(collapseRepeats(compactInstall(clean()))),
    git: () => compactGit(command, exact()),
    "git-status": () => compactGitStatus(command, exact()),
    "git-log": () => compactGitLog(command, exact()),
    "git-diff": () => compactGitDiff(command, exact()),
    github: () => compactGitHub(command, clean()),
    search: () => groupMatches(exact()), // every match is kept
    list: () => compactList(command, clean()),
    table: () => compactTable(clean()),
    // A CI log is mostly the output of tests and builds.
    logs: () => capLines(compactLogs(/^(?:gh|glab)\b/.test(command) ? compactTests(plainCiLog(clean())) : clean())),
  };
  const lines = kind === "mixed" ? printed : rules[kind]();
  const complete =
    LAYOUT_KINDS.has(kind) &&
    !lines.some((l) => LEFT_OUT.test(l)) &&
    !(kind === "git-log" && hasBodies(printed, lines)) &&
    !(kind === "list" && printed.some((l) => LS_ROW.test(l)));
  return { lines, complete };
}

/** True when the short form of a log dropped more than the first line of a message. */
const hasBodies = (printed: string[], short: string[]) =>
  !short.some((l) => l.startsWith("commit ")) && printed.filter((l) => /^ {4}\S/.test(l)).length > short.length;

/** The first filter for everything the script prints, and before it those that name single lines. */
function applyFilters(
  { commands, whole }: PrintedScript,
  lines: string[],
  filters: readonly OutputFilter[]
): Step & { name: string | null } {
  let step: Step & { name: string | null } = { lines, complete: true, name: null };
  for (const f of filters) {
    const n = commands.filter((c) => matchesCommand(f, c.text)).length;
    const all = whole && n > 0 && n === commands.length;
    if (!all && !(n > 0 && f.anywhere)) continue;
    const after = filterLines(f, step.lines, !all);
    if (after.length !== step.lines.length || after.some((l, i) => l !== step.lines[i])) {
      step = { lines: after, complete: step.complete && Boolean(f.quiet), name: step.name ?? f.name };
    }
    if (all) break;
  }
  return step;
}

/** A small gain is not worth showing the model something other than the real output. */
function worthIt(kind: OutputKind | null, complete: boolean, length: number, gain: number): boolean {
  if (complete) return length >= MIN_LAYOUT_CHARS && (gain >= 100 || (gain >= 40 && gain > length * 0.15));
  // Saving the original and saying where costs about 100 characters.
  return length >= MIN_CHARS && (kind ? gain > length * 0.15 : gain >= 400);
}

/** `own` are the user's filters; one with the name of a built-in filter takes its place. */
export function compressOutput(command: string, raw: string, own: readonly OutputFilter[] = []): CompressedOutput {
  const script = printedCommands(command);
  const kind = kindOf(script);
  const same: CompressedOutput = { kind, text: raw, changed: false, complete: true };
  if (own.some((f) => f.raw && script.commands.some((c) => matchesCommand(f, c.text)))) return same;

  const source = raw.replace(/\r+\n/g, "\n");
  const mine = applyFilters(script, source.split("\n"), own);
  const builtIn = applyFilters(script, mine.lines, BUILT_IN_FILTERS.filter((f) => !own.some((o) => o.name === f.name)));
  const step = kind ? compactKind(kind, command, builtIn.lines) : compactMixed(command, builtIn.lines);

  const joined = step.lines.join("\n");
  const text = kind ? joined.replace(/^(?:[ \t]*\n)+/, "").trimEnd() : joined;
  const shown = text || "(no output besides progress and passing results)";
  const complete = mine.complete && builtIn.complete && step.complete;
  const gain = source.length - shown.length;
  // Names on one line take a fifth fewer tokens than one per line, in as many characters.
  const listed = kind === "list" && complete && source.length >= MIN_CHARS && step.lines.length < builtIn.lines.length / 2;
  if (!listed && (gain <= 0 || (!mine.name && !worthIt(kind, complete, source.length, gain)))) return same;
  return { kind: mine.name ?? kind ?? builtIn.name ?? "mixed", text: shown, changed: true, complete };
}
